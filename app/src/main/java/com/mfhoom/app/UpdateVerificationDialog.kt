package com.mfhoom.app

import android.app.Activity

/**
 * Legacy verification popup disabled in v5.5.2:
 * Clean launches silently verify and clear temporary downloaded APK installers.
 */
object UpdateVerificationDialog {
    fun show(activity: Activity) {
        RollbackManager.markVerifiedAndCleanup(activity)
    }
}
