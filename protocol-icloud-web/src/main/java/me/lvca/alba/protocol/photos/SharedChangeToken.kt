package me.lvca.alba.protocol.photos

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Where a shared album read left off: each CloudKit database's zone token by scope ([databases]), every newer album by
 * ID with its zone name ([modern]), and each shared stream's album tag by album ID ([legacy]).
 */
internal data class SharedChangeToken(
    val databases: Map<String, String>,
    val modern: Map<String, String>,
    val legacy: Map<String, String>,
) {
    fun encode(): String = JsonObject(mapOf(
        "v" to JsonPrimitive(VERSION),
        "databases" to databases.json(),
        "modern" to modern.json(),
        "legacy" to legacy.json(),
    )).toString()

    companion object {
        private const val VERSION = 1

        private fun Map<String, String>.json() = JsonObject(mapValues { JsonPrimitive(it.value) })

        private fun JsonObject.strings(key: String): Map<String, String> =
            requireNotNull(this[key]?.jsonObject).mapValues { requireNotNull(it.value.jsonPrimitive.contentOrNull) }

        /** The token [value] encodes, or null when it is not one this version wrote. */
        fun decode(value: String): SharedChangeToken? = runCatching {
            val root = Json.parseToJsonElement(value).jsonObject
            require(root["v"]?.jsonPrimitive?.contentOrNull == VERSION.toString())
            SharedChangeToken(root.strings("databases"), root.strings("modern"), root.strings("legacy"))
        }.getOrNull()
    }
}
