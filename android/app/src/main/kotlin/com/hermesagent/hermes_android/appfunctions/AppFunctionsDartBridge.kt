package com.hermesagent.hermes_android.appfunctions

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.appfunctions.AppFunctionAppUnknownException
import com.hermesagent.hermes_android.MobilePushPlugin
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/**
 * Runs AppFunction calls in a headless Flutter engine, where the app's own
 * connection store, sign-ins and dashboard client live (see
 * lib/core/services/app_functions_host.dart).
 *
 * The engine starts on the first call and stops after [IDLE_MS] without
 * calls, or when the service is destroyed, so it never outlives the work
 * the system asked for. All engine access is on the main thread.
 */
internal object AppFunctionsDartBridge {
    private const val CHANNEL = "com.hermesagent.hermes_android/app_functions"
    private const val ENTRYPOINT = "appFunctionsMain"
    private const val START_TIMEOUT_MS = 15_000L
    private const val CALL_TIMEOUT_MS = 45_000L
    private const val IDLE_MS = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val startLock = Mutex()
    private var engine: FlutterEngine? = null
    private var channel: MethodChannel? = null
    private var activeCalls = 0
    private val stopWhenIdle = Runnable { if (activeCalls == 0) stop() }

    suspend fun call(context: Context, method: String, args: Map<String, Any?> = emptyMap()): Any? =
        withContext(Dispatchers.Main.immediate) {
            val ch = ensureStarted(context.applicationContext)
            activeCalls++
            main.removeCallbacks(stopWhenIdle)
            try {
                val reply = try {
                    withTimeout(CALL_TIMEOUT_MS) { invoke(ch, method, args) }
                } catch (_: TimeoutCancellationException) {
                    throw AppFunctionAppUnknownException(
                        "z0 Agent took longer than ${CALL_TIMEOUT_MS / 1000} s to answer. Try again."
                    )
                }
                AppFunctionReplies.value(reply)
            } finally {
                activeCalls--
                if (activeCalls == 0) main.postDelayed(stopWhenIdle, IDLE_MS)
            }
        }

    /** Called from the service's onDestroy: no binder is left to answer. */
    fun release() {
        main.post { if (activeCalls == 0) stop() }
    }

    private suspend fun ensureStarted(app: Context): MethodChannel = startLock.withLock {
        channel?.let { return it }
        val loader = FlutterInjector.instance().flutterLoader()
        if (!loader.initialized()) loader.startInitialization(app)
        loader.ensureInitializationComplete(app, null)
        val started = FlutterEngine(app)
        // Same engine-scoped storage plugins as the Activity's engine, so a
        // credential read here is fenced like every other engine's.
        MobilePushPlugin.install(started)
        val ch = MethodChannel(started.dartExecutor.binaryMessenger, CHANNEL)
        val ready = CompletableDeferred<Unit>()
        ch.setMethodCallHandler { call, result ->
            if (call.method == "ready") {
                ready.complete(Unit)
                result.success(null)
            } else {
                result.notImplemented()
            }
        }
        started.dartExecutor.executeDartEntrypoint(
            DartExecutor.DartEntrypoint(loader.findAppBundlePath(), ENTRYPOINT)
        )
        try {
            withTimeout(START_TIMEOUT_MS) { ready.await() }
        } catch (_: TimeoutCancellationException) {
            started.destroy()
            throw AppFunctionAppUnknownException("z0 Agent could not start its background worker.")
        }
        engine = started
        channel = ch
        ch
    }

    private suspend fun invoke(ch: MethodChannel, method: String, args: Map<String, Any?>): Any? =
        suspendCancellableCoroutine { cont ->
            ch.invokeMethod(method, args, object : MethodChannel.Result {
                override fun success(result: Any?) { if (cont.isActive) cont.resume(result) }
                override fun error(code: String, message: String?, details: Any?) {
                    if (cont.isActive) {
                        cont.resume(mapOf("error" to mapOf("kind" to "unavailable", "message" to message)))
                    }
                }
                override fun notImplemented() {
                    if (cont.isActive) {
                        cont.resume(mapOf("error" to mapOf("kind" to "unsupported", "message" to "z0 Agent has no handler for $method.")))
                    }
                }
            })
        }

    private fun stop() {
        main.removeCallbacks(stopWhenIdle)
        channel?.setMethodCallHandler(null)
        channel = null
        engine?.destroy()
        engine = null
    }
}
