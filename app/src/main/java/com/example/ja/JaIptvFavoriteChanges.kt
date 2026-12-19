package com.example.ja

/** A removal is retained so an older account snapshot cannot restore the favorite. */
internal object JaIptvFavoriteChanges {
    data class Change(val favorite: Boolean, val updatedAt: Long)

    fun merge(local: Map<String, Change>, cloud: Map<String, Change>): Map<String, Change> {
        val result = cloud.toMutableMap()
        for ((id, change) in local) {
            val previous = result[id]
            if (previous == null || change.updatedAt > previous.updatedAt ||
                (change.updatedAt == previous.updatedAt && !change.favorite)) {
                result[id] = change
            }
        }
        return result
    }

    fun membership(legacyIds: Set<String>, changes: Map<String, Change>): Set<String> =
        legacyIds.toMutableSet().apply {
            changes.forEach { (id, change) -> if (change.favorite) add(id) else remove(id) }
        }

    fun encode(changes: Map<String, Change>): String = org.json.JSONObject().apply {
        changes.toSortedMap().forEach { (id, change) -> put(id, org.json.JSONObject()
            .put("favorite", change.favorite).put("updated_at", change.updatedAt)) }
    }.toString()

    fun decode(value: String?): Map<String, Change> = runCatching {
        val json = org.json.JSONObject(value ?: "{}")
        buildMap {
            for (id in json.keys()) {
                val row = json.optJSONObject(id) ?: continue
                if (row.has("favorite")) put(id, Change(row.optBoolean("favorite"), row.optLong("updated_at")))
            }
        }
    }.getOrDefault(emptyMap())
}
