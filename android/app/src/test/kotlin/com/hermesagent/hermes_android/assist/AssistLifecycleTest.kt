package com.hermesagent.hermes_android.assist

import android.app.Activity
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AssistLifecycleTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeSession : AssistBus.Session {
        var hidden = 0
        override fun hideFromOverlay() { hidden++ }
    }

    private class FakeOverlay : AssistBus.Overlay {
        var captures = mutableListOf<AssistCapture>()
        var sessionHidden = 0
        var shared = mutableListOf<Pair<ScreenShareFlow.Outcome, File?>>()
        override fun onCaptureChanged(capture: AssistCapture) { captures += capture }
        override fun onSessionHidden() { sessionHidden++ }
        override fun onScreenShared(outcome: ScreenShareFlow.Outcome, file: File?) { shared += outcome to file }
    }

    @Test fun hidingTheSessionClosesTheOverlay() {
        val session = FakeSession()
        val overlay = FakeOverlay()
        AssistBus.sessionShown(session)
        AssistBus.attachOverlay(overlay)
        AssistBus.sessionHidden(session)
        assertEquals(1, overlay.sessionHidden)
        AssistBus.detachOverlay(overlay)
    }

    @Test fun closingTheOverlayHidesTheSessionAndForgetsTheScreen() {
        val session = FakeSession()
        val overlay = FakeOverlay()
        AssistBus.sessionShown(session)
        AssistBus.updateCapture { it.copy(screenText = "hello") }
        AssistBus.attachOverlay(overlay)
        // The overlay sees what the session already collected.
        assertEquals("hello", overlay.captures.last().screenText)
        AssistBus.detachOverlay(overlay)
        assertEquals(1, session.hidden)
        assertEquals(AssistCapture.EMPTY, AssistBus.capture)
        AssistBus.sessionHidden(session)
    }

    @Test fun aStaleSessionCannotCloseANewOverlay() {
        val old = FakeSession()
        val current = FakeSession()
        val overlay = FakeOverlay()
        AssistBus.sessionShown(old)
        AssistBus.sessionShown(current)
        AssistBus.attachOverlay(overlay)
        AssistBus.sessionHidden(old)
        assertEquals(0, overlay.sessionHidden)
        AssistBus.detachOverlay(overlay)
        AssistBus.sessionHidden(current)
    }

    @Test fun aSharedScreenNobodyWaitsForIsDeleted() {
        val file = tmp.newFile("shared.png").apply { writeBytes(byteArrayOf(1)) }
        AssistBus.screenShared(ScreenShareFlow.Outcome.CAPTURED, file)
        assertFalse(file.exists())
    }

    @Test fun screenShareServiceWithoutConsentStopsWithoutGoingForeground() {
        val overlay = FakeOverlay()
        AssistBus.attachOverlay(overlay)
        val controller = Robolectric.buildService(
            AssistScreenShareService::class.java,
            Intent().putExtra(AssistScreenShareService.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED),
        ).create()
        val service = controller.get()
        controller.startCommand(0, 1)
        val shadow = shadowOf(service)
        assertNull(shadow.lastForegroundNotification)
        assertTrue(shadow.isStoppedBySelf)
        // No result to report either: nothing was shared.
        assertTrue(overlay.shared.isEmpty())
        AssistBus.detachOverlay(overlay)
    }

    @Test fun stoppingTheServiceReportsCancelOnce() {
        val overlay = FakeOverlay()
        AssistBus.attachOverlay(overlay)
        val controller = Robolectric.buildService(
            AssistScreenShareService::class.java,
            Intent().setAction(AssistScreenShareService.ACTION_STOP),
        ).create()
        controller.startCommand(0, 1)
        controller.destroy()
        assertEquals(listOf(ScreenShareFlow.Outcome.CANCELLED), overlay.shared.map { it.first })
        AssistBus.detachOverlay(overlay)
    }
}
