package io.rulesassistant.bgra.storage

import io.rulesassistant.bgra.config.StorageProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.Delete
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.util.UUID

/**
 * Binary data that has no business in the database: page images, cover
 * thumbnails and narration. A private S3 bucket (MinIO locally).
 */
@Component
class BlobStore(
    private val s3: S3Client,
    private val presigner: S3Presigner,
    private val properties: StorageProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val bucket: String get() = properties.bucket

    companion object {
        fun pagePrefix(gameId: UUID) = "pages/$gameId/"

        /** Zero-padded so a listing comes back in page order. */
        fun pageKey(gameId: UUID, pageNumber: Int) = pagePrefix(gameId) + "%03d.jpg".format(pageNumber)

        fun coverKey(gameId: UUID) = "covers/$gameId.jpg"

        fun audioPrefix(gameId: UUID) = "audio/$gameId/"

        fun audioKey(gameId: UUID, summaryHash: String) = audioPrefix(gameId) + "$summaryHash.mp3"
    }

    fun put(key: String, bytes: ByteArray, contentType: String) {
        s3.putObject({ it.bucket(bucket).key(key).contentType(contentType) }, RequestBody.fromBytes(bytes))
    }

    fun get(key: String): ByteArray? =
        try {
            s3.getObjectAsBytes { it.bucket(bucket).key(key) }.asByteArray()
        } catch (e: NoSuchKeyException) {
            null
        }

    /** Every key under [prefix], in key order. */
    fun list(prefix: String): List<String> =
        s3.listObjectsV2Paginator { it.bucket(bucket).prefix(prefix) }
            .contents()
            .map { it.key() }
            .sorted()

    fun delete(key: String) {
        s3.deleteObject { it.bucket(bucket).key(key) }
    }

    fun deletePrefix(prefix: String) {
        list(prefix).chunked(1000).forEach { keys ->
            s3.deleteObjects {
                it.bucket(bucket).delete(
                    Delete.builder().objects(keys.map { key -> ObjectIdentifier.builder().key(key).build() }).build(),
                )
            }
        }
        log.debug("Deleted objects under {}", prefix)
    }

    /** A time-limited link the browser can fetch the object from directly. */
    fun signedUrl(key: String): String =
        presigner.presignGetObject {
            it.signatureDuration(properties.audioLinkLifetime)
                .getObjectRequest { request -> request.bucket(bucket).key(key) }
        }.url().toString()
}
