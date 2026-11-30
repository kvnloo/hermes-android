package com.hermesagent.hermes_android.assist

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Android requires a digital assistant to name a speech recognizer, and makes
 * it the system recognizer while the assistant is chosen. Hermes has no
 * speech engine of its own, so this forwards each request to another
 * recognizer on the device (Google's, Samsung's, …) and relays the results.
 * When there is none, callers get ERROR_CLIENT instead of a hang.
 */
class HmAssistRecognitionService : RecognitionService() {
    private var delegate: SpeechRecognizer? = null

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback) {
        release()
        val target = AssistSpeech.delegateComponent(this)
        if (target == null) {
            Log.w(HmAssistService.TAG, "no other speech recognizer to forward to")
            runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(this, target) }.getOrNull()
        if (recognizer == null) {
            runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }
        delegate = recognizer
        recognizer.setRecognitionListener(Relay(listener))
        recognizer.startListening(recognizerIntent ?: Intent())
    }

    override fun onStopListening(listener: Callback) {
        delegate?.stopListening()
    }

    override fun onCancel(listener: Callback) {
        release()
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun release() {
        delegate?.let { runCatching { it.cancel() }; runCatching { it.destroy() } }
        delegate = null
    }

    private inner class Relay(private val out: Callback) : RecognitionListener {
        private fun relay(block: () -> Unit) {
            // The caller may have gone away; that is not our crash.
            runCatching(block)
        }

        override fun onReadyForSpeech(params: Bundle?) = relay { out.readyForSpeech(params ?: Bundle()) }
        override fun onBeginningOfSpeech() = relay { out.beginningOfSpeech() }
        override fun onRmsChanged(rmsdB: Float) = relay { out.rmsChanged(rmsdB) }
        override fun onBufferReceived(buffer: ByteArray?) = relay { if (buffer != null) out.bufferReceived(buffer) }
        override fun onEndOfSpeech() = relay { out.endOfSpeech() }
        override fun onError(error: Int) {
            relay { out.error(error) }
            release()
        }
        override fun onResults(results: Bundle?) {
            relay { out.results(results ?: Bundle()) }
            release()
        }
        override fun onPartialResults(partialResults: Bundle?) = relay { out.partialResults(partialResults ?: Bundle()) }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}

internal object AssistSpeech {
    fun delegateComponent(context: Context): ComponentName? {
        val services = runCatching {
            context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        }.getOrDefault(emptyList())
        val candidates = services.mapNotNull { info ->
            info.serviceInfo?.let { ComponentName(it.packageName, it.name) }
        }
        return RecognizerChoice.pick(candidates, context.packageName)
    }

    /** A recognizer for the overlay's mic that never loops back into Hermes. */
    fun create(context: Context): SpeechRecognizer? {
        val target = delegateComponent(context) ?: return null
        return runCatching { SpeechRecognizer.createSpeechRecognizer(context, target) }.getOrNull()
    }
}
