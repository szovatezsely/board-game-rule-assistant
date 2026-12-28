package io.rulesassistant.bgra.storage

import io.rulesassistant.bgra.config.StorageProperties
import org.springframework.stereotype.Component
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest
import software.amazon.awssdk.services.dynamodb.model.WriteRequest

typealias Item = Map<String, AttributeValue>

/**
 * The single DynamoDB table every repository shares. Items are addressed by a
 * partition key (`pk`) and a sort key (`sk`):
 *
 * | pk            | sk                       | holds                                 |
 * |---------------|--------------------------|---------------------------------------|
 * | `GAMES`       | `<game id>`              | the game itself (library listing)     |
 * | `GAME#<id>`   | `SUMMARY`                | the summary text                      |
 * | `GAME#<id>`   | `PAGE#0001`              | page state (no text, cheap to poll)   |
 * | `GAME#<id>`   | `TEXT#0001`              | the page transcript                   |
 * | `GAME#<id>`   | `CHAT#<millis>#<id>`     | one chat message                      |
 * | `GAME#<id>`   | `AUDIO`                  | narration state and object key        |
 * | `TTS`         | `STATE`                  | when Gemini TTS may be asked again    |
 *
 * Games share one partition so the library is a single query; everything that
 * belongs to a game shares that game's partition so deleting it is one query
 * plus a batch delete. Large text (summary, transcripts) is kept out of the
 * items that are polled while a rulebook is processed, because a read costs
 * capacity by item size and the table runs on the free provisioned allowance.
 */
@Component
class DynamoTable(
    val client: DynamoDbClient,
    properties: StorageProperties,
) {
    val name: String = properties.table

    fun key(pk: String, sk: String): Item = mapOf("pk" to s(pk), "sk" to s(sk))

    fun get(pk: String, sk: String, consistent: Boolean = true): Item? =
        client.getItem { it.tableName(name).key(key(pk, sk)).consistentRead(consistent) }
            .item()
            .takeIf { it.isNotEmpty() }

    fun put(item: Item) {
        client.putItem { it.tableName(name).item(item) }
    }

    /** Items of one partition, optionally only those whose sort key starts with [skPrefix], in sort-key order. */
    fun query(pk: String, skPrefix: String? = null, consistent: Boolean = true, keysOnly: Boolean = false): List<Item> {
        val values = mutableMapOf(":pk" to s(pk))
        val condition = if (skPrefix != null) {
            values[":prefix"] = s(skPrefix)
            "pk = :pk AND begins_with(sk, :prefix)"
        } else {
            "pk = :pk"
        }
        return client.queryPaginator {
            it.tableName(name)
                .keyConditionExpression(condition)
                .expressionAttributeValues(values)
                .consistentRead(consistent)
                .apply { if (keysOnly) projectionExpression("pk, sk") }
        }.items().toList()
    }

    /**
     * Applies [update] to one item. Returns false when its condition fails,
     * which callers use both for "the game was deleted meanwhile" and for
     * claiming a background run exactly once.
     */
    fun update(pk: String, sk: String, update: Update): Boolean =
        try {
            client.updateItem {
                it.tableName(name)
                    .key(key(pk, sk))
                    .updateExpression(update.expression())
                    .expressionAttributeNames(update.names)
                    .apply {
                        if (update.values.isNotEmpty()) expressionAttributeValues(update.values)
                        update.condition?.let(::conditionExpression)
                    }
            }
            true
        } catch (e: ConditionalCheckFailedException) {
            false
        }

    fun delete(pk: String, sk: String) {
        client.deleteItem { it.tableName(name).key(key(pk, sk)) }
    }

    /** Deletes many items, 25 per request, re-sending whatever DynamoDB throttles. */
    fun deleteAll(keys: List<Item>) {
        keys.map { key -> key.filterKeys { it == "pk" || it == "sk" } }
            .chunked(25)
            .forEach { chunk ->
                var pending: List<WriteRequest> = chunk.map {
                    WriteRequest.builder().deleteRequest(DeleteRequest.builder().key(it).build()).build()
                }
                var attempt = 0
                while (pending.isNotEmpty()) {
                    if (attempt > 0) Thread.sleep((200L shl attempt.coerceAtMost(5)))
                    val response = client.batchWriteItem { it.requestItems(mapOf(name to pending)) }
                    pending = response.unprocessedItems()[name].orEmpty()
                    attempt++
                }
            }
    }

    /** Builds an update expression; every attribute goes through a name placeholder, as `status` is a reserved word. */
    class Update {
        private val sets = mutableListOf<String>()
        private val removes = mutableListOf<String>()
        val names = mutableMapOf<String, String>()
        val values = mutableMapOf<String, AttributeValue>()
        var condition: String? = null
            private set

        /** Sets [attribute], or removes it when [value] is null. */
        fun set(attribute: String, value: AttributeValue?): Update {
            if (value == null) return remove(attribute)
            names["#$attribute"] = attribute
            values[":$attribute"] = value
            sets += "#$attribute = :$attribute"
            return this
        }

        fun remove(attribute: String): Update {
            names["#$attribute"] = attribute
            removes += "#$attribute"
            return this
        }

        /**
         * A condition written with `#name` and `:value` placeholders; names are
         * registered automatically, values are passed in [conditionValues].
         */
        fun condition(expression: String, vararg conditionValues: Pair<String, AttributeValue>): Update {
            Regex("#([A-Za-z]+)").findAll(expression).forEach { names[it.value] = it.groupValues[1] }
            conditionValues.forEach { (placeholder, value) -> values[placeholder] = value }
            condition = expression
            return this
        }

        fun expression(): String = buildString {
            if (sets.isNotEmpty()) append("SET ").append(sets.joinToString(", "))
            if (removes.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append("REMOVE ").append(removes.joinToString(", "))
            }
        }
    }
}

fun s(value: String): AttributeValue = AttributeValue.fromS(value)

fun n(value: Number): AttributeValue = AttributeValue.fromN(value.toString())

fun bool(value: Boolean): AttributeValue = AttributeValue.fromBool(value)

fun Item.str(name: String): String? = this[name]?.s()

fun Item.int(name: String): Int? = this[name]?.n()?.toInt()

fun Item.long(name: String): Long? = this[name]?.n()?.toLong()

fun Item.flag(name: String): Boolean = this[name]?.bool() ?: false
