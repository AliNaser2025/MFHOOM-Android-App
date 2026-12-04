package com.mfhoom.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class RemoteVersionInfo(
    val versionCode: Int,
    val versionName: String,
    val major: Int,
    val minor: Int,
    val patch: Int,
    val buildRun: Int,
    val commitSha: String,
    val schemaVersion: Int,
    val apkUrl: String,
    val devApkUrl: String,
    val notes: String,
    val channelTag: String
)

/**
 * Semantic Versioned In-App Self-Updater with Staging Channel support,
 * Pre-Update Rollback Backup, Cached APK Reuse, and Seamless Unknown-Sources Permission Auto-Resume.
 */
object InAppUpdateManager {

    private const val RESUME_PREFS = "mfhoom_update_resume_prefs"
    private const val KEY_PENDING_AFTER_PERM = "pending_update_after_permission"
    private const val KEY_TARGET_CODE = "pending_target_version_code"
    private const val KEY_TARGET_RUN = "pending_target_build_run"
    private const val KEY_TARGET_NAME = "pending_target_version_name"
    private const val KEY_TARGET_APK_URL = "pending_target_apk_url"
    private const val KEY_CACHED_APK_CODE = "cached_apk_version_code"
    private const val KEY_CACHED_APK_RUN = "cached_apk_build_run"

    private const val MIN_VALID_APK_BYTES = 1_000_000L

    private val isDownloadingOrInstalling = AtomicBoolean(false)
    private var permLauncherRef: WeakReference<ActivityResultLauncher<Intent>>? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun registerPermissionLauncher(launcher: ActivityResultLauncher<Intent>) {
        permLauncherRef = WeakReference(launcher)
    }

    fun parseLocalVersionTriple(): Triple<Int, Int, Int> {
        val parts = BuildConfig.VERSION_NAME.split(".")
        val maj = parts.getOrNull(0)?.toIntOrNull() ?: 5
        val min = parts.getOrNull(1)?.toIntOrNull() ?: 5
        val pat = parts.getOrNull(2)?.toIntOrNull() ?: 0
        return Triple(maj, min, pat)
    }

    fun classifyUpdate(remote: RemoteVersionInfo): String {
        val (localMajor, localMinor, localPatch) = parseLocalVersionTriple()
        return when {
            remote.major > localMajor -> "🏗️ تحديث رئيسي في البنية الكاملة (v${remote.versionName} • Run #${remote.buildRun})"
            remote.minor > localMinor -> "✨ تحديث إضافة مميزات جديدة (v${remote.versionName} • Run #${remote.buildRun})"
            remote.patch > localPatch -> "🛠️ تحديث تصحيح أخطاء وتحسين الأداء (v${remote.versionName} • Run #${remote.buildRun})"
            remote.versionCode == BuildConfig.VERSION_CODE && remote.buildRun > BuildConfig.BUILD_RUN ->
                "🚀 بناء جديد متاح (v${remote.versionName} • Run #${remote.buildRun})"
            else -> "🔄 تحديث جديد (v${remote.versionName} • Run #${remote.buildRun})"
        }
    }

