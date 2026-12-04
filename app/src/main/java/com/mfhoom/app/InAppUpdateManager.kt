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
import java.util.concurrent.TimeUnit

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
 * Semantic Versioned In-App Self-Updater with Staging Channel support & Pre-Update Rollback Backup.
 */
object InAppUpdateManager {

    private const val PUBLIC_VERSION_JSON_URL =
        "https://github.com/AliNaser2025/MFHOOM-Android-App/releases/download/latest/version.json"
    private const val DEV_VERSION_JSON_URL =
        "https://github.com/AliNaser2025/MFHOOM-Android-App/releases/download/dev-staging/dev_version.json"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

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

        AlertDialog.Builder(activity)
            .setTitle(classification)
            .setMessage(
                "$channelHint\n" +
                "الإصدار الحالي: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE} • Run #${BuildConfig.BUILD_RUN})\n" +
                "الإصدار الجديد: v${info.versionName} (Build ${info.versionCode} • Run #${info.buildRun}$shortSha)\n\n" +
                "${info.notes}\n\n" +
                "سيتم حفظ نسخة احتياطية من الإصدار الحالي تلقائياً قبل التثبيت."
            )
            .setPositiveButton("⬇️ تحميل وتثبيت التحديث") { _, _ ->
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

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 28, 40, 28)
        }
        val tvStatus = TextView(activity).apply {
            text = "⏳ جاري تجهيز النسخة الاحتياطية وتحميل v${info.versionName} (0%)..."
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
            try {
                // Step 1: Backup working APK & snapshot user data
                RollbackManager.backupBeforeUpdate(activity.applicationContext, info.versionCode)

                // Step 2: Download APK to cacheDir/updates/MFHOOM-App-update.apk (bypass CDN cache)
                val outApk = File(RollbackManager.getUpdatesDir(activity.applicationContext), "MFHOOM-App-update.apk")
                val cacheBustSep = if (targetApkUrl.contains("?")) "&" else "?"
                val req = Request.Builder()
                    .url("$targetApkUrl${cacheBustSep}t=${System.currentTimeMillis()}")
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    resp.close()
                    withContext(Dispatchers.Main) {
                        progressDialog.dismiss()
                        Toast.makeText(activity, "❌ فشل تحميل التحديث (HTTP ${resp.code})", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val body = resp.body ?: run {
                    resp.close()
                    withContext(Dispatchers.Main) {
                        progressDialog.dismiss()
                        Toast.makeText(activity, "❌ ملف التحديث فارغ", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                val totalBytes = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(outApk).use { output ->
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
                                        pb.progress = pct
                                        tvStatus.text = "⬇️ جاري تحميل التحديث v${info.versionName}... $pct%"
                                    }
                                }
                            }
                        }
                    }
                }
                resp.close()

                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    launchPackageInstaller(activity, outApk)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    Toast.makeText(activity, "❌ خطأ أثناء تحميل التحديث: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchPackageInstaller(activity: Activity, apkFile: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                AlertDialog.Builder(activity)
                    .setTitle("🔓 مطلوب إذن التثبيت")
                    .setMessage("يرجى تفعيل 'السماح من هذا المصدر' لتثبيت التحديث الجديد مباشرة فوق التطبيق.")
                    .setPositiveButton("فتح الإعدادات") { _, _ ->
                        val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        }
                        activity.startActivity(permIntent)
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
