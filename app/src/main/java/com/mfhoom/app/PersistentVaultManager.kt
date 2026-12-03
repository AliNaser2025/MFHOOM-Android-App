package com.mfhoom.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import java.io.File

data class VaultRestoreReport(
    val foundExistingVault: Boolean,
    val accountsCount: Int = 0,
    val roomsCount: Int = 0,
    val messagesCount: Int = 0,
    val mediaFilesCount: Int = 0,
    val cookiesRestored: Boolean = false
)

object PersistentVaultManager {

    private const val VAULT_FOLDER_NAME = "MFHOOM_Vault"

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun buildAllFilesPermissionIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            } catch (_: Exception) {
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }
    }

    fun getVaultRoot(context: Context): File {
        val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val primary = File(docs, VAULT_FOLDER_NAME)
        return try {
            if (!primary.exists()) primary.mkdirs()
            if (primary.exists() && primary.canWrite()) {
                primary
            } else {
                File(context.getExternalFilesDir(null) ?: context.filesDir, VAULT_FOLDER_NAME).apply { mkdirs() }
            }
        } catch (_: Exception) {
            File(context.filesDir, VAULT_FOLDER_NAME).apply { mkdirs() }
        }
    }

    fun getDbDir(context: Context): File = File(getVaultRoot(context), "db").apply { mkdirs() }
    fun getCookiesDir(context: Context): File = File(getVaultRoot(context), "cookies").apply { mkdirs() }
    fun getMediaImagesDir(context: Context): File = File(getVaultRoot(context), "media/images").apply { mkdirs() }
    fun getMediaVideosDir(context: Context): File = File(getVaultRoot(context), "media/videos").apply { mkdirs() }
    fun getMediaAudioDir(context: Context): File = File(getVaultRoot(context), "media/audio").apply { mkdirs() }

    fun getVaultCookiesFile(context: Context): File = File(getCookiesDir(context), "cookies.txt")

    fun syncCookiesToVault(context: Context) {
        try {
            val internal = File(context.filesDir, "cookies.txt")
            val external = getVaultCookiesFile(context)
            if (internal.exists() && internal.length() > 50) {
                internal.copyTo(external, overwrite = true)
            }
        } catch (_: Exception) {}
    }

    fun saveDbJson(context: Context, fileName: String, json: String) {
        try {
            File(getDbDir(context), fileName).writeText(json, Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    fun readDbJson(context: Context, fileName: String): String? {
        return try {
            val f = File(getDbDir(context), fileName)
            if (f.exists()) f.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Scans /storage/emulated/0/Documents/MFHOOM_Vault/ on launch.
     * If existing data is found after a fresh install, restores accounts, cookies, profile, rooms & media.
     */
    fun restoreVaultIfPresent(context: Context): VaultRestoreReport {
        val dbDir = getDbDir(context)
        val accountsFile = File(dbDir, "accounts.json")
        val roomsFile = File(dbDir, "rooms.json")
        val msgsFile = File(dbDir, "messages.json")
        val vaultCookies = getVaultCookiesFile(context)

        val hasAnyData = accountsFile.exists() || roomsFile.exists() || msgsFile.exists() || vaultCookies.exists()
        if (!hasAnyData) {
            return VaultRestoreReport(foundExistingVault = false)
        }

        var cookiesRestored = false
        val internalCookies = File(context.filesDir, "cookies.txt")
        if (vaultCookies.exists() && vaultCookies.length() > 50 && (!internalCookies.exists() || internalCookies.length() < 50)) {
            try {
                vaultCookies.copyTo(internalCookies, overwrite = true)
                cookiesRestored = true
            } catch (_: Exception) {}
        }

        var accountsCount = 0
        if (accountsFile.exists()) {
            try {
                val mgr = AccountsManager(context)
                if (mgr.loadAccounts().isEmpty()) {
                    val raw = accountsFile.readText(Charsets.UTF_8)
                    if (mgr.importFromJson(raw)) {
                        accountsCount = mgr.loadAccounts().size
                    }
                } else {
                    accountsCount = mgr.loadAccounts().size
                }
            } catch (_: Exception) {}
        }

        val roomsCount = ChatRepository.loadRooms(context).size
        val msgsCount = ChatRepository.countAllMessages(context)
        val mediaCount = countFiles(getMediaImagesDir(context)) +
            countFiles(getMediaVideosDir(context)) +
            countFiles(getMediaAudioDir(context))

        return VaultRestoreReport(
            foundExistingVault = true,
            accountsCount = accountsCount,
            roomsCount = roomsCount,
            messagesCount = msgsCount,
            mediaFilesCount = mediaCount,
            cookiesRestored = cookiesRestored
        )
    }

    private fun countFiles(dir: File): Int {
        if (!dir.exists() || !dir.isDirectory) return 0
        return dir.listFiles()?.count { it.isFile } ?: 0
    }
}
