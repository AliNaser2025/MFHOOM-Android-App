package com.mfhoom.app

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment

class SettingsVaultFragment : Fragment() {

    private lateinit var btnOpenAccountsVault: Button
    private lateinit var btnOpenDownloadHistory: Button
    private lateinit var btnVaultSwitchLanguage: Button
    private lateinit var etCustomBrokerUrl: EditText
    private lateinit var btnSaveBrokerUrl: Button
    private lateinit var btnSettingsAudioSelfTest: Button

    private lateinit var tvVaultPathStatus: TextView
    private lateinit var btnGrantVaultPermission: Button
    private lateinit var btnRestoreVaultNow: Button
    private lateinit var tvStorageSummary: TextView
    private lateinit var pbStorageUsage: ProgressBar
    private lateinit var tvCategoryBreakdown: TextView
    private lateinit var btnCleanTempCache: Button
    private lateinit var btnCleanAllCategory: Button
    private lateinit var tvEmptyChatStorage: TextView
    private lateinit var llChatStorageList: LinearLayout

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_settings_vault, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        btnOpenAccountsVault   = view.findViewById(R.id.btnOpenAccountsVault)
        btnOpenDownloadHistory = view.findViewById(R.id.btnOpenDownloadHistory)
        btnVaultSwitchLanguage = view.findViewById(R.id.btnVaultSwitchLanguage)
        etCustomBrokerUrl        = view.findViewById(R.id.etCustomBrokerUrl)
        btnSaveBrokerUrl         = view.findViewById(R.id.btnSaveBrokerUrl)
        btnSettingsAudioSelfTest = view.findViewById(R.id.btnSettingsAudioSelfTest)

        tvVaultPathStatus       = view.findViewById(R.id.tvVaultPathStatus)
        btnGrantVaultPermission = view.findViewById(R.id.btnGrantVaultPermission)
        btnRestoreVaultNow      = view.findViewById(R.id.btnRestoreVaultNow)
        tvStorageSummary        = view.findViewById(R.id.tvStorageSummary)
        pbStorageUsage          = view.findViewById(R.id.pbStorageUsage)
        tvCategoryBreakdown     = view.findViewById(R.id.tvCategoryBreakdown)
        btnCleanTempCache       = view.findViewById(R.id.btnCleanTempCache)
        btnCleanAllCategory     = view.findViewById(R.id.btnCleanAllCategory)
        tvEmptyChatStorage    = view.findViewById(R.id.tvEmptyChatStorage)
        llChatStorageList       = view.findViewById(R.id.llChatStorageList)

        val ctx = requireContext()
        etCustomBrokerUrl.setText(InternetSignalingClient.getBrokerUrl(ctx))

        btnOpenAccountsVault.setOnClickListener {
            (activity as? MainActivity)?.openAccountsSubTab()
        }

        btnOpenDownloadHistory.setOnClickListener {
            (activity as? MainActivity)?.openHistorySubTab()
        }

        btnVaultSwitchLanguage.setOnClickListener {
            (activity as? MainActivity)?.toggleLanguagePublic()
        }

        btnSaveBrokerUrl.setOnClickListener {
            val url = etCustomBrokerUrl.text.toString().trim()
            if (url.startsWith("ws://") || url.startsWith("wss://")) {
                InternetSignalingClient.setBrokerUrl(ctx, url)
                Toast.makeText(ctx, "✅ تم تحديث خادم الربط وإعادة الاتصال", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "يجب أن يبدأ الرابط بـ wss:// أو ws://", Toast.LENGTH_SHORT).show()
            }
        }

        btnSettingsAudioSelfTest.setOnClickListener {
            VoiceCallManager.runAudioSelfTest(ctx) { status ->
                activity?.runOnUiThread {
                    btnSettingsAudioSelfTest.text = status
                }
            }
        }

