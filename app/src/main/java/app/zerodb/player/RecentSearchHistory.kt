package app.zerodb.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONException

/** Local search history, ordered from most to least recent. */
class RecentSearchHistory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("recent_searches", Context.MODE_PRIVATE)

    fun read(): List<String> {
        val raw = try {
            prefs.getString("queries", null)
        } catch (_: ClassCastException) {
            null
        } ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val result = mutableListOf<String>()
            for (index in 0 until array.length()) {
                val query = (array.opt(index) as? String)?.trim().orEmpty()
                if (query.isNotEmpty() && result.none { it.equals(query, ignoreCase = true) }) {
                    result.add(query)
                    if (result.size == LIMIT) break
                }
            }
            result
        } catch (_: JSONException) {
            emptyList()
        }
    }

    fun record(query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return read()
        return save((listOf(trimmed) + read().filterNot { it.equals(trimmed, ignoreCase = true) }).take(LIMIT))
    }

    fun remove(query: String): List<String> =
        save(read().filterNot { it.equals(query.trim(), ignoreCase = true) })

    fun clear(): List<String> = save(emptyList())

    private fun save(queries: List<String>): List<String> {
        prefs.edit().putString("queries", JSONArray(queries).toString()).apply()
        return queries
    }

    private companion object {
        const val LIMIT = 8
    }
}
