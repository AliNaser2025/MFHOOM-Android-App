package com.mfhoom.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Manages the password-protected Developer Staging Channel (dev-staging vs latest)
 * and 1-tap public release promotion via GitHub Releases API / workflow_dispatch.
 */
object DeveloperChannelManager {

    private const val ENCRYPTED_PREFS_NAME = "mfhoom_dev_channel_secure"
    private const val MASTER_KEY_ALIAS = "_androidx_security_master_key_"
    private const val KEY_PIN_HASH = "dev_pin_sha256"
    private const val KEY_GITHUB_PAT = "github_pat"
    private const val KEY_DEV_CHANNEL = "dev_staging_enabled"

    private const val REPO_OWNER_NAME = "AliNaser2025/MFHOOM-Android-App"
    private const val RELEASES_API = "https://api.github.com/repos/$REPO_OWNER_NAME/releases"
    private const val DISPATCH_API = "https://api.github.com/repos/$REPO_OWNER_NAME/actions/workflows/build_apk.yml/dispatches"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun getSecurePrefs(context: Context): SharedPreferences {
        return try {
            buildEncryptedPrefs(context.applicationContext)
        } catch (_: Throwable) {
            try {
                val prefsDir = File(context.filesDir.parentFile, "shared_prefs")
                File(prefsDir, "$ENCRYPTED_PREFS_NAME.xml").delete()
                val ks = KeyStore.getInstance("AndroidKeyStore")
                ks.load(null)
                if (ks.containsAlias(MASTER_KEY_ALIAS)) {
                    ks.deleteEntry(MASTER_KEY_ALIAS)
                }
                buildEncryptedPrefs(context.applicationContext)
            } catch (_: Throwable) {
                context.applicationContext.getSharedPreferences("mfhoom_dev_channel_fallback", Context.MODE_PRIVATE)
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

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun isPinSet(context: Context): Boolean {
        return !getSecurePrefs(context).getString(KEY_PIN_HASH, null).isNullOrBlank()
    }

    fun setDeveloperCredentials(context: Context, pin: String, pat: String?) {
        val ed = getSecurePrefs(context).edit()
        if (pin.isNotBlank()) {
            ed.putString(KEY_PIN_HASH, sha256(pin.trim()))
        }
        if (pat != null) {
            ed.putString(KEY_GITHUB_PAT, pat.trim())
        }
        ed.apply()
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val saved = getSecurePrefs(context).getString(KEY_PIN_HASH, null) ?: return false
        return saved == sha256(pin.trim())
    }

    fun getGitHubPat(context: Context): String {
        return getSecurePrefs(context).getString(KEY_GITHUB_PAT, "") ?: ""
    }

    fun isDevStagingEnabled(context: Context): Boolean {
        return getSecurePrefs(context).getBoolean(KEY_DEV_CHANNEL, false)
    }

    fun setDevStagingEnabled(context: Context, enabled: Boolean) {
        getSecurePrefs(context).edit().putBoolean(KEY_DEV_CHANNEL, enabled).apply()
    }

    fun getActiveChannelTag(context: Context): String {
        return if (isDevStagingEnabled(context)) "dev-staging" else "latest"
    }

    fun openDeveloperPanel(activity: Activity, onChanged: () -> Unit) {
        if (!isPinSet(activity)) {
            showInitialSetupDialog(activity, onChanged)
        } else {
            showPinUnlockDialog(activity, onChanged)
        }
    }

    private fun showInitialSetupDialog(activity: Activity, onChanged: () -> Unit) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etPin = EditText(activity).apply {
            hint = "أدخل رمز/كلمة مرور المطور (4 أحرف على الأقل)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val etPat = EditText(activity).apply {
            hint = "GitHub PAT (اختياري — للنشر بنقرة واحدة)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(etPin)
        box.addView(etPat)

        AlertDialog.Builder(activity)
            .setTitle("🔐 إعداد لوحة المطور السرية")
            .setMessage("هذه اللوحة محمية لحماية المستخدمين من التحديثات غير المختبرة.")
            .setView(box)
            .setPositiveButton("حفظ وفتح اللوحة") { _, _ ->
                val pin = etPin.text.toString().trim()
                val pat = etPat.text.toString().trim()
                if (pin.length < 4) {
                    Toast.makeText(activity, "يجب أن يكون الرمز 4 أحرف على الأقل", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                setDeveloperCredentials(activity, pin, pat)
                showUnlockedDeveloperPanel(activity, onChanged)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showPinUnlockDialog(activity: Activity, onChanged: () -> Unit) {
        val etPin = EditText(activity).apply {
            hint = "رمز المطور السري"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(activity)
            .setTitle("🛠️ فتح لوحة المطور")
            .setMessage("أدخل رمز المطور السري للوصول إلى قناة dev-staging والاعتماد.")
            .setView(etPin)
            .setPositiveButton("دخول") { _, _ ->
                if (verifyPin(activity, etPin.text.toString())) {
                    showUnlockedDeveloperPanel(activity, onChanged)
                } else {
                    Toast.makeText(activity, "❌ رمز المطور غير صحيح", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showUnlockedDeveloperPanel(activity: Activity, onChanged: () -> Unit) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 12)
        }

        val swChannel = Switch(activity).apply {
            text = "تفعيل قناة المطور التجريبية (dev-staging)"
            isChecked = isDevStagingEnabled(activity)
            setTextColor(Color.parseColor("#25D366"))
            setPadding(0, 8, 0, 16)
        }
        swChannel.setOnCheckedChangeListener { _, checked ->
            setDevStagingEnabled(activity, checked)
            onChanged()
            Toast.makeText(
                activity,
                if (checked) "🧪 تم التحويل إلى قناة المطور (dev-staging)" else "🌍 تم التحويل إلى القناة العامة (latest)",
                Toast.LENGTH_SHORT
            ).show()
        }
        container.addView(swChannel)

        val tvInfo = TextView(activity).apply {
            text = "الإصدار الحالي المثبت: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE} • Run #${BuildConfig.BUILD_RUN})\n" +
                "القناة العامة (latest) تصل لكل المستخدمين.\nقناة المطور (dev-staging) تصل لهذا الهاتف فقط للاختبار قبل الاعتماد."
            textSize = 12f
            setPadding(0, 0, 0, 16)
        }
        container.addView(tvInfo)

        val etPat = EditText(activity).apply {
            hint = "GitHub PAT (صلاحية repo / workflow)"
            setText(getGitHubPat(activity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(etPat)

        val btnSavePat = Button(activity).apply {
            text = "💾 حفظ GitHub PAT وتغيير الرمز"
            setOnClickListener {
                setDeveloperCredentials(activity, "", etPat.text.toString())
                Toast.makeText(activity, "✅ تم حفظ رمز GitHub بنجاح", Toast.LENGTH_SHORT).show()
            }
        }
        container.addView(btnSavePat)

        val tvPromoteStatus = TextView(activity).apply {
            text = ""
            textSize = 12f
            setPadding(0, 12, 0, 8)
        }
        container.addView(tvPromoteStatus)

        val btnApprove = Button(activity).apply {
            text = "✅ اعتماد ونشر التحديث للجميع (Approve & Submit to Public)"
            setBackgroundColor(Color.parseColor("#25D366"))
            setTextColor(Color.parseColor("#041A0D"))
            setOnClickListener {
                val currentPat = etPat.text.toString().trim()
                if (currentPat.isNotBlank()) {
                    setDeveloperCredentials(activity, "", currentPat)
                }
                isEnabled = false
                tvPromoteStatus.text = "⏳ جاري اعتماد ونشر dev-staging إلى القناة العامة latest..."
                promoteDevStagingToPublic(
                    context = activity,
                    onProgress = { msg ->
                        activity.runOnUiThread { tvPromoteStatus.text = msg }
                    },
                    onDone = { ok, msg ->
                        activity.runOnUiThread {
                            isEnabled = true
                            tvPromoteStatus.text = msg
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                )
            }
        }
        container.addView(btnApprove)

        AlertDialog.Builder(activity)
            .setTitle("🛠️ لوحة المطور والاعتماد")
            .setView(container)
            .setPositiveButton("إغلاق") { _, _ -> onChanged() }
            .show()
    }

    /**
     * Promotes dev-staging to public `latest` release via GitHub workflow_dispatch (promote_to_public=true)
     * and GitHub Releases API verification.
     */
    fun promoteDevStagingToPublic(
        context: Context,
        onProgress: (String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        val pat = getGitHubPat(context)
        if (pat.isBlank()) {
            onDone(false, "❌ أدخل GitHub PAT أولاً لتتمكن من النشر للقناة العامة")
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                onProgress("⏳ التحقق من وجود نسخة dev-staging على GitHub Releases...")
                val devReq = Request.Builder()
                    .url("$RELEASES_API/tags/dev-staging")
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("Accept", "application/vnd.github+json")
                    .build()
                val devResp = httpClient.newCall(devReq).execute()
                val devBody = devResp.body?.string() ?: ""
                if (!devResp.isSuccessful) {
                    withContext(Dispatchers.Main) {
                        onDone(false, "❌ تعذر قراءة إصدار dev-staging (HTTP ${devResp.code})")
                    }
                    return@launch
                }

                // Trigger promote_to_public workflow_dispatch first (fast server-to-server copy on GitHub)
                onProgress("🚀 جاري إرسال أمر اعتماد ونشر dev-staging إلى latest عبر GitHub...")
                val dispatchJson = JSONObject().apply {
                    put("ref", "main")
                    put("inputs", JSONObject().apply {
                        put("promote_to_public", true)
                    })
                }.toString()
                val dispatchReq = Request.Builder()
                    .url(DISPATCH_API)
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("Accept", "application/vnd.github+json")
                    .post(dispatchJson.toRequestBody("application/json".toMediaType()))
                    .build()
                val dispResp = httpClient.newCall(dispatchReq).execute()
                if (dispResp.isSuccessful || dispResp.code == 204) {
                    withContext(Dispatchers.Main) {
                        onDone(true, "✅ تم إرسال أمر الاعتماد! سيصبح التحديث متاحاً في القناة العامة (latest) خلال ~20 ثانية.")
                    }
                    return@launch
                }

                // Fallback: Direct GitHub Releases API promotion (download dev-staging assets & upload to latest)
                onProgress("⏳ النشر المباشر عبر GitHub Releases API...")
                val devRelease = JSONObject(devBody)
                val assets = devRelease.optJSONArray("assets") ?: JSONArray()
                var apkDownloadUrl = ""
                var jsonDownloadUrl = ""
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    when (a.optString("name")) {
                        "MFHOOM-App-dev.apk" -> apkDownloadUrl = a.optString("browser_download_url")
                        "dev_version.json" -> jsonDownloadUrl = a.optString("browser_download_url")
                    }
                }
                if (apkDownloadUrl.isBlank() || jsonDownloadUrl.isBlank()) {
                    withContext(Dispatchers.Main) {
                        onDone(false, "❌ لم يتم العثور على ملفات dev-staging للترقية")
                    }
                    return@launch
                }

                // Create or get `latest` release
                val getLatestReq = Request.Builder()
                    .url("$RELEASES_API/tags/latest")
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("Accept", "application/vnd.github+json")
                    .build()
                val latestResp = httpClient.newCall(getLatestReq).execute()
                val latestReleaseJson = if (latestResp.isSuccessful) {
                    JSONObject(latestResp.body?.string() ?: "{}")
                } else {
                    val createPayload = JSONObject().apply {
                        put("tag_name", "latest")
                        put("name", "MFHOOM Public Release")
                        put("body", "الإصدار الرسمي المعتمد للجميع")
                        put("prerelease", false)
                    }.toString()
                    val createReq = Request.Builder()
                        .url(RELEASES_API)
                        .addHeader("Authorization", "Bearer $pat")
                        .addHeader("Accept", "application/vnd.github+json")
                        .post(createPayload.toRequestBody("application/json".toMediaType()))
                        .build()
                    val cr = httpClient.newCall(createReq).execute()
                    if (!cr.isSuccessful) {
                        withContext(Dispatchers.Main) {
                            onDone(false, "❌ فشل إنشاء release عام (HTTP ${cr.code})")
                        }
                        return@launch
                    }
                    JSONObject(cr.body?.string() ?: "{}")
                }

                // Delete stale latest assets if present
                val existingAssets = latestReleaseJson.optJSONArray("assets") ?: JSONArray()
                for (i in 0 until existingAssets.length()) {
                    val assetObj = existingAssets.getJSONObject(i)
                    val assetId = assetObj.optLong("id", -1L)
                    if (assetId > 0) {
                        val delReq = Request.Builder()
                            .url("$RELEASES_API/assets/$assetId")
                            .addHeader("Authorization", "Bearer $pat")
                            .delete()
                            .build()
                        httpClient.newCall(delReq).execute().close()
                    }
                }

                val uploadBase = latestReleaseJson.optString("upload_url").substringBefore("{")
                val jsonBytes = httpClient.newCall(Request.Builder().url(jsonDownloadUrl).build()).execute().body?.bytes()
                val apkBytes = httpClient.newCall(Request.Builder().url(apkDownloadUrl).build()).execute().body?.bytes()
                if (jsonBytes == null || apkBytes == null) {
                    withContext(Dispatchers.Main) {
                        onDone(false, "❌ فشل تحميل ملفات dev-staging لرفعها")
                    }
                    return@launch
                }

                val upJsonReq = Request.Builder()
                    .url("$uploadBase?name=version.json")
                    .addHeader("Authorization", "Bearer $pat")
                    .post(jsonBytes.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(upJsonReq).execute().close()

                val upApkReq = Request.Builder()
                    .url("$uploadBase?name=MFHOOM-App-latest.apk")
                    .addHeader("Authorization", "Bearer $pat")
                    .post(apkBytes.toRequestBody("application/vnd.android.package-archive".toMediaType()))
                    .build()
                val upApkResp = httpClient.newCall(upApkReq).execute()
                val ok = upApkResp.isSuccessful
                upApkResp.close()

                withContext(Dispatchers.Main) {
                    onDone(ok, if (ok) "✅ تم اعتماد ونشر التحديث للقناة العامة (latest) بنجاح!" else "❌ فشل رفع APK للقناة العامة")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onDone(false, "❌ خطأ أثناء الاعتماد: ${e.message}")
                }
            }
        }
    }
}
