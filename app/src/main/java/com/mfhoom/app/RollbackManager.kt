package com.mfhoom.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Handles Pre-Update Backups, Crash-Triggered Auto-Rollback, and User-Initiated Rollback.
 */
object RollbackManager {

    private const val PREFS_NAME = "mfhoom_updater_prefs"
    private const val KEY_PREV_CODE = "previous_working_version_code"
    private const val KEY_PREV_RUN = "previous_working_build_run"
    private const val KEY_PREV_NAME = "previous_working_version_name"
    private const val KEY_PENDING_TARGET_CODE = "pending_target_version_code"
    private const val KEY_PENDING_VERIFY = "update_pending_verify"
    private const val KEY_BLOCKED_BROKEN = "blocked_broken_version"
    private const val KEY_BLOCKED_BROKEN_RUN = "blocked_broken_build_run"
    private const val KEY_ROLLBACK_REQUIRED = "rollback_required"

    fun getUpdatesDir(context: Context): File {
        return File(context.cacheDir, "updates").apply { mkdirs() }
    }

    fun getRollbackApkFile(context: Context): File {
        return File(getUpdatesDir(context), "rollback_previous.apk")
    }

    fun getPreUpdateBackupDir(context: Context): File {
        return File(getUpdatesDir(context), "pre_update_backup").apply { mkdirs() }
    }

    fun backupBeforeUpdate(context: Context, targetVersionCode: Int) {
        try {
            val updatesDir = getUpdatesDir(context)
            val sourceApk = File(context.applicationInfo.sourceDir)
            val rollbackApk = getRollbackApkFile(context)
            if (sourceApk.exists()) {
                sourceApk.copyTo(rollbackApk, overwrite = true)
            }

            val backupDir = getPreUpdateBackupDir(context)
            snapshotUserData(context, backupDir)

            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putInt(KEY_PREV_CODE, BuildConfig.VERSION_CODE)
                .putInt(KEY_PREV_RUN, BuildConfig.BUILD_RUN)
                .putString(KEY_PREV_NAME, BuildConfig.VERSION_NAME)
                .putInt(KEY_PENDING_TARGET_CODE, targetVersionCode)
                .putBoolean(KEY_PENDING_VERIFY, true)
                .putBoolean(KEY_ROLLBACK_REQUIRED, false)
                .commit()

            // Remove old update apk leftovers except rollback apk and backup
            File(updatesDir, "MFHOOM-App-latest.apk").delete()
        } catch (_: Throwable) {}
    }

