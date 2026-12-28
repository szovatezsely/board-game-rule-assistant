package io.rulesassistant.bgra.service

import io.rulesassistant.bgra.config.IngestionProperties
import io.rulesassistant.bgra.config.WorkerProperties
import io.rulesassistant.bgra.domain.Game
import io.rulesassistant.bgra.domain.GameStatus
import io.rulesassistant.bgra.repository.AudioRepository
import io.rulesassistant.bgra.repository.ChatRepository
import io.rulesassistant.bgra.repository.GameRepository
import io.rulesassistant.bgra.storage.BlobStore
import io.rulesassistant.bgra.web.dto.PageResponse
import io.rulesassistant.bgra.worker.BackgroundWork
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

class GameNotFoundException(id: UUID) :
    RuntimeException("Nem található társasjáték ezzel az azonosítóval: $id")

class InvalidUploadException(message: String) : RuntimeException(message)

class UploadTooLargeException(message: String) : RuntimeException(message)

@Service
class GameService(
    private val games: GameRepository,
    private val chats: ChatRepository,
    private val audio: AudioRepository,
    private val blobs: BlobStore,
    private val images: ImagePreprocessor,
    private val background: BackgroundWork,
    private val properties: IngestionProperties,
    private val workerProperties: WorkerProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    companion object {
        /** Stands in until the pipeline reads the real name off the pages. */
        const val PLACEHOLDER_TITLE = "Feldolgozás alatt…"

        /**
         * A page arrives already shrunk by the browser (a few hundred KB).
         * Lambda accepts at most 6 MB per request, base64-encoded, so this is
         * also the ceiling for a page uploaded without shrinking.
         */
        const val MAX_PAGE_BYTES = 4 * 1024 * 1024

        const val INTERRUPTED_MESSAGE =
            "A feldolgozás megszakadt. Indítsd újra a feldolgozást; a már beolvasott oldalakat nem kell újra fizetni."
    }

    fun listGames(): List<Game> = games.findAll().map(::reportStall)

    fun getGame(id: UUID): Game =
        games.findById(id, withSummary = true)?.let(::reportStall) ?: throw GameNotFoundException(id)

    fun findCover(id: UUID): ByteArray? = blobs.get(BlobStore.coverKey(id))

    /**
     * A game in progress that has not moved for longer than any run can take
     * has lost its run (an invocation that crashed or timed out). It is marked
     * failed, so the UI offers a retry instead of a spinner that never stops.
     * This replaces marking interrupted games failed at startup, which on
     * Lambda — where the app starts all the time — would kill healthy runs.
     */
    private fun reportStall(game: Game): Game {
        if (game.status.isTerminal) return game
        val stalledSince = Instant.now().minus(workerProperties.stallAfter)
        if (game.updatedAt.isAfter(stalledSince)) return game
        if (games.failStalled(game, INTERRUPTED_MESSAGE)) {
            log.warn("Game {} made no progress since {}; marked as interrupted", game.id, game.updatedAt)
        }
        return games.findById(game.id, withSummary = true) ?: game
    }

    /**
     * Per-page transcription state for the detail view. Only the transcript
     * length is exposed — the full text is model context, not UI content.
     */
    fun pageStates(id: UUID): List<PageResponse> =
        games.findPages(id).map { page ->
            PageResponse(
                pageNumber = page.pageNumber,
                transcribed = page.transcribed,
                characterCount = page.characterCount,
                printedPageNumber = page.printedPageNumber,
            )
        }

    // ---------------------------------------------------------------- uploads

    /**
     * Begins an upload. Pages then arrive one request at a time — the whole
     * rulebook would not fit in a single Lambda request — and the game only
     * appears in the library once [finishUpload] confirms every page is there.
     */
    fun startUpload(): UUID = UUID.randomUUID()

    /**
     * Stores one page. Validation happens here, synchronously, so the user
     * learns about an unreadable file immediately. A page the browser already
     * shrank to the vision size is stored exactly as sent; anything larger, or
     * a PNG, is normalised here.
     */
    fun storePage(uploadId: UUID, pageNumber: Int, bytes: ByteArray, filename: String?) {
        if (pageNumber < 1 || pageNumber > properties.maxPagesPerGame) {
            throw InvalidUploadException("Egy szabálykönyv legfeljebb ${properties.maxPagesPerGame} oldalas lehet.")
        }
        if (bytes.size > MAX_PAGE_BYTES) {
            throw UploadTooLargeException(
                "A(z) ${pageNumber}. kép túl nagy (${bytes.size / (1024 * 1024)} MB). Legfeljebb 4 MB lehet egy oldal.",
            )
        }
        // An upload id is a fresh game id; once the game exists its pages are final.
        if (games.exists(uploadId)) throw InvalidUploadException("Ez a feltöltés már lezárult.")

        val name = filename?.takeIf { it.isNotBlank() } ?: "$pageNumber. kép"
        images.validateDecodable(bytes, name)
        blobs.put(BlobStore.pageKey(uploadId, pageNumber), images.normaliseForVision(bytes), "image/jpeg")
    }

    /**
     * Completes an upload: checks that pages 1..[pageCount] all arrived, creates
     * the game with a cover from the first page, and starts ingestion.
     *
     * Pages are kept in the order the browser numbered them. The upload form
     * sorts by name naturally (2.jpg before 10.jpg) and lets the user reorder,
     * so that order is the user's decision. Pages photographed out of order are
     * still put right later, by their printed numbers.
     */
    fun finishUpload(uploadId: UUID, title: String?, pageCount: Int): Game {
        if (pageCount < 1) throw InvalidUploadException("Legalább egy képet fel kell tölteni a szabálykönyvből.")
        if (pageCount > properties.maxPagesPerGame) {
            throw InvalidUploadException(
                "Egyszerre legfeljebb ${properties.maxPagesPerGame} oldal tölthető fel, most $pageCount kép érkezett.",
            )
        }
        if (games.exists(uploadId)) throw InvalidUploadException("Ez a feltöltés már lezárult.")

        val stored = blobs.list(BlobStore.pagePrefix(uploadId)).toSet()
        val missing = (1..pageCount).filterNot { BlobStore.pageKey(uploadId, it) in stored }
        if (missing.isNotEmpty()) {
            throw InvalidUploadException(
                "Nem érkezett meg minden oldal (hiányzik: ${missing.joinToString(", ")}). Próbáld újra a feltöltést.",
            )
        }

        val hasCover = try {
            val first = requireNotNull(blobs.get(BlobStore.pageKey(uploadId, 1)))
            blobs.put(BlobStore.coverKey(uploadId), images.createThumbnail(first), "image/jpeg")
            true
        } catch (e: Exception) {
            log.warn("Could not create a cover for game {}: {}", uploadId, e.message)
            false
        }

        val providedTitle = title?.trim()?.takeIf { it.isNotBlank() }
        val game = games.insert(uploadId, providedTitle ?: PLACEHOLDER_TITLE, pageCount, hasCover)
        (1..pageCount).forEach { games.insertPage(uploadId, it, "image/jpeg") }
        log.info("Stored {} pages for new game {} ('{}')", pageCount, uploadId, game.title)

        background.startIngestion(uploadId, inferTitle = providedTitle == null)
        return getGame(uploadId)
    }

    // ------------------------------------------------------------ processing

    /** Re-runs ingestion for a failed game, reusing every transcript already paid for. */
    fun retryIngestion(id: UUID): Game {
        val game = getGame(id)
        if (!game.status.isTerminal) {
            throw InvalidUploadException("A feldolgozás már folyamatban van.")
        }
        games.updateStatus(id, GameStatus.PENDING, "Újrafeldolgozásra vár", errorMessage = null)
        // If the first attempt died before naming the game, the placeholder is
        // still showing, so the retry has to try again — otherwise a game that
        // failed once keeps "Feldolgozás alatt…" as its title forever.
        background.startIngestion(id, inferTitle = game.title == PLACEHOLDER_TITLE)
        return getGame(id)
    }

    /**
     * Re-reads every page from its stored image and rebuilds the summary.
     *
     * Unlike [retryIngestion], this deliberately throws the existing transcripts
     * away. Transcription quality depends on the prompt, and when that improves
     * — reading order on multi-column spreads, for instance — the only way to
     * benefit is to read the pages again. Costs one Groq call per page, so it is
     * an explicit user action rather than something automatic.
     */
    fun rescan(id: UUID): Game {
        val game = getGame(id)
        if (!game.status.isTerminal) {
            throw InvalidUploadException("A feldolgozás már folyamatban van.")
        }
        val cleared = games.clearTranscripts(id)
        dropNarration(id)
        games.updateProgress(id, pagesProcessed = 0, detail = "Újraolvasásra vár")
        games.updateStatus(id, GameStatus.PENDING, "Újraolvasásra vár", errorMessage = null)
        log.info("Cleared {} transcripts for game {} - full re-scan queued", cleared, id)
        background.startIngestion(id, inferTitle = game.title == PLACEHOLDER_TITLE)
        return getGame(id)
    }

    /**
     * Rewrites the summary from the stored transcripts. No pages are re-read, so
     * this costs one text call and invalidates the cached narration.
     */
    fun regenerateSummary(id: UUID): Game {
        val game = getGame(id)
        if (game.status != GameStatus.READY && game.status != GameStatus.FAILED) {
            throw InvalidUploadException("A feldolgozás még folyamatban van.")
        }
        dropNarration(id)
        games.updateStatus(id, GameStatus.PENDING, "Összefoglaló újragenerálása", errorMessage = null)
        background.startIngestion(id, inferTitle = game.title == PLACEHOLDER_TITLE)
        return getGame(id)
    }

    private fun dropNarration(id: UUID) {
        audio.delete(id)
        blobs.deletePrefix(BlobStore.audioPrefix(id))
    }

    /** Deletes the game, its pages, transcripts, chat and narration, and their files. */
    fun deleteGame(id: UUID) {
        if (!games.delete(id)) throw GameNotFoundException(id)
        blobs.deletePrefix(BlobStore.pagePrefix(id))
        blobs.deletePrefix(BlobStore.audioPrefix(id))
        blobs.delete(BlobStore.coverKey(id))
        log.info("Deleted game {}", id)
    }

    fun clearChat(id: UUID) {
        if (!games.exists(id)) throw GameNotFoundException(id)
        val removed = chats.clearHistory(id)
        log.info("Cleared {} chat messages for game {}", removed, id)
    }
}
