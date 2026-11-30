package com.hermesagent.hermes_android.assist

import android.content.ComponentName
import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AssistModelTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class Node(
        override val text: CharSequence? = null,
        override val contentDescription: CharSequence? = null,
        override val isPassword: Boolean = false,
        override val children: List<ScreenNode> = emptyList(),
    ) : ScreenNode

    // --- Screen share consent --------------------------------------------

    @Test fun shareStartsOnlyAfterConsentWithToken() {
        val flow = ScreenShareFlow()
        assertTrue(flow.request(available = true))
        assertTrue(flow.consent(granted = true, hasToken = true))
        assertEquals(ScreenShareFlow.State.CAPTURING, flow.state)
        assertTrue(flow.finish())
        assertEquals(ScreenShareFlow.State.IDLE, flow.state)
    }

    @Test fun deniedConsentNeverStartsTheService() {
        val flow = ScreenShareFlow()
        flow.request(available = true)
        assertFalse(flow.consent(granted = false, hasToken = true))
        assertEquals(ScreenShareFlow.State.IDLE, flow.state)
        // A granted result code without the token is not consent either.
        flow.request(available = true)
        assertFalse(flow.consent(granted = true, hasToken = false))
        assertEquals(ScreenShareFlow.State.IDLE, flow.state)
    }

    @Test fun consentWithoutARequestIsIgnored() {
        val flow = ScreenShareFlow()
        assertFalse(flow.consent(granted = true, hasToken = true))
        assertEquals(ScreenShareFlow.State.IDLE, flow.state)
    }

    @Test fun unavailableOrBusyRequestsAreRefused() {
        val flow = ScreenShareFlow()
        assertFalse(flow.request(available = false))
        assertTrue(flow.request(available = true))
        assertFalse(flow.request(available = true))
    }

    @Test fun cancelStopsACaptureAndDropsTheLateResult() {
        val flow = ScreenShareFlow()
        flow.request(available = true)
        flow.consent(granted = true, hasToken = true)
        assertTrue(flow.cancel())
        assertFalse(flow.finish())
        assertFalse(ScreenShareFlow().cancel())
    }

    // --- Screen text ------------------------------------------------------

    @Test fun screenTextSkipsPasswordsAndDuplicates() {
        val tree = Node(
            children = listOf(
                Node(text = "Inbox"),
                Node(text = "hunter2", isPassword = true),
                Node(contentDescription = "Compose"),
                Node(text = "  Inbox  "),
                Node(children = listOf(Node(text = "Meeting\nat 3"))),
            ),
        )
        assertEquals("Inbox\nCompose\nMeeting at 3", ScreenText.extract(listOf(tree)))
    }

    @Test fun screenTextIsCappedAndEmptyIsNull() {
        assertNull(ScreenText.extract(listOf(Node())))
        val long = Node(children = (1..50).map { Node(text = "line $it ".repeat(10)) })
        val text = ScreenText.extract(listOf(long), maxChars = 100)!!
        assertTrue(text.length <= 101)
        assertTrue(text.endsWith("…"))
    }

    @Test fun passwordInputTypes() {
        val text = InputType.TYPE_CLASS_TEXT
        assertTrue(ScreenText.isPasswordInput(text or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(ScreenText.isPasswordInput(text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(ScreenText.isPasswordInput(text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertTrue(ScreenText.isPasswordInput(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(ScreenText.isPasswordInput(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertFalse(ScreenText.isPasswordInput(InputType.TYPE_CLASS_NUMBER))
    }

    // --- Recognizer delegate ----------------------------------------------

    @Test fun recognizerNeverPicksItself() {
        val own = ComponentName("io.github.kvnloo.z0agent", "x.HmAssistRecognitionService")
        assertNull(RecognizerChoice.pick(listOf(own), own.packageName))
        val google = ComponentName("com.google.android.tts", "g.Recognizer")
        val other = ComponentName("org.example", "a.Recognizer")
        assertEquals(google, RecognizerChoice.pick(listOf(own, other, google), own.packageName))
        assertEquals(other, RecognizerChoice.pick(listOf(own, other), own.packageName))
    }

    // --- Handoff ----------------------------------------------------------

    @Test fun handoffOnlyCarriesFilesFromTheAssistFolder() {
        val dir = tmp.newFolder("assist")
        val shot = File(dir, "shared-1.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val empty = File(dir, "empty.txt").apply { writeText("") }
        val outside = tmp.newFile("secret.db").apply { writeText("x") }
        val sneaky = File(dir, "../secret.db").path
        val payload = AssistHandoff.payload(
            " What is this? ",
            arrayOf(shot.path, empty.path, outside.path, sneaky),
            arrayOf("screen.png", "e.txt", "secret.db", "secret.db"),
            arrayOf("image/png", "text/plain", "application/octet-stream", "application/octet-stream"),
            dir,
        )!!
        assertEquals("What is this?", payload["text"])
        assertEquals(true, payload["send"])
        @Suppress("UNCHECKED_CAST")
        val files = payload["files"] as List<Map<String, Any?>>
        assertEquals(1, files.size)
        assertEquals("screen.png", files[0]["name"])
        assertEquals(3L, files[0]["byteLength"])
    }

    @Test fun handoffWithoutAQuestionIsDropped() {
        val dir = tmp.newFolder("assist")
        assertNull(AssistHandoff.payload("  ", null, null, null, dir))
    }

    @Test fun handoffTokenIsSingleUse() {
        assertFalse(AssistHandoff.consumeToken(null))
        val token = AssistHandoff.issueToken()
        assertFalse(AssistHandoff.consumeToken("forged"))
        assertTrue(AssistHandoff.consumeToken(token))
        assertFalse(AssistHandoff.consumeToken(token))
    }

    @Test fun handoffFileListSkipsMissingFiles() {
        val dir = tmp.newFolder("assist")
        val shot = File(dir, "s.png").apply { writeBytes(byteArrayOf(9)) }
        val gone = File(dir, "gone.txt")
        val files = AssistHandoff.files(shot, gone, null)
        assertEquals(listOf("screen.png"), files.map { it.name })
        assertEquals("a_b.txt", AssistHandoff.safeName("../x/a?b.txt"))
    }
}
