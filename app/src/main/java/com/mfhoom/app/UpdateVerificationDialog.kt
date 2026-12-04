package com.mfhoom.app

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Post-Update Verification Dialog with 15-second free exploration loop.
 */
object UpdateVerificationDialog {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isShowing = false

    fun show(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed || isShowing) return
        isShowing = true

        AlertDialog.Builder(activity)
            .setTitle("✅ تم التحديث بنجاح! هل كل حاجة تمام؟")
            .setMessage(
                "أنت الآن على الإصدار v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE} • Run #${BuildConfig.BUILD_RUN}).\n\n" +
                "يمكنك تجربة التطبيق بحرية لمدة 15 ثانية قبل حذف النسخة الاحتياطية القديمة، أو التراجع فوراً في حال وجود أي مشكلة."
            )
            .setCancelable(false)
            .setPositiveButton("تمام، امسح النسخة القديمة") { _, _ ->
                isShowing = false
                RollbackManager.markVerifiedAndCleanup(activity)
                Toast.makeText(activity, "✅ تم اعتماد التحديث وتنظيف النسخة القديمة", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("خبيها لمدة 15 ثانية") { dialog, _ ->
                isShowing = false
                dialog.dismiss()
                Toast.makeText(activity, "⏳ جرب التطبيق... ستظهر نافذة التأكيد بعد 15 ثانية", Toast.LENGTH_SHORT).show()
                mainHandler.postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        show(activity)
                    }
                }, 15_000L)
            }
            .setNegativeButton("في مشكلة — تراجع") { _, _ ->
                isShowing = false
                RollbackManager.triggerUserRollback(activity)
            }
            .show()
    }
}
