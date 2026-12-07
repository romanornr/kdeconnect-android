/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect_tp.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ClipboardListener internal constructor(
    ctx: Context,
    private val lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val startProcess: (Array<String>) -> Process = { ProcessBuilder(*it).redirectErrorStream(true).start() },
    private val isTopApp: () -> Boolean = ::processIsTopApp,
) {
    enum class ClipboardContentType {
        Text,
        Password,
    }

    interface ClipboardObserver {
        fun clipboardChanged(content: String, contentType: ClipboardContentType)
    }

    private val observers: HashSet<ClipboardObserver> = HashSet()

    private val context = ctx.applicationContext
    var currentContent: String? = null
        private set
    var currentContentType: ClipboardContentType = ClipboardContentType.Text
        private set
    var updateTimestamp: Long = 0
        private set

    private lateinit var cm: ClipboardManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private val permissionPrefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    // The running log reader, if any. Each run keeps its own state and timers, so a run that has
    // ended cannot act on a later one.
    private val readerLock = Any()
    private var logReader: LogReader? = null

    init {
        mainHandler.post {
            cm = context.getSystemService<ClipboardManager>()!!
            cm.addPrimaryClipChangedListener { this.onClipboardChanged() }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onResume(owner: LifecycleOwner) {
                        startLogReader()
                    }

                    override fun onPause(owner: LifecycleOwner) {
                        currentLogReader()?.probe()
                    }
                })
                startLogReader()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Exported because SystemUI sends this broadcast under its own UID, which a
                // non-exported receiver would not hear. Only the system may send it.
                ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        requestLogAccessIfNeeded()
                    }
                }, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_EXPORTED)
            }
        }
    }

    private fun needsConsent() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun currentLogReader() = synchronized(readerLock) { logReader }

    internal fun startLogReader() {
        // Start logcat only while the app is the top app. Since Android 13, logd asks the user for
        // consent only in that state. Otherwise it denies silently but keeps the logcat process alive
        // and blind to other UIDs, so clipboard sync stops until the process is killed.
        if (needsConsent() && !isTopApp()) {
            return
        }
        if (!ClipboardPlugin.canSyncAutomatically(context)) {
            return
        }
        val reader = synchronized(readerLock) {
            if (logReader != null) {
                return
            }
            LogReader().also { logReader = it }
        }
        ThreadHelper.runOnNewThread { reader.run() }
    }

    // Shows Android's log access dialog without waiting for the user to open the app: our invisible
    // activity makes the app the top app for a moment, which is all the consent check requires.
    // An unanswered or declined request is not repeated here. Opening the app asks again.
    private fun requestLogAccessIfNeeded() {
        if (needsConsent() && ClipboardPlugin.canSyncAutomatically(context) && currentLogReader() == null &&
            !permissionPrefs.getBoolean(KEY_LOG_ACCESS_UNANSWERED, false)
        ) {
            context.startActivity(ClipboardFloatingActivity.getLogAccessIntent(context))
        }
    }

    // logd holds a new reader back, delivering nothing, until the user answers the consent dialog.
    // A declined reader then runs but sees only the app's own lines. Neither is reported to the app.
    private enum class ReaderState { AWAITING_CONSENT, CONSENT_DECIDED, PROBE_SENT, VERIFIED, ENDED }

    // One run of the logcat child process.
    private inner class LogReader {
        private var state = if (needsConsent()) ReaderState.AWAITING_CONSENT else ReaderState.VERIFIED
        private var process: Process? = null
        private var consentMarkersLeft = CONSENT_MARKER_REPEATS
        private var probesLeft = PROBE_ATTEMPTS
        private val consentMarker = Runnable { writeConsentMarker() }
        private val probeTimeout = Runnable { onProbeTimeout() }

        fun run() {
            try {
                // The app may have left the foreground since this was queued. A resume during this check
                // found this run and did nothing, so look again once the run is gone.
                if (needsConsent() && !isTopApp()) {
                    stop()
                    startLogReader()
                    return
                }
                val timeStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                // Listen only ClipboardService errors after now
                val logcatFilter = if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM) { "E ClipboardService" } else { "ClipboardService:E" }
                val command = mutableListOf("logcat", "-T", timeStamp, logcatFilter)
                if (needsConsent()) {
                    command.add("$CONSENT_MARKER_TAG:I")
                }
                command.add("*:S")
                val started = startProcess(command.toTypedArray())
                synchronized(this) { process = started }
                if (needsConsent()) {
                    // The dialog's answer is never reported to the app, so the request counts as
                    // unanswered from the moment it is made until a reader proves it can see system logs.
                    permissionPrefs.edit().putBoolean(KEY_LOG_ACCESS_UNANSWERED, true).apply()
                    mainHandler.post(consentMarker)
                }
                BufferedReader(InputStreamReader(started.inputStream)).use { reader ->
                    reader.forEachLine { line -> onLogLine(line) }
                }
                if (!isEnded()) {
                    Log.w("ClipboardListener", "Clipboard log reader ended; will retry when the app resumes")
                }
            } catch (e: Exception) {
                // Stopping a run destroys its process, which breaks this read. The stop reports its own reason.
                if (!isEnded()) {
                    Log.w("ClipboardListener", "Clipboard log reader failed; will retry when the app resumes", e)
                }
            } finally {
                stop()
            }
        }

        private fun isEnded() = synchronized(this) { state == ReaderState.ENDED }

        // Ends this run and frees the slot for a new one. Safe to repeat and to call from any thread.
        private fun stop() {
            // Ended before the slot is freed, so nothing still queued for this run can act once a
            // new run exists.
            synchronized(this) { state = ReaderState.ENDED }
            // Freed before the cleanup below, so a resume or unlock during it is not turned away by
            // a run that is already over.
            synchronized(readerLock) {
                if (logReader === this) {
                    logReader = null
                }
            }
            synchronized(this) {
                mainHandler.removeCallbacks(consentMarker)
                mainHandler.removeCallbacks(probeTimeout)
                process?.destroy()
            }
        }

        // A declined reader still receives the app's own lines, so a marker arrives once the dialog is
        // answered either way, and never before. It is repeated because logd may prune a single line
        // from its buffer while the dialog stays open. No arrival at all means the reader is unusable.
        private fun writeConsentMarker() {
            synchronized(this) {
                if (state != ReaderState.AWAITING_CONSENT) {
                    return
                }
                if (consentMarkersLeft-- > 0) {
                    mainHandler.postDelayed(consentMarker, CONSENT_MARKER_INTERVAL_MS)
                    Log.i(CONSENT_MARKER_TAG, "Clipboard log reader waiting for log access")
                    return
                }
                state = ReaderState.ENDED
            }
            Log.w("ClipboardListener", "Clipboard log reader delivered nothing; stopping it")
            stop()
        }

        private fun onLogLine(line: String) {
            if (line.contains(CONSENT_MARKER_TAG)) {
                synchronized(this) {
                    if (state == ReaderState.AWAITING_CONSENT) {
                        state = ReaderState.CONSENT_DECIDED
                        mainHandler.removeCallbacks(consentMarker)
                        mainHandler.post { probe() }
                    }
                }
                return
            }
            if (!line.contains(BuildConfig.APPLICATION_ID)) {
                return
            }
            val isProbeAnswer: Boolean
            synchronized(this) {
                if (state == ReaderState.ENDED) {
                    return
                }
                // Any denial written by the system proves the reader can see system logs, not only the
                // one the probe caused.
                isProbeAnswer = state == ReaderState.PROBE_SENT
                if (state != ReaderState.VERIFIED) {
                    state = ReaderState.VERIFIED
                    mainHandler.removeCallbacks(consentMarker)
                    mainHandler.removeCallbacks(probeTimeout)
                    permissionPrefs.edit().putBoolean(KEY_LOG_ACCESS_UNANSWERED, false).apply()
                }
            }
            // The probe's denied read adds one denial of its own, so a real change in the same window
            // produces a second line, and each launch reads the latest clip.
            if (!isProbeAnswer) {
                context.startActivity(ClipboardFloatingActivity.getIntent(context, false))
            }
        }

        // A denied reader cannot be told apart from a working one by looking at the process. Reading the
        // clipboard from the background makes Android log a denial for this package; a working reader
        // sees that line within moments. If it does not arrive, the reader is blind and gets replaced.
        fun probe() {
            synchronized(this) {
                // A read while the app is in front succeeds and logs nothing, so wait for the next pause.
                if (state != ReaderState.CONSENT_DECIDED || lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    return
                }
                state = ReaderState.PROBE_SENT
                mainHandler.postDelayed(probeTimeout, PROBE_TIMEOUT_MS)
            }
            val denied = try {
                cm.primaryClip == null
            } catch (_: Exception) {
                false
            }
            if (!denied) {
                // The read went through, so no denial was logged and no answer will come. Try again later.
                synchronized(this) {
                    if (state == ReaderState.PROBE_SENT) {
                        state = ReaderState.CONSENT_DECIDED
                        mainHandler.removeCallbacks(probeTimeout)
                    }
                }
            }
        }

        private fun onProbeTimeout() {
            synchronized(this) {
                if (state != ReaderState.PROBE_SENT) {
                    return
                }
                state = ReaderState.CONSENT_DECIDED
                // Stopping a working reader costs the user another consent dialog, so one late line
                // is not enough to give up.
                if (--probesLeft > 0) {
                    mainHandler.post { probe() }
                    return
                }
                // Decided here, under the lock, so a line arriving now cannot verify a reader that
                // is about to be stopped.
                state = ReaderState.ENDED
            }
            Log.w("ClipboardListener", "Clipboard log reader did not show the probe's denial; stopping it")
            stop()
            // The app may have been opened since the probe. That resume found this reader and did nothing.
            startLogReader()
        }
    }

    fun registerObserver(observer: ClipboardObserver) {
        observers.add(observer)
    }

    fun removeObserver(observer: ClipboardObserver) {
        observers.remove(observer)
    }

    fun onClipboardChanged() {
        try {
            val clip = cm.primaryClip!!
            val item = clip.getItemAt(0)
            val content = item.coerceToText(context).toString()
            val contentType = detectContentType(clip)

            if (content == currentContent && contentType == currentContentType) {
                return
            }
            updateTimestamp = System.currentTimeMillis()
            currentContent = content
            currentContentType = contentType

            for (observer in observers) {
                observer.clipboardChanged(content, contentType)
            }
        } catch (_: Exception) {
            //Probably clipboard was not text
        }
    }

    fun setText(text: String?) {
        if (this::cm.isInitialized) {
            if (text == currentContent) {
                return
            }
            updateTimestamp = System.currentTimeMillis()
            currentContent = text
            currentContentType = ClipboardContentType.Text
            cm.setPrimaryClip(ClipData.newPlainText(null, text))
        }
    }

    companion object {
        private var _instance: ClipboardListener? = null
        private const val PROBE_TIMEOUT_MS = 2000L
        private const val PROBE_ATTEMPTS = 2
        private const val CONSENT_MARKER_TAG = "ClipboardLogReader"
        private const val CONSENT_MARKER_INTERVAL_MS = 10_000L
        // Android gives up on an unanswered request after 400 seconds.
        private const val CONSENT_MARKER_REPEATS = 45
        private const val PREFS_NAME = "permission_prefs"
        private const val KEY_LOG_ACCESS_UNANSWERED = "clipboard_log_access_unanswered"

        // A resumed activity behind the lock screen counts as TOP_SLEEPING, not FOREGROUND, and
        // Android refuses log access in that state without showing anything.
        private fun processIsTopApp(): Boolean {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }

        fun instance(context: Context): ClipboardListener {
            // FIXME: The _instance we return won't be completely initialized yet since initialization happens on a new thread (why?)
            return _instance ?: ClipboardListener(context).also { _instance = it }
        }

        fun detectContentType(clip: ClipData?): ClipboardContentType {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return ClipboardContentType.Text
            }
            if (clip?.description?.extras
                    ?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
            ) {
                return ClipboardContentType.Password
            }
            return ClipboardContentType.Text
        }
    }
}