        btnGrantVaultPermission.setOnClickListener {
            try {
                startActivity(PersistentVaultManager.buildAllFilesPermissionIntent(ctx))
            } catch (e: Exception) {
                Toast.makeText(ctx, "تعذر فتح الإعدادات: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        btnRestoreVaultNow.setOnClickListener {
            val report = PersistentVaultManager.restoreVaultIfPresent(ctx)
            if (report.foundExistingVault) {
                AlertDialog.Builder(ctx)
                    .setTitle("♻️ تم العثور على خزنة سابقة!")
                    .setMessage(
                        "تمت الاستعادة بنجاح:\n" +
                        "• الحسابات: ${report.accountsCount}\n" +
                        "• الغرف والمحادثات: ${report.roomsCount}\n" +
                        "• الرسائل: ${report.messagesCount}\n" +
                        "• ملفات الوسائط: ${report.mediaFilesCount}"
                    )
                    .setPositiveButton("ممتاز", null)
                    .show()
                refreshStorageUi()
            } else {
                Toast.makeText(ctx, "لم يتم العثور على بيانات خزنة سابقة بعد", Toast.LENGTH_SHORT).show()
            }
        }

        btnCleanTempCache.setOnClickListener {
            val freed = StorageCleanerManager.cleanTempCache(ctx)
            Toast.makeText(ctx, "تم تحرير ${StorageCleanerManager.formatSize(freed)}", Toast.LENGTH_SHORT).show()
            refreshStorageUi()
        }

        btnCleanAllCategory.setOnClickListener {
            val options = arrayOf(
                "🎬 حذف كل الفيديوهات من كل الغرف",
                "🖼️ حذف كل الصور من كل الغرف",
                "🎵 حذف كل الملفات الصوتية من كل الغرف"
            )
            AlertDialog.Builder(ctx)
                .setTitle("🗑 حذف نوع محدد (مع البقاء في الغرف)")
                .setItems(options) { _, which ->
                    val cat = when (which) {
                        0 -> StorageCleanerManager.MediaCategory.VIDEOS
                        1 -> StorageCleanerManager.MediaCategory.IMAGES
                        else -> StorageCleanerManager.MediaCategory.AUDIO
                    }
                    val freed = StorageCleanerManager.deleteCategoryAcrossAllChats(ctx, cat)
                    Toast.makeText(ctx, "تم تحرير ${StorageCleanerManager.formatSize(freed)} مع بقاء الغرف", Toast.LENGTH_LONG).show()
                    refreshStorageUi()
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }

        refreshStorageUi()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) refreshStorageUi()
    }

    override fun onResume() {
        super.onResume()
        refreshStorageUi()
    }

    private fun refreshStorageUi() {
        val ctx = context ?: return
        val hasAccess = PersistentVaultManager.hasAllFilesAccess()
        val vaultPath = PersistentVaultManager.getVaultRoot(ctx).absolutePath
        tvVaultPathStatus.text = if (hasAccess) {
            "✅ الحفظ الدائم مفعّل: $vaultPath"
        } else {
            "⚠️ فعّل إذن الوصول للملفات لحفظ بياناتك عند حذف التطبيق:\n$vaultPath"
        }
        btnGrantVaultPermission.visibility = if (hasAccess) View.GONE else View.VISIBLE

        val ov = StorageCleanerManager.getStorageOverview(ctx)
        tvStorageSummary.text =
            "استهلاك الخزنة: ${StorageCleanerManager.formatSize(ov.totalVaultBytes)}  •  المتاح: ${StorageCleanerManager.formatSize(ov.freeDeviceBytes)}"

        val usedPercent = if (ov.totalDeviceBytes > 0) {
            (((ov.totalVaultBytes + ov.downloadedMediaBytes).toDouble() / ov.totalDeviceBytes.toDouble()) * 100.0).toInt().coerceIn(2, 100)
        } else 5
        pbStorageUsage.progress = usedPercent

        tvCategoryBreakdown.text =
            "🎬 فيديو: ${StorageCleanerManager.formatSize(ov.videosBytes)}   •   " +
            "🖼️ صور: ${StorageCleanerManager.formatSize(ov.imagesBytes)}   •   " +
            "🎵 صوت: ${StorageCleanerManager.formatSize(ov.audioBytes)}\n" +
            "📥 تنزيلات: ${StorageCleanerManager.formatSize(ov.downloadedMediaBytes)}   •   " +
            "🧹 كاش: ${StorageCleanerManager.formatSize(ov.tempCacheBytes)}"

        val chats = StorageCleanerManager.getPerChatBreakdown(ctx)
        llChatStorageList.removeAllViews()
        if (chats.isEmpty()) {
            tvEmptyChatStorage.visibility = View.VISIBLE
            return
        }
        tvEmptyChatStorage.visibility = View.GONE

        for (chat in chats) {
            llChatStorageList.addView(buildChatStorageCard(ctx, chat))
        }
    }

    private fun buildChatStorageCard(ctx: android.content.Context, chat: ChatStorageBreakdown): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_rounded)
            setPadding(14.dp(ctx), 12.dp(ctx), 14.dp(ctx), 12.dp(ctx))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dp(ctx) }
        }

        card.addView(TextView(ctx).apply {
            text = (if (chat.isGroup) "🏠 " else "💬 ") + "${chat.roomName}  (${StorageCleanerManager.formatSize(chat.totalBytes)})"
            setTextColor(Color.WHITE)
            textSize = 14f
        })

        card.addView(TextView(ctx).apply {
            text = "الرسائل: ${chat.messagesCount}  |  فيديو: ${StorageCleanerManager.formatSize(chat.videosBytes)}  |  صور: ${StorageCleanerManager.formatSize(chat.imagesBytes)}  |  صوت: ${StorageCleanerManager.formatSize(chat.audioBytes)}"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 11f
            setPadding(0, 4.dp(ctx), 0, 8.dp(ctx))
        })

        card.addView(Button(ctx).apply {
            text = "🧹 حذف داتا الغرفة (مع البقاء في الجروب)"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#19222E"))
            setTextColor(Color.parseColor("#25D366"))
            setOnClickListener { showSelectiveDeleteDialog(ctx, chat) }
        })

        return card
    }

    private fun showSelectiveDeleteDialog(ctx: android.content.Context, chat: ChatStorageBreakdown) {
        val options = arrayOf(
            "🎬 حذف الفيديوهات فقط (${StorageCleanerManager.formatSize(chat.videosBytes)})",
            "🖼️ حذف الصور فقط (${StorageCleanerManager.formatSize(chat.imagesBytes)})",
            "🎵 حذف الصوتيات فقط (${StorageCleanerManager.formatSize(chat.audioBytes)})",
            "🔥 مسح كل الوسائط والرسائل (مع البقاء في الجروب)"
        )
        AlertDialog.Builder(ctx)
            .setTitle("إدارة مساحة: ${chat.roomName}")
            .setItems(options) { _, which ->
                val freed = when (which) {
                    0 -> StorageCleanerManager.deleteChatCategory(ctx, chat.roomId, StorageCleanerManager.MediaCategory.VIDEOS)
                    1 -> StorageCleanerManager.deleteChatCategory(ctx, chat.roomId, StorageCleanerManager.MediaCategory.IMAGES)
                    2 -> StorageCleanerManager.deleteChatCategory(ctx, chat.roomId, StorageCleanerManager.MediaCategory.AUDIO)
                    else -> StorageCleanerManager.clearChatDataKeepGroup(ctx, chat.roomId)
                }
                Toast.makeText(
                    ctx,
                    "✅ تم تحرير ${StorageCleanerManager.formatSize(freed)} — ما زلت عضواً في «${chat.roomName}»",
                    Toast.LENGTH_LONG
                ).show()
                refreshStorageUi()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun Int.dp(ctx: android.content.Context): Int = (this * ctx.resources.displayMetrics.density).toInt()
}
