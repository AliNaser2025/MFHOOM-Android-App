package com.mfhoom.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class CrashActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRACE = "extra_crash_trace"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val trace = intent.getStringExtra(EXTRA_TRACE) ?: try {
            val f = File(filesDir, "last_crash.txt")
            if (f.exists()) f.readText(Charsets.UTF_8) else "Unknown crash"
        } catch (_: Throwable) {
            "Unknown crash"
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090C10"))
            setPadding(32, 48, 32, 48)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        root.addView(TextView(this).apply {
            text = "⚠️ تقرير خطأ تطبيق مفهوم (MFHOOM)"
            setTextColor(Color.parseColor("#EF4444"))
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16)
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 20 }
        }

        btnRow.addView(Button(this).apply {
            text = "📋 نسخ الخطأ"
            setBackgroundColor(Color.parseColor("#5865F2"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MFHOOM Crash", trace))
                Toast.makeText(this@CrashActivity, "تم نسخ تفاصيل الخطأ", Toast.LENGTH_SHORT).show()
            }
        })

        btnRow.addView(Button(this).apply {
            text = "🔄 إعادة تشغيل"
            setBackgroundColor(Color.parseColor("#25D366"))
            setTextColor(Color.parseColor("#041A0D"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                startActivity(Intent(this@CrashActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                })
                finish()
            }
        })

        root.addView(btnRow)

        root.addView(TextView(this).apply {
            text = trace
            setTextColor(Color.WHITE)
            textSize = 12f
            setTextIsSelectable(true)
            setBackgroundColor(Color.parseColor("#11161D"))
            setPadding(24, 24, 24, 24)
        })

        scroll.addView(root)
        setContentView(scroll)
    }
}
