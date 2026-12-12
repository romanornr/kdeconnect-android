package org.kde.kdeconnect.plugins.clipboard

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.ClipboardDenied
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.ConsentMarker
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.Ended
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.NotStarted
import org.kde.kdeconnect.plugins.clipboard.LogcatProcess.Event.Started
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Duration

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [33])
class ClipboardLogReaderTest {
    // A LogcatProcess without a worker: the test reports its events, and calls stopped() where logcat would end.
    private class FakeLogcat(val emit: (LogcatProcess.Event) -> Unit) {
        val process = LogcatProcess(emit, canStart = { true }, runInBackground = {})
        val closed get() = process.isClosed

        fun stopped() = process.close()
    }

    private lateinit var application: Application
    // Kept in a field: LifecycleRegistry holds its owner only weakly.
    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = this@ClipboardLogReaderTest.lifecycle
    }
    private lateinit var lifecycle: LifecycleRegistry
    private var top = false
    private var clipboardEnabled = true
    private val runs = mutableListOf<FakeLogcat>()
    private val logcat get() = runs.last()

    @Before
    fun setup() {
        application = ApplicationProvider.getApplicationContext()
        shadowOf(application).grantPermissions(Manifest.permission.READ_LOGS)
        lifecycle = LifecycleRegistry(owner)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    private fun listen() {
        ClipboardLogReader(application, lifecycle, { top }, { clipboardEnabled }) { FakeLogcat(it).also(runs::add).process }
    }

    private fun resume() {
        top = true
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    private fun pause() {
        top = false
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
    }

    private fun unlock() {
        application.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun idleFor(duration: Duration) = shadowOf(Looper.getMainLooper()).idleFor(duration)

    // A started reader whose consent dialog has been answered, so the next pause probes it.
    private fun answered(): FakeLogcat = logcat.apply {
        emit(Started)
        emit(ConsentMarker)
    }

    private fun startedActivity(): Intent? = shadowOf(application).nextStartedActivity

    private fun assertClipboardReadStarted() {
        val started = startedActivity()
        assertEquals(ClipboardFloatingActivity::class.java.name, started?.component?.className)
        assertFalse(started!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    private fun logs() = ShadowLog.getLogsForTag("ClipboardListener").map { it.msg }

    @Test
    fun startsOnlyOnceResumedAsTheTopApp() {
        listen()
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        assertEquals(0, runs.size)

        resume()
        assertEquals(1, runs.size)
    }

    @Test
    fun foregroundImportanceAloneDoesNotStartAReaderBeforeResume() {
        top = true
        listen()
        assertEquals(0, runs.size)

        resume()
        assertEquals(1, runs.size)
    }

    @Test
    fun resumedBehindTheLockScreenDoesNotStart() {
        listen()
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(0, runs.size)
    }

    @Test
    fun resumeWhileARunExistsDoesNotStartASecond() {
        listen()
        resume()
        pause()
        resume()
        assertEquals(1, runs.size)
        assertFalse(logcat.closed)
    }

    @Test
    fun runThatCouldNotStartIsReplacedOnTheNextResume() {
        listen()
        resume()
        pause()
        logcat.emit(NotStarted)
        assertEquals(1, runs.size)

        resume()
        assertEquals(2, runs.size)
    }

    @Test
    fun runThatCouldNotStartIsReplacedAtOnceIfTheAppIsBackInFront() {
        listen()
        resume()
        // Left and came back within Android's pause delay, which reports neither.
        logcat.emit(NotStarted)
        assertEquals(2, runs.size)
    }

    @Test
    fun appReopenedWhileARunWasStartingGetsAReaderAndNoMore() {
        listen()
        resume()
        pause()
        runs.first().stopped()
        // Turned away: the first run still exists.
        resume()
        runs.first().emit(NotStarted)
        assertEquals(2, runs.size)

        logcat.stopped()
        logcat.emit(Ended(null))
        assertEquals(2, runs.size)
    }

    @Test
    fun systemDenialStartsAClipboardRead() {
        listen()
        resume()
        logcat.emit(Started)
        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
    }

    @Test
    fun readerIsNotProbedWhileTheAppIsOpen() {
        listen()
        resume()
        val reader = answered()
        idleFor(Duration.ofSeconds(5))
        assertFalse(reader.closed)
    }

    @Test
    fun copyReadBehindTheMarkerIsNotTakenForTheProbeAnswer() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        // Both lines were read before the main thread handled either.
        logcat.emit(ConsentMarker)
        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
    }

    @Test
    fun probeAnswerIsNotTakenForACopy() {
        listen()
        resume()
        answered()
        pause()
        logcat.emit(ClipboardDenied)
        assertNull(startedActivity())

        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
    }

    @Test
    fun readerIsNotProbedUntilTheConsentDialogIsAnswered() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        idleFor(Duration.ofMinutes(5))
        assertFalse(logcat.closed)
        assertTrue(ShadowLog.getLogsForTag("ClipboardLogReader").size > 1)

        logcat.emit(ConsentMarker)
        idleFor(Duration.ofSeconds(4))
        assertTrue(logcat.closed)
    }

    @Test
    fun blindReaderIsStoppedAfterTwoMissedProbesAndReplacedOnTheNextResume() {
        listen()
        resume()
        answered()
        pause()
        idleFor(Duration.ofSeconds(2))
        assertFalse("One missed probe is not enough to stop a reader", logcat.closed)
        idleFor(Duration.ofSeconds(2))
        assertTrue(logcat.closed)
        assertNull(startedActivity())

        resume()
        assertEquals(2, runs.size)
    }

    @Test
    fun blindReaderIsReplacedIfTheAppCameToTheFrontWithoutAResume() {
        listen()
        resume()
        answered()
        pause()
        idleFor(Duration.ofSeconds(2))
        // Resumed while Android still reported another app on top, then on top without a further event.
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        top = true
        idleFor(Duration.ofSeconds(2))
        assertEquals(2, runs.size)
    }

    @Test
    fun blindReaderFoundAfterTheAppWasOpenedIsReplacedRightAway() {
        listen()
        resume()
        answered()
        // Each probe is sent while paused, and the app is opened before it times out.
        repeat(2) {
            pause()
            resume()
            idleFor(Duration.ofSeconds(2))
        }
        assertEquals(2, runs.size)
    }

    @Test
    fun probeReadThatSucceedsDoesNotStopTheReader() {
        application.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(null, "text"))
        listen()
        resume()
        answered()
        pause()
        idleFor(Duration.ofSeconds(3))
        assertFalse(logcat.closed)
    }

    @Test
    fun readerThatNeverDeliversAnythingIsStoppedAfter45Markers() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        idleFor(Duration.ofSeconds(449))
        assertFalse(logcat.closed)
        assertEquals(45, ShadowLog.getLogsForTag("ClipboardLogReader").size)
        idleFor(Duration.ofSeconds(1))
        assertTrue(logcat.closed)
    }

    @Test
    fun runThatEndsIsReportedAndReplacedOnTheNextResume() {
        listen()
        resume()
        logcat.emit(Ended(null))
        assertTrue(logcat.closed)
        assertTrue(logs().any { it.contains("ended; will retry") })

        pause()
        resume()
        assertEquals(2, runs.size)
    }

    @Test
    fun runThatEndsWhileTheAppIsReopenedIsReplacedAtOnce() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        logcat.stopped()
        // Reopened after logcat ended but before the end reached the main thread.
        resume()
        logcat.emit(Ended(null))
        assertEquals(2, runs.size)
    }

    @Test
    fun resumeWhileTheReaderWorksDoesNotReplaceItWhenItEndsLater() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        resume()
        logcat.stopped()
        logcat.emit(Ended(null))
        assertEquals(1, runs.size)
    }

    @Test
    fun unlockAfterLogcatEndedButBeforeTheEndArrivedAsksForLogAccess() {
        listen()
        resume()
        logcat.emit(Started)
        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
        pause()
        logcat.stopped()
        unlock()
        logcat.emit(Ended(null))
        assertTrue(startedActivity()!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun unlockWhileAQueuedDenialStillHasToClearTheRefusalAsksForLogAccess() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        logcat.stopped()
        unlock()
        assertNull(startedActivity())

        // Read before logcat stopped, delivered after the unlock.
        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
        logcat.emit(Ended(null))
        assertTrue(startedActivity()!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun probeTimeoutDueAfterLogcatStoppedLeavesTheEndToItsLastEvent() {
        listen()
        resume()
        answered()
        pause()
        idleFor(Duration.ofSeconds(2))
        // A blind stop would now start a new reader.
        resume()
        logcat.stopped()
        idleFor(Duration.ofSeconds(2))
        assertEquals(1, runs.size)

        logcat.emit(Ended(null))
        assertTrue(logs().any { it.contains("ended; will retry") })
        assertTrue(logs().none { it.contains("probe's denial") })
        assertEquals(1, runs.size)
    }

    @Test
    fun pauseAfterLogcatStoppedDoesNotTakeAQueuedCopyForTheProbeAnswer() {
        listen()
        resume()
        val reader = answered()
        reader.stopped()
        pause()
        reader.emit(ClipboardDenied)
        assertClipboardReadStarted()
    }

    @Test
    fun resumeBehindTheLockScreenWhileTheEndIsQueuedIsNotHeldBack() {
        listen()
        resume()
        logcat.emit(Started)
        pause()
        logcat.stopped()
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        top = true
        logcat.emit(Ended(null))
        assertEquals(1, runs.size)
    }

    @Test
    fun runThatFailsIsReported() {
        listen()
        resume()
        logcat.emit(Ended(IOException("logcat exited")))
        assertTrue(logcat.closed)
        assertTrue(logs().any { it.contains("failed; will retry") })
    }

    @Test
    fun runStoppedOnPurposeIsNotReportedAsEndedOrFailed() {
        listen()
        resume()
        answered()
        pause()
        idleFor(Duration.ofSeconds(4))
        // Closing the process breaks the read that is in progress.
        logcat.emit(Ended(InterruptedIOException()))
        assertTrue(logs().none { it.contains("will retry") })
    }

    @Test
    fun eventsFromAnEndedRunAreIgnored() {
        listen()
        resume()
        val first = logcat
        first.emit(Ended(null))
        pause()
        resume()
        val second = logcat

        first.emit(ClipboardDenied)
        assertNull(startedActivity())
        first.emit(NotStarted)
        assertEquals(2, runs.size)
        assertFalse(second.closed)
    }

    @Test
    fun endedRunWritesNoMoreMarkers() {
        listen()
        resume()
        logcat.emit(Started)
        logcat.emit(Ended(null))
        val markers = ShadowLog.getLogsForTag("ClipboardLogReader").size
        idleFor(Duration.ofMinutes(1))
        assertEquals(markers, ShadowLog.getLogsForTag("ClipboardLogReader").size)
    }

    @Test
    fun runWhoseLogcatStoppedBeforeItsStartArrivedWritesNoMarker() {
        listen()
        resume()
        logcat.stopped()
        logcat.emit(Started)
        assertEquals(0, ShadowLog.getLogsForTag("ClipboardLogReader").size)
    }

    @Test
    fun readerStartSuppressesUnlockPromptsUntilVerification() {
        listen()
        resume()
        answered()
        pause()
        idleFor(Duration.ofSeconds(4))
        unlock()
        assertNull(startedActivity())

        // The user opens the app and allows access.
        resume()
        logcat.emit(Started)
        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
        logcat.emit(Ended(null))
        unlock()
        assertTrue(startedActivity()!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun unlockWithoutAReaderAsksForLogAccess() {
        listen()
        unlock()
        val started = startedActivity()
        assertEquals(ClipboardFloatingActivity::class.java.name, started?.component?.className)
        assertTrue(started!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun disablingClipboardEverywherePreventsStartsAndUnlockPromptsUntilReenabled() {
        listen()
        clipboardEnabled = false
        resume()
        assertEquals(0, runs.size)
        pause()
        unlock()
        assertNull(startedActivity())

        clipboardEnabled = true
        unlock()
        assertTrue(startedActivity()!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
        resume()
        assertEquals(1, runs.size)
    }

    @Test
    fun unlockWhileARunIsStartingDoesNotAsk() {
        listen()
        resume()
        unlock()
        assertNull(startedActivity())
    }

    @Test
    fun missingPermissionStartsNothingAndAGrantTakesEffectOnResume() {
        shadowOf(application).denyPermissions(Manifest.permission.READ_LOGS)
        listen()
        resume()
        unlock()
        assertEquals(0, runs.size)
        assertNull(startedActivity())

        pause()
        shadowOf(application).grantPermissions(Manifest.permission.READ_LOGS)
        resume()
        assertEquals(1, runs.size)
    }

    @Test
    @Config(sdk = [29])
    fun beforeAndroid13TheReaderStartsInTheBackgroundAndNeedsNoProbe() {
        listen()
        assertEquals(1, runs.size)
        logcat.emit(Started)
        logcat.emit(ClipboardDenied)
        assertClipboardReadStarted()
    }
}
