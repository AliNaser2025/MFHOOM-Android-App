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
import android.widget.ScrollView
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
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Manages the password-protected Developer Staging Channel (dev-staging vs latest),
 * crash-safe Oppo/ColorOS token persistence, GitHub API verification, manual rollback,
 * and 1-tap public release promotion.
 */
object DeveloperChannelManager {

    private const val ENCRYPTED_PREFS_NAME = "mfhoom_dev_channel_secure"
    private const val FALLBACK_PREFS_NAME = "mfhoom_dev_prefs"

    private const val KEY_PIN_HASH = "dev_pin_sha256"
    private const val KEY_GITHUB_PAT = "github_pat"
    private const val KEY_GITHUB_OWNER = "github_owner"
    private const val KEY_GITHUB_REPO = "github_repo"
    private const val KEY_DEV_CHANNEL = "dev_staging_enabled"

    const val DEFAULT_OWNER = "AliNaser2025"
    const val DEFAULT_REPO = "MFHOOM-Android-App"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun getFallbackPrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun tryGetEncryptedPrefs(context: Context): SharedPreferences? {
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                ENCRYPTED_PREFS_NAME,
                masterKeyAlias,
                context.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Throwable) {
            // Oppo/ColorOS Keystore corruption (KeyStoreException / AEADBadTagException):
            // gracefully fall back to mfhoom_dev_prefs without wiping saved credentials.
            null
        }
    }

    private fun writeString(context: Context, key: String, value: String) {
        getFallbackPrefs(context).edit().putString(key, value).apply()
        try {
            tryGetEncryptedPrefs(context)?.edit()?.putString(key, value)?.apply()
        } catch (_: Throwable) {}
    }

    private fun readString(context: Context, key: String, default: String = ""): String {
        val encVal = try {
            tryGetEncryptedPrefs(context)?.getString(key, null)
        } catch (_: Throwable) {
            null
        }
        if (!encVal.isNullOrBlank()) return encVal
        return getFallbackPrefs(context).getString(key, default) ?: default
    }

    private fun writeBoolean(context: Context, key: String, value: Boolean) {
        getFallbackPrefs(context).edit().putBoolean(key, value).apply()
        try {
            tryGetEncryptedPrefs(context)?.edit()?.putBoolean(key, value)?.apply()
        } catch (_: Throwable) {}
    }

    private fun readBoolean(context: Context, key: String, default: Boolean = false): Boolean {
        try {
            val enc = tryGetEncryptedPrefs(context)
            if (enc != null && enc.contains(key)) {
                return enc.getBoolean(key, default)
            }
        } catch (_: Throwable) {}
        return getFallbackPrefs(context).getBoolean(key, default)
    }

    fun sanitizeInput(raw: String?): String {
        if (raw == null) return ""
        return raw
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .trim('"', '\'', '`')
            .trim()
    }

    private fun maskToken(token: String): String {
        val clean = sanitizeInput(token)
        if (clean.isEmpty()) return "غير محفوظ"
        val prefix = when {
            clean.startsWith("github_pat_") -> "github_pat_"
            clean.startsWith("ghp_") -> "ghp_"
            clean.length > 4 -> clean.take(4)
            else -> ""
        }
        val suffix = if (clean.length >= 4) clean.takeLast(4) else clean
        return "$prefix••••$suffix"
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun isPinSet(context: Context): Boolean {
        return readString(context, KEY_PIN_HASH).isNotBlank()
    }

    fun setDeveloperCredentials(
        context: Context,
        pin: String? = null,
        pat: String? = null,
        owner: String? = null,
        repo: String? = null
    ) {
        val cleanPin = sanitizeInput(pin)
        if (cleanPin.isNotEmpty()) {
            writeString(context, KEY_PIN_HASH, sha256(cleanPin))
        }
        if (pat != null) {
            writeString(context, KEY_GITHUB_PAT, sanitizeInput(pat))
        }
        if (owner != null) {
            writeString(context, KEY_GITHUB_OWNER, sanitizeInput(owner).ifBlank { DEFAULT_OWNER })
        }
        if (repo != null) {
            writeString(context, KEY_GITHUB_REPO, sanitizeInput(repo).ifBlank { DEFAULT_REPO })
        }
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val saved = readString(context, KEY_PIN_HASH)
        if (saved.isBlank()) return false
        return saved == sha256(sanitizeInput(pin))
    }

    fun getGitHubPat(context: Context): String = sanitizeInput(readString(context, KEY_GITHUB_PAT))

    fun getGitHubOwner(context: Context): String =
        sanitizeInput(readString(context, KEY_GITHUB_OWNER, DEFAULT_OWNER)).ifBlank { DEFAULT_OWNER }

    fun getGitHubRepo(context: Context): String =
        sanitizeInput(readString(context, KEY_GITHUB_REPO, DEFAULT_REPO)).ifBlank { DEFAULT_REPO }

    fun isDevStagingEnabled(context: Context): Boolean = readBoolean(context, KEY_DEV_CHANNEL, false)

    fun setDevStagingEnabled(context: Context, enabled: Boolean) {
        writeBoolean(context, KEY_DEV_CHANNEL, enabled)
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
        val etOwner = EditText(activity).apply {
            hint = "اسم حساب GitHub (افتراضي: $DEFAULT_OWNER)"
            setText(getGitHubOwner(activity))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val etPin = EditText(activity).apply {
            hint = "أدخل رمز/كلمة مرور المطور (4 أحرف على الأقل)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val etPat = EditText(activity).apply {
            hint = "GitHub Token (ghp_... أو github_pat_... اختياري)"
            setText(getGitHubPat(activity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(etOwner)
        box.addView(etPin)
        box.addView(etPat)

        AlertDialog.Builder(activity)
            .setTitle("🔐 إعداد لوحة المطور السرية")
            .setMessage("هذه اللوحة محمية لحماية المستخدمين من التحديثات غير المختبرة.")
            .setView(box)
            .setPositiveButton("حفظ وفتح اللوحة") { _, _ ->
                val owner = sanitizeInput(etOwner.text.toString()).ifBlank { DEFAULT_OWNER }
                val pin = sanitizeInput(etPin.text.toString())
                val pat = sanitizeInput(etPat.text.toString())
                if (pin.length < 4) {
                    Toast.makeText(activity, "يجب أن يكون الرمز 4 أحرف على الأقل", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                setDeveloperCredentials(activity, pin = pin, pat = pat, owner = owner, repo = DEFAULT_REPO)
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

    private fun buildSavedStatusText(context: Context): String {
        val owner = getGitHubOwner(context)
        val repo = getGitHubRepo(context)
        val token = getGitHubPat(context)
        return if (token.isNotBlank()) {
            "✅ التوكن محفوظ (${maskToken(token)}) • الحساب: $owner/$repo"
        } else {
            "⚠️ لا يوجد توكن محفوظ بعد • الحساب: $owner/$repo"
        }
    }

    private fun showUnlockedDeveloperPanel(activity: Activity, onChanged: () -> Unit) {
        val scroll = ScrollView(activity)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 16)
        }
        scroll.addView(container)

        val swChannel = Switch(activity).apply {
            text = "تفعيل قناة المطور التجريبية (dev-staging)"
            isChecked = isDevStagingEnabled(activity)
            setTextColor(Color.parseColor("#25D366"))
            setPadding(0, 8, 0, 12)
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
            setPadding(0, 0, 0, 10)
        }
        container.addView(tvInfo)

        val tvSavedStatus = TextView(activity).apply {
            text = buildSavedStatusText(activity)
            textSize = 12f
            setTextColor(Color.parseColor("#53BDEB"))
            setPadding(0, 4, 0, 12)
        }
        container.addView(tvSavedStatus)

        val etOwner = EditText(activity).apply {
            hint = "GitHub Username (مثال: $DEFAULT_OWNER)"
            setText(getGitHubOwner(activity))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        container.addView(etOwner)

        val etRepo = EditText(activity).apply {
            hint = "Repository Name (مثال: $DEFAULT_REPO)"
            setText(getGitHubRepo(activity))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        container.addView(etRepo)

        val etPat = EditText(activity).apply {
            hint = "GitHub Token (ghp_... أو github_pat_...)"
            setText(getGitHubPat(activity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(etPat)

        val etNewPin = EditText(activity).apply {
            hint = "تغيير رمز المطور (اختياري — اتركه فارغاً للإبقاء)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(etNewPin)

        val tvPromoteStatus = TextView(activity).apply {
            text = ""
            textSize = 12f
            setPadding(0, 10, 0, 10)
        }
        container.addView(tvPromoteStatus)

        val btnSaveAndVerify = Button(activity).apply {
            text = "💾 حفظ وفحص الاتصال بـ GitHub"
            setOnClickListener {
                val owner = sanitizeInput(etOwner.text.toString()).ifBlank { DEFAULT_OWNER }
                val repo = sanitizeInput(etRepo.text.toString()).ifBlank { DEFAULT_REPO }
                val token = sanitizeInput(etPat.text.toString())
                val newPin = sanitizeInput(etNewPin.text.toString())

                if (newPin.isNotEmpty() && newPin.length < 4) {
                    Toast.makeText(activity, "الرمز الجديد يجب أن يكون 4 أحرف على الأقل", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                setDeveloperCredentials(
                    context = activity,
                    pin = newPin.ifEmpty { null },
                    pat = token,
                    owner = owner,
                    repo = repo
                )
                etOwner.setText(owner)
                etRepo.setText(repo)
                etPat.setText(token)
                etNewPin.setText("")
                tvSavedStatus.text = buildSavedStatusText(activity)

                if (token.isBlank()) {
                    tvPromoteStatus.text = "✅ تم حفظ بيانات الحساب محلياً (أدخل التوكن للنشر التلقائي)"
                    return@setOnClickListener
                }

                isEnabled = false
                tvPromoteStatus.text = "⏳ جاري فحص التوكن والمستودع ($owner/$repo)..."
                verifyGitHubTokenOnline(owner, repo, token) { _, statusMsg ->
                    activity.runOnUiThread {
                        isEnabled = true
                        tvPromoteStatus.text = statusMsg
                        tvSavedStatus.text = buildSavedStatusText(activity)
                    }
                }
            }
        }
        container.addView(btnSaveAndVerify)

        val btnApprove = Button(activity).apply {
            text = "✅ اعتماد ونشر التحديث للجميع (Approve & Submit to Public)"
            setBackgroundColor(Color.parseColor("#25D366"))
            setTextColor(Color.parseColor("#041A0D"))
            setOnClickListener {
                val owner = sanitizeInput(etOwner.text.toString()).ifBlank { DEFAULT_OWNER }
                val repo = sanitizeInput(etRepo.text.toString()).ifBlank { DEFAULT_REPO }
                val currentPat = sanitizeInput(etPat.text.toString())
                setDeveloperCredentials(
                    context = activity,
                    pat = currentPat.ifEmpty { null },
                    owner = owner,
                    repo = repo
                )
                tvSavedStatus.text = buildSavedStatusText(activity)

                isEnabled = false
                tvPromoteStatus.text = "⏳ جاري اعتماد ونشر dev-staging إلى القناة العامة latest..."
                promoteDevStagingToPublic(
                    context = activity,
                    onProgress = { msg ->
                        activity.runOnUiThread { tvPromoteStatus.text = msg }
                    },
                    onDone = { _, msg ->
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

        val btnManualRollback = Button(activity).apply {
            text = "⏪ تراجع للنسخة السابقة"
            setOnClickListener {
                RollbackManager.triggerUserRollback(activity)
            }
        }
        container.addView(btnManualRollback)

        AlertDialog.Builder(activity)
            .setTitle("🛠️ لوحة المطور والاعتماد")
            .setView(scroll)
            .setPositiveButton("إغلاق") { _, _ -> onChanged() }
            .show()
    }

    private fun parseGitHubErrorMessage(code: Int, rawBody: String): String {
        val parsedMsg = try {
            JSONObject(rawBody).optString("message", "").trim()
        } catch (_: Throwable) {
            ""
        }
        val detail = when (code) {
            401 -> parsedMsg.ifBlank { "Bad credentials" }
            403 -> parsedMsg.ifBlank { "Missing repo/workflow scope" }
            404 -> parsedMsg.ifBlank { "Repo not found" }
            else -> parsedMsg.ifBlank { "GitHub API error" }
        }
        return "$code $detail"
    }

    fun verifyGitHubTokenOnline(
        owner: String,
        repo: String,
        token: String,
        onResult: (Boolean, String) -> Unit
    ) {
        val cleanOwner = sanitizeInput(owner).ifBlank { DEFAULT_OWNER }
        val cleanRepo = sanitizeInput(repo).ifBlank { DEFAULT_REPO }
        val cleanToken = sanitizeInput(token)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val req = Request.Builder()
                    .url("https://api.github.com/repos/$cleanOwner/$cleanRepo")
                    .addHeader("Authorization", "Bearer $cleanToken")
                    .addHeader("Accept", "application/vnd.github+json")
                    .addHeader("User-Agent", "MFHOOM-Android")
                    .build()
                val resp = httpClient.newCall(req).execute()
                val code = resp.code
                val body = resp.body?.string() ?: ""
                resp.close()

                if (code in 200..299) {
                    onResult(true, "✅ التوكن صالح ومتصل بالمستودع ($cleanOwner/$cleanRepo)")
                } else {
                    val reason = parseGitHubErrorMessage(code, body)
                    onResult(false, "❌ تم حفظ التوكن محلياً ولكن رفض GitHub الوصول: $reason")
                }
            } catch (io: IOException) {
                onResult(true, "💾 تم حفظ التوكن محلياً (تعذر الفحص أونلاين: ${io.message ?: "لا يوجد إنترنت"})")
            } catch (e: Exception) {
                onResult(false, "❌ خطأ أثناء الفحص: ${e.message}")
            }
        }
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
        val owner = getGitHubOwner(context)
        val repo = getGitHubRepo(context)
        if (pat.isBlank()) {
            onDone(false, "❌ أدخل GitHub Token أولاً ثم اضغط حفظ لتتمكن من النشر للقناة العامة")
            return
        }

        val releasesApi = "https://api.github.com/repos/$owner/$repo/releases"
        val dispatchApi = "https://api.github.com/repos/$owner/$repo/actions/workflows/build_apk.yml/dispatches"

        CoroutineScope(Dispatchers.IO).launch {
            try {
                onProgress("⏳ التحقق من وجود نسخة dev-staging على $owner/$repo...")
                val devReq = Request.Builder()
                    .url("$releasesApi/tags/dev-staging")
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("Accept", "application/vnd.github+json")
                    .addHeader("User-Agent", "MFHOOM-Android")
                    .build()
                val devResp = httpClient.newCall(devReq).execute()
                val devCode = devResp.code
                val devBody = devResp.body?.string() ?: ""
                devResp.close()
                if (devCode !in 200..299) {
                    val err = parseGitHubErrorMessage(devCode, devBody)
                    withContext(Dispatchers.Main) {
                        onDone(false, "❌ تعذر قراءة إصدار dev-staging: $err")
                    }
                    return@launch
                }

                // Trigger promote_to_public workflow_dispatch first
                onProgress("🚀 جاري إرسال أمر اعتماد ونشر dev-staging إلى latest عبر GitHub...")
                val dispatchJson = JSONObject().apply {
                    put("ref", "main")
                    put("inputs", JSONObject().apply {
                        put("promote_to_public", true)
                    })
                }.toString()
                val dispatchReq = Request.Builder()
                    .url(dispatchApi)
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("Accept", "application/vnd.github+json")
                    .addHeader("User-Agent", "MFHOOM-Android")
                    .post(dispatchJson.toRequestBody("application/json".toMediaType()))
                    .build()
                val dispResp = httpClient.newCall(dispatchReq).execute()
                val dispOk = dispResp.isSuccessful || dispResp.code == 204
                dispResp.close()
                if (dispOk) {
                    withContext(Dispatchers.Main) {
                        onDone(true, "✅ تم إرسال أمر الاعتماد! سيصبح التحديث متاحاً في القناة العامة (latest) خلال ~20 ثانية.")
                    }
                    return@launch
                }

                // Fallback: Direct GitHub Releases API promotion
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

                val getLatestReq = Request.Builder()
                    .url("$releasesApi/tags/latest")
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("Accept", "application/vnd.github+json")
                    .addHeader("User-Agent", "MFHOOM-Android")
                    .build()
                val latestResp = httpClient.newCall(getLatestReq).execute()
                val latestOk = latestResp.isSuccessful
                val latestBody = latestResp.body?.string() ?: "{}"
                latestResp.close()

                val latestReleaseJson = if (latestOk) {
                    JSONObject(latestBody)
                } else {
                    val createPayload = JSONObject().apply {
                        put("tag_name", "latest")
                        put("name", "MFHOOM Public Release")
                        put("body", "الإصدار الرسمي المعتمد للجميع")
                        put("prerelease", false)
                    }.toString()
                    val createReq = Request.Builder()
                        .url(releasesApi)
                        .addHeader("Authorization", "Bearer $pat")
                        .addHeader("Accept", "application/vnd.github+json")
                        .addHeader("User-Agent", "MFHOOM-Android")
                        .post(createPayload.toRequestBody("application/json".toMediaType()))
                        .build()
                    val cr = httpClient.newCall(createReq).execute()
                    val crCode = cr.code
                    val crBody = cr.body?.string() ?: "{}"
                    cr.close()
                    if (crCode !in 200..299) {
                        val err = parseGitHubErrorMessage(crCode, crBody)
                        withContext(Dispatchers.Main) {
                            onDone(false, "❌ فشل إنشاء release عام: $err")
                        }
                        return@launch
                    }
                    JSONObject(crBody)
                }

                val existingAssets = latestReleaseJson.optJSONArray("assets") ?: JSONArray()
                for (i in 0 until existingAssets.length()) {
                    val assetObj = existingAssets.getJSONObject(i)
                    val assetId = assetObj.optLong("id", -1L)
                    if (assetId > 0) {
                        val delReq = Request.Builder()
                            .url("$releasesApi/assets/$assetId")
                            .addHeader("Authorization", "Bearer $pat")
                            .addHeader("User-Agent", "MFHOOM-Android")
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
                    .addHeader("User-Agent", "MFHOOM-Android")
                    .post(jsonBytes.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(upJsonReq).execute().close()

                val upApkReq = Request.Builder()
                    .url("$uploadBase?name=MFHOOM-App-latest.apk")
                    .addHeader("Authorization", "Bearer $pat")
                    .addHeader("User-Agent", "MFHOOM-Android")
                    .post(apkBytes.toRequestBody("application/vnd.android.package-archive".toMediaType()))
                    .build()
                val upApkResp = httpClient.newCall(upApkReq).execute()
                val ok = upApkResp.isSuccessful
                val upCode = upApkResp.code
                val upBody = upApkResp.body?.string() ?: ""
                upApkResp.close()

                withContext(Dispatchers.Main) {
                    if (ok) {
                        onDone(true, "✅ تم اعتماد ونشر التحديث للقناة العامة (latest) بنجاح!")
                    } else {
                        onDone(false, "❌ فشل رفع APK للقناة العامة: ${parseGitHubErrorMessage(upCode, upBody)}")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onDone(false, "❌ خطأ أثناء الاعتماد: ${e.message}")
                }
            }
        }
    }
}
