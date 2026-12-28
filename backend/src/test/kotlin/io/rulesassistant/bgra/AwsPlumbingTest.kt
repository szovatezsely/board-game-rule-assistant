package io.rulesassistant.bgra

import io.rulesassistant.bgra.auth.SessionCookies
import io.rulesassistant.bgra.config.AuthProperties
import io.rulesassistant.bgra.config.IngestionProperties
import io.rulesassistant.bgra.config.WorkerProperties
import io.rulesassistant.bgra.service.ImagePreprocessor
import io.rulesassistant.bgra.storage.BlobStore
import io.rulesassistant.bgra.storage.DynamoTable
import io.rulesassistant.bgra.storage.n
import io.rulesassistant.bgra.storage.s
import io.rulesassistant.bgra.worker.Job
import io.rulesassistant.bgra.worker.JobType
import io.rulesassistant.bgra.worker.RunClock
import io.rulesassistant.bgra.worker.WorkerToken
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SessionCookiesTest {

    private val sessions = SessionCookies(AuthProperties(password = "titok"))

    @Test
    fun `an issued cookie is accepted and a tampered one is not`() {
        val cookie = sessions.issue()
        assertTrue(sessions.isValid(cookie))

        val (expiry, signature) = cookie.split('.')
        // Extending the expiry invalidates the signature.
        assertFalse(sessions.isValid("${expiry.toLong() + 3600}.$signature"))
        assertFalse(sessions.isValid("$expiry.${signature.reversed()}"))
        assertFalse(sessions.isValid("garbage"))
        assertFalse(sessions.isValid(null))
    }

    @Test
    fun `changing the password logs every browser out`() {
        val cookie = sessions.issue()
        assertFalse(SessionCookies(AuthProperties(password = "masik")).isValid(cookie))
    }

    @Test
    fun `an expired cookie is rejected`() {
        val expired = SessionCookies(AuthProperties(password = "titok", sessionLifetime = Duration.ofSeconds(-5)))
        assertFalse(expired.isValid(expired.issue()))
    }

    @Test
    fun `password check`() {
        assertTrue(sessions.passwordMatches("titok"))
        assertFalse(sessions.passwordMatches("Titok"))
        assertFalse(SessionCookies(AuthProperties(password = "")).passwordMatches(""))
    }
}

class WorkerPlumbingTest {

    @Test
    fun `worker token depends on the password and never shows in a job's toString`() {
        val token = WorkerToken(AuthProperties(password = "titok"))
        assertTrue(token.matches(token.value()))
        assertFalse(token.matches(null))
        assertNotEquals(token.value(), WorkerToken(AuthProperties(password = "masik")).value())

        val job = Job(JobType.INGEST, UUID.randomUUID(), "run-1", token = token.value())
        assertFalse(job.toString().contains(token.value()))
    }

    @Test
    fun `a run stops starting pages after the soft limit and keeps room for the summary`() {
        val properties = WorkerProperties()
        val fresh = RunClock(properties)
        assertFalse(fresh.pastSoftLimit())
        assertTrue(fresh.hasRoomForSummary())

        val late = RunClock(properties, Instant.now().minus(Duration.ofMinutes(6)))
        assertFalse(late.pastSoftLimit())
        // 14 - 6 = 8 minutes left: not enough for the 10-minute summary reserve.
        assertFalse(late.hasRoomForSummary())

        assertTrue(RunClock(properties, Instant.now().minus(Duration.ofMinutes(12))).pastSoftLimit())
    }

    @Test
    fun `page keys sort in page order`() {
        val id = UUID.randomUUID()
        val keys = listOf(10, 2, 1).map { BlobStore.pageKey(id, it) }.sorted()
        assertEquals(listOf(1, 2, 10).map { BlobStore.pageKey(id, it) }, keys)
    }
}

class DynamoUpdateTest {

    @Test
    fun `null values become removals and reserved words go through placeholders`() {
        val update = DynamoTable.Update()
            .set("status", s("READY"))
            .set("statusDetail", null)
            .set("pagesProcessed", n(3))
            .condition("attribute_exists(#pk) AND #runId = :expectedRun", ":expectedRun" to s("r1"))

        assertEquals("SET #status = :status, #pagesProcessed = :pagesProcessed REMOVE #statusDetail", update.expression())
        assertEquals(
            mapOf(
                "#status" to "status", "#statusDetail" to "statusDetail", "#pagesProcessed" to "pagesProcessed",
                "#pk" to "pk", "#runId" to "runId",
            ),
            update.names,
        )
        assertEquals(setOf(":status", ":pagesProcessed", ":expectedRun"), update.values.keys)
    }
}

class PageNormalisationTest {

    private val preprocessor = ImagePreprocessor(IngestionProperties())

    private fun image(width: Int, height: Int, format: String): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            paint = Color.WHITE
            fillRect(0, 0, width, height)
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    private fun widthOf(bytes: ByteArray) = ImageIO.read(ByteArrayInputStream(bytes)).width

    @Test
    fun `a page the browser already shrank is stored byte for byte`() {
        val shrunk = image(1600, 1200, "jpg")
        assertContentEquals(shrunk, preprocessor.normaliseForVision(shrunk))
    }

    @Test
    fun `an unshrunk photo or a PNG is converted to a vision-sized JPEG`() {
        val large = preprocessor.normaliseForVision(image(4000, 3000, "jpg"))
        assertEquals(1600, widthOf(large))

        val png = preprocessor.normaliseForVision(image(800, 600, "png"))
        assertEquals(0xFF.toByte(), png[0])
        assertEquals(0xD8.toByte(), png[1])
    }
}
