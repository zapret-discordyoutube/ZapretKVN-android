package io.github.zapretkvn.android.profiles

import io.github.zapretkvn.android.config.JsonConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The name of a server is its tag, and the stars and the servers fixed for a service are kept by it. A subscription that renames its lines
 * would lose them, so a refresh is compared by what a line really is: the whole outbound (address, protocol, key) without its tag.
 */
internal object ServerRenames {
    /**
     * Old tag → new tag, only where exactly one line had this content before and exactly one has it now. Also when the old name now belongs
     * to another line («Cluk · 2» after a line above it was removed): the star follows the line, not the number.
     */
    fun between(oldJson: String, newJson: String): Map<String, String> {
        if (oldJson == newJson) return emptyMap()
        val before = lines(oldJson)
        val after = lines(newJson)
        val moved = before.filter { (tag, content) -> after[tag] != content }
        if (moved.isEmpty()) return emptyMap()
        val oldContents = before.values.groupingBy { it }.eachCount()
        val newByContent = after.entries.groupBy({ it.value }, { it.key })
        return moved.mapNotNull { (tag, content) ->
            if (oldContents[content] != 1) return@mapNotNull null
            newByContent[content]?.singleOrNull()?.let { tag to it }
        }.toMap()
    }

    private fun lines(json: String): Map<String, JsonObject> = runCatching {
        ((JsonConfig.parse(json) as JsonObject)["outbounds"] as? JsonArray).orEmpty().mapNotNull { element ->
            val outbound = element as? JsonObject ?: return@mapNotNull null
            val tag = (outbound["tag"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if ("server" !in outbound) null else tag to JsonObject(outbound.filterKeys { it != "tag" })
        }.toMap()
    }.getOrDefault(emptyMap())
}

/** Writes a refreshed subscription: the server chosen meanwhile stays chosen, and what is kept by a server's name follows its new name. */
internal suspend fun ProfileStore.applyRefreshed(profileId: String, preparedJson: String, onRenamed: suspend (profileId: String, names: Map<String, String>) -> Unit) {
    val current = read(profileId).json
    val next = ManagedProfileEditor.preserveSelectorDefaults(current, preparedJson).json
    update(profileId, next)
    val names = ServerRenames.between(current, next)
    if (names.isNotEmpty()) onRenamed(profileId, names)
}
