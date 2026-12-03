package com.mfhoom.app

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryFragment : Fragment() {

    private lateinit var btnClearHistory: Button
    private lateinit var tvNoHistoryMsg: TextView
    private lateinit var llHistoryList: LinearLayout

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_history, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        btnClearHistory = view.findViewById(R.id.btnClearHistory)
        tvNoHistoryMsg  = view.findViewById(R.id.tvNoHistoryMsg)
        llHistoryList   = view.findViewById(R.id.llHistoryList)

        btnClearHistory.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            AlertDialog.Builder(ctx)
                .setTitle(getString(R.string.clear_history))
                .setMessage(getString(R.string.confirm_clear_history))
                .setPositiveButton("نعم، مسح") { _, _ ->
                    HistoryManager.clearHistory(ctx)
                    refreshHistoryList()
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }

        refreshHistoryList()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) refreshHistoryList()
    }

    override fun onResume() {
        super.onResume()
        refreshHistoryList()
    }

    private fun refreshHistoryList() {
        val ctx = context ?: return
        llHistoryList.removeAllViews()
        val items = HistoryManager.loadHistory(ctx)

        if (items.isEmpty()) {
            tvNoHistoryMsg.visibility = View.VISIBLE
            return
        }
        tvNoHistoryMsg.visibility = View.GONE

        val dateFormat = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault())
        for (item in items) {
            val card = buildHistoryCard(ctx, item, dateFormat)
            llHistoryList.addView(card)
        }
    }

    private fun buildHistoryCard(ctx: Context, item: HistoryItem, dateFormat: SimpleDateFormat): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#121821"))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, 12)
            layoutParams = lp
            setPadding(12, 12, 12, 12)
            gravity = Gravity.CENTER_VERTICAL
        }

        val thumbSize = (64 * resources.displayMetrics.density).toInt()
        val ivThumb = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                marginEnd = (12 * resources.displayMetrics.density).toInt()
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#18202C"))
            setImageResource(if (item.isVideo) android.R.drawable.ic_media_play else android.R.drawable.ic_menu_gallery)
        }
        card.addView(ivThumb)

        if (item.filePath.isNotBlank()) {
            loadThumbnailAsync(item, ivThumb)
        }

        val details = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        // Title + Status Badge
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tvTitle = TextView(ctx).apply {
            text = (if (item.isVideo) "🎬 " else "🖼️ ") + item.title
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(tvTitle)

        val isSuccess = item.status.equals("Success", ignoreCase = true)
        val tvBadge = TextView(ctx).apply {
            text = if (isSuccess) "✓ ناجح" else "✕ فشل"
            textSize = 10f
            setPadding(8, 3, 8, 3)
            setTextColor(if (isSuccess) Color.parseColor("#06140D") else Color.WHITE)
            setBackgroundColor(if (isSuccess) Color.parseColor("#00E676") else Color.parseColor("#EF4444"))
        }
        headerRow.addView(tvBadge)
        details.addView(headerRow)

        val sizeText = formatFileSize(item.fileSize)
        val dateText = dateFormat.format(Date(item.timestamp))
        val tvMeta = TextView(ctx).apply {
            text = "${item.source} • $dateText • $sizeText"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 11f
            setPadding(0, 4, 0, 6)
        }
        details.addView(tvMeta)

        // Action Buttons Row: Play / Share / Delete
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        if (item.filePath.isNotBlank() && File(item.filePath).exists()) {
            val btnPlay = Button(ctx).apply {
                text = if (item.isVideo) "▶ تشغيل" else "👁 فتح"
                textSize = 11sp
                setTextColor(Color.parseColor("#06140D"))
                setBackgroundColor(Color.parseColor("#00E676"))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 34.dpToPx(ctx)).apply {
                    marginEnd = 6
                }
                setPadding(10, 0, 10, 0)
                setOnClickListener { openMediaItem(item) }
            }
            actions.addView(btnPlay)

            val btnShare = Button(ctx).apply {
                text = "📤 مشاركة"
                textSize = 11sp
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#18202C"))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 34.dpToPx(ctx)).apply {
                    marginEnd = 6
                }
                setPadding(10, 0, 10, 0)
                setOnClickListener { shareMediaFile(item) }
            }
            actions.addView(btnShare)
        }

        val btnDelete = Button(ctx).apply {
            text = "🗑 حذف"
            textSize = 11sp
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#7F1D1D"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 34.dpToPx(ctx))
            setPadding(10, 0, 10, 0)
            setOnClickListener {
                HistoryManager.deleteHistoryItem(ctx, item.id)
                refreshHistoryList()
            }
        }
        actions.addView(btnDelete)

        details.addView(actions)
        card.addView(details)

        card.setOnClickListener {
            if (item.filePath.isNotBlank()) openMediaItem(item)
        }
        return card
    }

    private fun Int.dpToPx(ctx: Context): Int = (this * ctx.resources.displayMetrics.density).toInt()

    private fun loadThumbnailAsync(item: HistoryItem, ivThumb: ImageView) {
        Thread {
            try {
                val file = File(item.filePath)
                if (!file.exists()) return@Thread
                val bitmap: Bitmap? = if (item.isVideo) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } catch (_: Exception) {
                        null
                    } finally {
                        try { retriever.release() } catch (_: Exception) {}
                    }
                } else {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                }
                if (bitmap != null) {
                    activity?.runOnUiThread { ivThumb.setImageBitmap(bitmap) }
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun openMediaItem(item: HistoryItem) {
        val ctx = context ?: return
        val file = File(item.filePath)
        if (!file.exists()) {
            Toast.makeText(ctx, "الملف غير موجود في الذاكرة", Toast.LENGTH_SHORT).show()
            return
        }
        if (item.isVideo) {
            val intent = Intent(ctx, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_FILE_PATH, file.absolutePath)
                putExtra(PlayerActivity.EXTRA_TITLE, item.title)
            }
            startActivity(intent)
        } else {
            try {
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "image/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "عرض الصورة بواسطة"))
            } catch (e: Exception) {
                Toast.makeText(ctx, "تعذر فتح الصورة: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareMediaFile(item: HistoryItem) {
        val ctx = context ?: return
        val file = File(item.filePath)
        if (!file.exists()) {
            Toast.makeText(ctx, "الملف غير موجود للمشاركة", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = if (item.isVideo) "video/*" else "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "مشاركة الملف عبر"))
        } catch (e: Exception) {
            Toast.makeText(ctx, "تعذر مشاركة الملف: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "—"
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
}
