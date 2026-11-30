package com.hermesagent.hermes_android.assist

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * The digital-assistant entry point. Android binds this while Hermes is the
 * chosen assistant; the work happens in the session.
 */
class HmAssistService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        Log.i(TAG, "assistant ready")
    }

    companion object {
        internal const val TAG = "HmAssist"
    }
}

/** Creates one [HmAssistSession] each time the user invokes the assistant. */
class HmAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = HmAssistSession(this)
}

/**
 * One invocation (long-press power, corner swipe, assist gesture). The session
 * draws nothing itself: it collects what Android allows about the screen and
 * opens [AssistOverlayActivity] above the current app.
 */
internal class HmAssistSession(context: Context) : VoiceInteractionSession(context), AssistBus.Session {
    private var shown = false

    override fun onCreate() {
        super.onCreate()
        // The overlay activity is the UI; keep the session window out of the way.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        shown = true
        AssistBus.sessionShown(this)
        AssistFiles.clear(context)
        Log.i(HmAssistService.TAG, "session shown flags=$showFlags")
        val intent = Intent(context, AssistOverlayActivity::class.java)
            .putExtra(AssistOverlayActivity.EXTRA_FROM_SESSION, true)
        try {
            startAssistantActivity(intent)
        } catch (e: RuntimeException) {
            // Android refused (for example, the session was hidden meanwhile).
            Log.w(HmAssistService.TAG, "couldn't open the assistant", e)
            hide()
        }
    }

    override fun onHide() {
        shown = false
        AssistBus.sessionHidden(this)
        super.onHide()
    }

    override fun onDestroy() {
        if (shown) AssistBus.sessionHidden(this)
        shown = false
        super.onDestroy()
    }

    override fun hideFromOverlay() {
        if (shown) hide()
    }

    // Android 10+: one call per activity on screen.
    override fun onHandleAssist(state: AssistState) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!state.isFocused) return
        takeStructure(state.assistStructure)
    }

    @Deprecated("Android 9 and earlier")
    @Suppress("DEPRECATION")
    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        takeStructure(structure)
    }

    override fun onAssistStructureFailure(failure: Throwable) {
        Log.w(HmAssistService.TAG, "screen structure unavailable: ${failure.javaClass.simpleName}")
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (screenshot == null) return
        val own = AssistBus.capture.sourcePackage == context.packageName
        if (own) return
        val file = File(AssistFiles.dir(context), "screen-${System.currentTimeMillis()}.png")
        Thread {
            val ok = runCatching {
                FileOutputStream(file).use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }.isSuccess
            if (!ok) {
                file.delete()
                return@Thread
            }
            AssistBus.updateCapture { current ->
                // A screen the user shared on purpose wins over Android's snapshot.
                if (current.shared) {
                    file.delete()
                    current
                } else {
                    current.screenshot?.delete()
                    current.copy(screenshot = file)
                }
            }
        }.start()
    }

    private fun takeStructure(structure: AssistStructure?) {
        if (structure == null) return
        val pkg = structure.activityComponent?.packageName
        // Hermes never reads its own screens.
        if (pkg == context.packageName) {
            AssistBus.updateCapture {
                it.screenshot?.takeUnless { _ -> it.shared }?.delete()
                it.copy(
                    sourcePackage = pkg,
                    screenText = null,
                    screenshot = if (it.shared) it.screenshot else null,
                )
            }
            return
        }
        val roots = (0 until structure.windowNodeCount).mapNotNull {
            structure.getWindowNodeAt(it).rootViewNode?.let(::ViewNodeAdapter)
        }
        val text = ScreenText.extract(roots)
        AssistBus.updateCapture { it.copy(sourcePackage = pkg, screenText = text) }
    }

    private class ViewNodeAdapter(private val node: AssistStructure.ViewNode) : ScreenNode {
        override val text: CharSequence? get() = node.text
        override val contentDescription: CharSequence? get() = node.contentDescription
        override val isPassword: Boolean get() = ScreenText.isPasswordInput(node.inputType)
        override val children: List<ScreenNode>
            get() = (0 until node.childCount).map { ViewNodeAdapter(node.getChildAt(it)) }
    }
}
