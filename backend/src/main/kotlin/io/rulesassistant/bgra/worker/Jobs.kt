package io.rulesassistant.bgra.worker

import io.rulesassistant.bgra.config.AuthProperties
import io.rulesassistant.bgra.config.WorkerProperties
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class JobType { INGEST, NARRATE }

/**
 * One background run. [runId] must match the id the game (or its narration)
 * currently expects, so a duplicate or outdated delivery does nothing.
 */
data class Job(
    val type: JobType,
    val gameId: UUID,
    val runId: String,
    val inferTitle: Boolean = false,
    /** Proves the job came from this app; see [WorkerToken]. */
    val token: String? = null,
) {
    /** Leaves the token out, so it never ends up in a log line. */
    override fun toString(): String = "Job(type=$type, gameId=$gameId, runId=$runId, inferTitle=$inferTitle)"
}

fun newRunId(): String = UUID.randomUUID().toString()

/**
 * Background runs reach the app as plain HTTP requests on `/events` (that is
 * how the Lambda Web Adapter hands over non-HTTP invocations). The same path
 * is reachable through the public function URL, so every job carries this
 * token, derived from the app password, which outsiders do not know.
 */
@Component
class WorkerToken(auth: AuthProperties) {
    private val token: String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(("bgra-worker\n" + auth.password).toByteArray(), "HmacSHA256"))
        doFinal("background-job".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun value(): String = token

    fun matches(candidate: String?): Boolean =
        candidate != null && MessageDigest.isEqual(candidate.toByteArray(), token.toByteArray())
}

/**
 * How long the current run has been going. Lambda stops a run after 15
 * minutes, so long work checks this and hands over to a fresh run in time.
 */
class RunClock(private val properties: WorkerProperties, private val startedAt: Instant = Instant.now()) {
    fun elapsed(): Duration = Duration.between(startedAt, Instant.now())

    /** No new page should be started once this is true. */
    fun pastSoftLimit(): Boolean = elapsed() >= properties.runSoftLimit

    /** Whether enough of the run is left to write the summary without being cut off. */
    fun hasRoomForSummary(): Boolean = properties.runHardLimit.minus(elapsed()) >= properties.summaryReserve
}