    private fun getCachedApkIfMatching(context: Context, targetVersionCode: Int, targetBuildRun: Int): File? {
        val outApk = File(RollbackManager.getUpdatesDir(context.applicationContext), "MFHOOM-App-update.apk")
        if (!outApk.exists() || outApk.length() <= MIN_VALID_APK_BYTES) return null
        val prefs = context.applicationContext.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE)
        val cachedCode = prefs.getInt(KEY_CACHED_APK_CODE, -1)
        val cachedRun = prefs.getInt(KEY_CACHED_APK_RUN, -1)
        return if (cachedCode == targetVersionCode && cachedRun == targetBuildRun) outApk else null
    }

    private fun canInstallPackages(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()
    }

    private fun savePendingPermissionState(
        context: Context,
        targetVersionCode: Int,
        targetBuildRun: Int,
        targetVersionName: String,
        apkUrl: String
    ) {
        context.applicationContext.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PENDING_AFTER_PERM, true)
            .putInt(KEY_TARGET_CODE, targetVersionCode)
            .putInt(KEY_TARGET_RUN, targetBuildRun)
            .putString(KEY_TARGET_NAME, targetVersionName)
            .putString(KEY_TARGET_APK_URL, apkUrl)
            .commit()
    }

    private fun launchUnknownSourcesSettings(activity: Activity) {
        val permIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}")
        )
        try {
            val launcher = permLauncherRef?.get()
            if (launcher != null) {
                launcher.launch(permIntent)
            } else {
                activity.startActivity(permIntent)
            }
        } catch (e: Exception) {
            Toast.makeText(activity, "تعذر فتح إعدادات التثبيت: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Called from both ActivityResultCallback AND MainActivity.onResume():
     * Automatically resumes installation (if APK is already cached) or starts downloading
     * as soon as the user enables "Allow from this source".
     */
    fun onHostResumed(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val ctx = activity.applicationContext
        val prefs = ctx.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE)
        val pending = prefs.getBoolean(KEY_PENDING_AFTER_PERM, false)
        if (!pending) return

        if (!canInstallPackages(ctx)) return

        if (!isDownloadingOrInstalling.compareAndSet(false, true)) return

        val targetCode = prefs.getInt(KEY_TARGET_CODE, 0)
        val targetRun = prefs.getInt(KEY_TARGET_RUN, 0)
        val targetName = prefs.getString(KEY_TARGET_NAME, "") ?: ""
        val targetUrl = prefs.getString(KEY_TARGET_APK_URL, "") ?: ""

        prefs.edit().putBoolean(KEY_PENDING_AFTER_PERM, false).commit()

        val cachedApk = getCachedApkIfMatching(ctx, targetCode, targetRun)
        if (cachedApk != null) {
            Toast.makeText(activity, "⚡ جاري تثبيت التحديث المحمّل مسبقاً...", Toast.LENGTH_SHORT).show()
            isDownloadingOrInstalling.set(false)
            launchPackageInstaller(activity, cachedApk, targetCode, targetRun, targetName, targetUrl)
            return
        }

        if (targetUrl.isNotBlank() && targetCode > 0) {
            isDownloadingOrInstalling.set(false)
            executeDownloadAndInstall(
                activity = activity,
                targetVersionCode = targetCode,
                targetBuildRun = targetRun,
                targetVersionName = targetName.ifBlank { "$targetCode" },
                targetApkUrl = targetUrl
            )
        } else {
            isDownloadingOrInstalling.set(false)
        }
    }

    fun checkForUpdates(activity: Activity, manualTrigger: Boolean = false) {
        val ctx = activity.applicationContext
        val isDevChannel = DeveloperChannelManager.isDevStagingEnabled(ctx)
        val owner = DeveloperChannelManager.getGitHubOwner(ctx)
        val repo = DeveloperChannelManager.getGitHubRepo(ctx)
        val url = if (isDevChannel) {
            "https://github.com/$owner/$repo/releases/download/dev-staging/dev_version.json"
        } else {
            "https://github.com/$owner/$repo/releases/download/latest/version.json"
        }
        val channelLabel = if (isDevChannel) "dev-staging" else "latest"

        if (manualTrigger) {
            Toast.makeText(activity, "🔍 جاري البحث عن تحديثات ($channelLabel)...", Toast.LENGTH_SHORT).show()
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val req = Request.Builder()
                    .url("$url?t=${System.currentTimeMillis()}")
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    resp.close()
                    if (manualTrigger) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(activity, "لا توجد تحديثات متاحة حالياً ($channelLabel)", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@launch
                }

                val body = resp.body?.string() ?: ""
                resp.close()
                val obj = JSONObject(body)
                val vCode = obj.optInt("versionCode", 0)
                val vName = obj.optString("versionName", "")
                val parts = vName.split(".")
                val maj = obj.optInt("major", parts.getOrNull(0)?.toIntOrNull() ?: 0)
                val min = obj.optInt("minor", parts.getOrNull(1)?.toIntOrNull() ?: 0)
                val pat = obj.optInt("patch", parts.getOrNull(2)?.toIntOrNull() ?: 0)
                val bRun = obj.optInt("buildRun", 0)
                val cSha = obj.optString("commitSha", "")

                val info = RemoteVersionInfo(
                    versionCode = vCode,
                    versionName = vName,
                    major = maj,
                    minor = min,
                    patch = pat,
                    buildRun = bRun,
                    commitSha = cSha,
                    schemaVersion = obj.optInt("schemaVersion", 10),
                    apkUrl = obj.optString("apkUrl", ""),
                    devApkUrl = obj.optString("devApkUrl", ""),
                    notes = obj.optString("notes", "تحديث جديد لتطبيق مفهوم"),
                    channelTag = channelLabel
                )

                if (RollbackManager.isVersionBlocked(ctx, info.versionCode, info.buildRun)) {
                    if (manualTrigger) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                activity,
                                "تم تجاهل الإصدار v${info.versionName} (Run #${info.buildRun}) لأنه محظور مسبقاً بعد التراجع.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return@launch
                }

                val isNewerUpdate = info.versionCode > BuildConfig.VERSION_CODE ||
                    (info.versionCode == BuildConfig.VERSION_CODE && info.buildRun > BuildConfig.BUILD_RUN)

                if (isNewerUpdate) {
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            showUpdateAvailableDialog(activity, info, isDevChannel)
                        }
                    }
                } else if (manualTrigger) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            activity,
                            "✅ لديك أحدث إصدار حالياً: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE} • Run #${BuildConfig.BUILD_RUN}) [$channelLabel]",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                if (manualTrigger) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(activity, "تعذر التحقق من التحديثات: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(activity: Activity, info: RemoteVersionInfo, isDevChannel: Boolean) {
        val classification = classifyUpdate(info)
        val channelHint = if (isDevChannel) "🧪 قناة المطور التجريبية (dev-staging)" else "🌍 القناة العامة المعتمدة (latest)"
        val shortSha = if (info.commitSha.length >= 7) " • ${info.commitSha.take(7)}" else ""
        val alreadyCached = getCachedApkIfMatching(activity, info.versionCode, info.buildRun) != null
        val positiveLabel = if (alreadyCached) "⚡ تثبيت التحديث الجاهز فوراً" else "⬇️ تحميل وتثبيت التحديث"

        AlertDialog.Builder(activity)
            .setTitle(classification)
            .setMessage(
                "$channelHint\n" +
                "الإصدار الحالي: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE} • Run #${BuildConfig.BUILD_RUN})\n" +
                "الإصدار الجديد: v${info.versionName} (Build ${info.versionCode} • Run #${info.buildRun}$shortSha)\n\n" +
                "${info.notes}\n\n" +
                "سيتم حفظ نسخة احتياطية من الإصدار الحالي تلقائياً قبل التثبيت."
            )
            .setPositiveButton(positiveLabel) { _, _ ->
                downloadAndInstallUpdate(activity, info, isDevChannel)
            }
            .setNegativeButton("لاحقاً", null)
            .show()
    }

    fun downloadAndInstallUpdate(activity: Activity, info: RemoteVersionInfo, isDevChannel: Boolean) {
        val targetApkUrl = if (isDevChannel && info.devApkUrl.isNotBlank()) info.devApkUrl else info.apkUrl
        if (targetApkUrl.isBlank()) {
            Toast.makeText(activity, "رابط التحديث غير متوفر", Toast.LENGTH_SHORT).show()
            return
        }

        // 1. Check Unknown-Sources permission BEFORE starting download (never call finishAffinity here!)
        if (!canInstallPackages(activity)) {
            savePendingPermissionState(
                context = activity,
                targetVersionCode = info.versionCode,
                targetBuildRun = info.buildRun,
                targetVersionName = info.versionName,
                apkUrl = targetApkUrl
            )
            AlertDialog.Builder(activity)
                .setTitle("🔓 مطلوب إذن التثبيت لمرة واحدة")
                .setMessage("يرجى تفعيل «السماح من هذا المصدر» وسيبدأ تحميل وتثبيت التحديث تلقائياً فور رجوعك للتطبيق دون إعادة الضغط.")
                .setPositiveButton("فتح الإعدادات والمتابعة") { _, _ ->
                    launchUnknownSourcesSettings(activity)
                }
                .setNegativeButton("إلغاء") { _, _ ->
                    activity.applicationContext
                        .getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_PENDING_AFTER_PERM, false)
                        .apply()
                }
                .show()
            return
        }

        // 2. Reuse already-cached APK if it matches targetVersionCode & targetBuildRun
        val existingApk = getCachedApkIfMatching(activity, info.versionCode, info.buildRun)
        if (existingApk != null) {
            CoroutineScope(Dispatchers.IO).launch {
                RollbackManager.backupBeforeUpdate(activity.applicationContext, info.versionCode)
                withContext(Dispatchers.Main) {
                    launchPackageInstaller(
                        activity = activity,
                        apkFile = existingApk,
                        targetVersionCode = info.versionCode,
                        targetBuildRun = info.buildRun,
                        targetVersionName = info.versionName,
                        targetApkUrl = targetApkUrl
                    )
                }
            }
            return
        }

        executeDownloadAndInstall(
            activity = activity,
            targetVersionCode = info.versionCode,
            targetBuildRun = info.buildRun,
            targetVersionName = info.versionName,
            targetApkUrl = targetApkUrl
        )
    }

    private fun executeDownloadAndInstall(
        activity: Activity,
        targetVersionCode: Int,
        targetBuildRun: Int,
        targetVersionName: String,
        targetApkUrl: String
    ) {
        if (!isDownloadingOrInstalling.compareAndSet(false, true)) return

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 28, 40, 28)
        }
        val tvStatus = TextView(activity).apply {
            text = "⏳ جاري تجهيز النسخة الاحتياطية وتحميل v$targetVersionName (0%)..."
            textSize = 13f
            setPadding(0, 0, 0, 14)
        }
        val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        box.addView(tvStatus)
        box.addView(pb)

        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("⬇️ جاري تحميل التحديث")
            .setView(box)
            .setCancelable(false)
            .show()

        CoroutineScope(Dispatchers.IO).launch {
            val appCtx = activity.applicationContext
            try {
                // Step 1: Backup working APK & snapshot user data
                RollbackManager.backupBeforeUpdate(appCtx, targetVersionCode)

                // Step 2: Download APK to cacheDir/updates/MFHOOM-App-update.apk (bypass CDN cache)
                val updatesDir = RollbackManager.getUpdatesDir(appCtx)
                val tempApk = File(updatesDir, "MFHOOM-App-update.apk.part")
                val outApk = File(updatesDir, "MFHOOM-App-update.apk")

                val cacheBustSep = if (targetApkUrl.contains("?")) "&" else "?"
                val req = Request.Builder()
                    .url("$targetApkUrl${cacheBustSep}t=${System.currentTimeMillis()}")
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val errCode = resp.code
                    resp.close()
                    isDownloadingOrInstalling.set(false)
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) progressDialog.dismiss()
                        Toast.makeText(activity, "❌ فشل تحميل التحديث (HTTP $errCode)", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val body = resp.body ?: run {
                    resp.close()
                    isDownloadingOrInstalling.set(false)
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) progressDialog.dismiss()
                        Toast.makeText(activity, "❌ ملف التحديث فارغ", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val totalBytes = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(tempApk).use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    withContext(Dispatchers.Main) {
                                        if (!activity.isFinishing && !activity.isDestroyed) {
                                            pb.progress = pct
                                            tvStatus.text = "⬇️ جاري تحميل التحديث v$targetVersionName... $pct%"
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                resp.close()

                if (!tempApk.exists() || tempApk.length() <= MIN_VALID_APK_BYTES) {
                    tempApk.delete()
                    isDownloadingOrInstalling.set(false)
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) progressDialog.dismiss()
                        Toast.makeText(activity, "❌ ملف التحديث المحمّل غير مكتمل", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                if (outApk.exists()) outApk.delete()
                tempApk.renameTo(outApk)

                appCtx.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_CACHED_APK_CODE, targetVersionCode)
                    .putInt(KEY_CACHED_APK_RUN, targetBuildRun)
                    .commit()

                isDownloadingOrInstalling.set(false)
                withContext(Dispatchers.Main) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        progressDialog.dismiss()
                        launchPackageInstaller(
                            activity = activity,
                            apkFile = outApk,
                            targetVersionCode = targetVersionCode,
                            targetBuildRun = targetBuildRun,
                            targetVersionName = targetVersionName,
                            targetApkUrl = targetApkUrl
                        )
                    }
                }
            } catch (e: Exception) {
                isDownloadingOrInstalling.set(false)
                withContext(Dispatchers.Main) {
                    if (!activity.isFinishing && !activity.isDestroyed) progressDialog.dismiss()
                    Toast.makeText(activity, "❌ خطأ أثناء تحميل التحديث: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchPackageInstaller(
        activity: Activity,
        apkFile: File,
        targetVersionCode: Int,
        targetBuildRun: Int,
        targetVersionName: String,
        targetApkUrl: String
    ) {
        try {
            if (!canInstallPackages(activity)) {
                // Save pending state so returning from Settings immediately installs cached apkFile without re-downloading!
                savePendingPermissionState(
                    context = activity,
                    targetVersionCode = targetVersionCode,
                    targetBuildRun = targetBuildRun,
                    targetVersionName = targetVersionName,
                    apkUrl = targetApkUrl
                )
                AlertDialog.Builder(activity)
                    .setTitle("🔓 مطلوب إذن التثبيت")
                    .setMessage("ملف التحديث جاهز ومحفوظ! فعّل «السماح من هذا المصدر» وسيفتح المثبت تلقائياً فور رجوعك دون إعادة التحميل.")
                    .setPositiveButton("فتح الإعدادات") { _, _ ->
                        launchUnknownSourcesSettings(activity)
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
                return
            }

            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
            activity.finishAffinity()
        } catch (e: Exception) {
            Toast.makeText(activity, "❌ تعذر فتح مثبت التحديث: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
