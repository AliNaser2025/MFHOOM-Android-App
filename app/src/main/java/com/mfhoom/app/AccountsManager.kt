package com.mfhoom.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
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

    companion object {
        private const val ENCRYPTED_PREFS_NAME = "mfhoom_secure_accounts"
        private const val MASTER_KEY_ALIAS = "_androidx_security_master_key_"
    }

    private val prefs: SharedPreferences = createSafeEncryptedPrefs(appContext)

    private fun createSafeEncryptedPrefs(context: Context): SharedPreferences {
        return try {
            buildEncryptedPrefs(context)
        } catch (_: Throwable) {
            // Reinstall over older APK can invalidate KeyStore key (AEADBadTagException / KeyStoreException).
            // Clear corrupted encrypted prefs XML + KeyStore alias and recreate cleanly once.
            try {
                val prefsDir = File(context.filesDir.parentFile, "shared_prefs")
                File(prefsDir, "$ENCRYPTED_PREFS_NAME.xml").delete()
                val ks = KeyStore.getInstance("AndroidKeyStore")
                ks.load(null)
                if (ks.containsAlias(MASTER_KEY_ALIAS)) {
                    ks.deleteEntry(MASTER_KEY_ALIAS)
                }
                buildEncryptedPrefs(context)
            } catch (_: Throwable) {
                context.getSharedPreferences("mfhoom_accounts_fallback", Context.MODE_PRIVATE)
            }
        }
    }

    private fun buildEncryptedPrefs(context: Context): SharedPreferences {
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        return EncryptedSharedPreferences.create(
            ENCRYPTED_PREFS_NAME,
            masterKeyAlias,
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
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
        val list = mutableListOf<Account>()
        try {
            val arr = JSONArray(json)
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
        } catch (_: Throwable) {}
        return list
    }

    fun exportToJson(): String {
        val wrapper = JSONObject()
        wrapper.put("version", 2)
        wrapper.put("accounts", JSONArray(prefs.getString("accounts_json", "[]") ?: "[]"))
        try {
            val cookiesFile = File(appContext.filesDir, "cookies.txt")
            if (cookiesFile.exists()) {
                wrapper.put("cookies_txt", cookiesFile.readText(Charsets.UTF_8))
            }
        } catch (_: Throwable) {}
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
        } catch (_: Throwable) {
            false
        }
    }
}
