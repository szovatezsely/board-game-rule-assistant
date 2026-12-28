package io.rulesassistant.bgra.domain

import java.time.Instant
import java.util.UUID

/**
 * Lifecycle of a rulebook upload. Ingestion is asynchronous, so the frontend
 * polls the game until it reaches [READY] or [FAILED].
 */
enum class GameStatus {
    /** Images stored, waiting for a worker run to pick the game up. */
    PENDING,

    /** Vision model is reading the pages one by one. */
    TRANSCRIBING,

    /** All pages read, the text model is writing the Hungarian summary. */
    SUMMARIZING,

    /** Summary available; the game can be played back and asked about. */
    READY,

    FAILED,
    ;

    val isTerminal: Boolean get() = this == READY || this == FAILED
}

data class Game(
    val id: UUID,
    val title: String,
    val status: GameStatus,
    val statusDetail: String? = null,
    val errorMessage: String? = null,
    val pageCount: Int = 0,
    val pagesProcessed: Int = 0,
    /** Only loaded by the detail view; listings carry [hasSummary] instead. */
    val summary: String? = null,
    val hasSummary: Boolean = !summary.isNullOrBlank(),
    val hasCover: Boolean = false,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/**
 * One uploaded page and what is known about its transcript. The transcript
 * text itself is stored separately, so listing page states stays cheap.
 */
data class GamePage(
    val gameId: UUID,
    val pageNumber: Int,
    val imageMime: String,
    val transcribed: Boolean,
    val characterCount: Int,
    val printedPageNumber: Int? = null,
)

/** A page together with its image bytes. Only loaded when the bytes are needed. */
data class GamePageImage(
    val pageNumber: Int,
    val imageMime: String,
    val imageData: ByteArray,
) {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = pageNumber
}

enum class ChatRole { USER, ASSISTANT }

data class ChatMessage(
    val id: UUID,
    val gameId: UUID,
    val role: ChatRole,
    val content: String,
    val createdAt: Instant,
)

enum class AudioState { PENDING, READY, FAILED }

/**
 * The narration of a game's summary. The recording itself lives in object
 * storage under [objectKey]; [summaryHash] identifies the summary text and the
 * voice that spoke it, so a changed summary or voice invalidates it.
 */
data class StoredAudio(
    val state: AudioState,
    val summaryHash: String? = null,
    val engine: String? = null,
    val objectKey: String? = null,
    val mimeType: String? = null,
    val errorMessage: String? = null,
    val runId: String? = null,
    val updatedAt: Instant,
)