    fun snapshotUserData(context: Context, destDir: File) {
        try {
            destDir.mkdirs()
            val dbDir = PersistentVaultManager.getDbDir(context)
            if (dbDir.exists()) {
                val dbBackup = File(destDir, "db").apply { mkdirs() }
                dbDir.listFiles()?.forEach { f ->
                    if (f.isFile) {
                        try { f.copyTo(File(dbBackup, f.name), overwrite = true) } catch (_: Throwable) {}
                    }
                }
            }
            val cookies = File(context.filesDir, "cookies.txt")
            if (cookies.exists()) {
                try { cookies.copyTo(File(destDir, "cookies.txt"), overwrite = true) } catch (_: Throwable) {}
            }
            val prefsDir = File(context.filesDir.parentFile, "shared_prefs")
            if (prefsDir.exists()) {
                val prefsBackup = File(destDir, "shared_prefs").apply { mkdirs() }
                prefsDir.listFiles()?.forEach { f ->
                    if (f.isFile && !f.name.contains("secure")) {
                        try { f.copyTo(File(prefsBackup, f.name), overwrite = true) } catch (_: Throwable) {}
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    fun restoreBackupSnapshot(context: Context) {
        try {
            val backupDir = getPreUpdateBackupDir(context)
            if (!backupDir.exists()) return

            val dbBackup = File(backupDir, "db")
            if (dbBackup.exists()) {
                val dbDir = PersistentVaultManager.getDbDir(context)
                dbBackup.listFiles()?.forEach { f ->
                    if (f.isFile) {
                        try { f.copyTo(File(dbDir, f.name), overwrite = true) } catch (_: Throwable) {}
                    }
                }
            }

            val cookiesBak = File(backupDir, "cookies.txt")
            if (cookiesBak.exists()) {
                try { cookiesBak.copyTo(File(context.filesDir, "cookies.txt"), overwrite = true) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /**
     * Called inside UncaughtExceptionHandler when a crash occurs in an unverified update.
     */
    fun onCrashDetected(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_PENDING_VERIFY, false)) {
                prefs.edit()
                    .putInt(KEY_BLOCKED_BROKEN, BuildConfig.VERSION_CODE)
                    .putInt(KEY_BLOCKED_BROKEN_RUN, BuildConfig.BUILD_RUN)
                    .putBoolean(KEY_ROLLBACK_REQUIRED, true)
                    .commit()
            }
        } catch (_: Throwable) {}
    }

    fun isVersionBlocked(context: Context, remoteVersionCode: Int, remoteBuildRun: Int = 0): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val blocked = prefs.getInt(KEY_BLOCKED_BROKEN, -1)
        if (blocked <= 0 || remoteVersionCode != blocked) return false
        val blockedRun = prefs.getInt(KEY_BLOCKED_BROKEN_RUN, 0)
        return remoteBuildRun == 0 || blockedRun == 0 || remoteBuildRun <= blockedRun
    }

    fun checkPendingVerificationOnLaunch(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rollbackRequired = prefs.getBoolean(KEY_ROLLBACK_REQUIRED, false)
        val pendingVerify = prefs.getBoolean(KEY_PENDING_VERIFY, false)
        val prevCode = prefs.getInt(KEY_PREV_CODE, 0)
        val prevRun = prefs.getInt(KEY_PREV_RUN, 0)

        if (rollbackRequired) {
            AlertDialog.Builder(activity)
                .setTitle("⚠️ تم اكتشاف خطأ في التحديث الجديد")
                .setMessage("تم اكتشاف خطأ في التحديث الجديد — جاري استرجاع النسخة السابقة السليمة مع الحفاظ على خزنتك.")
                .setCancelable(false)
                .setPositiveButton("استرجاع النسخة السابقة") { _, _ ->
                    triggerUserRollback(activity)
                }
                .setNegativeButton("متابعة التجربة") { _, _ ->
                    prefs.edit().putBoolean(KEY_ROLLBACK_REQUIRED, false).apply()
                }
                .show()
            return
        }

        if (pendingVerify || File(getUpdatesDir(activity), "MFHOOM-App-update.apk").exists()) {
            val appCtx = activity.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                silentlyVerifyAndCleanInstallers(appCtx)
            }
        }
    }

    fun hasRollbackBackup(context: Context): Boolean = getRollbackApkFile(context).exists()

    fun silentlyVerifyAndCleanInstallers(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val prevCode = prefs.getInt(KEY_PREV_CODE, 0)
            val prevRun = prefs.getInt(KEY_PREV_RUN, 0)
            if (BuildConfig.VERSION_CODE != prevCode || BuildConfig.BUILD_RUN != prevRun) {
                prefs.edit()
                    .putBoolean(KEY_PENDING_VERIFY, false)
                    .putBoolean(KEY_ROLLBACK_REQUIRED, false)
                    .apply()
            }

            val resumePrefs = context.getSharedPreferences("mfhoom_update_resume_prefs", Context.MODE_PRIVATE)
            val pendingPerm = resumePrefs.getBoolean("pending_update_after_permission", false)
            val cachedCode = resumePrefs.getInt("cached_apk_version_code", -1)
            val cachedRun = resumePrefs.getInt("cached_apk_build_run", -1)
            val alreadyInstalledCached = cachedCode <= 0 ||
                BuildConfig.VERSION_CODE > cachedCode ||
                (BuildConfig.VERSION_CODE == cachedCode && BuildConfig.BUILD_RUN >= cachedRun)

            val updatesDir = getUpdatesDir(context)
            File(updatesDir, "MFHOOM-App-latest.apk").delete()
            if (!pendingPerm && alreadyInstalledCached) {
                File(updatesDir, "MFHOOM-App-update.apk").delete()
            }
        } catch (_: Throwable) {}
    }

    fun triggerUserRollback(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_BLOCKED_BROKEN, BuildConfig.VERSION_CODE)
            .putInt(KEY_BLOCKED_BROKEN_RUN, BuildConfig.BUILD_RUN)
            .putBoolean(KEY_PENDING_VERIFY, false)
            .putBoolean(KEY_ROLLBACK_REQUIRED, false)
            .apply()

        restoreBackupSnapshot(activity)

        val rollbackApk = getRollbackApkFile(activity)
        if (!rollbackApk.exists()) {
            Toast.makeText(
                activity,
                "تم حظر هذه النسخة واستعادة البيانات. ملف التثبيت السابق غير موجود في الكاش.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val prevName = prefs.getString(KEY_PREV_NAME, "السابقة") ?: "السابقة"
        AlertDialog.Builder(activity)
            .setTitle("↩️ الرجوع للنسخة السابقة (v$prevName)")
            .setMessage(
                "تم حفظ بياناتك في الخزنة الدائمة واستعادة لقطة ما قبل التحديث، وحظر هذا التحديث تلقائياً.\n\n" +
                "ملاحظة أندرويد: إذا رفض النظام تثبيت نسخة أقدم فوق النسخة الحالية، احذف النسخة الحالية أولاً ثم ثبّت النسخة السابقة — بياناتك في /Documents/MFHOOM_Vault/ آمنة ولن تُمسح."
            )
            .setPositiveButton("تثبيت النسخة السابقة الآن") { _, _ ->
                launchRollbackApkInstaller(activity, rollbackApk)
            }
            .setNeutralButton("إلغاء تثبيت الحالية أولاً") { _, _ ->
                try {
                    val delIntent = Intent(Intent.ACTION_DELETE).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                    activity.startActivity(delIntent)
                } catch (_: Throwable) {
                    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                    activity.startActivity(appSettings)
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun launchRollbackApkInstaller(activity: Activity, apkFile: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${activity.packageName}")
                }
                activity.startActivity(permIntent)
                Toast.makeText(activity, "اسمح بتثبيت التطبيقات ثم أعد الضغط", Toast.LENGTH_LONG).show()
                return
            }
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(activity, "تعذر تشغيل مثبت النسخة السابقة: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun markVerifiedAndCleanup(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean(KEY_PENDING_VERIFY, false)
                .putBoolean(KEY_ROLLBACK_REQUIRED, false)
                .apply()

            val updatesDir = getUpdatesDir(context)
            getRollbackApkFile(context).delete()
            File(updatesDir, "MFHOOM-App-latest.apk").delete()
            File(updatesDir, "MFHOOM-App-update.apk").delete()
            getPreUpdateBackupDir(context).deleteRecursively()
        } catch (_: Throwable) {}
    }
}
