package com.mfhoom.app

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

class DownloaderFragment : Fragment() {

    private lateinit var tvPythonStatus: TextView
    private lateinit var etMediaUrl: EditText
    private lateinit var btnPasteUrl: Button
    private lateinit var btnClearUrl: Button
    private lateinit var btnPickCookies: Button
    private lateinit var tvCookiesPath: TextView
    private lateinit var btnDownload: Button
    private lateinit var btnCancelDownload: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvSpeedEta: TextView
    private lateinit var tvDownloadResult: TextView

    // Type toggle
    private lateinit var rgDownloadType: RadioGroup
    private lateinit var rbVideo: RadioButton
    private lateinit var rbAudio: RadioButton
    private lateinit var rbImage: RadioButton
    private lateinit var llVideoOptions: View
    private lateinit var llImageOptions: View

    // Video options
    private lateinit var spQuality: Spinner
    private lateinit var spLanguage: Spinner

    // Image options
    private lateinit var spImageFormat: Spinner
    private lateinit var cbAllImages: CheckBox

    private var cookiesFilePath: String? = null

    private val pickCookies = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { copyUriToCache(it) }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_downloader, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        tvPythonStatus    = view.findViewById(R.id.tvPythonStatus)
        etMediaUrl        = view.findViewById(R.id.etMediaUrl)
        btnPasteUrl       = view.findViewById(R.id.btnPasteUrl)
        btnClearUrl       = view.findViewById(R.id.btnClearUrl)
        btnPickCookies    = view.findViewById(R.id.btnPickCookies)
        tvCookiesPath     = view.findViewById(R.id.tvCookiesPath)
        btnDownload       = view.findViewById(R.id.btnDownload)
        btnCancelDownload = view.findViewById(R.id.btnCancelDownload)
        progressBar       = view.findViewById(R.id.progressBarDownloader)
        tvSpeedEta        = view.findViewById(R.id.tvSpeedEta)
        tvDownloadResult  = view.findViewById(R.id.tvDownloadResult)
        rgDownloadType    = view.findViewById(R.id.rgDownloadType)
        rbVideo           = view.findViewById(R.id.rbVideo)
        rbAudio           = view.findViewById(R.id.rbAudio)
        rbImage           = view.findViewById(R.id.rbImage)
        llVideoOptions    = view.findViewById(R.id.llVideoOptions)
        llImageOptions    = view.findViewById(R.id.llImageOptions)
        spQuality         = view.findViewById(R.id.spQuality)
        spLanguage        = view.findViewById(R.id.spLanguage)
        spImageFormat     = view.findViewById(R.id.spImageFormat)
        cbAllImages       = view.findViewById(R.id.cbAllImages)

        btnPasteUrl.setOnClickListener { pasteFromClipboard() }
        btnClearUrl.setOnClickListener { etMediaUrl.setText("") }

