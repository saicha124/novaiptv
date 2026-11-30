package com.novatv.player.data

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

internal fun JsonObject.str(key: String): String {
    val value = get(key) ?: return ""
    if (value.isJsonNull) return ""
    return runCatching { value.asString }.getOrDefault("")
}

internal fun JsonObject.num(key: String): Long {
    val value = get(key) ?: return 0L
    if (value.isJsonNull) return 0L
    return runCatching { value.asLong }.getOrDefault(0L)
}

internal fun JsonObject.flag(key: String): Boolean {
    val value = get(key) ?: return false
    if (value.isJsonNull) return false
    return runCatching {
        if (value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) value.asBoolean
        else value.asString == "1" || value.asString.equals("true", true)
    }.getOrDefault(false)
}

internal fun JsonObject.obj(key: String): JsonObject? {
    val value = get(key) ?: return null
    return if (value.isJsonObject) value.asJsonObject else null
}

internal fun JsonObject.arr(key: String): JsonArray? {
    val value = get(key) ?: return null
    return if (value.isJsonArray) value.asJsonArray else null
}

internal fun JsonArray.objects(): List<JsonObject> =
    filter { it.isJsonObject }.map { it.asJsonObject }

internal fun JsonElement.text(): String {
    if (isJsonNull) return ""
    return runCatching { asString }.getOrDefault("")
}

internal fun JsonObject.firstString(vararg keys: String): String {
    keys.forEach { key -> str(key).takeIf { it.isNotBlank() }?.let { return it } }
    return ""
}
