package io.rulesassistant.bgra.tts

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import io.rulesassistant.bgra.config.TtsProperties
import io.rulesassistant.bgra.storage.BlobStore
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Lazy
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.lambda.LambdaClient
import software.amazon.awssdk.services.lambda.model.InvocationType
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant

class TtsException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** What to read out, and with which voices. */
data class SpeechRequest(
    val text: String,
    /** False while Gemini's daily quota is known to be spent: Piper reads it straight away. */
    val allowGemini: Boolean,
    /** Where the finished MP3 must be stored. */
    val objectKey: String,
)

/** The engine that actually spoke (Gemini, or Piper as fallback). */
data class SpeechResult(
    val engine: String,
    val mimeType: String,
    /** Set when Gemini reported its daily quota as spent. */
    val geminiBlockedUntil: Instant?,
)

/**
 * Renders Hungarian speech: Gemini TTS when a key is set, offline Piper
 * otherwise or as the fallback. The result is an MP3 in object storage.
 */
interface SpeechSynthesizer {
    fun synthesize(request: SpeechRequest): SpeechResult
}

@JsonIgnoreProperties(ignoreUnknown = true)
private data class LambdaSpeechResponse(
    @JsonProperty("engine") val engine: String? = null,
    @JsonProperty("content_type") val contentType: String? = null,
    @JsonProperty("gemini_blocked_until") val geminiBlockedUntil: Double? = null,
    @JsonProperty("error") val error: String? = null,
)

private fun requestBody(request: SpeechRequest, properties: TtsProperties) = mapOf(
    "text" to request.text,
    "length_scale" to properties.lengthScale,
    "allow_gemini" to request.allowGemini,
    "gemini_model" to properties.geminiModel,
    "gemini_voice" to properties.geminiVoice,
)

/**
 * Local development: the TTS container answers with the MP3, which is then
 * stored the same way the TTS Lambda stores it on AWS.
 */
@Component
@ConditionalOnProperty(prefix = "tts", name = ["mode"], havingValue = "http", matchIfMissing = true)
class HttpSpeechSynthesizer(
    private val properties: TtsProperties,
    private val blobs: BlobStore,
    restClientBuilder: RestClient.Builder,
) : SpeechSynthesizer {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * HTTP/1.1 is pinned deliberately: the JDK client otherwise opens with an
     * h2c upgrade, which uvicorn's h11 worker rejects, and the request body
     * never arrives. The read timeout is long because a Piper recording of a
     * long summary takes minutes.
     */
    private val client: RestClient = restClientBuilder
        .baseUrl(properties.baseUrl)
        .requestFactory(
            JdkClientHttpRequestFactory(
                HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(10))
                    .build(),
            ).apply { setReadTimeout(properties.timeout) },
        )
        .build()

    override fun synthesize(request: SpeechRequest): SpeechResult {
        log.info("Requesting speech synthesis for {} characters", request.text.length)
        val response = try {
            client.post()
                .uri("/synthesize")
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody(request, properties))
                .retrieve()
                .toEntity(ByteArray::class.java)
        } catch (e: Exception) {
            throw TtsException("A felolvasó szolgáltatás nem érhető el vagy hibát adott: ${e.message}", e)
        }
        val audio = response.body?.takeIf { it.isNotEmpty() }
            ?: throw TtsException("A felolvasó szolgáltatás üres hangfájlt adott vissza.")
        val mime = response.headers.contentType?.toString() ?: "audio/mpeg"
        blobs.put(request.objectKey, audio, mime)
        return SpeechResult(
            engine = response.headers.getFirst("X-TTS-Engine") ?: "unknown",
            mimeType = mime,
            geminiBlockedUntil = response.headers.getFirst("X-Gemini-Blocked-Until")
                ?.toDoubleOrNull()?.let { Instant.ofEpochMilli((it * 1000).toLong()) },
        )
    }
}

/**
 * On AWS: the TTS Lambda function, called synchronously from a background run.
 * It writes the MP3 to the bucket itself, so only a small JSON reply comes back.
 */
@Component
@ConditionalOnProperty(prefix = "tts", name = ["mode"], havingValue = "lambda")
class LambdaSpeechSynthesizer(
    private val properties: TtsProperties,
    private val blobs: BlobStore,
    @Lazy private val lambda: LambdaClient,
    private val json: ObjectMapper,
) : SpeechSynthesizer {
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require(properties.functionName.isNotBlank()) { "tts.function-name must be set when tts.mode is lambda" }
    }

    override fun synthesize(request: SpeechRequest): SpeechResult {
        log.info("Invoking {} for {} characters of speech", properties.functionName, request.text.length)
        val payload = requestBody(request, properties) + mapOf("bucket" to blobs.bucket, "key" to request.objectKey)
        val response = try {
            lambda.invoke {
                it.functionName(properties.functionName)
                    .invocationType(InvocationType.REQUEST_RESPONSE)
                    .payload(SdkBytes.fromByteArray(json.writeValueAsBytes(payload)))
            }
        } catch (e: Exception) {
            throw TtsException("A felolvasó szolgáltatás nem érhető el: ${e.message}", e)
        }
        val body = response.payload()?.asUtf8String().orEmpty()
        if (response.functionError() != null) {
            throw TtsException("A felolvasó szolgáltatás hibát adott: ${body.take(300)}")
        }
        val result = json.readValue(body, LambdaSpeechResponse::class.java)
        if (result.error != null || result.engine == null) {
            throw TtsException("A felolvasó szolgáltatás hibát adott: ${result.error ?: body.take(300)}")
        }
        return SpeechResult(
            engine = result.engine,
            mimeType = result.contentType ?: "audio/mpeg",
            geminiBlockedUntil = result.geminiBlockedUntil?.let { Instant.ofEpochMilli((it * 1000).toLong()) },
        )
    }
}
