package com.hermesagent.hermes_android.assist

import android.os.Handler
import android.os.Looper
import java.io.File
import java.lang.ref.WeakReference

/**
 * Ties the pieces of one assistant invocation together inside the app
 * process: the voice-interaction session Android shows, the overlay activity
 * it starts, and the one-shot screen-share service. Everything runs on the
 * main thread.
 *
 * Lifecycle rules:
 *  - Android hides the session (Home, another app, the lock screen) → the
 *    overlay finishes.
 *  - The overlay finishes (sent, closed, Back) → the session is hidden, and a
 *    running screen share is stopped.
 */
internal object AssistBus {
    interface Overlay {
        fun onCaptureChanged(capture: AssistCapture)
        fun onSessionHidden()
        fun onScreenShared(outcome: ScreenShareFlow.Outcome, file: File?)
    }

    interface Session {
        fun hideFromOverlay()
    }

    private val main = Handler(Looper.getMainLooper())
    private var session: WeakReference<Session>? = null
    private var overlay: WeakReference<Overlay>? = null

    var capture: AssistCapture = AssistCapture.EMPTY
        private set

    fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    fun sessionShown(s: Session) = post {
        session = WeakReference(s)
        capture = AssistCapture.EMPTY
    }

    fun sessionHidden(s: Session) = post {
        if (session?.get() !== s) return@post
        session = null
        overlay?.get()?.onSessionHidden()
    }

    fun updateCapture(transform: (AssistCapture) -> AssistCapture) = post {
        capture = transform(capture)
        overlay?.get()?.onCaptureChanged(capture)
    }

    fun attachOverlay(o: Overlay) = post {
        overlay = WeakReference(o)
        o.onCaptureChanged(capture)
    }

    fun detachOverlay(o: Overlay) = post {
        if (overlay?.get() !== o) return@post
        overlay = null
        capture = AssistCapture.EMPTY
        session?.get()?.hideFromOverlay()
    }

    fun screenShared(outcome: ScreenShareFlow.Outcome, file: File?) = post {
        val target = overlay?.get()
        if (target == null) {
            // Nobody is waiting any more: don't keep the picture around.
            file?.delete()
        } else {
            target.onScreenShared(outcome, file)
        }
    }
}
