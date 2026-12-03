package com.mfhoom.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Account(
    val id: String = UUID.randomUUID().toString(),
    val platform: String,
    val username: String,
    val password: String,
    val notes: String,
    val createdAt: Long = System.currentTimeMillis()
)

class AccountsManager(private val appContext: Context) {

    private val prefs: SharedPreferences

    init {
        prefs = try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                "mfhoom_secure_accounts",
                masterKeyAlias,
                appContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            appContext.getSharedPreferences("mfhoom_accounts_fallback", Context.MODE_PRIVATE)
        } catch (t: Throwable) {
            appContext.getSharedPreferences("mfhoom_accounts_fallback", Context.MODE_PRIVATE)
        }
    }

    fun saveAccounts(accounts: List<Account>) {
        val arr = JSONArray()
        accounts.forEach { acc ->
            val obj = JSONObject()
            obj.put("id", acc.id)
            obj.put("platform", acc.platform)
            obj.put("username", acc.username)
            obj.put("password", acc.password)
            obj.put("notes", acc.notes)
            obj.put("createdAt", acc.createdAt)
            arr.put(obj)
        }
        prefs.edit().putString("accounts_json", arr.toString()).apply()
        PersistentVaultManager.saveDbJson(appContext, "accounts.json", exportToJson())
    }

    fun loadAccounts(): MutableList<Account> {
        val json = prefs.getString("accounts_json", "[]") ?: "[]"
        val arr = JSONArray(json)
        val list = mutableListOf<Account>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(
                Account(
                    id        = obj.optString("id", UUID.randomUUID().toString()),
                    platform  = obj.optString("platform"),
                    username  = obj.optString("username"),
                    password  = obj.optString("password"),
                    notes     = obj.optString("notes"),
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                )
            )
        }
        return list
    }

    fun exportToJson(): String {
        val wrapper = JSONObject()
        wrapper.put("version", 2)
        wrapper.put("accounts", JSONArray(prefs.getString("accounts_json", "[]") ?: "[]"))
        val cookiesFile = File(appContext.filesDir, "cookies.txt")
        if (cookiesFile.exists()) {
            wrapper.put("cookies_txt", cookiesFile.readText(Charsets.UTF_8))
        }
        return wrapper.toString(2)
    }

    fun importFromJson(json: String): Boolean {
        return try {
            val trimmed = json.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                prefs.edit().putString("accounts_json", arr.toString()).apply()
                true
            } else {
                val obj = JSONObject(trimmed)
                val arr = obj.optJSONArray("accounts") ?: JSONArray()
                prefs.edit().putString("accounts_json", arr.toString()).apply()
                val cookiesText = obj.optString("cookies_txt", "")
                if (cookiesText.isNotBlank()) {
                    File(appContext.filesDir, "cookies.txt").writeText(cookiesText, Charsets.UTF_8)
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
