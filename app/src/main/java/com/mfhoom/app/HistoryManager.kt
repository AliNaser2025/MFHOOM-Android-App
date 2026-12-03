package com.mfhoom.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class HistoryItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val filePath: String,
    val isVideo: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
    val fileSize: Long = 0L,
    val source: String = "التحميل",
    val status: String = "Success"
)

object HistoryManager {

    private const val PREFS_NAME = "mfhoom_history_prefs"
    private const val KEY_HISTORY = "history_items"

    @Synchronized
    fun addHistoryItem(context: Context, item: HistoryItem) {
        val list = loadHistory(context).toMutableList()
        if (item.filePath.isNotBlank()) {
            list.removeAll { it.filePath == item.filePath && it.status == item.status }
        }
        list.add(0, item)
        saveHistory(context, list)
    }

    @Synchronized
    fun loadHistory(context: Context): List<HistoryItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_HISTORY, "[]") ?: "[]"
        val list = mutableListOf<HistoryItem>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val path = obj.optString("filePath")
                val file = if (path.isNotBlank()) File(path) else null
                val actualSize = if (file != null && file.exists()) file.length() else obj.optLong("fileSize", 0L)

                list.add(
                    HistoryItem(
                        id        = obj.optString("id", UUID.randomUUID().toString()),
                        title     = obj.optString("title", "بدون عنوان"),
                        filePath  = path,
                        isVideo   = obj.optBoolean("isVideo", true),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        fileSize  = actualSize,
                        source    = obj.optString("source", "التحميل"),
                        status    = obj.optString("status", "Success")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    @Synchronized
    fun deleteHistoryItem(context: Context, id: String) {
        val list = loadHistory(context).toMutableList()
        list.removeAll { it.id == id }
        saveHistory(context, list)
    }

    @Synchronized
    fun clearHistory(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    private fun saveHistory(context: Context, list: List<HistoryItem>) {
        val arr = JSONArray()
        for (item in list.take(200)) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("title", item.title)
            obj.put("filePath", item.filePath)
            obj.put("isVideo", item.isVideo)
            obj.put("timestamp", item.timestamp)
            obj.put("fileSize", item.fileSize)
            obj.put("source", item.source)
            obj.put("status", item.status)
            arr.put(obj)
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
    }
}
