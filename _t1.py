import pathlib
p = pathlib.Path("app/src/main/java/com/mfhoom/app/InAppUpdateManager.kt")
src = p.read_text(encoding="utf-8")
m = "    private const val PREFS_UPDATER" if "PREFS_UPDATER" in src else "    fun downloadAndInstallUpdate("
assert m in src
nb = """
    private const val PREFS_UPDATER = "mfhoom_updater_prefs"

    private fun getValidCachedApk(ctx: Context, versionCode: Int, buildRun: Int): File? {
        val outApk = File(RollbackManager.getUpdatesDir(ctx), "MFHOOM-App-update.apk")
        if (!outApk.exists() || outApk.length() <= 1_000_000L) return null
        val prefs = ctx.getSharedPreferences(PREFS_UPDATER, Context.MODE_PRIVATE)
        return if (prefs.getInt("cached_apk_version_code", -1) == versionCode && prefs.getInt("cached_apk_build_run", -1) == buildRun) outApk else null
    }

    private fun promptUnknownSourcesPermission(activity: Activity, versionCode: Int, buildRun: Int, versionName: String, apkUrl: String) {
        activity.getSharedPreferences(PREFS_UPDATER, Context.MODE_PRIVATE).edit().putBoolean("pending_update_after_permission", true).putInt("pending_version_code", versionCode).putInt("pending_build_run", buildRun).putString("pending_version_name", versionName).putString("pending_apk_url", apkUrl).apply()
        AlertDialog.Builder(activity).setTitle("\U0001F513 \u0645\u0637\u0644\u0648\u0628 \u0625\u0630\u0646 \u0627\u0644\u062A\u062B\u0628\u064A\u062A").setMessage("\u064A\u0631\u062C\u0649 \u062A\u0641\u0639\u064A\u0644 \u0627\u0644\u0633\u0645\u0627\u062D \u0645\u0646 \u0647\u0630\u0627 \u0627\u0644\u0645\u0635\u062F\u0631 \u0644\u062A\u062B\u0628\u064A\u062A \u0627\u0644\u062A\u062D\u062F\u064A\u062B \u0645\u0628\u0627\u0634\u0631\u0629 \u062F\u0648\u0646 \u0625\u0639\u0627\u062F\u0629 \u0627\u0644\u062A\u062D\u0645\u064A\u0644.").setPositiveButton("\u0641\u062A\u062D \u0627\u0644\u0625\u0639\u062F\u0627\u062F\u0627\u062A") { _, _ -> activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply { data = Uri.parse("package:${activity.packageName}") }) }.setNegativeButton("\u0625\u0644\u063A\u0627\u0621") { _, _ -> activity.getSharedPreferences(PREFS_UPDATER, Context.MODE_PRIVATE).edit().putBoolean("pending_update_after_permission", false).apply() }.show()
    }

    fun onHostResumed(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS_UPDATER, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("pending_update_after_permission", false)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) return
        prefs.edit().putBoolean("pending_update_after_permission", false).apply()
        val vCode = prefs.getInt("pending_version_code", 0)
        val bRun = prefs.getInt("pending_build_run", 0)
        val vName = prefs.getString("pending_version_name", "") ?: ""
        val apkUrl = prefs.getString("pending_apk_url", "") ?: ""
        val cachedApk = getValidCachedApk(activity.applicationContext, vCode, bRun)
        if (cachedApk != null) {
            Toast.makeText(activity, "\u26A1 \u062C\u0627\u0631\u064A \u062A\u062B\u0628\u064A\u062A \u0627\u0644\u062A\u062D\u062F\u064A\u062B \u0627\u0644\u0645\u062D\u0645\u0651\u0644 \u0645\u0628\u0627\u0634\u0631\u0629...", Toast.LENGTH_SHORT).show()
            launchPackageInstaller(activity, cachedApk, vCode, bRun, vName, apkUrl)
        } else if (apkUrl.isNotBlank()) {
            startApkDownloadAndInstall(activity, vCode, bRun, vName, apkUrl)
        }
    }

    fun downloadAndInstallUpdate(activity: Activity, info: RemoteVersionInfo, isDevChannel: Boolean) {
        val targetApkUrl = if (isDevChannel && info.devApkUrl.isNotBlank()) info.devApkUrl else info.apkUrl
        if (targetApkUrl.isBlank()) { Toast.makeText(activity, "\u0631\u0627\u0628\u0637 \u0627\u0644\u062A\u062D\u062F\u064A\u062B \u063A\u064A\u0631 \u0645\u062A\u0648\u0641\u0631", Toast.LENGTH_SHORT).show(); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) { promptUnknownSourcesPermission(activity, info.versionCode, info.buildRun, info.versionName, targetApkUrl); return }
        val cachedApk = getValidCachedApk(activity.applicationContext, info.versionCode, info.buildRun)
        if (cachedApk != null) { Toast.makeText(activity, "\u26A1 \u0627\u0644\u062A\u062D\u062F\u064A\u062B \u062C\u0627\u0647\u0632 \u2014 \u062C\u0627\u0631\u064A \u0627\u0644\u062A\u062B\u0628\u064A\u062A...", Toast.LENGTH_SHORT).show(); launchPackageInstaller(activity, cachedApk, info.versionCode, info.buildRun, info.versionName, targetApkUrl); return }
        startApkDownloadAndInstall(activity, info.versionCode, info.buildRun, info.versionName, targetApkUrl)
    }

                if (!resp.isSuccessful) { resp.close(); withContext(Dispatchers.Main) { progressDialog.dismiss(); Toast.makeText(activity, "\u274C \u0641\u0634\u0644 \u0627\u0644\u062A\u062D\u0645\u064A\u0644 (HTTP ${resp.code})", Toast.LENGTH_LONG).show() }; return@launch }
                val body = resp.body ?: run { resp.close(); withContext(Dispatchers.Main) { progressDialog.dismiss() }; return@launch }
                val totalBytes = body.contentLength(); var downloaded = 0L; var lastPct = -1
                body.byteStream().use { input -> FileOutputStream(outApk).use { output -> val buf = ByteArray(65536); while (true) { val r = input.read(buf); if (r == -1) break; output.write(buf, 0, r); downloaded += r; if (totalBytes > 0) { val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100); if (pct != lastPct) { lastPct = pct; withContext(Dispatchers.Main) { pb.progress = pct; tvStatus.text = "\u2B07\uFE0F \u062C\u0627\u0631\u064A \u062A\u062D\u0645\u064A\u0644 v$versionName... $pct%" } } } } } }
                resp.close()
                activity.applicationContext.getSharedPreferences(PREFS_UPDATER, Context.MODE_PRIVATE).edit().putInt("cached_apk_version_code", versionCode).putInt("cached_apk_build_run", buildRun).apply()
                withContext(Dispatchers.Main) { progressDialog.dismiss(); launchPackageInstaller(activity, outApk, versionCode, buildRun, versionName, targetApkUrl) }
            } catch (e: Exception) { withContext(Dispatchers.Main) { progressDialog.dismiss(); Toast.makeText(activity, "\u274C \u062E\u0637\u0623: ${e.message}", Toast.LENGTH_LONG).show() } }
        }
    }

