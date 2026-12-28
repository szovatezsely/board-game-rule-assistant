package io.rulesassistant.bgra.repository

import io.rulesassistant.bgra.domain.Game
import io.rulesassistant.bgra.domain.GamePage
import io.rulesassistant.bgra.domain.GameStatus
import io.rulesassistant.bgra.service.GameNotFoundException
import io.rulesassistant.bgra.service.PageOrder
import io.rulesassistant.bgra.service.RulebookPage
import io.rulesassistant.bgra.storage.DynamoTable
import io.rulesassistant.bgra.storage.DynamoTable.Update
import io.rulesassistant.bgra.storage.Item
import io.rulesassistant.bgra.storage.bool
import io.rulesassistant.bgra.storage.flag
import io.rulesassistant.bgra.storage.int
import io.rulesassistant.bgra.storage.long
import io.rulesassistant.bgra.storage.n
import io.rulesassistant.bgra.storage.s
import io.rulesassistant.bgra.storage.str
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

/**
 * Games, their pages and transcripts in DynamoDB (see [DynamoTable] for the
 * key layout). Page images live in object storage, not here.
 *
 * Every update of an existing game is conditional on the game still existing:
 * a background run that keeps working after the user deleted its game must not
 * quietly bring the game back. Such an update throws [GameNotFoundException],
 * which ends the run.
 */
@Repository
class GameRepository(private val table: DynamoTable) {

    private companion object {
        const val GAMES = "GAMES"
        const val SUMMARY = "SUMMARY"
        const val PAGE = "PAGE#"
        const val TEXT = "TEXT#"
        val IN_PROGRESS = listOf(GameStatus.PENDING, GameStatus.TRANSCRIBING, GameStatus.SUMMARIZING)

        fun partition(gameId: UUID) = "GAME#$gameId"

        fun pageSk(pageNumber: Int) = PAGE + "%04d".format(pageNumber)

        fun textSk(pageNumber: Int) = TEXT + "%04d".format(pageNumber)
    }

    private fun now(): Instant = Instant.now()

    private fun toGame(item: Item, summary: String? = null) = Game(
        id = UUID.fromString(item.str("sk")),
        title = item.str("title").orEmpty(),
        status = GameStatus.valueOf(item.str("status") ?: GameStatus.FAILED.name),
        statusDetail = item.str("statusDetail"),
        errorMessage = item.str("errorMessage"),
        pageCount = item.int("pageCount") ?: 0,
        pagesProcessed = item.int("pagesProcessed") ?: 0,
        summary = summary,
        hasSummary = item.flag("hasSummary"),
        hasCover = item.flag("hasCover"),
        createdAt = Instant.ofEpochMilli(item.long("createdAt") ?: 0),
        updatedAt = Instant.ofEpochMilli(item.long("updatedAt") ?: 0),
    )

    /** Updates the game item, failing loudly if the game no longer exists. */
    private fun updateGame(id: UUID, update: Update) {
        update.set("updatedAt", n(now().toEpochMilli()))
        if (update.condition == null) update.condition("attribute_exists(#pk)")
        if (!table.update(GAMES, id.toString(), update)) throw GameNotFoundException(id)
    }

    fun insert(id: UUID, title: String, pageCount: Int, hasCover: Boolean): Game {
        val timestamp = n(now().toEpochMilli())
        table.put(
            mapOf(
                "pk" to s(GAMES),
                "sk" to s(id.toString()),
                "title" to s(title),
                "status" to s(GameStatus.PENDING.name),
                "statusDetail" to s("Feldolgozásra vár"),
                "pageCount" to n(pageCount),
                "pagesProcessed" to n(0),
                "hasSummary" to bool(false),
                "hasCover" to bool(hasCover),
                "createdAt" to timestamp,
                "updatedAt" to timestamp,
            ),
        )
        return requireNotNull(findById(id)) { "Game $id disappeared right after insert" }
    }

    fun exists(id: UUID): Boolean = table.get(GAMES, id.toString()) != null

    /** The library, newest first. Eventually consistent: it is polled, and a second's lag is harmless. */
    fun findAll(): List<Game> =
        table.query(GAMES, consistent = false).map { toGame(it) }.sortedByDescending { it.createdAt }

    fun findById(id: UUID, withSummary: Boolean = false): Game? {
        val item = table.get(GAMES, id.toString()) ?: return null
        val summary = if (withSummary && item.flag("hasSummary")) findSummary(id) else null
        return toGame(item, summary)
    }

    fun findSummary(id: UUID): String? = table.get(partition(id), SUMMARY)?.str("text")

    fun updateStatus(id: UUID, status: GameStatus, detail: String?, errorMessage: String? = null) {
        updateGame(
            id,
            Update()
                .set("status", s(status.name))
                .set("statusDetail", detail?.let(::s))
                .set("errorMessage", errorMessage?.let(::s)),
        )
    }

    fun updateProgress(id: UUID, pagesProcessed: Int, detail: String) {
        updateGame(id, Update().set("pagesProcessed", n(pagesProcessed)).set("statusDetail", s(detail)))
    }

    fun updateSummary(id: UUID, summary: String) {
        if (!exists(id)) throw GameNotFoundException(id)
        table.put(mapOf("pk" to s(partition(id)), "sk" to s(SUMMARY), "text" to s(summary)))
        updateGame(id, Update().set("hasSummary", bool(true)))
    }

    fun updateTitle(id: UUID, title: String) {
        updateGame(id, Update().set("title", s(title)))
    }

    /** Removes the game item and everything in its partition. Returns false if there was no such game. */
    fun delete(id: UUID): Boolean {
        if (!exists(id)) return false
        table.delete(GAMES, id.toString())
        table.deleteAll(table.query(partition(id), keysOnly = true))
        return true
    }

