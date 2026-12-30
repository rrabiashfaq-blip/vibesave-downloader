package com.vibesave.anime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class HistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences("vibesave_history", Context.MODE_PRIVATE)
    private val keyItems = "items_v1"
    private val maxItems = 60

    @Synchronized
    fun add(entry: JSONObject) {
        val current = getAll()
        val updated = JSONArray()
        updated.put(entry)
        val entryId = entry.optString("id")
        for (i in 0 until current.length()) {
            if (updated.length() >= maxItems) break
            val item = current.optJSONObject(i) ?: continue
            if (item.optString("id") != entryId) {
                updated.put(item)
            }
        }
        prefs.edit().putString(keyItems, updated.toString()).apply()
    }

    @Synchronized
    fun getAll(): JSONArray {
        val raw = prefs.getString(keyItems, "[]") ?: "[]"
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    fun remove(id: String) {
        val current = getAll()
        val updated = JSONArray()
        for (i in 0 until current.length()) {
            val item = current.optJSONObject(i) ?: continue
            if (item.optString("id") != id) {
                updated.put(item)
            }
        }
        prefs.edit().putString(keyItems, updated.toString()).apply()
    }

    @Synchronized
    fun clearAll() {
        prefs.edit().putString(keyItems, "[]").apply()
    }
}
