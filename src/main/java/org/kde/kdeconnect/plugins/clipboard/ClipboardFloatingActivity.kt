/*
 * SPDX-FileCopyrightText: 2020 Anjani Kumar <anjanik012@gmail.com>
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.clipboard

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.kde.kdeconnect_tp.R

/*
    An activity to access the clipboard on Android 10 and later by raising over other apps.
    This is invisible and doesn't require any interaction from the user.
    This should be called when a change in clipboard is detected. This can be done by manually
    when user wants to send the clipboard or by reading system log files which requires a special
    privileged permission android.permission.READ_LOGS.
    https://developer.android.com/reference/android/Manifest.permission#READ_LOGS
    This permission can be gained by only from the adb by the user.
    https://www.reddit.com/r/AndroidBusters/comments/fh60lt/how_to_solve_a_problem_with_the_clipboard_on/
    Like:
    # Enable the READ_LOGS permission. There is no other way to do this for a regular user app.
    adb -d shell pm grant org.kde.kdeconnect_tp android.permission.READ_LOGS;
    # Allow "Drawing over other apps", also accessible from Settings on the phone.
    # Required: without it Android blocks this activity from starting while the app is in the background.
    adb -d shell appops set org.kde.kdeconnect_tp SYSTEM_ALERT_WINDOW allow;
    # Kill the app, new permissions take effect on restart.
    adb -d shell am force-stop org.kde.kdeconnect_tp;

    It is started from the foreground notification, the quick settings tile and ClipboardLogReader.
    ClipboardLogReader also starts it to become the top app for a moment, which Android requires before
    it asks the user for log access.
 */
class ClipboardFloatingActivity : AppCompatActivity() {

    private val finishRunnable = Runnable { finish() }

    private val requestsLogAccess get() = intent.getBooleanExtra(KEY_REQUEST_LOG_ACCESS, false)

    // A zero-alpha window may never get input focus, so the consent launch waits for top-resumed instead.
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity && requestsLogAccess) ClipboardListener.instance(this).logReader?.ensureRunning()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (requestsLogAccess) return
            // We are now sure that clipboard can be accessed from here.
            ClipboardListener.instance(this).onClipboardChanged()
            if (shouldShowToast()) {
                Toast.makeText(this, R.string.pref_plugin_clipboard_sent, Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_clipboard_floating)
        val wlp = window.attributes
        wlp.dimAmount = 0f
        wlp.flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        if (requestsLogAccess) {
            wlp.flags = wlp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            // Android 12 and later check the window's alpha before passing taps to the app below.
            wlp.alpha = 0f
            window.decorView.postDelayed(finishRunnable, LOG_ACCESS_WAIT_MS)
        }
        window.attributes = wlp
    }

    override fun onPause() {
        super.onPause()
        // Android's consent dialog is an activity of its own. Its answer no longer depends on this one.
        if (requestsLogAccess) {
            finish()
        }
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(finishRunnable)
        super.onDestroy()
    }

    private fun shouldShowToast(): Boolean {
        return intent.getBooleanExtra(KEY_SHOW_TOAST, false)
    }

    companion object {
        private const val KEY_SHOW_TOAST = "SHOW_TOAST"
        internal const val KEY_REQUEST_LOG_ACCESS = "REQUEST_LOG_ACCESS"
        // Stay on top for a slow logcat start after unlock, but finish even if no dialog appears.
        private const val LOG_ACCESS_WAIT_MS = 3000L

        fun getIntent(context: Context, showToast: Boolean): Intent {
            return baseIntent(context).putExtra(KEY_SHOW_TOAST, showToast)
        }

        fun getLogAccessIntent(context: Context): Intent {
            return baseIntent(context).putExtra(KEY_REQUEST_LOG_ACCESS, true)
        }

        private fun baseIntent(context: Context): Intent {
            return Intent(context.applicationContext, ClipboardFloatingActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK
            }
        }
    }
}
