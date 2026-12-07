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
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect_tp.BuildConfig
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.time.Duration

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [33])
class ClipboardListenerTest {
    private lateinit var application: Application
    private lateinit var owner: LifecycleOwner
    private lateinit var lifecycle: LifecycleRegistry
    private val workers = ArrayDeque<Runnable>()
    private var top = false
    private var topCheck: () -> Boolean = { top }
    private var launches = 0
    private var destroyed = 0
    private var command = emptyArray<String>()

    @Before
    fun setup() {
        application = ApplicationProvider.getApplicationContext()
        shadowOf(application).grantPermissions(Manifest.permission.READ_LOGS)
        owner = object : LifecycleOwner {
            override val lifecycle: Lifecycle
                get() = this@ClipboardListenerTest.lifecycle
        }
        lifecycle = LifecycleRegistry(owner)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        mockkObject(ThreadHelper)
        every { ThreadHelper.runOnNewThread(any()) } answers {
            workers.addLast(firstArg())
        }
    }

    @After
    fun cleanup() {
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        workers.clear()
        unmockkObject(ThreadHelper)
    }

    private fun reader(
        stream: InputStream = (marker() + denial()).byteInputStream(),
        onDestroy: () -> Unit = {},
    ): Process = mockk {
        every { inputStream } returns stream
        every { destroy() } answers { destroyed++; onDestroy() }
    }

    private fun denial() = "ClipboardService: Denying clipboard access to ${BuildConfig.APPLICATION_ID}\n"

    // logd delivers this line, written by the app itself, once the consent dialog has been answered.
    private fun marker() = "ClipboardLogReader: Clipboard log reader started\n"

    private fun unlock() {
        application.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        idle()
    }

