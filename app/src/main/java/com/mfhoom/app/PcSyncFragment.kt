package com.mfhoom.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PcSyncFragment : Fragment() {

    private companion object {
        const val MODE_PHONE_PC = 0
        const val MODE_PHONE_PHONE = 1
    }

    // Card 1 Views
    private lateinit var btnModePhonePc: Button
    private lateinit var btnModePhonePhone: Button
    private lateinit var tvConnectionStatus: TextView
    private lateinit var tvMyDeviceInfo: TextView
    private lateinit var tvMyDeviceIp: TextView
    private lateinit var btnScanQrPair: Button
    private lateinit var btnShowQrPair: Button

    // Card 2 Views
    private lateinit var tvDiscoveredTitle: TextView
    private lateinit var btnManualIp: Button
    private lateinit var btnRefreshDevices: Button
    private lateinit var tvEmptyDevices: TextView
    private lateinit var llDevicesList: LinearLayout

    // Card 3 Views
    private lateinit var btnPickAndSendFiles: Button
    private lateinit var progressBarTransfer: ProgressBar
    private lateinit var tvTransferProgress: TextView
    private lateinit var etQuickText: EditText
    private lateinit var btnPasteClipboard: Button
    private lateinit var btnSendQuickText: Button
    private lateinit var tvEmptyRecent: TextView
    private lateinit var llRecentReceived: LinearLayout

    private var currentMode = MODE_PHONE_PC
    private var lastDiscoveredDevices: List<DiscoveredDevice> = emptyList()
    private val manualDevices = mutableListOf<DiscoveredDevice>()
    private var activeDeviceId: String? = null
    private var activeP2pPeerName: String? = null

    private val pickDocumentsLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            sendFilesNow(uris)
        }

    private val qrPairLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val scanned = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT)
                    ?: return@registerForActivityResult
                handleScannedQrPayload(scanned)
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_pcsync, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        btnModePhonePc = view.findViewById(R.id.btnModePhonePc)
        btnModePhonePhone = view.findViewById(R.id.btnModePhonePhone)
        tvConnectionStatus = view.findViewById(R.id.tvConnectionStatus)
        tvMyDeviceInfo = view.findViewById(R.id.tvMyDeviceInfo)
        tvMyDeviceIp = view.findViewById(R.id.tvMyDeviceIp)
        btnScanQrPair = view.findViewById(R.id.btnScanQrPair)
        btnShowQrPair = view.findViewById(R.id.btnShowQrPair)

        tvDiscoveredTitle = view.findViewById(R.id.tvDiscoveredTitle)
        btnManualIp = view.findViewById(R.id.btnManualIp)
        btnRefreshDevices = view.findViewById(R.id.btnRefreshDevices)
        tvEmptyDevices = view.findViewById(R.id.tvEmptyDevices)
        llDevicesList = view.findViewById(R.id.llDevicesList)

        btnPickAndSendFiles = view.findViewById(R.id.btnPickAndSendFiles)
        progressBarTransfer = view.findViewById(R.id.progressBarTransfer)
        tvTransferProgress = view.findViewById(R.id.tvTransferProgress)
        etQuickText = view.findViewById(R.id.etQuickText)
        btnPasteClipboard = view.findViewById(R.id.btnPasteClipboard)
        btnSendQuickText = view.findViewById(R.id.btnSendQuickText)
        tvEmptyRecent = view.findViewById(R.id.tvEmptyRecent)
        llRecentReceived = view.findViewById(R.id.llRecentReceived)

        val ctx = requireContext()

        LocalTransferServer.start(
            context = ctx,
            onMessage = { sender, text ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    Toast.makeText(
                        ctx,
                        "📋 تم استلام نص من $sender:\n${text.take(60)}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onFile = { file, sender ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    Toast.makeText(
                        ctx,
                        "📥 تم حفظ ملف من $sender:\n${file.name}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        )

        P2pDirectManager.init(
            context = ctx,
            onState = { status, connected ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    if (connected) {
                        activeP2pPeerName = status
                    }
                    updateConnectionStatusBanner()
                }
            },
            onText = { txt ->
                LocalTransferServer.recordReceivedItem(
                    title = txt.take(60),
                    isFile = false,
                    contentOrPath = txt,
                    sender = "ربط P2P",
                    sizeBytes = txt.toByteArray(Charsets.UTF_8).size.toLong()
                )
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    Toast.makeText(ctx, "📋 نص P2P مباشر:\n${txt.take(60)}", Toast.LENGTH_LONG).show()
                }
            },
            onFile = { file ->
                LocalTransferServer.recordReceivedItem(
                    title = file.name,
                    isFile = true,
                    contentOrPath = file.absolutePath,
                    sender = "ربط P2P",
                    sizeBytes = file.length()
                )
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    Toast.makeText(ctx, "📥 ملف P2P مباشر:\n${file.name}", Toast.LENGTH_LONG).show()
                }
            }
        )

        viewLifecycleOwner.lifecycleScope.launch {
            LocalTransferServer.recentReceived.collectLatest { items ->
                renderRecentReceived(items)
            }
        }

        btnModePhonePc.setOnClickListener { switchMode(MODE_PHONE_PC) }
        btnModePhonePhone.setOnClickListener { switchMode(MODE_PHONE_PHONE) }

        btnScanQrPair.setOnClickListener {
            qrPairLauncher.launch(Intent(requireContext(), QrScanActivity::class.java))
        }

        btnShowQrPair.setOnClickListener {
            generateAndShowP2pQr()
        }

        btnManualIp.setOnClickListener {
            showManualIpDialog()
        }

        btnRefreshDevices.setOnClickListener {
            updateMyDeviceInfo()
            renderFilteredDevices(LanDiscoveryManager.getDiscoveredDevices())
            Toast.makeText(ctx, "تم تحديث الأجهزة القريبة", Toast.LENGTH_SHORT).show()
        }

        btnPickAndSendFiles.setOnClickListener {
            if (!hasActiveTarget()) {
                Toast.makeText(ctx, "اختر جهازاً أو امسح QR للربط أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickDocumentsLauncher.launch(arrayOf("*/*"))
        }

        btnPasteClipboard.setOnClickListener {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            if (clipText.isBlank()) {
                Toast.makeText(ctx, "الحافظة فارغة", Toast.LENGTH_SHORT).show()
            } else {
                etQuickText.setText(clipText)
                etQuickText.setSelection(clipText.length)
            }
        }

        btnSendQuickText.setOnClickListener {
            val textToSend = etQuickText.text.toString().trim()
            if (textToSend.isEmpty()) {
                Toast.makeText(ctx, "اكتب نصاً أو الصق رابطاً للإرسال", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sendQuickTextNow(textToSend)
        }

        updateMyDeviceInfo()
        switchMode(MODE_PHONE_PC)
        renderRecentReceived(LocalTransferServer.getRecentReceived())
    }

    override fun onStart() {
        super.onStart()
        val ctx = context ?: return
        updateMyDeviceInfo()
        LanDiscoveryManager.start(ctx) { devices ->
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                lastDiscoveredDevices = devices
                renderFilteredDevices(devices)
            }
        }
    }

    private fun switchMode(mode: Int) {
        currentMode = mode
        val ctx = context ?: return

        val activeBg = ContextCompat.getColor(ctx, R.color.mfhoom_primary)
        val activeFg = ContextCompat.getColor(ctx, R.color.mfhoom_on_primary)
        val idleBg = ContextCompat.getColor(ctx, R.color.mfhoom_surface_card)
        val idleFg = ContextCompat.getColor(ctx, R.color.mfhoom_text_primary)

        if (mode == MODE_PHONE_PC) {
            btnModePhonePc.setBackgroundColor(activeBg)
            btnModePhonePc.setTextColor(activeFg)
            btnModePhonePhone.setBackgroundColor(idleBg)
            btnModePhonePhone.setTextColor(idleFg)
            btnShowQrPair.visibility = View.GONE
        } else {
            btnModePhonePhone.setBackgroundColor(activeBg)
            btnModePhonePhone.setTextColor(activeFg)
            btnModePhonePc.setBackgroundColor(idleBg)
            btnModePhonePc.setTextColor(idleFg)
            btnShowQrPair.visibility = View.VISIBLE
        }

        renderFilteredDevices(lastDiscoveredDevices)
    }

    private fun updateMyDeviceInfo() {
        val ctx = context ?: return
        val name = IdentityManager.getDeviceName(ctx)
        val ip = LanDiscoveryManager.getLocalIpAddress()
        tvMyDeviceInfo.text = "جهازي: $name"
        tvMyDeviceIp.text = "http://$ip:${LocalTransferServer.SERVER_PORT}"
    }

    private fun filteredDevicesForCurrentMode(all: List<DiscoveredDevice>): List<DiscoveredDevice> {
        val combined = (all + manualDevices)
            .distinctBy { "${it.ip}:${it.port}" }
        return if (currentMode == MODE_PHONE_PC) {
            combined.filter { it.type.equals("PC", ignoreCase = true) }
        } else {
            combined.filter { !it.type.equals("PC", ignoreCase = true) }
        }
    }

    private fun getActiveDevice(): DiscoveredDevice? {
        val filtered = filteredDevicesForCurrentMode(lastDiscoveredDevices)
        val matched = activeDeviceId?.let { id -> filtered.firstOrNull { it.id == id } }
        if (matched != null) return matched
        val first = filtered.firstOrNull()
        if (first != null) {
            activeDeviceId = first.id
        }
        return first
    }

    private fun hasActiveTarget(): Boolean {
        if (getActiveDevice() != null) return true
        return currentMode == MODE_PHONE_PHONE && P2pDirectManager.isConnected()
    }

    private fun updateConnectionStatusBanner() {
        val target = getActiveDevice()
        tvConnectionStatus.text = when {
            target != null -> {
                val icon = if (target.type.equals("PC", ignoreCase = true)) "💻" else "📱"
                "🟢 متصل بجهاز: $icon ${target.name} (${target.ip})"
            }
            currentMode == MODE_PHONE_PHONE && P2pDirectManager.isConnected() -> {
                activeP2pPeerName ?: "🟢 متصل مباشرة عبر QR P2P"
            }
            currentMode == MODE_PHONE_PC -> {
                "🔍 جاري البحث عن أجهزة PC القريبة..."
            }
            else -> {
                "🔍 جاري البحث عن الهواتف القريبة أو اربط عبر QR..."
            }
        }
    }

    private fun renderFilteredDevices(allDevices: List<DiscoveredDevice>) {
        lastDiscoveredDevices = allDevices
        val filtered = filteredDevicesForCurrentMode(allDevices)
        val label = if (currentMode == MODE_PHONE_PC) "أجهزة PC القريبة" else "الهواتف القريبة"
        tvDiscoveredTitle.text = "📡 $label (${filtered.size})"

        if (activeDeviceId == null && filtered.isNotEmpty()) {
            activeDeviceId = filtered.first().id
        }
        updateConnectionStatusBanner()

        llDevicesList.removeAllViews()
        if (filtered.isEmpty()) {
            tvEmptyDevices.visibility = View.VISIBLE
            tvEmptyDevices.text = if (currentMode == MODE_PHONE_PC) {
                "🔍 جاري البحث عن أجهزة PC على نفس الشبكة...\nتأكد من تشغيل mfhoom_pc_hub.py على الكمبيوتر أو استخدم الاتصال اليدوي بالـ IP"
            } else {
                "🔍 جاري البحث عن هواتف MFHOOM القريبة...\nأو اضغط \"عرض كود QR\" و \"مسح QR للربط\" للاتصال الفوري"
            }
            return
        }

        tvEmptyDevices.visibility = View.GONE
        val ctx = context ?: return

        for (device in filtered) {
            val isSelected = device.id == activeDeviceId
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(14, 12, 14, 12)
                setBackgroundColor(
                    Color.parseColor(if (isSelected) "#0B3B2D" else "#19222E")
                )
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 8)
                layoutParams = lp
            }

            val icon = if (device.type.equals("PC", ignoreCase = true)) "💻" else "📱"
            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvName = TextView(ctx).apply {
                text = "$icon ${device.name}"
                setTextColor(Color.WHITE)
                textSize = 14f
            }
            infoCol.addView(tvName)

            val tvMeta = TextView(ctx).apply {
                text = "${device.ip}:${device.port}"
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 11f
            }
            infoCol.addView(tvMeta)
            row.addView(infoCol)

            val tvBadge = TextView(ctx).apply {
                text = if (isSelected) "✓ متصل" else "اتصال"
                setTextColor(
                    Color.parseColor(if (isSelected) "#25D366" else "#53BDEB")
                )
                textSize = 12f
                setPadding(12, 6, 12, 6)
            }
            row.addView(tvBadge)

            row.setOnClickListener {
                activeDeviceId = device.id
                renderFilteredDevices(lastDiscoveredDevices)
                Toast.makeText(ctx, "تم اختيار ${device.name}", Toast.LENGTH_SHORT).show()
            }

            llDevicesList.addView(row)
        }
    }

    private fun generateAndShowP2pQr() {
        val ctx = context ?: return
        P2pDirectManager.createOfferQrPayload(
            onPayloadReady = { payload ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    val bitmap = QrCodeGenerator.generateQrBitmap(payload, 520)
                    val wrapper = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        setPadding(24, 20, 24, 12)
                        setBackgroundColor(Color.parseColor("#11161D"))
                    }
                    val tvHint = TextView(ctx).apply {
                        text = "امسح هذا الكود من الهاتف الثاني عبر زر \"مسح QR للربط\""
                        setTextColor(Color.parseColor("#9CA3AF"))
                        textSize = 12f
                        gravity = Gravity.CENTER
                        setPadding(0, 0, 0, 14)
                    }
                    wrapper.addView(tvHint)

                    if (bitmap != null) {
                        val iv = ImageView(ctx).apply {
                            setImageBitmap(bitmap)
                            setBackgroundColor(Color.WHITE)
                            setPadding(16, 16, 16, 16)
                            layoutParams = LinearLayout.LayoutParams(
                                240.dpToPx(ctx),
                                240.dpToPx(ctx)
                            )
                        }
                        wrapper.addView(iv)
                    }

                    AlertDialog.Builder(ctx)
                        .setTitle("🔗 كود الربط السريع بين الهاتفين")
                        .setView(wrapper)
                        .setPositiveButton("إغلاق", null)
                        .show()
                }
            },
            onError = { err ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    Toast.makeText(ctx, "❌ $err", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun handleScannedQrPayload(scanned: String) {
        val ctx = context ?: return
        val trimmed = scanned.trim()

        if (trimmed.startsWith("{") && trimmed.contains("p2p_pair")) {
            switchMode(MODE_PHONE_PHONE)
            P2pDirectManager.acceptRemoteQrPayload(
                qrJson = trimmed,
                onAnswerQrReady = {
                    activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        try {
                            val obj = org.json.JSONObject(trimmed)
                            val peerIp = obj.optString("ip", "")
                            val peerPort = obj.optInt("port", LocalTransferServer.SERVER_PORT)
                            val peerName = obj.optString("name", "هاتف مقترن QR")
                            if (peerIp.isNotBlank()) {
                                addManualTarget(peerIp, peerPort, peerName, "ANDROID")
                            }
                        } catch (_: Exception) {}
                        updateConnectionStatusBanner()
                        Toast.makeText(ctx, "✅ تم ربط الهاتفين بنجاح!", Toast.LENGTH_SHORT).show()
                    }
                },
                onError = { err ->
                    activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        Toast.makeText(ctx, "❌ $err", Toast.LENGTH_LONG).show()
                    }
                }
            )
            return
        }

        val parsed = parseManualIpOrUrl(trimmed)
        if (parsed != null) {
            val (host, port) = parsed
            val type = if (currentMode == MODE_PHONE_PC) "PC" else "ANDROID"
            addManualTarget(host, port, "جهاز QR ($host)", type)
            Toast.makeText(ctx, "✅ تم الربط مع $host:$port", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(ctx, "❌ صيغة QR غير مدعومة", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showManualIpDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "مثال: 192.168.1.5 أو 192.168.1.5:8765"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setBackgroundColor(Color.parseColor("#19222E"))
            setPadding(20, 18, 20, 18)
        }

        AlertDialog.Builder(ctx)
            .setTitle("🔧 اتصال يدوي بالـ IP")
            .setMessage("أدخل عنوان IP الخاص بالجهاز الآخر على نفس الشبكة:")
            .setView(input)
            .setPositiveButton("اتصال") { _, _ ->
                val raw = input.text.toString().trim()
                val parsed = parseManualIpOrUrl(raw)
                if (parsed == null) {
                    Toast.makeText(ctx, "أدخل عنوان IP صحيح", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val (host, port) = parsed
                val type = if (currentMode == MODE_PHONE_PC) "PC" else "ANDROID"
                verifyAndAddManualIp(host, port, type)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun verifyAndAddManualIp(host: String, port: Int, type: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, "⏳ جاري فحص الاتصال بـ $host:$port...", Toast.LENGTH_SHORT).show()
        viewLifecycleOwner.lifecycleScope.launch {
            val resolvedName = withContext(Dispatchers.IO) {
                try {
                    val conn = (URL("http://$host:$port/api/ping").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3000
                        readTimeout = 3000
                        requestMethod = "GET"
                    }
                    val code = conn.responseCode
                    val body = if (code in 200..299) conn.inputStream.bufferedReader().readText() else ""
                    conn.disconnect()
                    if (body.trim().startsWith("{")) {
                        val obj = org.json.JSONObject(body)
                        obj.optString("name", "").ifBlank { "جهاز ($host)" }
                    } else if (code in 200..299) {
                        "جهاز ($host)"
                    } else null
                } catch (_: Exception) {
                    null
                }
            }
            if (!isAdded) return@launch
            val displayName = resolvedName ?: "جهاز يدوي ($host)"
            addManualTarget(host, port, displayName, type)
            if (resolvedName != null) {
                Toast.makeText(ctx, "✅ تم الاتصال بـ $displayName", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    ctx,
                    "⚠️ تمت إضافة $host (قد يتطلب السماح بالمنفذ $port)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun addManualTarget(host: String, port: Int, name: String, type: String) {
        val id = "manual_${host}_$port"
        manualDevices.removeAll { it.ip == host && it.port == port }
        val dev = DiscoveredDevice(
            id = id,
            name = name,
            type = type,
            ip = host,
            port = port
        )
        manualDevices.add(0, dev)
        activeDeviceId = id
        renderFilteredDevices(lastDiscoveredDevices)
    }

    private fun parseManualIpOrUrl(raw: String): Pair<String, Int>? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        return try {
            if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
                val u = Uri.parse(clean)
                val h = u.host ?: return null
                val p = if (u.port > 0) u.port else LocalTransferServer.SERVER_PORT
                h to p
            } else {
                val parts = clean.split(":")
                val h = parts[0].trim()
                if (h.isEmpty() || h.contains(" ")) return null
                val p = parts.getOrNull(1)?.toIntOrNull() ?: LocalTransferServer.SERVER_PORT
                h to p
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sendFilesNow(uris: List<Uri>) {
        val ctx = context ?: return
        val target = getActiveDevice()

        if (target == null && currentMode == MODE_PHONE_PHONE && P2pDirectManager.isConnected()) {
            progressBarTransfer.visibility = View.VISIBLE
            progressBarTransfer.progress = 10
            tvTransferProgress.visibility = View.VISIBLE
            tvTransferProgress.text = "⏳ جاري إرسال الملفات عبر قناة P2P..."

            var completed = 0
            for ((idx, uri) in uris.withIndex()) {
                P2pDirectManager.sendFile(ctx, uri) { ok, msg ->
                    completed++
                    val pct = ((completed * 100) / uris.size).coerceIn(0, 100)
                    activity?.runOnUiThread {
                        if (!isAdded) return@runOnUiThread
                        progressBarTransfer.progress = pct
                        tvTransferProgress.text = "[$completed/${uris.size}] $msg ($pct%)"
                        if (idx == uris.lastIndex || completed == uris.size) {
                            Toast.makeText(ctx, if (ok) "✅ $msg" else "❌ $msg", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            return
        }

        if (target == null) {
            Toast.makeText(ctx, "اختر جهازاً متصلاً أولاً", Toast.LENGTH_SHORT).show()
            return
        }

        progressBarTransfer.visibility = View.VISIBLE
        progressBarTransfer.progress = 0
        tvTransferProgress.visibility = View.VISIBLE
        tvTransferProgress.text = "0% • جاري تحضير ${uris.size} ملف للإرسال إلى ${target.name}..."

        LocalTransferServer.sendFilesWithProgress(
            context = ctx,
            devices = listOf(target),
            fileUris = uris,
            onProgress = { percent, fileIndex, totalFiles, status ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    progressBarTransfer.progress = percent
                    tvTransferProgress.text = "$percent% [$fileIndex/$totalFiles] • $status"
                }
            },
            onComplete = { success, fail ->
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    progressBarTransfer.progress = if (fail == 0) 100 else progressBarTransfer.progress
                    tvTransferProgress.text = if (fail == 0) {
                        "✅ 100% — تم إرسال $success ملف بنجاح إلى ${target.name}"
                    } else {
                        "⚠️ اكتمل: $success ناجح، $fail فشل"
                    }
                    Toast.makeText(
                        ctx,
                        if (fail == 0) "✅ تم الإرسال بنجاح!" else "⚠️ فشل إرسال $fail ملف",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun sendQuickTextNow(text: String) {
        val ctx = context ?: return
        val target = getActiveDevice()

        if (target == null && currentMode == MODE_PHONE_PHONE && P2pDirectManager.isConnected()) {
            val ok = P2pDirectManager.sendText(text)
            if (ok) etQuickText.setText("")
            Toast.makeText(ctx, if (ok) "✅ تم إرسال النص عبر P2P" else "❌ تعذر الإرسال", Toast.LENGTH_SHORT).show()
            return
        }

        if (target == null) {
            Toast.makeText(ctx, "اختر جهازاً متصلاً أولاً", Toast.LENGTH_SHORT).show()
            return
        }

        progressBarTransfer.visibility = View.VISIBLE
        progressBarTransfer.progress = 50
        tvTransferProgress.visibility = View.VISIBLE
        tvTransferProgress.text = "⏳ جاري إرسال النص إلى ${target.name}..."

        LocalTransferServer.sendTextToDevices(listOf(target), text) { sent, _ ->
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                progressBarTransfer.progress = if (sent > 0) 100 else 0
                if (sent > 0) {
                    etQuickText.setText("")
                    tvTransferProgress.text = "✅ تم إرسال النص إلى ${target.name}"
                    Toast.makeText(ctx, "✅ تم إرسال النص بنجاح", Toast.LENGTH_SHORT).show()
                } else {
                    tvTransferProgress.text = "❌ فشل إرسال النص إلى ${target.name}"
                    Toast.makeText(ctx, "❌ تعذر الوصول إلى ${target.name}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderRecentReceived(items: List<ReceivedTransferItem>) {
        val ctx = context ?: return
        llRecentReceived.removeAllViews()

        if (items.isEmpty()) {
            tvEmptyRecent.visibility = View.VISIBLE
            return
        }
        tvEmptyRecent.visibility = View.GONE

        val df = SimpleDateFormat("HH:mm", Locale.getDefault())
        for (item in items.take(5)) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#19222E"))
                setPadding(12, 10, 12, 10)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, 6)
                layoutParams = lp
            }

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val icon = if (item.isFile) "📄" else "📋"
            val tvTitle = TextView(ctx).apply {
                text = "$icon ${item.title}"
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 1
            }
            col.addView(tvTitle)

            val timeStr = df.format(Date(item.timestamp))
            val metaText = if (item.isFile && item.sizeBytes > 0L) {
                "من ${item.sender} • ${formatSize(item.sizeBytes)} • $timeStr"
            } else {
                "من ${item.sender} • نص • $timeStr"
            }
            val tvMeta = TextView(ctx).apply {
                text = metaText
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 11f
            }
            col.addView(tvMeta)
            card.addView(col)

            val btnAction = Button(ctx).apply {
                text = if (item.isFile) "📂 فتح" else "📋 نسخ"
                textSize = 11f
                setBackgroundColor(
                    Color.parseColor(if (item.isFile) "#25D366" else "#53BDEB")
                )
                setTextColor(Color.parseColor("#041A0D"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    34.dpToPx(ctx)
                )
                setOnClickListener {
                    if (item.isFile) {
                        openReceivedFile(ctx, item.contentOrPath, item.title)
                    } else {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("MFHOOM Received", item.contentOrPath))
                        Toast.makeText(ctx, "✅ تم نسخ النص", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            card.addView(btnAction)
            llRecentReceived.addView(card)
        }
    }

    private fun openReceivedFile(ctx: Context, filePath: String, title: String) {
        val file = File(filePath)
        if (!file.exists()) {
            Toast.makeText(ctx, "الملف غير موجود على الجهاز", Toast.LENGTH_SHORT).show()
            return
        }
        val ext = file.extension.lowercase(Locale.US)
        if (ext in setOf("mp4", "mkv", "webm", "avi", "mov", "mp3", "m4a", "wav")) {
            startActivity(
                Intent(ctx, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_FILE_PATH, file.absolutePath)
                    putExtra(PlayerActivity.EXTRA_TITLE, title)
                }
            )
            return
        }
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            Toast.makeText(ctx, "تعذر فتح الملف: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatSize(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun Int.dpToPx(ctx: Context): Int = (this * ctx.resources.displayMetrics.density).toInt()
}