    // ------------------------------------------------------- background runs

    /**
     * Names the run that may work on this game next. Any other run — a
     * duplicate delivery of the same event, or one left over from before a
     * retry — finds its id no longer current and stops.
     */
    fun assignRun(id: UUID, runId: String) {
        updateGame(id, Update().set("runId", s(runId)).remove("runClaimedAt"))
    }

    /** Claims the assigned run, exactly once. False means the run is stale or already taken. */
    fun claimRun(id: UUID, runId: String): Boolean =
        table.update(
            GAMES, id.toString(),
            Update()
                .set("runClaimedAt", n(now().toEpochMilli()))
                .set("updatedAt", n(now().toEpochMilli()))
                .condition("#runId = :expectedRun AND attribute_not_exists(#runClaimedAt)", ":expectedRun" to s(runId)),
        )

    fun isCurrentRun(id: UUID, runId: String): Boolean =
        table.get(GAMES, id.toString())?.str("runId") == runId

    fun clearRun(id: UUID) {
        updateGame(id, Update().remove("runId").remove("runClaimedAt"))
    }

    /**
     * Marks a game that stopped moving as failed, so the UI offers a retry.
     * Conditional on it not having moved since it was read, so a run that is
     * merely slow and has just reported progress is left alone.
     */
    fun failStalled(game: Game, message: String): Boolean =
        table.update(
            GAMES, game.id.toString(),
            Update()
                .set("status", s(GameStatus.FAILED.name))
                .remove("statusDetail")
                .set("errorMessage", s(message))
                .set("updatedAt", n(now().toEpochMilli()))
                .remove("runId")
                .remove("runClaimedAt")
                .condition(
                    "#updatedAt = :seenAt AND #status IN (:p, :t, :s)",
                    ":seenAt" to n(game.updatedAt.toEpochMilli()),
                    ":p" to s(IN_PROGRESS[0].name),
                    ":t" to s(IN_PROGRESS[1].name),
                    ":s" to s(IN_PROGRESS[2].name),
                ),
        )

    // ------------------------------------------------------------------ pages

    fun insertPage(gameId: UUID, pageNumber: Int, mime: String) {
        table.put(
            mapOf(
                "pk" to s(partition(gameId)),
                "sk" to s(pageSk(pageNumber)),
                "pageNumber" to n(pageNumber),
                "imageMime" to s(mime),
                "transcribed" to bool(false),
                "charCount" to n(0),
            ),
        )
    }

    fun findPages(gameId: UUID): List<GamePage> =
        table.query(partition(gameId), PAGE).map {
            GamePage(
                gameId = gameId,
                pageNumber = it.int("pageNumber") ?: 0,
                imageMime = it.str("imageMime") ?: "image/jpeg",
                transcribed = it.flag("transcribed"),
                characterCount = it.int("charCount") ?: 0,
                printedPageNumber = it.int("printedPageNumber"),
            )
        }.sortedBy { it.pageNumber }

    /** Stores a page's transcript. The page state is updated first, so a deleted game fails here. */
    fun updateTranscript(gameId: UUID, pageNumber: Int, transcript: String, printedPageNumber: Int?) {
        val stateUpdated = table.update(
            partition(gameId), pageSk(pageNumber),
            Update()
                .set("transcribed", bool(transcript.isNotBlank()))
                .set("charCount", n(transcript.length))
                .set("printedPageNumber", printedPageNumber?.let(::n))
                .condition("attribute_exists(#pk)"),
        )
        if (!stateUpdated) throw GameNotFoundException(gameId)
        table.put(
            buildMap {
                put("pk", s(partition(gameId)))
                put("sk", s(textSk(pageNumber)))
                put("pageNumber", n(pageNumber))
                put("text", s(transcript))
                printedPageNumber?.let { put("printedPageNumber", n(it)) }
            },
        )
    }

    /** Pages still lacking a transcript, so a resumed run skips work already paid for. */
    fun findUntranscribedPageNumbers(gameId: UUID): List<Int> =
        findPages(gameId).filterNot { it.transcribed }.map { it.pageNumber }

    /**
     * Discards every transcript so the pages are read again from the stored
     * images. Used when the transcription prompt improves — the resumable
     * pipeline would otherwise skip pages it has already read.
     */
    fun clearTranscripts(gameId: UUID): Int {
        val pages = findPages(gameId)
        pages.forEach { page ->
            table.update(
                partition(gameId), pageSk(page.pageNumber),
                Update().set("transcribed", bool(false)).set("charCount", n(0)).remove("printedPageNumber"),
            )
        }
        table.deleteAll(table.query(partition(gameId), TEXT, keysOnly = true))
        return pages.count { it.transcribed }
    }

    fun countTranscribed(gameId: UUID): Int = findPages(gameId).count { it.transcribed }

    /**
     * Every transcribed page in upload order, with its printed page number. The
     * callers put them in book order with
     * [io.rulesassistant.bgra.service.PageOrder].
     */
    fun findTranscribedPages(gameId: UUID): List<RulebookPage> =
        table.query(partition(gameId), TEXT)
            .mapNotNull { item ->
                val text = item.str("text")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                RulebookPage(
                    uploadNumber = item.int("pageNumber") ?: 0,
                    printedNumber = item.int("printedPageNumber"),
                    text = text,
                )
            }
            .sortedBy { it.uploadNumber }

    /** The rulebook in book order, capped at [limitChars] of formatted text. */
    fun loadRulebookPages(gameId: UUID, limitChars: Int): List<RulebookPage> {
        var used = 0
        return PageOrder.arrange(findTranscribedPages(gameId)).takeWhile { page ->
            used += page.formattedLength
            used <= limitChars
        }
    }
}