    // Each step runs on one read call and returns the bytes to deliver, or null for end of stream.
    private fun scripted(vararg steps: () -> ByteArray?): InputStream = object : InputStream() {
        private val pending = ArrayDeque(steps.toList())

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val chunk = pending.removeFirstOrNull()?.invoke() ?: return -1
            require(chunk.size <= length) { "Scripted chunk does not fit the reader's buffer" }
            chunk.copyInto(bytes, offset)
            return chunk.size
        }
    }

    private fun listen(start: () -> Process = { reader() }) {
        ClipboardListener(application, lifecycle, { command = it; launches++; start() }, { topCheck() })
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun runWorkers() {
        // A broken ownership guard must fail here rather than enqueue work forever.
        repeat(10) {
            if (workers.isEmpty()) return
            workers.removeFirst().run()
        }
        assertEquals("Reader workers did not settle", 0, workers.size)
    }

    private fun resume() {
        top = true
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    private fun pause() {
        top = false
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
    }

    private fun assertClipboardReadRequested() {
        assertEquals(
            ClipboardFloatingActivity::class.java.name,
            shadowOf(application).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun backgroundAndStartedAppDoNotRequestLogAccessUntilResumed() {
        listen()
        runWorkers()
        assertEquals(0, launches)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        runWorkers()
        assertEquals(0, launches)

        resume()
        runWorkers()
        assertEquals(1, launches)
        assertClipboardReadRequested()
    }

    @Test
    fun resumedBehindLockScreenDoesNotRequestLogAccess() {
        listen()
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        runWorkers()
        assertEquals(0, launches)
    }

    @Test
    fun queuedReaderDoesNotRequestLogAccessAfterAppLeavesForeground() {
        listen()
        resume()
        pause()
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        runWorkers()
        assertEquals(0, launches)

        resume()
        runWorkers()
        assertEquals(1, launches)
        assertClipboardReadRequested()
    }

    @Test
    fun foregroundReentryDoesNotDuplicateAReaderThatIsStillRunning() {
        listen {
            reader(scripted(
                { pause(); resume(); denial().toByteArray() },
                { denial().toByteArray() },
            ))
        }
        resume()
        runWorkers()
        assertEquals(1, launches)
        assertClipboardReadRequested()
        assertEquals(1, destroyed)
    }

    @Test
    fun stoppedReaderIsReplacedOnNextResume() {
        listen { if (launches == 1) reader("".byteInputStream()) else reader() }
        resume()
        runWorkers()
        assertNull(shadowOf(application).nextStartedActivity)
        assertEquals(1, destroyed)
        assertTrue(ShadowLog.getLogsForTag("ClipboardListener").any { it.msg.contains("ended; will retry") })

        pause()
        resume()
        runWorkers()
        assertEquals(2, launches)
        assertClipboardReadRequested()
        assertEquals(2, destroyed)
    }

    @Test
    fun probeAnsweredByReaderIsNotTreatedAsACopy() {
        listen {
            reader(scripted(
                { marker().toByteArray() },
                { pause(); idle(); denial().toByteArray() },
                { denial().toByteArray() },
            ))
        }
        resume()
        runWorkers()
        // First denial answers the probe, second is a real clipboard change.
        assertClipboardReadRequested()
        assertNull(shadowOf(application).nextStartedActivity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(1, destroyed)
    }

    @Test
    fun blindReaderIsStoppedAfterProbeTimeoutAndReplacedOnNextResume() {
        listen {
            if (launches == 1) reader(scripted({ marker().toByteArray() }, {
                pause()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
                assertEquals("One missed probe is not enough to stop a reader", 0, destroyed)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
                assertEquals("Blind reader should be destroyed after the second missed probe", 1, destroyed)
                null
            })) else reader()
        }
        resume()
        runWorkers()
        assertNull(shadowOf(application).nextStartedActivity)
        assertTrue(ShadowLog.getLogsForTag("ClipboardListener").none { it.msg.contains("will retry") })

        resume()
        runWorkers()
        assertEquals(2, launches)
        assertClipboardReadRequested()
    }

    @Test
    fun blindReaderStoppedOnPurposeIsNotReportedAsFailed() {
        listen {
            reader(scripted({ marker().toByteArray() }, {
                pause()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
                // On a device, destroying the process breaks the read that is in progress.
                throw InterruptedIOException("read interrupted by close() on another thread")
            }))
        }
        resume()
        runWorkers()

        val logs = ShadowLog.getLogsForTag("ClipboardListener").map { it.msg }
        assertTrue(logs.any { it.contains("did not show the probe's denial; stopping it") })
        assertTrue(logs.none { it.contains("will retry") })
    }

    @Test
    fun readerThatBreaksOnItsOwnIsReportedAsFailed() {
        listen { reader(scripted({ throw IOException("logcat exited") })) }
        resume()
        runWorkers()

        assertTrue(ShadowLog.getLogsForTag("ClipboardListener").any { it.msg.contains("failed; will retry") })
    }

    @Test
    fun readerWaitingForConsentIsNotProbedUntilTheAnswerArrives() {
        listen {
            reader(scripted(
                {
                    pause()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))
                    assertEquals("Reader must survive while the dialog is unanswered", 0, destroyed)
                    marker().toByteArray()
                },
                { idle(); denial().toByteArray() },
                { denial().toByteArray() },
            ))
        }
        resume()
        runWorkers()
        // The probe ran only after the marker: its denial is swallowed, the next one is a copy.
        assertClipboardReadRequested()
        assertNull(shadowOf(application).nextStartedActivity)
        // The marker only works if the app writes it and the reader's filter lets it through.
        assertTrue(command.contains("ClipboardLogReader:I"))
        assertTrue(ShadowLog.getLogsForTag("ClipboardLogReader").size > 1)
    }

    @Test
    fun readerThatNeverDeliversAnythingIsStopped() {
        listen {
            reader(scripted({
                pause()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(8))
                assertEquals(1, destroyed)
                null
            }))
        }
        resume()
        runWorkers()
    }

    @Test
    fun probeReadThatIsNotDeniedDoesNotStopTheReader() {
        application.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(null, "text"))
        listen {
            reader(scripted({ marker().toByteArray() }, {
                pause()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
                assertEquals(0, destroyed)
                null
            }))
        }
        resume()
        runWorkers()
    }

    @Test
    fun blindReaderStoppedAfterTheAppWasOpenedIsReplacedWithoutAnotherResume() {
        listen {
            if (launches == 1) reader(scripted({ marker().toByteArray() }, {
                // Both probes are sent while paused, and each time the app is opened before the timeout.
                repeat(2) {
                    pause()
                    idle()
                    resume()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
                }
                null
            })) else reader()
        }
        resume()
        runWorkers()
        runWorkers()
        assertEquals(2, launches)
    }

    @Test
    fun staleProbeTimeoutDoesNotStopTheNextReader() {
        listen {
            if (launches == 1) {
                reader(scripted({ marker().toByteArray() }, { pause(); idle(); null }))
            } else {
                reader(scripted({ marker().toByteArray() }, {
                    pause()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
                    assertEquals("Only the first reader has ended", 1, destroyed)
                    denial().toByteArray()
                }))
            }
        }
        resume()
        runWorkers()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        resume()
        runWorkers()
        assertEquals(2, launches)
    }

    @Test
    fun unansweredLogAccessRequestStopsUnlockPromptUntilAReaderIsVerified() {
        listen {
            if (launches == 1) reader(scripted({ marker().toByteArray() }, {
                pause()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
                null
            })) else reader()
        }
        resume()
        runWorkers()
        unlock()
        assertNull(shadowOf(application).nextStartedActivity)

        // The user opens the app and allows access.
        resume()
        runWorkers()
        assertClipboardReadRequested()
        unlock()
        assertTrue(shadowOf(application).nextStartedActivity!!
            .getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun appOpenedWhileAnEndedReaderIsCleanedUpGetsAReplacement() {
        listen {
            if (launches == 1) reader("".byteInputStream()) { pause(); resume() } else reader()
        }
        resume()
        runWorkers()
        assertEquals(2, launches)
    }

    @Test
    fun appReopenedWhileTheReaderChecksTheForegroundGetsAReader() {
        listen()
        resume()
        // The check answers from the moment the user had left. The user comes back before it returns.
        topCheck = {
            topCheck = { top }
            pause()
            resume()
            false
        }
        runWorkers()
        assertEquals(1, launches)
    }

    @Test
    fun unlockWithoutReaderRequestsLogAccessThroughInvisibleActivity() {
        listen()
        unlock()
        val started = shadowOf(application).nextStartedActivity
        assertEquals(ClipboardFloatingActivity::class.java.name, started?.component?.className)
        assertTrue(started!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun unlockWithRunningReaderDoesNothing() {
        listen()
        resume()
        unlock()
        assertNull(shadowOf(application).nextStartedActivity)
    }

    @Test
    fun missingPermissionDoesNotStartReaderAndGrantCanTakeEffectOnResume() {
        shadowOf(application).denyPermissions(Manifest.permission.READ_LOGS)
        listen()
        resume()
        runWorkers()
        assertEquals(0, launches)

        pause()
        shadowOf(application).grantPermissions(Manifest.permission.READ_LOGS)
        resume()
        runWorkers()
        assertEquals(1, launches)
        assertClipboardReadRequested()
    }

    @Test
    @Config(sdk = [29])
    fun androidBeforeConsentGateKeepsBackgroundDetection() {
        listen()
        runWorkers()
        assertEquals(1, launches)
        assertClipboardReadRequested()
    }
}
