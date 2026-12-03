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
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var activeFragment: Fragment? = null
    private lateinit var roomsFragment: Fragment
    private lateinit var downloaderFragment: Fragment
    private lateinit var pcSyncFragment: Fragment
    private lateinit var storageFragment: Fragment
    private lateinit var accountsFragment: Fragment
    private lateinit var historyFragment: Fragment

    private lateinit var llFloatingVoiceBar: LinearLayout
    private lateinit var tvFloatingVoiceInfo: TextView
    private lateinit var btnFloatingVoiceMute: Button
    private lateinit var btnFloatingVoiceHangup: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        // Default to Arabic RTL on first launch if no locale is set
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        if (currentLocales.isEmpty) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ar"))
        }

        super.onCreate(savedInstanceState)

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                runOnUiThread { showErrorScreen(throwable) }
            } catch (_: Throwable) {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }

        try {
            setContentView(R.layout.activity_main)

            llFloatingVoiceBar     = findViewById(R.id.llFloatingVoiceBar)
            tvFloatingVoiceInfo    = findViewById(R.id.tvFloatingVoiceInfo)
            btnFloatingVoiceMute   = findViewById(R.id.btnFloatingVoiceMute)
            btnFloatingVoiceHangup = findViewById(R.id.btnFloatingVoiceHangup)

            findViewById<Button>(R.id.btnYoutubeChannel).setOnClickListener { openYoutubeChannel() }
            findViewById<Button>(R.id.btnSwitchLanguage).setOnClickListener { toggleLanguage() }
            findViewById<Button>(R.id.btnOpenHistory).setOnClickListener { showHistoryFragment() }

            llFloatingVoiceBar.setOnClickListener {
                startActivity(Intent(this, VoiceCallActivity::class.java))
            }
            btnFloatingVoiceMute.setOnClickListener { VoiceCallManager.toggleMute() }
            btnFloatingVoiceHangup.setOnClickListener { VoiceCallManager.hangUp(this) }

            observeVoiceCallBar()
            initPythonRuntime()
            restorePersistentVaultOnLaunch()
            LocalTransferServer.start(applicationContext)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                }
            }

            val bottomNav = findViewById<BottomNavigationView>(R.id.bottomNav)

            if (savedInstanceState == null) {
                roomsFragment      = RoomsFragment()
                downloaderFragment = DownloaderFragment()
                pcSyncFragment     = PcSyncFragment()
                storageFragment    = StorageManagerFragment()
                accountsFragment   = AccountsFragment()
                historyFragment    = HistoryFragment()

                supportFragmentManager.beginTransaction()
                    .add(R.id.fragmentContainer, roomsFragment, "rooms")
                    .add(R.id.fragmentContainer, downloaderFragment, "downloader").hide(downloaderFragment)
                    .add(R.id.fragmentContainer, pcSyncFragment, "pcsync").hide(pcSyncFragment)
                    .add(R.id.fragmentContainer, storageFragment, "storage").hide(storageFragment)
                    .add(R.id.fragmentContainer, accountsFragment, "accounts").hide(accountsFragment)
                    .add(R.id.fragmentContainer, historyFragment, "history").hide(historyFragment)
                    .commit()

                activeFragment = roomsFragment
                bottomNav.selectedItemId = R.id.nav_rooms
            } else {
                roomsFragment      = supportFragmentManager.findFragmentByTag("rooms") ?: RoomsFragment()
                downloaderFragment = supportFragmentManager.findFragmentByTag("downloader") ?: DownloaderFragment()
                pcSyncFragment     = supportFragmentManager.findFragmentByTag("pcsync") ?: PcSyncFragment()
                storageFragment    = supportFragmentManager.findFragmentByTag("storage") ?: StorageManagerFragment()
                accountsFragment   = supportFragmentManager.findFragmentByTag("accounts") ?: AccountsFragment()
                historyFragment    = supportFragmentManager.findFragmentByTag("history") ?: HistoryFragment()

                activeFragment = when (bottomNav.selectedItemId) {
                    R.id.nav_downloader -> downloaderFragment
                    R.id.nav_pcsync     -> pcSyncFragment
                    R.id.nav_storage    -> storageFragment
                    R.id.nav_accounts   -> accountsFragment
                    else                -> roomsFragment
                }
            }

            bottomNav.setOnItemSelectedListener { item ->
                try {
                    val targetFragment: Fragment = when (item.itemId) {
                        R.id.nav_rooms      -> roomsFragment
                        R.id.nav_downloader -> downloaderFragment
                        R.id.nav_pcsync     -> pcSyncFragment
                        R.id.nav_storage    -> storageFragment
                        R.id.nav_accounts   -> accountsFragment
                        else -> return@setOnItemSelectedListener false
                    }
                    switchToFragment(targetFragment)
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

    private fun switchToFragment(target: Fragment) {
        if (activeFragment != target) {
            supportFragmentManager.beginTransaction()
                .hide(activeFragment!!)
                .show(target)
                .commit()
            activeFragment = target
        }
    }

    private fun showHistoryFragment() {
        switchToFragment(historyFragment)
    }

    private fun toggleLanguage() {
        val current = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val next = if (current.startsWith("ar")) "en" else "ar"
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(next))
    }

    private fun observeVoiceCallBar() {
        lifecycleScope.launch {
            VoiceCallManager.callState.collect { st ->
                if (st.isActive) {
                    llFloatingVoiceBar.visibility = View.VISIBLE
                    val mins = st.durationSeconds / 60
                    val secs = st.durationSeconds % 60
                    val timeStr = String.format(Locale.US, "%02d:%02d", mins, secs)
                    tvFloatingVoiceInfo.text = "🔊 ${st.roomName} • $timeStr"
                    btnFloatingVoiceMute.text = if (st.isMuted) "🔇" else "🎙️"
                } else {
                    llFloatingVoiceBar.visibility = View.GONE
                }
            }
        }
    }

    private fun restorePersistentVaultOnLaunch() {
        val prefs = getSharedPreferences("mfhoom_v3_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("vault_checked_initial", false)) return
        Thread {
            try {
                val report = PersistentVaultManager.restoreVaultIfPresent(applicationContext)
                prefs.edit().putBoolean("vault_checked_initial", true).apply()
                if (report.foundExistingVault && (report.accountsCount > 0 || report.roomsCount > 0 || report.cookiesRestored)) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "♻️ تمت استعادة بيانات الخزنة الدائمة تلقائياً (${report.accountsCount} حساب، ${report.roomsCount} غرفة)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun initPythonRuntime() {
        Thread {
            try {
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(applicationContext))
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun openYoutubeChannel() {
        val url = "https://www.youtube.com/channel/UC9w313M-hsdnvYNqMJ77eeA"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "تعذّر فتح الرابط: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showErrorScreen(throwable: Throwable) {
        try {
            val scrollView = ScrollView(this).apply {
                setBackgroundColor(Color.parseColor("#0D1117"))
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
                setBackgroundColor(Color.parseColor("#5865F2"))
                setTextColor(Color.WHITE)
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MFHOOM Crash", errorText))
                    Toast.makeText(this@MainActivity, "تم نسخ تفاصيل الخطأ للحافظة", Toast.LENGTH_SHORT).show()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 24 }
            }
            val tvDetails = TextView(this).apply {
                text = errorText
                setTextColor(Color.WHITE)
                textSize = 12f
                setTextIsSelectable(true)
                setBackgroundColor(Color.parseColor("#161B22"))
                setPadding(24, 24, 24, 24)
            }
            container.addView(tvTitle)
            container.addView(btnCopy)
            container.addView(tvDetails)
            scrollView.addView(container)
            setContentView(scrollView)
        } catch (_: Throwable) {}
    }
}
