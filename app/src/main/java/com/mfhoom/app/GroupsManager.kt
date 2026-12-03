package com.mfhoom.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class BroadcastGroup(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val memberIds: List<String>,
    val memberNames: List<String>
)

object GroupsManager {

    private const val PREFS_NAME = "mfhoom_groups_prefs"
    private const val KEY_GROUPS = "broadcast_groups"

    @Synchronized
    fun loadGroups(context: Context): MutableList<BroadcastGroup> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_GROUPS, "[]") ?: "[]"
        val list = mutableListOf<BroadcastGroup>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val idsArr = obj.optJSONArray("memberIds") ?: JSONArray()
                val namesArr = obj.optJSONArray("memberNames") ?: JSONArray()
                val ids = mutableListOf<String>()
                val names = mutableListOf<String>()
                for (j in 0 until idsArr.length()) ids.add(idsArr.getString(j))
                for (j in 0 until namesArr.length()) names.add(namesArr.getString(j))
                list.add(
                    BroadcastGroup(
                        id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                        name = obj.optString("name", "مجموعة"),
                        memberIds = ids,
                        memberNames = names
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun addGroup(context: Context, name: String, devices: List<DiscoveredDevice>): BroadcastGroup {
        val groups = loadGroups(context)
        val group = BroadcastGroup(
            name = name.trim(),
            memberIds = devices.map { it.id },
            memberNames = devices.map { it.name }
        )
        groups.add(0, group)
        saveGroups(context, groups)
        return group
    }

    @Synchronized
    fun deleteGroup(context: Context, groupId: String) {
        val groups = loadGroups(context)
        groups.removeAll { it.id == groupId }
        saveGroups(context, groups)
    }

    private fun saveGroups(context: Context, groups: List<BroadcastGroup>) {
        val arr = JSONArray()
        for (g in groups) {
            val obj = JSONObject()
            obj.put("id", g.id)
            obj.put("name", g.name)
            obj.put("memberIds", JSONArray(g.memberIds))
            obj.put("memberNames", JSONArray(g.memberNames))
            arr.put(obj)
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_GROUPS, arr.toString()).apply()
    }
}