        val ctx = context ?: return
        val qualities = arrayOf("أفضل جودة (MP4)", "1080p (MP4)", "720p (MP4)", "360p (MP4)")
        val languages = arrayOf("العربية (الافتراضية)", "الإنجليزية (English)")
        spQuality.adapter  = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, qualities)
        spLanguage.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, languages)

        val imageFormats = arrayOf("jpg (JPEG)", "png (PNG)", "webp (WebP)", "original (كما هي)")
        spImageFormat.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, imageFormats)

        rgDownloadType.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbVideo -> {
                    llVideoOptions.visibility = View.VISIBLE
                    llImageOptions.visibility = View.GONE
                    btnDownload.text = "🎬 بدء تحميل الفيديو"
                }
                R.id.rbAudio -> {
                    llVideoOptions.visibility = View.GONE
                    llImageOptions.visibility = View.GONE
                    btnDownload.text = "🎵 بدء تحميل الصوت"
                }
                R.id.rbImage -> {
                    llVideoOptions.visibility = View.GONE
                    llImageOptions.visibility = View.VISIBLE
                    btnDownload.text = "🖼️ بدء تحميل الصور"
                }
            }
        }

        btnPickCookies.setOnClickListener { pickCookies.launch("*/*") }

        btnDownload.setOnClickListener {
            when {
                rbVideo.isChecked -> startMediaDownload(isAudioOnly = false)
                rbAudio.isChecked -> startMediaDownload(isAudioOnly = true)
                else -> startImageDownload()
            }
        }

        btnCancelDownload.setOnClickListener {
            DownloadForegroundService.cancelDownload(ctx)
            toast("جاري إيقاف التحميل...")
        }

        checkDefaultCookies()
        initPython()
        observeDownloadService()
    }

    override fun onResume() {
        super.onResume()
        checkDefaultCookies()
    }

    private fun observeDownloadService() {
        viewLifecycleOwner.lifecycleScope.launch {
            DownloadForegroundService.downloadState.collect { state ->
                if (state == null) return@collect
                if (state.isRunning) {
                    btnDownload.isEnabled = false
                    btnCancelDownload.visibility = View.VISIBLE
                    progressBar.visibility = View.VISIBLE
                    progressBar.isIndeterminate = (state.percent == 0)
                    progressBar.progress = state.percent
                    tvSpeedEta.visibility = View.VISIBLE
                    tvSpeedEta.text = if (state.speed.isNotBlank()) {
                        "التقدم: ${state.percent}%  •  السرعة: ${state.speed}  •  المتبقي: ${state.eta}"
                    } else {
                        "⏳ جاري الاتصال واستخراج الرابط..."
                    }
                    tvDownloadResult.visibility = View.VISIBLE
                    tvDownloadResult.text = state.message
                    tvDownloadResult.setTextColor(0xFFFBBF24.toInt())
                } else {
                    btnDownload.isEnabled = true
                    btnCancelDownload.visibility = View.GONE
                    progressBar.visibility = View.GONE
                    tvSpeedEta.visibility = View.GONE
                    tvDownloadResult.visibility = View.VISIBLE
                    tvDownloadResult.text = state.message
                    tvDownloadResult.setTextColor(
                        if (state.isSuccess) 0xFF00E676.toInt() else 0xFFEF4444.toInt()
                    )
                    if (state.isSuccess && !state.filePath.isNullOrBlank()) {
                        tvDownloadResult.setOnClickListener {
                            val file = File(state.filePath)
                            if (file.exists()) {
                                val intent = Intent(requireContext(), PlayerActivity::class.java).apply {
                                    putExtra(PlayerActivity.EXTRA_FILE_PATH, file.absolutePath)
                                    putExtra(PlayerActivity.EXTRA_TITLE, state.title)
                                }
                                startActivity(intent)
                            }
                        }
                    } else {
                        tvDownloadResult.setOnClickListener(null)
                    }
                }
            }
        }
    }

    private fun pasteFromClipboard() {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val text = clip.getItemAt(0).coerceToText(ctx).toString().trim()
            if (text.isNotEmpty()) {
                etMediaUrl.setText(text)
                etMediaUrl.setSelection(text.length)
                toast("تم لصق الرابط")
            } else {
                toast("الحافظة فارغة")
            }
        } else {
            toast("الحافظة فارغة")
        }
    }

    private fun checkDefaultCookies() {
        val path = resolveActiveCookiesPath()
        if (path != null) {
            cookiesFilePath = path
            val file = File(path)
            tvCookiesPath.text = "✅ cookies جاهز (${file.name} - ${file.length()} B)"
            tvCookiesPath.setTextColor(0xFF00E676.toInt())
        }
    }

    private fun resolveActiveCookiesPath(): String? {
        cookiesFilePath?.let { p ->
            val f = File(p)
            if (f.exists() && f.length() > 50) return f.absolutePath
        }
        val ctx = context ?: return null
        val accountFile = File(ctx.filesDir, "cookies.txt")
        if (accountFile.exists() && accountFile.length() > 50) {
            return accountFile.absolutePath
        }
        val savedPath = ctx.getSharedPreferences("mfhoom_prefs", Context.MODE_PRIVATE)
            .getString("saved_cookies_path", null)
        if (!savedPath.isNullOrEmpty()) {
            val f = File(savedPath)
            if (f.exists() && f.length() > 50) return f.absolutePath
        }
        return null
    }

    private fun initPython() {
        Thread {
            try {
                val deadline = System.currentTimeMillis() + 15_000L
                while (!Python.isStarted() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(200)
                }
                if (!Python.isStarted()) {
                    activity?.runOnUiThread {
                        tvPythonStatus.text = "❌ انتهت مهلة تشغيل Python"
                        tvPythonStatus.setTextColor(0xFFEF4444.toInt())
                    }
                    return@Thread
                }
                val py  = Python.getInstance()
                val mod = py.getModule("mfhoom_core")
                val status = mod.callAttr("get_core_status").toString()
                activity?.runOnUiThread {
                    tvPythonStatus.text = "✅ $status"
                    tvPythonStatus.setTextColor(0xFF00E676.toInt())
                    btnDownload.isEnabled = true
                }
            } catch (e: Throwable) {
                activity?.runOnUiThread {
                    tvPythonStatus.text = "❌ خطأ في بايثون: ${e.message}"
                    tvPythonStatus.setTextColor(0xFFEF4444.toInt())
                }
            }
        }.start()
    }

    private fun startMediaDownload(isAudioOnly: Boolean) {
        val url = etMediaUrl.text.toString().trim()
        if (url.isEmpty()) { toast("أدخل الرابط أولاً"); return }

        val quality  = if (isAudioOnly) "صوت فقط (MP3)" else spQuality.selectedItem.toString()
        val language = spLanguage.selectedItem.toString()
        val effectiveCookies = resolveActiveCookiesPath()
        val ctx = context ?: return

        val dirType = if (isAudioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val publicDir = File(Environment.getExternalStoragePublicDirectory(dirType), "MFHOOM").apply {
            mkdirs()
        }.absolutePath

        DownloadForegroundService.startDownload(
            context = ctx,
            url = url,
            isVideo = true,
            quality = quality,
            language = language,
            imageFormat = "jpg",
            downloadAll = false,
            cookiesPath = effectiveCookies,
            targetDir = publicDir
        )
        toast(if (isAudioOnly) "بدأ تحميل الصوت في الخلفية..." else "بدأ تحميل الفيديو في الخلفية...")
    }

    private fun startImageDownload() {
        val url = etMediaUrl.text.toString().trim()
        if (url.isEmpty()) { toast("أدخل الرابط أولاً"); return }

        val rawFmt      = spImageFormat.selectedItem.toString()
        val imageFormat = rawFmt.substringBefore(" ").lowercase()
        val downloadAll = cbAllImages.isChecked
        val effectiveCookies = resolveActiveCookiesPath()
        val ctx = context ?: return

        val publicPicturesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MFHOOM").apply {
            mkdirs()
        }.absolutePath

        DownloadForegroundService.startDownload(
            context = ctx,
            url = url,
            isVideo = false,
            quality = "",
            language = "",
            imageFormat = imageFormat,
            downloadAll = downloadAll,
            cookiesPath = effectiveCookies,
            targetDir = publicPicturesDir
        )
        toast("بدأ تحميل الصور في الخلفية...")
    }

    private fun copyUriToCache(uri: Uri) {
        try {
            val ctx  = requireContext()
            val dest = File(ctx.cacheDir, "user_cookies.txt")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
            cookiesFilePath = dest.absolutePath
            ctx.getSharedPreferences("mfhoom_prefs", Context.MODE_PRIVATE)
                .edit().putString("saved_cookies_path", dest.absolutePath).apply()
            tvCookiesPath.text = "✅ cookies جاهز (${dest.length()} بايت)"
            tvCookiesPath.setTextColor(0xFF00E676.toInt())
        } catch (e: Exception) {
            AlertDialog.Builder(requireContext())
                .setMessage("تعذر قراءة ملف الكوكيز: ${e.message}")
                .setPositiveButton("حسناً", null).show()
        }
    }

    private fun toast(msg: String) = Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
}
