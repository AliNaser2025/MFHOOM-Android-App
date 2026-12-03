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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class PcSyncFragment : Fragment() {

    private lateinit var tvMyDeviceInfo: TextView
    private lateinit var tvServerStatus: TextView
    private lateinit var tvMyDeviceIp: TextView

    private lateinit var tvDiscoveredTitle: TextView
    private lateinit var btnSelectAll: Button
    private lateinit var btnUnselectAll: Button
    private lateinit var btnRefreshDevices: Button
    private lateinit var tvEmptyDevices: TextView
    private lateinit var llDevicesList: LinearLayout

    private lateinit var btnSendFiles: Button
    private lateinit var btnSendClipboard: Button
    private lateinit var btnBroadcastRoom: Button
    private lateinit var progressBarSync: ProgressBar
    private lateinit var tvSyncProgress: TextView

    private lateinit var cardBroadcastRoom: LinearLayout
    private lateinit var tvBroadcastHeader: TextView
    private lateinit var tvBroadcastFileName: TextView
    private lateinit var ivBroadcastQr: ImageView
    private lateinit var tvBroadcastUrl: TextView
    private lateinit var btnCopyBroadcastUrl: Button
    private lateinit var btnStopBroadcast: Button

    // Groups
    private lateinit var btnCreateGroup: Button
    private lateinit var llGroupsList: LinearLayout

    // WebRTC P2P
    private lateinit var tvP2pStatus: TextView
    private lateinit var btnP2pCreateOffer: Button
    private lateinit var btnP2pScanQr: Button
    private lateinit var btnP2pSendFile: Button
    private lateinit var btnP2pSendText: Button

    // Legacy Manual
    private lateinit var etServerUrl: EditText
    private lateinit var btnScanQr: Button
    private lateinit var btnPingServer: Button
    private lateinit var btnOpenBrowser: Button
    private lateinit var pingStatusCard: LinearLayout
    private lateinit var tvPingStatus: TextView
    private lateinit var qrResultCard: LinearLayout
    private lateinit var tvQrResult: TextView
    private lateinit var btnUseQrUrl: Button

    private val selectedDeviceIds = mutableSetOf<String>()
    private var lastDiscoveredDevices: List<DiscoveredDevice> = emptyList()
    private var pendingGroupTargets: List<DiscoveredDevice>? = null

    private val pickFilesLauncher = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val targets = pendingGroupTargets ?: getSelectedDevices()
        pendingGroupTargets = null
        sendSelectedFiles(uris, targets)
    }

    private val pickBroadcastFileLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        setupBroadcastRoom(uri)
    }

    private val pickP2pFileLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        Toast.makeText(ctx, "⏳ جاري إرسال الملف عبر WebRTC P2P...", Toast.LENGTH_SHORT).show()
        P2pDirectManager.sendFile(ctx, uri) { ok, msg ->
            activity?.runOnUiThread {
                Toast.makeText(ctx, if (ok) "✅ $msg" else "❌ $msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val qrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanned = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT) ?: return@registerForActivityResult
            tvQrResult.text = scanned
            qrResultCard.visibility = View.VISIBLE
        }
    }

    private val p2pQrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanned = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT) ?: return@registerForActivityResult
            P2pDirectManager.acceptRemoteQrPayload(
                scanned,
                onAnswerQrReady = { answerJson ->
                    activity?.runOnUiThread {
                        if (answerJson != null) {
                            showQrPayloadCard("⚡ رمز الرد (Answer QR)", "امسح هذا الكود من الهاتف الأول لإتمام الربط", answerJson)
                        } else {
                            Toast.makeText(requireContext(), "✅ تم إتمام ربط WebRTC P2P!", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onError = { err ->
                    activity?.runOnUiThread {
                        Toast.makeText(requireContext(), "❌ $err", Toast.LENGTH_LONG).show()
                    }
                }
            )
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_pcsync, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        tvMyDeviceInfo     = view.findViewById(R.id.tvMyDeviceInfo)
        tvServerStatus     = view.findViewById(R.id.tvServerStatus)
        tvMyDeviceIp       = view.findViewById(R.id.tvMyDeviceIp)

        tvDiscoveredTitle  = view.findViewById(R.id.tvDiscoveredTitle)
        btnSelectAll       = view.findViewById(R.id.btnSelectAll)
        btnUnselectAll     = view.findViewById(R.id.btnUnselectAll)
        btnRefreshDevices  = view.findViewById(R.id.btnRefreshDevices)
        tvEmptyDevices     = view.findViewById(R.id.tvEmptyDevices)
        llDevicesList      = view.findViewById(R.id.llDevicesList)

        btnSendFiles       = view.findViewById(R.id.btnSendFiles)
        btnSendClipboard   = view.findViewById(R.id.btnSendClipboard)
        btnBroadcastRoom   = view.findViewById(R.id.btnBroadcastRoom)
        progressBarSync    = view.findViewById(R.id.progressBarSync)
        tvSyncProgress     = view.findViewById(R.id.tvSyncProgress)

        cardBroadcastRoom    = view.findViewById(R.id.cardBroadcastRoom)
        tvBroadcastHeader    = view.findViewById(R.id.tvBroadcastHeader)
        tvBroadcastFileName  = view.findViewById(R.id.tvBroadcastFileName)
        ivBroadcastQr        = view.findViewById(R.id.ivBroadcastQr)
        tvBroadcastUrl       = view.findViewById(R.id.tvBroadcastUrl)
        btnCopyBroadcastUrl  = view.findViewById(R.id.btnCopyBroadcastUrl)
        btnStopBroadcast     = view.findViewById(R.id.btnStopBroadcast)

        btnCreateGroup = view.findViewById(R.id.btnCreateGroup)
        llGroupsList   = view.findViewById(R.id.llGroupsList)

        tvP2pStatus       = view.findViewById(R.id.tvP2pStatus)
        btnP2pCreateOffer = view.findViewById(R.id.btnP2pCreateOffer)
        btnP2pScanQr      = view.findViewById(R.id.btnP2pScanQr)
        btnP2pSendFile    = view.findViewById(R.id.btnP2pSendFile)
        btnP2pSendText    = view.findViewById(R.id.btnP2pSendText)

        etServerUrl    = view.findViewById(R.id.etServerUrl)
        btnScanQr      = view.findViewById(R.id.btnScanQr)
        btnPingServer  = view.findViewById(R.id.btnPingServer)
        btnOpenBrowser = view.findViewById(R.id.btnOpenBrowser)
        pingStatusCard = view.findViewById(R.id.pingStatusCard)
        tvPingStatus   = view.findViewById(R.id.tvPingStatus)
        qrResultCard   = view.findViewById(R.id.qrResultCard)
        tvQrResult     = view.findViewById(R.id.tvQrResult)
        btnUseQrUrl    = view.findViewById(R.id.btnUseQrUrl)

        val ctx = requireContext()

        LocalTransferServer.start(
            context = ctx,
            onMessage = { sender, text ->
                activity?.runOnUiThread {
                    Toast.makeText(ctx, "📋 تم استلام نص من $sender:\n${text.take(60)}", Toast.LENGTH_SHORT).show()
                }
            },
            onFile = { file, sender ->
                activity?.runOnUiThread {
                    Toast.makeText(ctx, "📥 تم حفظ ملف من $sender:\n${file.name}", Toast.LENGTH_LONG).show()
                }
            }
        )

        P2pDirectManager.init(
            context = ctx,
            onState = { status, _ ->
                activity?.runOnUiThread { tvP2pStatus.text = status }
            },
            onText = { txt ->
                activity?.runOnUiThread {
                    Toast.makeText(ctx, "📋 نص P2P مباشر:\n${txt.take(60)}", Toast.LENGTH_LONG).show()
                }
            },
            onFile = { file ->
                activity?.runOnUiThread {
                    Toast.makeText(ctx, "📥 ملف P2P مباشر:\n${file.name}", Toast.LENGTH_LONG).show()
                }
            }
        )

        updateDeviceHeader()
        renderGroupsList()

        btnSelectAll.setOnClickListener {
            selectedDeviceIds.clear()
            selectedDeviceIds.addAll(lastDiscoveredDevices.map { it.id })
            renderDevicesList(lastDiscoveredDevices)
        }

        btnUnselectAll.setOnClickListener {
            selectedDeviceIds.clear()
            renderDevicesList(lastDiscoveredDevices)
        }

        btnRefreshDevices.setOnClickListener {
            updateDeviceHeader()
            renderDevicesList(LanDiscoveryManager.getDiscoveredDevices())
            Toast.makeText(ctx, "تم تحديث قائمة الأجهزة", Toast.LENGTH_SHORT).show()
        }

        btnSendFiles.setOnClickListener {
            val selected = getSelectedDevices()
            if (selected.isEmpty()) {
                Toast.makeText(ctx, "اختر جهازاً واحداً على الأقل", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pendingGroupTargets = null
            pickFilesLauncher.launch("*/*")
        }

        btnSendClipboard.setOnClickListener {
            val selected = getSelectedDevices()
            if (selected.isEmpty()) {
                Toast.makeText(ctx, "اختر جهازاً واحداً على الأقل", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            promptAndSendText(selected)
        }

        btnBroadcastRoom.setOnClickListener {
            pickBroadcastFileLauncher.launch("*/*")
        }

        btnCopyBroadcastUrl.setOnClickListener {
            val url = tvBroadcastUrl.text.toString()
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Share URL", url))
            Toast.makeText(ctx, "تم نسخ النص / الرابط", Toast.LENGTH_SHORT).show()
        }

        btnStopBroadcast.setOnClickListener {
            LocalTransferServer.setFileForBroadcast(null)
            cardBroadcastRoom.visibility = View.GONE
            Toast.makeText(ctx, "تم إغلاق بطاقة البث", Toast.LENGTH_SHORT).show()
        }

        btnCreateGroup.setOnClickListener {
            val selected = getSelectedDevices()
            if (selected.isEmpty()) {
                Toast.makeText(ctx, "حدد أجهزة من القائمة أولاً لإنشاء مجموعة", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val input = EditText(ctx).apply {
                hint = "اسم المجموعة (مثال: أجهزة المكتب)"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                setPadding(20, 20, 20, 20)
            }
            AlertDialog.Builder(ctx)
                .setTitle("👥 حفظ مجموعة بث جديدة")
                .setView(input)
                .setPositiveButton("حفظ") { _, _ ->
                    val name = input.text.toString().trim().ifEmpty { "مجموعة (${selected.size})" }
                    GroupsManager.addGroup(ctx, name, selected)
                    renderGroupsList()
                    Toast.makeText(ctx, "تم حفظ المجموعة: $name", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        // WebRTC P2P Actions
        btnP2pCreateOffer.setOnClickListener {
            tvP2pStatus.text = "⏳ جاري توليد عرض WebRTC QR..."
            P2pDirectManager.createOfferQrPayload(
                onPayloadReady = { payload ->
                    activity?.runOnUiThread {
                        tvP2pStatus.text = "📲 امسح الكود من الهاتف الثاني ثم امسح كود الرد"
                        showQrPayloadCard("⚡ رمز ربط WebRTC P2P (Offer)", "امسحه من الجهاز الآخر", payload)
                    }
                },
                onError = { err ->
                    activity?.runOnUiThread {
                        tvP2pStatus.text = "❌ $err"
                    }
                }
            )
        }

        btnP2pScanQr.setOnClickListener {
            p2pQrLauncher.launch(Intent(requireContext(), QrScanActivity::class.java))
        }

        btnP2pSendFile.setOnClickListener {
            if (!P2pDirectManager.isConnected()) {
                Toast.makeText(ctx, "قم بالربط عبر WebRTC QR أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickP2pFileLauncher.launch("*/*")
        }

        btnP2pSendText.setOnClickListener {
            if (!P2pDirectManager.isConnected()) {
                Toast.makeText(ctx, "قم بالربط عبر WebRTC QR أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
            val input = EditText(ctx).apply {
                setText(clipText)
                setTextColor(Color.WHITE)
                setPadding(16, 16, 16, 16)
            }
            AlertDialog.Builder(ctx)
                .setTitle("📋 إرسال نص عبر WebRTC P2P")
                .setView(input)
                .setPositiveButton("إرسال") { _, _ ->
                    val txt = input.text.toString().trim()
                    if (txt.isNotEmpty()) {
                        val ok = P2pDirectManager.sendText(txt)
                        Toast.makeText(ctx, if (ok) "✅ تم الإرسال عبر P2P" else "❌ فشل الإرسال", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        // Legacy Actions
        btnScanQr.setOnClickListener { qrLauncher.launch(Intent(requireContext(), QrScanActivity::class.java)) }
        btnPingServer.setOnClickListener { pingServer() }
        btnOpenBrowser.setOnClickListener { openInBrowser() }
        btnUseQrUrl.setOnClickListener {
            etServerUrl.setText(tvQrResult.text)
            qrResultCard.visibility = View.GONE
        }
    }

    override fun onStart() {
        super.onStart()
        val ctx = context ?: return
        updateDeviceHeader()
        LanDiscoveryManager.start(ctx) { devices ->
            activity?.runOnUiThread {
                lastDiscoveredDevices = devices
                renderDevicesList(devices)
            }
        }
    }

    private fun updateDeviceHeader() {
        val ctx = context ?: return
        val name = IdentityManager.getDeviceName(ctx)
        val ip = LanDiscoveryManager.getLocalIpAddress()
        tvMyDeviceInfo.text = "جهازي: $name"
        tvMyDeviceIp.text = "IP: http://$ip:${LocalTransferServer.SERVER_PORT}"
        tvServerStatus.text = "● الخادم نشط"
    }

    private fun getSelectedDevices(): List<DiscoveredDevice> {
        return lastDiscoveredDevices.filter { selectedDeviceIds.contains(it.id) }
    }

    private fun renderDevicesList(devices: List<DiscoveredDevice>) {
        lastDiscoveredDevices = devices
        tvDiscoveredTitle.text = "📡 الأجهزة المتصلة (${devices.size})"

        if (devices.isEmpty()) {
            tvEmptyDevices.visibility = View.VISIBLE
            llDevicesList.removeAllViews()
            return
        }

        tvEmptyDevices.visibility = View.GONE
        llDevicesList.removeAllViews()

        val ctx = context ?: return
        for (device in devices) {
            val itemLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 10, 8, 10)
                setBackgroundColor(Color.parseColor("#18202C"))
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, 0, 0, 8)
                layoutParams = lp
            }

            val cb = CheckBox(ctx).apply {
                isChecked = selectedDeviceIds.contains(device.id)
                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) selectedDeviceIds.add(device.id) else selectedDeviceIds.remove(device.id)
                }
            }
            itemLayout.addView(cb)

            val infoLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(8, 0, 8, 0)
                layoutParams = lp
            }

            val icon = if (device.type.uppercase() == "PC") "💻" else "📱"
            val tvName = TextView(ctx).apply {
                text = "$icon ${device.name}"
                setTextColor(Color.WHITE)
                textSize = 14f
            }
            infoLayout.addView(tvName)

            val tvIp = TextView(ctx).apply {
                text = "${device.ip}:${device.port} • متصل الآن"
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 11f
            }
            infoLayout.addView(tvIp)

            itemLayout.addView(infoLayout)
            itemLayout.setOnClickListener { cb.isChecked = !cb.isChecked }
            llDevicesList.addView(itemLayout)
        }
    }

    private fun renderGroupsList() {
        val ctx = context ?: return
        val groups = GroupsManager.loadGroups(ctx)
        llGroupsList.removeAllViews()

        if (groups.isEmpty()) {
            val empty = TextView(ctx).apply {
                text = "لا توجد مجموعات محفوظة. حدد عدة أجهزة واضغط + حفظ."
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 12f
            }
            llGroupsList.addView(empty)
            return
        }

        for (group in groups) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#18202C"))
                setPadding(12, 10, 12, 10)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, 0, 0, 8)
                layoutParams = lp
            }

            val tvTitle = TextView(ctx).apply {
                text = "👥 ${group.name} (${group.memberIds.size} أجهزة)"
                setTextColor(Color.WHITE)
                textSize = 13f
            }
            card.addView(tvTitle)

            val tvMembers = TextView(ctx).apply {
                text = group.memberNames.joinToString(" • ")
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 11f
                setPadding(0, 2, 0, 6)
            }
            card.addView(tvMembers)

            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }

            val btnFiles = Button(ctx).apply {
                text = "📁 بث ملفات"
                textSize = 11sp
                setBackgroundColor(Color.parseColor("#00E676"))
                setTextColor(Color.parseColor("#06140D"))
                layoutParams = LinearLayout.LayoutParams(0, 36.dpToPx(ctx), 1f).apply { marginEnd = 6 }
                setOnClickListener {
                    val online = lastDiscoveredDevices.filter { group.memberIds.contains(it.id) }
                    if (online.isEmpty()) {
                        Toast.makeText(ctx, "لا يوجد أجهزة متصلة حالياً من هذه المجموعة", Toast.LENGTH_SHORT).show()
                    } else {
                        pendingGroupTargets = online
                        pickFilesLauncher.launch("*/*")
                    }
                }
            }

            val btnText = Button(ctx).apply {
                text = "📋 بث نص"
                textSize = 11sp
                setBackgroundColor(Color.parseColor("#00B0FF"))
                setTextColor(Color.parseColor("#06140D"))
                layoutParams = LinearLayout.LayoutParams(0, 36.dpToPx(ctx), 1f).apply { marginEnd = 6 }
                setOnClickListener {
                    val online = lastDiscoveredDevices.filter { group.memberIds.contains(it.id) }
                    if (online.isEmpty()) {
                        Toast.makeText(ctx, "لا يوجد أجهزة متصلة حالياً من هذه المجموعة", Toast.LENGTH_SHORT).show()
                    } else {
                        promptAndSendText(online)
                    }
                }
            }

            val btnDel = Button(ctx).apply {
                text = "✕"
                textSize = 11sp
                setBackgroundColor(Color.parseColor("#7F1D1D"))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(42.dpToPx(ctx), 36.dpToPx(ctx))
                setOnClickListener {
                    GroupsManager.deleteGroup(ctx, group.id)
                    renderGroupsList()
                }
            }

            row.addView(btnFiles)
            row.addView(btnText)
            row.addView(btnDel)
            card.addView(row)
            llGroupsList.addView(card)
        }
    }

    private fun Int.dpToPx(ctx: Context): Int = (this * ctx.resources.displayMetrics.density).toInt()

    private fun sendSelectedFiles(uris: List<Uri>, targets: List<DiscoveredDevice>) {
        val ctx = context ?: return
        if (targets.isEmpty()) return

        progressBarSync.visibility = View.VISIBLE
        tvSyncProgress.visibility = View.VISIBLE
        tvSyncProgress.text = "جاري تحضير ${uris.size} ملف للإرسال إلى ${targets.size} جهاز..."

        LocalTransferServer.sendFilesToDevices(
            context = ctx,
            devices = targets,
            fileUris = uris,
            onProgress = { fileIndex, totalFiles, devName, status ->
                activity?.runOnUiThread {
                    tvSyncProgress.text = "[$fileIndex / $totalFiles] -> $devName: $status"
                }
            },
            onComplete = { success, fail ->
                activity?.runOnUiThread {
                    progressBarSync.visibility = View.GONE
                    tvSyncProgress.text = "اكتمل الإرسال: $success ناجح، $fail فشل."
                    Toast.makeText(ctx, "اكتمل إرسال الملفات بنجاح!", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun promptAndSendText(targets: List<DiscoveredDevice>) {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""

        val input = EditText(ctx).apply {
            setText(clipText)
            setSelection(text.length)
            hint = "اكتب النص أو الرابط هنا..."
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#18202C"))
            setPadding(16, 16, 16, 16)
        }

        AlertDialog.Builder(ctx)
            .setTitle("📋 إرسال نص / رابط للجميع")
            .setMessage("سيتم بث النص فوراً إلى ${targets.size} جهاز محدد:")
            .setView(input)
            .setPositiveButton("إرسال") { _, _ ->
                val textToSend = input.text.toString().trim()
                if (textToSend.isEmpty()) return@setPositiveButton

                progressBarSync.visibility = View.VISIBLE
                tvSyncProgress.visibility = View.VISIBLE
                tvSyncProgress.text = "جاري إرسال النص إلى ${targets.size} جهاز..."

                LocalTransferServer.sendTextToDevices(targets, textToSend) { sent, total ->
                    activity?.runOnUiThread {
                        progressBarSync.visibility = View.GONE
                        tvSyncProgress.text = "تم بث النص إلى $sent من $total جهاز بنجاح."
                        Toast.makeText(ctx, "تم إرسال النص لـ $sent جهاز", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun setupBroadcastRoom(uri: Uri) {
        val ctx = context ?: return
        try {
            val cr = ctx.contentResolver
            val fileName = getFileName(cr, uri) ?: "broadcast_${System.currentTimeMillis()}"
            val tempFile = File(ctx.cacheDir, fileName)

            cr.openInputStream(uri)?.use { fis ->
                FileOutputStream(tempFile).use { fos ->
                    val buf = ByteArray(65536)
                    var n: Int
                    while (fis.read(buf).also { n = it } != -1) {
                        fos.write(buf, 0, n)
                    }
                }
            }

            LocalTransferServer.setFileForBroadcast(tempFile)
            val shareUrl = LocalTransferServer.getShareUrl()
            showQrPayloadCard(
                header = "📡 غرفة البث النشطة (التحميل المتعدد المباشر)",
                subtitle = "الملف المشترك: $fileName (${formatSize(tempFile.length())})",
                qrContent = shareUrl
            )
            Toast.makeText(ctx, "تم تفعيل غرفة البث!", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "فشل تجهيز ملف البث: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showQrPayloadCard(header: String, subtitle: String, qrContent: String) {
        tvBroadcastHeader.text = header
        tvBroadcastFileName.text = subtitle
        tvBroadcastUrl.text = qrContent
        val qrBitmap = QrCodeGenerator.generateQrBitmap(qrContent, 440)
        if (qrBitmap != null) {
            ivBroadcastQr.setImageBitmap(qrBitmap)
        }
        cardBroadcastRoom.visibility = View.VISIBLE
    }

    private fun getFileName(cr: android.content.ContentResolver, uri: Uri): String? {
        var name: String? = null
        try {
            cr.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = it.getString(idx)
                }
            }
        } catch (_: Exception) {}
        return name ?: uri.lastPathSegment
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

    private fun pingServer() {
        val rawUrl = etServerUrl.text.toString().trim()
        if (rawUrl.isEmpty()) {
            Toast.makeText(requireContext(), "أدخل عنوان الخادم", Toast.LENGTH_SHORT).show()
            return
        }
        pingStatusCard.visibility = View.VISIBLE
        tvPingStatus.text = "⏳ جاري الفحص..."

        Thread {
            val result = try {
                val conn = URL(rawUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout    = 4000
                conn.requestMethod  = "GET"
                val code = conn.responseCode
                conn.disconnect()
                "✅ الخادم متاح — استجابة: $code"
            } catch (e: Exception) {
                "❌ لا يمكن الوصول إلى الخادم\n${e.message}"
            }
            activity?.runOnUiThread { tvPingStatus.text = result }
        }.start()
    }

    private fun openInBrowser() {
        val rawUrl = etServerUrl.text.toString().trim()
        if (rawUrl.isEmpty()) {
            Toast.makeText(requireContext(), "أدخل عنوان الخادم", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl)))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "تعذر فتح الرابط", Toast.LENGTH_SHORT).show()
        }
    }
}
