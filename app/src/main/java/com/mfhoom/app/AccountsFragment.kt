package com.mfhoom.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import java.io.File
import java.io.FileOutputStream

class AccountsFragment : Fragment() {

    private lateinit var btnAddAccount: Button
    private lateinit var btnSafBackup: Button
    private lateinit var btnExportAccounts: Button
    private lateinit var btnImportAccounts: Button
    private lateinit var tvNoAccountsMsg: TextView
    private lateinit var llAccountsList: LinearLayout

    private lateinit var accountsManager: AccountsManager
    private var accounts = mutableListOf<Account>()

    private val importLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { importFromUri(it) }
    }

    private val safBackupLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        uri?.let { saveBackupToUri(it) }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_accounts, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        btnAddAccount     = view.findViewById(R.id.btnAddAccount)
        btnSafBackup      = view.findViewById(R.id.btnSafBackup)
        btnExportAccounts = view.findViewById(R.id.btnExportAccounts)
        btnImportAccounts = view.findViewById(R.id.btnImportAccounts)
        tvNoAccountsMsg   = view.findViewById(R.id.tvNoAccountsMsg)
        llAccountsList    = view.findViewById(R.id.llAccountsList)

        // Disable buttons until AccountsManager is ready
        btnAddAccount.isEnabled     = false
        btnSafBackup.isEnabled      = false
        btnExportAccounts.isEnabled = false
        tvNoAccountsMsg.text        = "⏳ جاري التهيئة..."

        // Init EncryptedSharedPreferences on background thread (can be slow)
        Thread {
            try {
                val ctx = context ?: return@Thread
                val mgr = AccountsManager(ctx.applicationContext)
                val loaded = mgr.loadAccounts()
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    accountsManager          = mgr
                    accounts                 = loaded
                    btnAddAccount.isEnabled     = true
                    btnSafBackup.isEnabled      = true
                    btnExportAccounts.isEnabled = true
                    refreshAccountsList()
                }
            } catch (e: Throwable) {
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    tvNoAccountsMsg.text = "❌ خطأ في التهيئة: ${e.message}"
                    tvNoAccountsMsg.visibility = android.view.View.VISIBLE
                }
            }
        }.start()

        btnAddAccount.setOnClickListener     { if (::accountsManager.isInitialized) showAddEditDialog(null) }
        btnSafBackup.setOnClickListener      { if (::accountsManager.isInitialized) safBackupLauncher.launch("mfhoom_vault_backup.json") }
        btnExportAccounts.setOnClickListener { if (::accountsManager.isInitialized) exportAccounts() }
        btnImportAccounts.setOnClickListener { importLauncher.launch("application/json") }
    }

    private fun refreshAccountsList() {
        llAccountsList.removeAllViews()
        accounts = accountsManager.loadAccounts()
        tvNoAccountsMsg.visibility = if (accounts.isEmpty()) View.VISIBLE else View.GONE

        for (acc in accounts) {
            val card = buildAccountCard(acc)
            llAccountsList.addView(card)
        }
    }

    private fun buildAccountCard(acc: Account): View {
        val ctx = requireContext()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1F2937"))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, 12)
            layoutParams = lp
            setPadding(16, 16, 16, 16)
        }

        // Platform title
        card.addView(TextView(ctx).apply {
            text = "🔑 ${acc.platform}"
            setTextColor(Color.parseColor("#818CF8"))
            textSize = 15f
            setPadding(0, 0, 0, 8)
        })

        // Username row
        card.addView(buildFieldRow(ctx, "👤 ${acc.username}", "نسخ المستخدم") {
            copyToClipboard(acc.username, "اسم المستخدم")
        })

        // Password row
        card.addView(buildPasswordRow(ctx, acc.password))

        // Notes
        if (acc.notes.isNotBlank()) {
            card.addView(TextView(ctx).apply {
                text = "📝 ${acc.notes}"
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 12f
                setPadding(0, 8, 0, 0)
            })
        }

        // Edit/Delete/Login row
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 10
            layoutParams = lp
        }
        val btnLogin = Button(ctx).apply {
            text = getString(R.string.btn_open_login)
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0D9488"))
            setOnClickListener {
                val intent = Intent(ctx, LoginWebViewActivity::class.java).apply {
                    putExtra(LoginWebViewActivity.EXTRA_PLATFORM, acc.platform)
                    putExtra(LoginWebViewActivity.EXTRA_USERNAME, acc.username)
                    putExtra(LoginWebViewActivity.EXTRA_PASSWORD, acc.password)
                }
                startActivity(intent)
            }
        }
        val btnEdit = Button(ctx).apply {
            text = getString(R.string.edit)
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#374151"))
            val lp2 = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp2.marginStart = 8
            layoutParams = lp2
        }
        val btnDelete = Button(ctx).apply {
            text = getString(R.string.delete)
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#7F1D1D"))
            val lp2 = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp2.marginStart = 8
            layoutParams = lp2
        }
        btnEdit.setOnClickListener   { showAddEditDialog(acc) }
        btnDelete.setOnClickListener {
            AlertDialog.Builder(ctx)
                .setTitle("حذف الحساب")
                .setMessage("هل تريد حذف حساب ${acc.platform}؟")
                .setPositiveButton("حذف") { _, _ ->
                    accounts.removeAll { it.id == acc.id }
                    accountsManager.saveAccounts(accounts)
                    refreshAccountsList()
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }
        actionRow.addView(btnLogin)
        actionRow.addView(btnEdit)
        actionRow.addView(btnDelete)
        card.addView(actionRow)

        return card
    }

    private fun buildFieldRow(ctx: Context, label: String, copyLabel: String, onCopy: () -> Unit): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 4
            layoutParams = lp

            addView(TextView(ctx).apply {
                text = label
                setTextColor(Color.parseColor("#D1D5DB"))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(Button(ctx).apply {
                text = getString(R.string.copy)
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#374151"))
                setOnClickListener { onCopy() }
            })
        }
    }

    private fun buildPasswordRow(ctx: Context, password: String): LinearLayout {
        var visible = false
        val tvPass = TextView(ctx).apply {
            text = "🔒 ••••••••"
            setTextColor(Color.parseColor("#D1D5DB"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 4
            layoutParams = lp
            addView(tvPass)
            addView(Button(ctx).apply {
                text = "👁"
                textSize = 14f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    visible = !visible
                    tvPass.text = if (visible) "🔑 $password" else "🔒 ••••••••"
                }
            })
            addView(Button(ctx).apply {
                text = getString(R.string.copy)
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#374151"))
                setOnClickListener { copyToClipboard(password, "كلمة المرور") }
            })
        }
        return row
    }

    private fun showAddEditDialog(existing: Account?) {
        val ctx = requireContext()
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 16)
        }

        fun editText(hint: String, initial: String = "", isPassword: Boolean = false) = EditText(ctx).apply {
            this.hint = hint
            setText(initial)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7280"))
            setBackgroundColor(Color.parseColor("#1F2937"))
            setPadding(12, 12, 12, 12)
            if (isPassword) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = 12
            layoutParams = lp
        }

        val etPlatform = editText(getString(R.string.platform_hint), existing?.platform ?: "")
        val etUsername = editText(getString(R.string.username_hint), existing?.username ?: "")
        val etPassword = editText(getString(R.string.password_hint), existing?.password ?: "", true)
        val etNotes    = editText(getString(R.string.notes_hint),    existing?.notes    ?: "")

        layout.addView(etPlatform)
        layout.addView(etUsername)
        layout.addView(etPassword)
        layout.addView(etNotes)

        AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "إضافة حساب" else "تعديل حساب")
            .setView(layout)
            .setPositiveButton(getString(R.string.save)) { _, _ ->
                val platform = etPlatform.text.toString().trim()
                val username = etUsername.text.toString().trim()
                val password = etPassword.text.toString()
                val notes    = etNotes.text.toString().trim()
                if (platform.isEmpty() || username.isEmpty()) {
                    Toast.makeText(ctx, "المنصة والمستخدم مطلوبان", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (existing != null) {
                    val idx = accounts.indexOfFirst { it.id == existing.id }
                    if (idx >= 0) accounts[idx] = existing.copy(platform = platform, username = username, password = password, notes = notes)
                } else {
                    accounts.add(Account(platform = platform, username = username, password = password, notes = notes))
                }
                accountsManager.saveAccounts(accounts)
                refreshAccountsList()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun saveBackupToUri(uri: Uri) {
        try {
            val json = accountsManager.exportToJson()
            requireContext().contentResolver.openOutputStream(uri)?.use { os ->
                os.write(json.toByteArray(Charsets.UTF_8))
                os.flush()
            }
            Toast.makeText(requireContext(), "☁️ تم حفظ النسخة الاحتياطية بنجاح!", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "فشل النسخ الاحتياطي: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportAccounts() {
        try {
            val json = accountsManager.exportToJson()
            val dir  = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val file = File(dir, "mfhoom_accounts_backup.json")
            file.writeText(json)
            Toast.makeText(requireContext(), "تم التصدير إلى: ${file.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "فشل التصدير: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importFromUri(uri: Uri) {
        try {
            val json = requireContext().contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: return
            if (accountsManager.importFromJson(json)) {
                refreshAccountsList()
                Toast.makeText(requireContext(), "تم الاستيراد بنجاح", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(requireContext(), "ملف JSON غير صالح", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "فشل الاستيراد: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun copyToClipboard(text: String, label: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), "تم نسخ $label", Toast.LENGTH_SHORT).show()
    }
}
