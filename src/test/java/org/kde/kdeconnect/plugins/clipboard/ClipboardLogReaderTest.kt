package org.kde.kdeconnect.plugins.clipboard

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect_tp.BuildConfig
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.InputStream
import java.io.SequenceInputStream
import java.time.Duration
import java.util.Enumeration

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [33])
class ClipboardLogReaderTest : LifecycleOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val main = shadowOf(Looper.getMainLooper())
    private var top = false
    private var enabled = true
    private val workers = ArrayDeque<Runnable>()
    private val commands = mutableListOf<List<String>>()
    private var destroyed = false
    private val child = mockk<Process>()
    private val denial = "E ClipboardService: Denying clipboard access to ${BuildConfig.APPLICATION_ID}, application is not in focus"
    private val marker = "I ClipboardLogReader: Waiting for log access"
    private lateinit var reader: ClipboardLogReader

    @Before
    fun listen() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_LOGS)
        lifecycle.currentState = Lifecycle.State.CREATED
        every { child.destroy() } answers { destroyed = true }
        reader = ClipboardLogReader(
            app, lifecycle, { top }, { enabled },
            startProcess = { command ->
                commands.add(command)
                child
            },
            runInBackground = { workers.add(it) },
        )
    }

    private fun resume() {
        top = true
        lifecycle.currentState = Lifecycle.State.RESUMED
    }

    private fun pause() {
        top = false
        lifecycle.currentState = Lifecycle.State.STARTED
    }

    private fun unlock(): Intent? {
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        main.idle()
        return shadowOf(app).nextStartedActivity
    }

    // Advance the main looper between logcat reads so the test can act while the pipe is open.
    private fun logcat(script: suspend SequenceScope<String>.() -> Unit = {}) {
        destroyed = false
        val lines = iterator(script)
        every { child.inputStream } answers {
            SequenceInputStream(object : Enumeration<InputStream> {
                override fun hasMoreElements(): Boolean {
                    main.idle()
                    return lines.hasNext()
                }

                override fun nextElement() = (lines.next() + "\n").byteInputStream()
            })
        }
        workers.removeFirst().run()
        main.idle()
    }

    private fun assertClipboardRead() {
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(ClipboardFloatingActivity::class.java.name, intent?.component?.className)
        assertFalse(intent!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun resumedBehindLockScreenWaitsForTopApp() {
        lifecycle.currentState = Lifecycle.State.RESUMED
        assertTrue(workers.isEmpty())
        pause()
        // Foreground importance also covers a process bound by the top app.
        top = true
        reader.ensureRunning()
        assertTrue(workers.isEmpty())
        resume()
        logcat()
        assertEquals(1, commands.size)
    }

    @Test
    fun lockingWhileWorkerIsQueuedPreventsStart() {
        resume()
        top = false
        logcat()
        assertTrue(commands.isEmpty())
    }

    @Test
    fun unlockAndResumeRequireClipboardEnabledAndLogPermission() {
        enabled = false
        resume()
        assertNull(unlock())
        assertTrue(workers.isEmpty())
        pause()
        enabled = true
        shadowOf(app).denyPermissions(Manifest.permission.READ_LOGS)
        resume()
        assertNull(unlock())
        assertTrue(workers.isEmpty())
        pause()
        shadowOf(app).grantPermissions(Manifest.permission.READ_LOGS)
        assertTrue(unlock()!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
        resume()
        logcat()
        assertEquals(1, commands.size)
    }

    @Test
    fun unansweredDialogSurvivesPauseAndBlindReaderIsReplacedOnlyOnOpen() {
        resume()
        logcat {
            pause()
            main.idleFor(Duration.ofMinutes(2))
            assertFalse(destroyed)
            assertTrue("ClipboardLogReader:I" in commands.single())
            assertTrue(ShadowLog.getLogsForTag("ClipboardLogReader").isNotEmpty())
            yield(marker)
            main.idleFor(Duration.ofSeconds(5))
            assertTrue(destroyed)
        }
        assertNull(unlock())
        resume()
        logcat { yield(denial) }
        assertClipboardRead()
        pause()
        assertTrue(unlock()!!.getBooleanExtra(ClipboardFloatingActivity.KEY_REQUEST_LOG_ACCESS, false))
    }

    @Test
    fun probeDoesNotSendOldClipAndNextCopyStillSyncs() {
        resume()
        logcat {
            pause()
            yield(marker)
            main.idleFor(Duration.ofMillis(2500))
            assertFalse(destroyed)
            yield(denial)
            assertNull(shadowOf(app).nextStartedActivity)
            main.idleFor(Duration.ofSeconds(5))
            assertFalse(destroyed)
            resume()
            assertTrue(workers.isEmpty())
            pause()
            yield(denial)
        }
        assertClipboardRead()
    }

    @Test
    fun readerIsNotProbedWhileTheAppIsOpen() {
        resume()
        logcat {
            yield(marker)
            main.idleFor(Duration.ofSeconds(10))
            assertFalse(destroyed)
        }
    }

    @Test
    fun timersOfAnEndedReaderLeaveItsReplacementAlone() {
        resume()
        logcat { main.idleFor(Duration.ofMinutes(4)) }
        pause()
        resume()
        logcat {
            main.idleFor(Duration.ofMinutes(4))
            assertFalse(destroyed)
        }
    }

    @Test
    fun onlyExactPackageDenialStartsClipboardRead() {
        resume()
        logcat {
            yield(denial.replace(",", ".debug,"))
            yield(denial.replace("to ", "to other."))
            yield("E ClipboardService: Failed to notify ${BuildConfig.APPLICATION_ID}, listener unavailable")
            assertNull(shadowOf(app).nextStartedActivity)
            yield(denial)
        }
        assertClipboardRead()
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    @Config(sdk = [29])
    fun android10ReadsInBackgroundWithoutConsent() {
        logcat { yield(denial) }
        assertClipboardRead()
        assertNull(unlock())
    }
}
