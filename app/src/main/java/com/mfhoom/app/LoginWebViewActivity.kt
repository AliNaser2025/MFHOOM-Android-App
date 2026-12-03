package com.mfhoom.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.*
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream

class LoginWebViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PLATFORM = "extra_platform"
        const val EXTRA_USERNAME = "extra_username"
        const val EXTRA_PASSWORD = "extra_password"
    }

    private lateinit var tvLoginTitle: TextView
    private lateinit var tvAccountInfo: TextView
    private lateinit var btnCopyEmail: Button
    private lateinit var btnCopyPassword: Button
    private lateinit var btnAutoFill: Button
    private lateinit var btnReload: Button
    private lateinit var btnOpenYoutubeConfirm: Button
    private lateinit var pbWebLoading: ProgressBar
    private lateinit var webView: WebView
    private lateinit var btnClose: Button
    private lateinit var btnSaveCookies: Button

    private var platform = ""
    private var username = ""
    private var password = ""
    private var hasNavigatedToYoutube = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login_webview)

        platform = intent.getStringExtra(EXTRA_PLATFORM) ?: "حساب"
        username = intent.getStringExtra(EXTRA_USERNAME) ?: ""
        password = intent.getStringExtra(EXTRA_PASSWORD) ?: ""

        tvLoginTitle          = findViewById(R.id.tvLoginTitle)
        tvAccountInfo         = findViewById(R.id.tvAccountInfo)
        btnCopyEmail          = findViewById(R.id.btnCopyEmail)
        btnCopyPassword       = findViewById(R.id.btnCopyPassword)
        btnAutoFill           = findViewById(R.id.btnAutoFill)
        btnReload             = findViewById(R.id.btnReload)
        btnOpenYoutubeConfirm = findViewById(R.id.btnOpenYoutubeConfirm)
        pbWebLoading          = findViewById(R.id.pbWebLoading)
        webView               = findViewById(R.id.webViewLogin)
        btnClose              = findViewById(R.id.btnClose)
        btnSaveCookies        = findViewById(R.id.btnSaveCookies)

        tvLoginTitle.text = "تسجيل الدخول — $platform"
        val maskedPass = if (password.isNotEmpty()) "••••••" else "بدون"
        tvAccountInfo.text = "👤 $username  |  🔒 $maskedPass"

        btnCopyEmail.setOnClickListener {
            copyToClipboard(username, "البريد الإلكتروني")
        }

        btnCopyPassword.setOnClickListener {
            copyToClipboard(password, "كلمة المرور")
        }

        btnAutoFill.setOnClickListener {
            injectAutoFill()
        }

        btnReload.setOnClickListener {
            webView.reload()
        }

        btnOpenYoutubeConfirm.setOnClickListener {
            hasNavigatedToYoutube = true
            toast("جاري فتح يوتيوب لتأكيد الجلسة...")
            webView.loadUrl("https://m.youtube.com")
        }

        btnClose.setOnClickListener {
            finish()
        }

        btnSaveCookies.setOnClickListener {
            extractAndSaveCookies()
        }

        setupWebView()

        val startUrl = resolveLoginUrl(platform)
        webView.loadUrl(startUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled   = true
        settings.useWideViewPort   = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        // Custom User-Agent without "wv" to bypass Google 403 disallowed_useragent
        settings.userAgentString = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress < 100) {
                    pbWebLoading.visibility = View.VISIBLE
                    pbWebLoading.progress = newProgress
                } else {
                    pbWebLoading.visibility = View.GONE
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false // Stay inside WebView
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pbWebLoading.visibility = View.GONE

                val currentUrl = url ?: ""
                // Auto redirect to YouTube after Google sign in completes
                if (!hasNavigatedToYoutube && isGoogleLoginSuccess(currentUrl)) {
                    hasNavigatedToYoutube = true
                    toast("تم تسجيل الدخول بنجاح! جاري التوجيه إلى يوتيوب لتثبيت الجلسة...")
                    view?.postDelayed({
                        view.loadUrl("https://m.youtube.com")
                    }, 1200)
                }
            }
        }
    }

    private fun isGoogleLoginSuccess(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("myaccount.google.com") ||
               lower.contains("accounts.google.com/b/") ||
               (lower.contains("google.com") && !lower.contains("servicelogin") && !lower.contains("signin") && lower.contains("checkcookie"))
    }

    private fun resolveLoginUrl(platform: String): String {
        val p = platform.trim().lowercase()
        return when {
            p.startsWith("http://") || p.startsWith("https://") -> platform.trim()
            p.contains("youtube") || p.contains("google") || p.contains("gmail") ->
                "https://accounts.google.com/ServiceLogin?service=youtube"
            p.contains("instagram") -> "https://www.instagram.com/accounts/login/"
            p.contains("facebook")  -> "https://m.facebook.com/login/"
            p.contains("twitter") || p == "x" -> "https://x.com/i/flow/login"
            p.contains("tiktok")   -> "https://www.tiktok.com/login"
            else -> "https://accounts.google.com/ServiceLogin?service=youtube"
        }
    }

    private fun injectAutoFill() {
        val escapedUser = username.replace("\\", "\\\\").replace("'", "\\'").replace("\"", "\\\"")
        val escapedPass = password.replace("\\", "\\\\").replace("'", "\\'").replace("\"", "\\\"")

        val js = """
            (function() {
                var user = '$escapedUser';
                var pass = '$escapedPass';
                var inputs = document.querySelectorAll('input');
                var filled = 0;
                for (var i = 0; i < inputs.length; i++) {
                    var el = inputs[i];
                    var type = (el.type || '').toLowerCase();
                    var name = (el.name || '').toLowerCase();
                    var id = (el.id || '').toLowerCase();
                    var auto = (el.autocomplete || '').toLowerCase();

                    if (user && (type === 'email' || type === 'text' || name.indexOf('user') !== -1 || name.indexOf('email') !== -1 || name.indexOf('login') !== -1 || id.indexOf('email') !== -1 || id.indexOf('user') !== -1 || auto === 'username' || auto === 'email')) {
                        el.value = user;
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                        filled++;
                    }
                    if (pass && (type === 'password' || name.indexOf('pass') !== -1 || id.indexOf('pass') !== -1 || auto === 'current-password')) {
                        el.value = pass;
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                        filled++;
                    }
                }
                return filled;
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            val count = res?.toIntOrNull() ?: 0
            if (count > 0) {
                toast("تمت تعبئة $count حقول بنجاح")
            } else {
                toast("لم يتم العثور على حقول إدخال في هذه الصفحة")
            }
        }
    }

    private fun extractAndSaveCookies() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()

        val currentUrl = webView.url ?: "https://www.youtube.com"

        // Probe all relevant URLs to ensure YouTube and Google session cookies are gathered
        val targetUrls = listOf(
            "https://www.youtube.com",
            "https://m.youtube.com",
            "https://accounts.google.com",
            "https://www.google.com",
            currentUrl
        )

        // Store unique cookies: key = "$domain#$name"
        data class CookieEntry(
            val domain: String,
            val flag: String,
            val path: String,
            val secure: String,
            val expiration: Long,
            val name: String,
            val value: String
        )

        val cookieMap = mutableMapOf<String, CookieEntry>()
        val expiry = (System.currentTimeMillis() / 1000L) + (365L * 24L * 3600L) // 1 year ahead

        for (u in targetUrls) {
            val rawCookies = cookieManager.getCookie(u) ?: continue
            val uri = Uri.parse(u)
            val host = uri.host ?: continue
            val domain = when {
                host.contains("youtube.com") -> ".youtube.com"
                host.contains("google.com") -> ".google.com"
                host.contains("instagram.com") -> ".instagram.com"
                host.contains("facebook.com") -> ".facebook.com"
                host.contains("twitter.com") || host.contains("x.com") -> ".x.com"
                else -> if (host.startsWith(".")) host else ".$host"
            }
            val flag = if (domain.startsWith(".")) "TRUE" else "FALSE"

            val pairs = rawCookies.split(";")
            for (pair in pairs) {
                val trimmed = pair.trim()
                val eqIdx = trimmed.indexOf('=')
                if (eqIdx > 0) {
                    val name = trimmed.substring(0, eqIdx).trim()
                    val value = trimmed.substring(eqIdx + 1).trim()
                    if (name.isNotEmpty()) {
                        val key = "$domain#$name"
                        cookieMap[key] = CookieEntry(
                            domain = domain,
                            flag = flag,
                            path = "/",
                            secure = "TRUE",
                            expiration = expiry,
                            name = name,
                            value = value
                        )
                    }
                }
            }
        }

        if (cookieMap.isEmpty()) {
            toast("⚠️ لم يتم العثور على كوكيز نشطة. تأكد من إتمام تسجيل الدخول وفتح يوتيوب أولاً.")
            return
        }

        // Build Netscape format cookies.txt (strictly 7 tab-separated columns)
        val sb = java.lang.StringBuilder()
        sb.append("# Netscape HTTP Cookie File\n")
        sb.append("# https://curl.se/docs/http-cookies.html\n")
        sb.append("# Generated by MFHOOM Android App\n\n")

        for (entry in cookieMap.values) {
            // domain \t flag \t path \t secure \t expiration \t name \t value
            sb.append("${entry.domain}\t${entry.flag}\t${entry.path}\t${entry.secure}\t${entry.expiration}\t${entry.name}\t${entry.value}\n")
        }

        try {
            val cookiesFile = File(filesDir, "cookies.txt")
            FileOutputStream(cookiesFile).use { out ->
                out.write(sb.toString().toByteArray(Charsets.UTF_8))
            }

            // Save default path in SharedPreferences
            getSharedPreferences("mfhoom_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("saved_cookies_path", cookiesFile.absolutePath)
                .apply()

            PersistentVaultManager.syncCookiesToVault(this)

            val hasYoutubeAuth = cookieMap.keys.any { it.contains("LOGIN_INFO") || it.contains("__Secure-3PSID") || it.contains("SID") }
            val confirmationMsg = if (hasYoutubeAuth) {
                "✅ تم حفظ ${cookieMap.size} كوكيز مع تأكيد تسجيل يوتيوب!"
            } else {
                "✅ تم حفظ ${cookieMap.size} كوكيز في cookies.txt"
            }

            toast(confirmationMsg)
            setResult(Activity.RESULT_OK)
            finish()
        } catch (e: Exception) {
            toast("فشل حفظ ملف الكوكيز: ${e.message}")
        }
    }

    private fun copyToClipboard(text: String, label: String) {
        if (text.isEmpty()) {
            toast("لا توجد بيانات لـ $label")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("تم نسخ $label")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
