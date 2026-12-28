package io.rulesassistant.bgra.repository

import io.rulesassistant.bgra.domain.AudioState
import io.rulesassistant.bgra.domain.ChatMessage
import io.rulesassistant.bgra.domain.ChatRole
import io.rulesassistant.bgra.domain.StoredAudio
import io.rulesassistant.bgra.storage.DynamoTable
import io.rulesassistant.bgra.storage.DynamoTable.Update
import io.rulesassistant.bgra.storage.Item
import io.rulesassistant.bgra.storage.long
import io.rulesassistant.bgra.storage.n
import io.rulesassistant.bgra.storage.s
import io.rulesassistant.bgra.storage.str
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

/** Chat history, one item per message in the game's partition, sorted by time. */
@Repository
class ChatRepository(private val table: DynamoTable) {

    private companion object {
        const val CHAT = "CHAT#"

        fun partition(gameId: UUID) = "GAME#$gameId"

        fun sortKey(createdAt: Instant, id: UUID) = CHAT + "%013d".format(createdAt.toEpochMilli()) + "#" + id
    }

    private fun toMessage(gameId: UUID, item: Item) = ChatMessage(
        id = UUID.fromString(item.str("id")),
        gameId = gameId,
        role = ChatRole.valueOf(item.str("role") ?: ChatRole.USER.name),
        content = item.str("content").orEmpty(),
        createdAt = Instant.ofEpochMilli(item.long("createdAt") ?: 0),
    )

    fun append(gameId: UUID, role: ChatRole, content: String): ChatMessage {
        val message = ChatMessage(UUID.randomUUID(), gameId, role, content, Instant.now())
        table.put(
            mapOf(
                "pk" to s(partition(gameId)),
                "sk" to s(sortKey(message.createdAt, message.id)),
                "id" to s(message.id.toString()),
                "role" to s(role.name),
                "content" to s(content),
                "createdAt" to n(message.createdAt.toEpochMilli()),
            ),
        )
        return message
    }

    fun findHistory(gameId: UUID): List<ChatMessage> =
        table.query(partition(gameId), CHAT).map { toMessage(gameId, it) }

    fun exists(message: ChatMessage): Boolean =
        table.get(partition(message.gameId), sortKey(message.createdAt, message.id)) != null

    fun delete(message: ChatMessage) {
        table.delete(partition(message.gameId), sortKey(message.createdAt, message.id))
    }

    fun clearHistory(gameId: UUID): Int {
        val keys = table.query(partition(gameId), CHAT, keysOnly = true)
        table.deleteAll(keys)
        return keys.size
    }
}

/**
 * Narration state per game. The recording itself is in object storage; this
 * records which summary and voice it belongs to, and whether a recording is
 * being made right now, so concurrent plays never start a second synthesis.
 */
@Repository
class AudioRepository(private val table: DynamoTable) {

    private companion object {
        const val AUDIO = "AUDIO"
        const val TTS = "TTS"
        const val STATE = "STATE"

        fun partition(gameId: UUID) = "GAME#$gameId"
    }

    fun find(gameId: UUID): StoredAudio? {
        val item = table.get(partition(gameId), AUDIO) ?: return null
        return StoredAudio(
            state = AudioState.valueOf(item.str("state") ?: AudioState.FAILED.name),
            summaryHash = item.str("summaryHash"),
            engine = item.str("engine"),
            objectKey = item.str("objectKey"),
            mimeType = item.str("mimeType"),
            errorMessage = item.str("errorMessage"),
            runId = item.str("runId"),
            updatedAt = Instant.ofEpochMilli(item.long("updatedAt") ?: 0),
        )
    }

    /**
     * Starts a new recording run, unless one is already under way (seen with
     * [expectedRunId]). The previous recording's key is kept so it can be
     * deleted once the new one exists. Returns false if another request won.
     */
    fun startRun(gameId: UUID, runId: String, expectedRunId: String?): Boolean {
        val update = Update()
            .set("state", s(AudioState.PENDING.name))
            .set("runId", s(runId))
            .set("updatedAt", n(Instant.now().toEpochMilli()))
            .remove("errorMessage")
            .remove("claimedAt")
        if (expectedRunId == null) {
            update.condition("attribute_not_exists(#runId)")
        } else {
            update.condition("#runId = :previousRun", ":previousRun" to s(expectedRunId))
        }
        return table.update(partition(gameId), AUDIO, update)
    }

    fun claimRun(gameId: UUID, runId: String): Boolean =
        table.update(
            partition(gameId), AUDIO,
            Update()
                .set("claimedAt", n(Instant.now().toEpochMilli()))
                .condition("#runId = :expectedRun AND attribute_not_exists(#claimedAt)", ":expectedRun" to s(runId)),
        )

    fun markReady(gameId: UUID, runId: String, summaryHash: String, engine: String, objectKey: String, mimeType: String): Boolean =
        table.update(
            partition(gameId), AUDIO,
            Update()
                .set("state", s(AudioState.READY.name))
                .set("summaryHash", s(summaryHash))
                .set("engine", s(engine))
                .set("objectKey", s(objectKey))
                .set("mimeType", s(mimeType))
                .set("updatedAt", n(Instant.now().toEpochMilli()))
                .remove("runId")
                .remove("claimedAt")
                .remove("errorMessage")
                .condition("#runId = :expectedRun", ":expectedRun" to s(runId)),
        )

    fun markFailed(gameId: UUID, runId: String, message: String) {
        table.update(
            partition(gameId), AUDIO,
            Update()
                .set("state", s(AudioState.FAILED.name))
                .set("errorMessage", s(message))
                .set("updatedAt", n(Instant.now().toEpochMilli()))
                .remove("runId")
                .remove("claimedAt")
                .condition("#runId = :expectedRun", ":expectedRun" to s(runId)),
        )
    }

    fun delete(gameId: UUID) {
        table.delete(partition(gameId), AUDIO)
    }

    /** Until when Gemini TTS must not be asked, because its free daily quota is spent. */
    fun geminiBlockedUntil(): Instant? =
        table.get(TTS, STATE, consistent = false)?.long("geminiBlockedUntil")?.let(Instant::ofEpochMilli)

    fun blockGeminiUntil(until: Instant) {
        table.put(mapOf("pk" to s(TTS), "sk" to s(STATE), "geminiBlockedUntil" to n(until.toEpochMilli())))
    }
}
