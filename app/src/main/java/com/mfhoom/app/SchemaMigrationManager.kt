package com.mfhoom.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Direct-Jump Multi-Version Schema Migration Engine:
 * Supports upgrading directly from any older release (e.g., v1.0.0) to v5.5.0+
 * via an idempotent sequential loop while keeping 100% of user data intact.
 */
object SchemaMigrationManager {

    const val CURRENT_SCHEMA_VERSION = 10
    private const val PREFS_NAME = "mfhoom_schema_prefs"
    private const val KEY_SCHEMA_VERSION = "data_schema_version"
    private const val VAULT_META_FILE = "vault_meta.json"

    @Synchronized
    fun runMigrationIfNeeded(context: Context) {
        val ctx = context.applicationContext
        val storedVersion = readStoredSchemaVersion(ctx)
        if (storedVersion >= CURRENT_SCHEMA_VERSION) return

        try {
            val backupDir = File(ctx.cacheDir, "updates/pre_migration_v$storedVersion")
            RollbackManager.snapshotUserData(ctx, backupDir)

            var v = storedVersion
            while (v < CURRENT_SCHEMA_VERSION) {
                migrateStep(ctx, v, v + 1)
                v++
            }
            persistSchemaVersion(ctx, CURRENT_SCHEMA_VERSION)
        } catch (_: Throwable) {}
    }

    private fun readStoredSchemaVersion(context: Context): Int {
        val prefVer = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SCHEMA_VERSION, 0)

        var vaultVer = 0
        try {
            val metaFile = File(PersistentVaultManager.getVaultRoot(context), VAULT_META_FILE)
            if (metaFile.exists() && metaFile.canRead()) {
                val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
                vaultVer = obj.optInt(KEY_SCHEMA_VERSION, 0)
            }
        } catch (_: Throwable) {}

        return maxOf(prefVer, vaultVer)
    }

    private fun persistSchemaVersion(context: Context, version: Int) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_SCHEMA_VERSION, version)
                .commit()

            val metaFile = File(PersistentVaultManager.getVaultRoot(context), VAULT_META_FILE)
            val obj = JSONObject().apply {
                put(KEY_SCHEMA_VERSION, version)
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("updatedAt", System.currentTimeMillis())
            }
            metaFile.writeText(obj.toString(2), Charsets.UTF_8)
        } catch (_: Throwable) {}
    }

    private fun migrateStep(context: Context, fromVersion: Int, toVersion: Int) {
        when (toVersion) {
            in 1..5 -> {
                // Legacy v1-v3 -> migrate loose internal filesDir JSONs & cookies into PersistentVaultManager
                migrateLegacyInternalFiles(context)
            }
            in 6..8 -> {
                // Backfill missing roomSecret, channels, message UUIDs, timestamps, deliveryState, senderId
                backfillLegacyRoomsAndMessages(context)
            }
            9, 10 -> {
                // Ensure all notification channels & vault folder layout exist
                backfillLegacyRoomsAndMessages(context)
                NotificationHelper.ensureAllChannels(context)
                PersistentVaultManager.syncCookiesToVault(context)
            }
        }
    }

    private fun migrateLegacyInternalFiles(context: Context) {
        val legacyRoomCandidates = listOf("rooms.json", "mfhoom_rooms.json", "chat_rooms.json")
        val dbDir = PersistentVaultManager.getDbDir(context)

        val targetRooms = File(dbDir, "rooms.json")
        if (!targetRooms.exists()) {
            for (name in legacyRoomCandidates) {
                val old = File(context.filesDir, name)
                if (old.exists() && old.length() > 2) {
                    try { old.copyTo(targetRooms, overwrite = false) } catch (_: Throwable) {}
                    break
                }
            }
        }

        val legacyMsgCandidates = listOf("messages.json", "mfhoom_messages.json", "chat_messages.json")
        val targetMsgs = File(dbDir, "messages.json")
        if (!targetMsgs.exists()) {
            for (name in legacyMsgCandidates) {
                val old = File(context.filesDir, name)
                if (old.exists() && old.length() > 2) {
                    try { old.copyTo(targetMsgs, overwrite = false) } catch (_: Throwable) {}
                    break
                }
            }
        }

        // Migrate legacy downloads/cookies into vault
        PersistentVaultManager.syncCookiesToVault(context)
    }

    private fun backfillLegacyRoomsAndMessages(context: Context) {
        val devId = IdentityManager.getDeviceId(context)
        try {
            val rawRooms = PersistentVaultManager.readDbJson(context, "rooms.json")
            if (!rawRooms.isNullOrBlank()) {
                val arr = JSONArray(rawRooms)
                var changed = false
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("roomSecret", "").isBlank()) {
                        obj.put("roomSecret", UUID.randomUUID().toString().replace("-", "").take(24))
                        changed = true
                    }
                    if (obj.optString("id", "").isBlank()) {
                        obj.put("id", UUID.randomUUID().toString().take(10))
                        changed = true
                    }
                    if (!obj.has("channels") || obj.optJSONArray("channels")?.length() == 0) {
                        obj.put("channels", JSONArray(listOf("# عام", "# وسائط", "🔊 الغرفة الصوتية")))
                        changed = true
                    }
                }
                if (changed) {
                    PersistentVaultManager.saveDbJson(context, "rooms.json", arr.toString())
                }
            }
        } catch (_: Throwable) {}

        try {
            val rawMsgs = PersistentVaultManager.readDbJson(context, "messages.json")
            if (!rawMsgs.isNullOrBlank()) {
                val arr = JSONArray(rawMsgs)
                var changed = false
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("id", "").isBlank()) {
                        obj.put("id", UUID.randomUUID().toString())
                        changed = true
                    }
                    if (obj.optLong("timestamp", 0L) <= 0L) {
                        val legacyTs = obj.optLong("timestampMs", System.currentTimeMillis())
                        obj.put("timestamp", legacyTs)
                        changed = true
                    }
                    if (obj.optString("deliveryState", "").isBlank()) {
                        obj.put("deliveryState", obj.optString("deliveryStatus", "DELIVERED"))
                        changed = true
                    }
                    if (obj.optString("senderId", "").isBlank()) {
                        obj.put("senderId", obj.optString("senderDeviceId", devId))
                        changed = true
                    }
                    if (obj.optString("channelName", "").isBlank()) {
                        obj.put("channelName", "# عام")
                        changed = true
                    }
                }
                if (changed) {
                    PersistentVaultManager.saveDbJson(context, "messages.json", arr.toString())
                }
            }
        } catch (_: Throwable) {}
    }
}
