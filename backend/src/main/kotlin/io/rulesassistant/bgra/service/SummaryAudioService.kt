package io.rulesassistant.bgra.service

import io.rulesassistant.bgra.config.GeminiProperties
import io.rulesassistant.bgra.config.TtsProperties
import io.rulesassistant.bgra.config.WorkerProperties
import io.rulesassistant.bgra.domain.AudioState
import io.rulesassistant.bgra.domain.StoredAudio
import io.rulesassistant.bgra.repository.AudioRepository
import io.rulesassistant.bgra.repository.GameRepository
import io.rulesassistant.bgra.storage.BlobStore
import io.rulesassistant.bgra.tts.SpeechRequest
import io.rulesassistant.bgra.tts.SpeechSynthesizer
import io.rulesassistant.bgra.worker.BackgroundWork
import io.rulesassistant.bgra.worker.Job
import io.rulesassistant.bgra.worker.newRunId
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Where the narration of a game stands, as the player needs to know it. */
sealed interface NarrationStatus {
    /** Ready to play from [url], a time-limited link. */
    data class Ready(val url: String, val engine: String) : NarrationStatus

    /** Being recorded right now. */
    data object Pending : NarrationStatus

    /** Not recorded for the current summary yet (or the last attempt failed). */
    data class Missing(val errorMessage: String?) : NarrationStatus
}

/**
 * Serves the spoken summary, synthesising it at most once per summary version.
 *
 * The user wanted to replay the narration freely, so caching is the whole point
 * here: offline Piper runs at roughly 2.5x realtime and Gemini costs free-tier
 * requests, so a summary is synthesised once per voice and replayed for free.
 *
 * Recording takes from under a minute (Gemini) to several minutes (Piper), far
 * longer than a request may stay open behind CloudFront, so it runs in a
 * background run and the player polls [status] until the MP3 is there.
 */
@Service
class SummaryAudioService(
    private val games: GameRepository,
    private val audio: AudioRepository,
    private val blobs: BlobStore,
    private val speech: SpeechSynthesizer,
    private val tts: TtsProperties,
    private val gemini: GeminiProperties,
    private val workerProperties: WorkerProperties,
    @Lazy private val background: BackgroundWork,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val geminiId get() = "gemini:${tts.geminiModel}:${tts.geminiVoice}"
    private val piperId get() = "piper:${tts.piperVoice}"

    /**
     * The voice a recording made now would use. Part of the cache key: switching
     * from Piper to Gemini (or to another voice) must re-record, not replay the
     * old recording. While Gemini's daily quota is spent this is Piper, so the
     * Piper recording made as a fallback is replayed instead of re-made.
     */
    private fun preferredEngine(): String {
        if (gemini.apiKey.isBlank()) return piperId
        val blockedUntil = audio.geminiBlockedUntil()
        return if (blockedUntil != null && Instant.now().isBefore(blockedUntil)) piperId else geminiId
    }

    private fun summaryOf(gameId: UUID): String {
        val game = games.findById(gameId, withSummary = true) ?: throw GameNotFoundException(gameId)
        return game.summary?.takeIf { it.isNotBlank() }
            ?: throw GameNotReadyException(
                "Ehhez a játékhoz még nem készült összefoglaló, ezért nincs mit felolvasni.",
            )
    }

    /** A recording in progress for longer than a run can take has lost its run. */
    private fun isStale(stored: StoredAudio): Boolean =
        stored.updatedAt.isBefore(Instant.now().minus(workerProperties.stallAfter))

    /** Reports the narration without starting anything. */
    fun status(gameId: UUID): NarrationStatus = statusFor(audio.find(gameId), sha256(preferredEngine() + "\n" + summaryOf(gameId)))

    private fun statusFor(stored: StoredAudio?, currentHash: String): NarrationStatus = when {
        stored == null -> NarrationStatus.Missing(null)
        stored.state == AudioState.PENDING && !isStale(stored) -> NarrationStatus.Pending
        stored.state == AudioState.READY && stored.summaryHash == currentHash && stored.objectKey != null ->
            NarrationStatus.Ready(blobs.signedUrl(stored.objectKey), stored.engine.orEmpty())
        stored.state == AudioState.FAILED -> NarrationStatus.Missing(stored.errorMessage)
        else -> NarrationStatus.Missing(null)
    }

    /** Returns the narration if it is current, and starts recording it otherwise. */
    fun request(gameId: UUID): NarrationStatus {
        val summary = summaryOf(gameId)
        val stored = audio.find(gameId)
        val status = statusFor(stored, sha256(preferredEngine() + "\n" + summary))
        if (status !is NarrationStatus.Missing) return status

        val runId = newRunId()
        // Two tabs pressing play at once: only one of them starts a recording.
        if (!audio.startRun(gameId, runId, expectedRunId = stored?.runId)) {
            return statusFor(audio.find(gameId), sha256(preferredEngine() + "\n" + summary))
        }
        try {
            background.startNarration(gameId, runId)
        } catch (e: Exception) {
            log.error("Could not start narration for game {}", gameId, e)
            audio.markFailed(gameId, runId, "A felolvasás nem indult el. Próbáld újra.")
            return NarrationStatus.Missing("A felolvasás nem indult el. Próbáld újra.")
        }
        log.info("Narration of game {} queued (run {})", gameId, runId)
        return NarrationStatus.Pending
    }

    /** Background run: records the summary and stores it. */
    fun run(job: Job) {
        val gameId = job.gameId
        if (!audio.claimRun(gameId, job.runId)) {
            log.info("Narration run {} for game {} is not current; nothing to do", job.runId, gameId)
            return
        }
        try {
            val summary = summaryOf(gameId)
            val previousKey = audio.find(gameId)?.objectKey
            val preferred = preferredEngine()
            // Named after what was requested; the stored hash follows the voice
            // that actually spoke, so a Piper fallback is re-made with Gemini
            // once Gemini is available again.
            val key = BlobStore.audioKey(gameId, sha256(job.runId + "\n" + summary).take(32))
            val result = speech.synthesize(SpeechRequest(summary, allowGemini = preferred == geminiId, objectKey = key))
            result.geminiBlockedUntil?.let {
                log.warn("Gemini TTS daily quota spent; Piper reads until {}", it)
                audio.blockGeminiUntil(it)
            }
            val storedHash = sha256(result.engine + "\n" + summary)
            if (audio.markReady(gameId, job.runId, storedHash, result.engine, key, result.mimeType)) {
                log.info("Stored narration for game {} ({})", gameId, result.engine)
                if (previousKey != null && previousKey != key) blobs.delete(previousKey)
            } else {
                // Superseded (summary regenerated or game deleted) while recording.
                blobs.delete(key)
            }
        } catch (e: Exception) {
            log.error("Narration failed for game {}", gameId, e)
            audio.markFailed(gameId, job.runId, e.message ?: "A felolvasás nem sikerült.")
        }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
