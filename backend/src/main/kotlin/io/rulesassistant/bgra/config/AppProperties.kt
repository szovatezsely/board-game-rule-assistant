package io.rulesassistant.bgra.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties(prefix = "groq")
data class GroqProperties(
    val apiKey: String = "",
    val baseUrl: String = "https://api.groq.com/openai/v1",
    /** Text model used for the Hungarian summary and for answering questions. */
    val textModel: String = "openai/gpt-oss-120b",
    /**
     * Vision model used to read the uploaded rulebook photos; gpt-oss is
     * text-only and cannot accept images at all.
     *
     * This must be a model whose `input_modalities` include `image`. Groq's
     * catalogue changes: the Llama 4 vision models this originally used were
     * retired, and `GET /models` is the authority on what the key can reach.
     * [io.rulesassistant.bgra.config.GroqModelValidator] checks it on startup.
     */
    val visionModel: String = "qwen/qwen3.8-27b",
    /**
     * Groq model that writes the read-aloud summary when Gemini is not
     * configured or unavailable; with a Gemini key, Gemini writes it (see
     * [io.rulesassistant.bgra.gemini.GeminiClient]). Blank means [textModel].
     *
     * Defaults to the Qwen model rather than gpt-oss-120b after a side-by-side
     * test on the same transcripts: gpt-oss misstated the game's goal, kept
     * recognition errors ("az ór" for "az őr"), used the wrong verbs and invented
     * a tie-break rule, and neither a stricter prompt, an editing pass nor medium
     * reasoning fixed that (medium no longer fits in an 8k request). Qwen got the
     * goal and wording right and invented nothing, though it stays closer to the
     * source text. Answers stay on [textModel], which needs its reasoning to
     * combine rules.
     *
     * It shares the vision model's per-minute allowance when both are Qwen; the
     * summary is written after transcription, so they rarely compete.
     */
    val summaryModel: String = "qwen/qwen3.8-27b",
    /** Reasoning effort for [summaryModel]: Qwen takes `none` or `default`, gpt-oss `low`/`medium`/`high`. */
    val summaryReasoningEffort: String = "none",
    /** gpt-oss reasoning budget. Kept low deliberately: rules answers should quote, not ruminate. */
    val reasoningEffort: String = "low",

    /**
     * Reasoning budget for the vision model, disabled by default.
     *
     * Transcription is mechanical: there is nothing to reason about, only text
     * to copy. Left on, the model spent its entire completion allowance thinking
     * about a dense two-column page and returned nothing at all — `finish_reason:
     * length` with an empty body. Switching it off cut a page from roughly 7,500
     * tokens to 2,700 and made the output strictly better.
     *
     * Note the vision model accepts only `none` or `default` here, not the
     * `low`/`medium`/`high` scale gpt-oss uses. Blank omits the parameter.
     */
    val visionReasoningEffort: String = "none",
    /**
     * `hidden` keeps chain-of-thought out of the response body. Without it the
     * vision model returns its deliberation inline and it gets stored as the
     * page transcript. Blank disables the parameter entirely.
     */
    val reasoningFormat: String = "hidden",
    val timeout: Duration = Duration.ofSeconds(180),
    /** Floor on the spacing between two calls, independent of token cost. */
    val minCallInterval: Duration = Duration.ofMillis(1200),
    val maxRetries: Int = 6,

    /**
     * Tokens-per-minute ceiling, measured from `x-ratelimit-limit-tokens`
     * (8000 on the free tier for both models used here).
     *
     * This is the binding constraint on the whole design, and it is easy to
     * misread. Groq counts `max_completion_tokens` against it at request time,
     * not the tokens actually generated — so reserving a large completion
     * budget gets a request rejected before a single token is produced. It also
     * means **no single request may exceed this total**, regardless of the
     * model's 131k context window.
     */
    val maxTokensPerMinute: Int = 8000,

    /**
     * Completion budget for a page transcription on the first attempt.
     *
     * Reserved against the per-minute allowance whether or not it is used, so it
     * is kept close to what a page really needs: measured pages of a card game
     * took 390-500 tokens. A page that runs out is re-read with
     * [visionMaxTokensDense] instead of being stored truncated.
     */
    val visionMaxTokens: Int = 1000,
    /** Completion budget for re-reading a page that did not fit in [visionMaxTokens]. */
    val visionMaxTokensDense: Int = 3500,
    /** Completion budget for the notes of one slice of a long rulebook. */
    val summaryNotesMaxTokens: Int = 2500,
    /** Completion budget for a single answer, including low-effort reasoning. */
    val answerMaxTokens: Int = 1200,

) {
    val hasApiKey: Boolean get() = apiKey.isNotBlank()

    val effectiveSummaryModel: String get() = summaryModel.ifBlank { textModel }

    /**
     * Prompt tokens available to a call reserving [completionTokens], with a
     * safety margin for the tokeniser estimate being approximate.
     */
    fun promptBudget(completionTokens: Int): Int =
        ((maxTokensPerMinute - completionTokens) * 0.9).toInt().coerceAtLeast(500)
}

