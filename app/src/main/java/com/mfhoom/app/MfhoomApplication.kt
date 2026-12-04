package com.mfhoom.app

import android.app.Application
import android.content.Intent
import android.os.Environment
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlin.system.exitProcess

class MfhoomApplication : Application() {

    private val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()

        // 1. Global Uncaught Exception Shield with Auto-Rollback Detection
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val trace = "${throwable.javaClass.name}: ${throwable.message}\n\n${throwable.stackTraceToString()}"
            Log.e("MFHOOM_CRASH", trace)

            RollbackManager.onCrashDetected(this@MfhoomApplication)

            try {
                File(filesDir, "last_crash.txt").writeText(trace, Charsets.UTF_8)
            } catch (_: Throwable) {}

            try {
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dl != null && dl.canWrite()) {
                    File(dl, "mfhoom_crash.txt").writeText(trace, Charsets.UTF_8)
                }
            } catch (_: Throwable) {}

            try {
                val intent = Intent(this, CrashActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra(CrashActivity.EXTRA_TRACE, trace)
                }
                startActivity(intent)
                Thread.sleep(300)
                exitProcess(1)
            } catch (_: Throwable) {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }

        // 2. Direct-Jump Schema Migration & Runtime Self-Healing before UI loads
        SchemaMigrationManager.runMigrationIfNeeded(this)
        SelfHealingValidator.validateAndHeal(this)

        // 3. Heavy Init Off Main Thread (Chaquopy Python + 4G/5G Signaling + Persistent Background Service)
        appScope.launch {
            try {
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(this@MfhoomApplication))
                }
            } catch (t: Throwable) {
                Log.e("MFHOOM", "Python init error", t)
            }
        }

        appScope.launch {
            try {
                LocalTransferServer.start(this@MfhoomApplication)
                HybridTransportManager.start(this@MfhoomApplication)
                BackgroundSyncService.start(this@MfhoomApplication)
            } catch (t: Throwable) {
                Log.e("MFHOOM", "Transport init error", t)
            }
        }
    }
}
