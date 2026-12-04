package com.mfhoom.app

import android.Manifest
import android.app.Activity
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
import androidx.activity.result.contract.ActivityResultContracts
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
    private lateinit var settingsVaultFragment: Fragment
    private lateinit var accountsFragment: Fragment
    private lateinit var historyFragment: Fragment

    private lateinit var tvGlobalConnectionStatus: TextView
    private lateinit var llFloatingVoiceBar: LinearLayout
    private lateinit var tvFloatingVoiceInfo: TextView
    private lateinit var btnFloatingVoiceMute: Button
    private lateinit var btnFloatingVoiceHangup: Button

    private val quickQrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val scanned = res.data?.getStringExtra(QrScanActivity.EXTRA_RESULT) ?: return@registerForActivityResult
            val joined = ChatRepository.joinRoomByInvite(this, scanned)
            Toast.makeText(this, "✅ تم الانضمام إلى: ${joined.name}", Toast.LENGTH_SHORT).show()
            switchToFragment(roomsFragment)
        }
    }

    private val unknownSourcesPermLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        InAppUpdateManager.onHostResumed(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val localePrefs = getSharedPreferences("mfhoom_v4_prefs", Context.MODE_PRIVATE)
        if (!localePrefs.getBoolean("locale_initialized_v4", false)) {
            localePrefs.edit().putBoolean("locale_initialized_v4", true).apply()
            val currentLocales = AppCompatDelegate.getApplicationLocales()
            if (currentLocales.isEmpty) {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ar"))
            }
        }

        super.onCreate(savedInstanceState)

        try {
            setContentView(R.layout.activity_main)

            tvGlobalConnectionStatus = findViewById(R.id.tvGlobalConnectionStatus)
            llFloatingVoiceBar       = findViewById(R.id.llFloatingVoiceBar)
            tvFloatingVoiceInfo      = findViewById(R.id.tvFloatingVoiceInfo)
            btnFloatingVoiceMute     = findViewById(R.id.btnFloatingVoiceMute)
            btnFloatingVoiceHangup   = findViewById(R.id.btnFloatingVoiceHangup)

            findViewById<Button>(R.id.btnYoutubeChannel).setOnClickListener { openYoutubeChannel() }
            findViewById<Button>(R.id.btnSwitchLanguage).setOnClickListener { toggleLanguage() }
            findViewById<Button>(R.id.btnQuickQr).setOnClickListener {
                quickQrLauncher.launch(Intent(this, QrScanActivity::class.java))
            }

            llFloatingVoiceBar.setOnClickListener {
                startActivity(Intent(this, VoiceCallActivity::class.java))
            }
            btnFloatingVoiceMute.setOnClickListener { VoiceCallManager.toggleMute() }
            btnFloatingVoiceHangup.setOnClickListener { VoiceCallManager.hangUp(this) }

            observeVoiceCallBar()
            observeTransportStatus()
            restorePersistentVaultOnLaunch()
            handleDeepLinkIntent(intent)
            InAppUpdateManager.registerPermissionLauncher(unknownSourcesPermLauncher)
            RollbackManager.checkPendingVerificationOnLaunch(this)
            InAppUpdateManager.checkForUpdates(this, manualTrigger = false)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                }
            }

            val bottomNav = findViewById<BottomNavigationView>(R.id.bottomNav)

            if (savedInstanceState == null) {
                roomsFragment         = RoomsFragment()
                downloaderFragment    = DownloaderFragment()
                pcSyncFragment        = PcSyncFragment()
                settingsVaultFragment = SettingsVaultFragment()
                accountsFragment      = AccountsFragment()
                historyFragment       = HistoryFragment()

                supportFragmentManager.beginTransaction()
                    .add(R.id.fragmentContainer, roomsFragment, "rooms")
                    .add(R.id.fragmentContainer, downloaderFragment, "downloader").hide(downloaderFragment)
                    .add(R.id.fragmentContainer, pcSyncFragment, "pcsync").hide(pcSyncFragment)
                    .add(R.id.fragmentContainer, settingsVaultFragment, "storage").hide(settingsVaultFragment)
                    .add(R.id.fragmentContainer, accountsFragment, "accounts").hide(accountsFragment)
                    .add(R.id.fragmentContainer, historyFragment, "history").hide(historyFragment)
                    .commit()

                activeFragment = roomsFragment
                bottomNav.selectedItemId = R.id.nav_rooms
            } else {
                roomsFragment         = supportFragmentManager.findFragmentByTag("rooms") ?: RoomsFragment()
                downloaderFragment    = supportFragmentManager.findFragmentByTag("downloader") ?: DownloaderFragment()
                pcSyncFragment        = supportFragmentManager.findFragmentByTag("pcsync") ?: PcSyncFragment()
                settingsVaultFragment = supportFragmentManager.findFragmentByTag("storage") ?: SettingsVaultFragment()
                accountsFragment      = supportFragmentManager.findFragmentByTag("accounts") ?: AccountsFragment()
                historyFragment       = supportFragmentManager.findFragmentByTag("history") ?: HistoryFragment()

                activeFragment = when (bottomNav.selectedItemId) {
                    R.id.nav_downloader -> downloaderFragment
                    R.id.nav_pcsync     -> pcSyncFragment
                    R.id.nav_storage    -> settingsVaultFragment
                    else                -> roomsFragment
                }
            }

            bottomNav.setOnItemSelectedListener { item ->
                try {
                    val targetFragment: Fragment = when (item.itemId) {
                        R.id.nav_rooms      -> roomsFragment
                        R.id.nav_downloader -> downloaderFragment
                        R.id.nav_pcsync     -> pcSyncFragment
                        R.id.nav_storage    -> settingsVaultFragment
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

    override fun onResume() {
        super.onResume()
        InAppUpdateManager.onHostResumed(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "mfhoom" && data.host == "join") {
            val joined = ChatRepository.joinRoomByInvite(this, data.toString())
            Toast.makeText(this, "✅ تم الانضمام إلى: ${joined.name}", Toast.LENGTH_SHORT).show()
        }
    }

    fun openAccountsSubTab() {
        switchToFragment(accountsFragment)
    }

    fun openHistorySubTab() {
        switchToFragment(historyFragment)
    }

    fun toggleLanguagePublic() {
        toggleLanguage()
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

    private fun toggleLanguage() {
        val current = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val next = if (current.startsWith("ar")) "en" else "ar"
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(next))
    }

    private fun observeTransportStatus() {
        lifecycleScope.launch {
            HybridTransportManager.status.collect { st ->
                val netLabel = if (st.internetOnline) "🟢 متصل بالإنترنت 4G/5G" else "🟡 بحث إنترنت"
                val lanLabel = "LAN: ${st.lanPeersCount}"
                tvGlobalConnectionStatus.text = "$netLabel  •  $lanLabel"
            }
        }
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
        val prefs = getSharedPreferences("mfhoom_v4_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("vault_checked_initial", false)) return
        Thread {
            try {
                val report = PersistentVaultManager.restoreVaultIfPresent(applicationContext)
                prefs.edit().putBoolean("vault_checked_initial", true).apply()
                if (report.foundExistingVault && (report.accountsCount > 0 || report.roomsCount > 0 || report.cookiesRestored)) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "♻️ تمت استعادة بيانات الخزنة الدائمة (${report.accountsCount} حساب، ${report.roomsCount} غرفة)",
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
                setBackgroundColor(Color.parseColor("#090C10"))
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
                setBackgroundColor(Color.parseColor("#11161D"))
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
