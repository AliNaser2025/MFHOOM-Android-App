package com.mfhoom.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.chaquo.python.android.AndroidPlatform
import com.chaquo.python.Python
import com.google.android.material.bottomnavigation.BottomNavigationView

class MainActivity : AppCompatActivity() {

    private var activeFragment: Fragment? = null
    private lateinit var downloaderFragment: Fragment
    private lateinit var accountsFragment: Fragment
    private lateinit var pcSyncFragment: Fragment
    private lateinit var historyFragment: Fragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ── 1. Uncaught exception handler ──
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                runOnUiThread {
                    showErrorScreen(throwable)
                }
            } catch (_: Throwable) {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }

        // ── 2. Safe UI & Tab loading ──
        try {
            setContentView(R.layout.activity_main)

            // Setup YouTube Channel button
            findViewById<View>(R.id.btnYoutubeChannel)?.setOnClickListener {
                openYoutubeChannel()
            }

            // Safe Python initialization in background thread
            initPythonRuntime()

            // Request Notification Permission on Android 13+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                }
            }

            val bottomNav = findViewById<BottomNavigationView>(R.id.bottomNav)

            if (savedInstanceState == null) {
                downloaderFragment = DownloaderFragment()
                accountsFragment   = AccountsFragment()
                pcSyncFragment     = PcSyncFragment()
                historyFragment    = HistoryFragment()

                supportFragmentManager.beginTransaction()
                    .add(R.id.fragmentContainer, downloaderFragment, "downloader")
                    .add(R.id.fragmentContainer, accountsFragment, "accounts").hide(accountsFragment)
                    .add(R.id.fragmentContainer, pcSyncFragment, "pcsync").hide(pcSyncFragment)
                    .add(R.id.fragmentContainer, historyFragment, "history").hide(historyFragment)
                    .commit()

                activeFragment = downloaderFragment
                bottomNav.selectedItemId = R.id.nav_downloader
            } else {
                downloaderFragment = supportFragmentManager.findFragmentByTag("downloader") ?: DownloaderFragment()
                accountsFragment   = supportFragmentManager.findFragmentByTag("accounts") ?: AccountsFragment()
                pcSyncFragment     = supportFragmentManager.findFragmentByTag("pcsync") ?: PcSyncFragment()
                historyFragment    = supportFragmentManager.findFragmentByTag("history") ?: HistoryFragment()

                activeFragment = when (bottomNav.selectedItemId) {
                    R.id.nav_accounts -> accountsFragment
                    R.id.nav_pcsync   -> pcSyncFragment
                    R.id.nav_history  -> historyFragment
                    else              -> downloaderFragment
                }
            }

            // Tab navigation using add/hide/show to preserve UI state completely
            bottomNav.setOnItemSelectedListener { item ->
                try {
                    val targetFragment: Fragment = when (item.itemId) {
                        R.id.nav_downloader -> downloaderFragment
                        R.id.nav_accounts   -> accountsFragment
                        R.id.nav_pcsync     -> pcSyncFragment
                        R.id.nav_history    -> historyFragment
                        else -> return@setOnItemSelectedListener false
                    }
                    if (activeFragment != targetFragment) {
                        supportFragmentManager.beginTransaction()
                            .hide(activeFragment!!)
                            .show(targetFragment)
                            .commit()
                        activeFragment = targetFragment
                    }
                    true
                } catch (t: Throwable) {
                    showErrorScreen(t)
                    false
                }
            }

        } catch (e: Throwable) {
            showErrorScreen(e)
        }
    }

    private fun initPythonRuntime() {
        Thread {
            try {
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(applicationContext))
                }
            } catch (_: Throwable) {
                // Background start failure will be handled by fragments
            }
        }.start()
    }

    private fun openYoutubeChannel() {
        val url = "https://www.youtube.com/channel/UC9w313M-hsdnvYNqMJ77eeA"
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "تعذّر فتح الرابط: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showErrorScreen(throwable: Throwable) {
        try {
            val scrollView = ScrollView(this).apply {
                setBackgroundColor(Color.parseColor("#0B1120"))
                setPadding(32, 48, 32, 48)
                isFillViewport = true
            }

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }

            val tvTitle = TextView(this).apply {
                text = "⚠️ تقرير خطأ تشغيل التطبيق"
                setTextColor(Color.parseColor("#EF4444"))
                textSize = 18f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 16)
            }

            val errorText = "${throwable.javaClass.name}: ${throwable.message}\n\n${throwable.stackTraceToString()}"

            val btnCopy = Button(this).apply {
                text = "📋 نسخ تفاصيل الخطأ"
                setBackgroundColor(Color.parseColor("#4F46E5"))
                setTextColor(Color.WHITE)
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MFHOOM Crash", errorText))
                    Toast.makeText(this@MainActivity, "تم نسخ تفاصيل الخطأ للحافظة", Toast.LENGTH_SHORT).show()
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 24
                layoutParams = lp
            }

            val tvDetails = TextView(this).apply {
                text = errorText
                setTextColor(Color.parseColor("#F9FAFB"))
                textSize = 12f
                setTextIsSelectable(true)
                setBackgroundColor(Color.parseColor("#111827"))
                setPadding(24, 24, 24, 24)
            }

            container.addView(tvTitle)
            container.addView(btnCopy)
            container.addView(tvDetails)
            scrollView.addView(container)

            setContentView(scrollView)
        } catch (_: Throwable) {
            // Ignore if already unable to display
        }
    }
}