/** Google Gemini, used for the summary when a key is set; Groq remains the fallback. */
@ConfigurationProperties(prefix = "gemini")
data class GeminiProperties(
    val apiKey: String = "",
    val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    /**
     * Tried in order. Overload on the free tier is per model and comes in
     * spikes, so a second Flash model usually answers when the first does not.
     * Both were checked for Hungarian quality on the same rulebook. Flash only:
     * Pro models have no free-tier quota at all (limit 0).
     */
    val models: List<String> = listOf("gemini-3.8-flash", "gemini-3.5-flash"),
    /** Includes the model's thinking, which measured ~4,000 tokens for an 8-page book. */
    val maxOutputTokens: Int = 24_000,
    /** Rulebook text sent in one call; far below the 1M-token window, but bounds a runaway upload. */
    val maxContextChars: Int = 400_000,
    val timeout: Duration = Duration.ofMinutes(5),
    /**
     * The first model is clearly the best writer, so it is worth waiting for:
     * with pauses growing by [retryDelay] each time, three attempts wait about
     * 45 seconds in total before the next model is tried.
     */
    val primaryAttempts: Int = 3,
    /** Fallback models get a short try each: moving on beats waiting out a spike. */
    val attemptsPerModel: Int = 2,
    val retryDelay: Duration = Duration.ofSeconds(15),
)

@ConfigurationProperties(prefix = "tts")
data class TtsProperties(
    /**
     * `http` calls the TTS container (local development); `lambda` invokes the
     * TTS Lambda function, which writes the recording straight to S3.
     */
    val mode: String = "http",
    val baseUrl: String = "http://tts:8200",
    /** Name of the TTS Lambda function when [mode] is `lambda`. */
    val functionName: String = "",
    val timeout: Duration = Duration.ofMinutes(14),
    /** >1.0 slows the voice down, which measurably helps comprehension of rules text. */
    val lengthScale: Double = 1.06,
    /** Gemini TTS model; used whenever a Gemini key is set and its daily quota is not spent. */
    val geminiModel: String = "gemini-3.8-flash-tts",
    /** One of Gemini's prebuilt voices. */
    val geminiVoice: String = "Kore",
    /** The offline Piper voice, part of the recording's cache key. */
    val piperVoice: String = "hu_HU-anna-medium.onnx",
)

/**
 * Where games live: one DynamoDB table for the structured data and one S3
 * bucket for page images, covers and narration. Locally both are emulated
 * (DynamoDB Local and MinIO) through the endpoint overrides.
 */
@ConfigurationProperties(prefix = "storage")
data class StorageProperties(
    val table: String = "rulebook-assistant",
    val bucket: String = "rulebook-assistant",
    /** Blank uses the region of the environment (AWS_REGION on Lambda). */
    val region: String = "",
    /** Local DynamoDB endpoint; blank means the real service. */
    val dynamodbEndpoint: String = "",
    /** S3 endpoint the backend talks to; blank means the real service. */
    val s3Endpoint: String = "",
    /**
     * S3 endpoint the *browser* reaches, used to sign narration links. Locally
     * the backend talks to `minio:9000` but the browser to `localhost:9000`.
     */
    val s3PublicEndpoint: String = "",
    /** Creates the table and bucket at startup if they are missing (local development only). */
    val createIfMissing: Boolean = false,
    /** How long a signed narration link stays valid. */
    val audioLinkLifetime: Duration = Duration.ofHours(1),
)

/**
 * Background work: ingestion and narration run outside the HTTP request that
 * asked for them. On Lambda that means an asynchronous invocation of the
 * function itself; locally, a single background thread.
 */
@ConfigurationProperties(prefix = "worker")
data class WorkerProperties(
    /** `local` or `lambda`. */
    val mode: String = "local",
    /** The function to invoke in `lambda` mode; defaults to the running function. */
    val functionName: String = "",
    /** Alias or version to invoke; the alias keeps background runs on SnapStart. */
    val qualifier: String = "",
    /**
     * Page transcription stops starting new pages after this long and hands the
     * rest to a fresh run, comfortably inside Lambda's 15-minute ceiling.
     */
    val runSoftLimit: Duration = Duration.ofMinutes(11),
    /** The hard end of a run (Lambda's timeout minus a safety margin). */
    val runHardLimit: Duration = Duration.ofMinutes(14),
    /** The summary is only started with at least this much of the run left. */
    val summaryReserve: Duration = Duration.ofMinutes(10),
    /**
     * A game in progress that has not moved for this long is reported as
     * interrupted, so the UI offers a retry instead of spinning forever.
     * Longer than a whole run, so a slow but live run is never cut off.
     */
    val stallAfter: Duration = Duration.ofMinutes(20),
)

/**
 * The single shared password in front of the app. Blank disables the login,
 * which is only acceptable on a local machine; the AWS deployment requires one.
 */
@ConfigurationProperties(prefix = "auth")
data class AuthProperties(
    val password: String = "",
    val sessionLifetime: Duration = Duration.ofDays(30),
) {
    val enabled: Boolean get() = password.isNotBlank()
}

@ConfigurationProperties(prefix = "ingestion")
data class IngestionProperties(
    /** Longest edge in pixels of the JPEG sent to the vision model. */
    val maxImageEdge: Int = 1600,
    val jpegQuality: Double = 0.8,
    /** Longest edge of the stored library thumbnail. */
    val thumbnailEdge: Int = 640,
    val maxPagesPerGame: Int = 80,
    /** Characters of rulebook text handed to the model. ~4 chars/token keeps us inside 131k. */
    val maxContextChars: Int = 220_000,
)
