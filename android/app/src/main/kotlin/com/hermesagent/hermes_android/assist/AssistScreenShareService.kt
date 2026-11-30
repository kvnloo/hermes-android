package com.hermesagent.hermes_android.assist

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.hermesagent.hermes_android.R
import java.io.File
import java.io.FileOutputStream

/**
 * Takes one picture of the screen the user chose to share with the
 * assistant, then stops. It only ever starts with the consent result from
 * Android's own screen-capture dialog, runs in the foreground with a visible
 * notification for the moment it holds the projection, and releases the
 * projection, virtual display and notification on every exit path.
 */
class AssistScreenShareService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var done = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finish(ScreenShareFlow.Outcome.CANCELLED, null)
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        // Android 14+ refuses getMediaProjection unless this service is already
        // in the foreground with the mediaProjection type, so go foreground
        // first. Without a consent result there is nothing to start.
        if (resultCode != Activity.RESULT_OK || data == null || projection != null) {
            Log.w(HmAssistService.TAG, "screen share started without consent; stopping")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            goForeground()
        } catch (e: RuntimeException) {
            Log.w(HmAssistService.TAG, "screen share couldn't go foreground", e)
            finish(ScreenShareFlow.Outcome.FAILED, null)
            return START_NOT_STICKY
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = runCatching { manager.getMediaProjection(resultCode, data) }.getOrNull()
        if (mp == null) {
            finish(ScreenShareFlow.Outcome.FAILED, null)
            return START_NOT_STICKY
        }
        projection = mp
        startCapture(mp)
        return START_NOT_STICKY
    }

    private fun startCapture(mp: MediaProjection) {
        val t = HandlerThread("assist-screen").also { it.start() }
        thread = t
        val handler = Handler(t.looper)
        worker = handler
        // Android 14+ requires a callback before the virtual display; it also
        // tells us when the user stops sharing from the status bar.
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                AssistBus.post { finish(ScreenShareFlow.Outcome.CANCELLED, null) }
            }
        }, handler)
        val metrics = screenMetrics()
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels))
        val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(1)
        val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(1)
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader = r
        display = runCatching {
            mp.createVirtualDisplay(
                "hermes-assist-screen", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
            )
        }.getOrNull()
        if (display == null) {
            AssistBus.post { finish(ScreenShareFlow.Outcome.FAILED, null) }
            return
        }
        // Give the consent dialog and the hidden overlay time to leave the
        // screen, then take the newest frame.
        val started = SystemClock.uptimeMillis()
        val poll = object : Runnable {
            override fun run() {
                if (done) return
                val image = runCatching { r.acquireLatestImage() }.getOrNull()
                if (image == null) {
                    if (SystemClock.uptimeMillis() - started > TIMEOUT_MS) {
                        AssistBus.post { finish(ScreenShareFlow.Outcome.FAILED, null) }
                    } else {
                        handler.postDelayed(this, 100)
                    }
                    return
                }
                val file = runCatching {
                    image.use {
                        val plane = it.planes[0]
                        val rowPixels = plane.rowStride / plane.pixelStride
                        val padded = Bitmap.createBitmap(rowPixels, it.height, Bitmap.Config.ARGB_8888)
                        padded.copyPixelsFromBuffer(plane.buffer)
                        val bitmap = Bitmap.createBitmap(padded, 0, 0, it.width, it.height)
                        val out = File(AssistFiles.dir(this@AssistScreenShareService), "shared-${System.currentTimeMillis()}.png")
                        FileOutputStream(out).use { stream -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream) }
                        if (bitmap !== padded) padded.recycle()
                        bitmap.recycle()
                        out
                    }
                }.getOrNull()
                AssistBus.post {
                    finish(if (file != null) ScreenShareFlow.Outcome.CAPTURED else ScreenShareFlow.Outcome.FAILED, file)
                }
            }
        }
        handler.postDelayed(poll, SETTLE_MS)
    }

    private fun screenMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            metrics.widthPixels = bounds.width()
            metrics.heightPixels = bounds.height()
            metrics.densityDpi = resources.displayMetrics.densityDpi
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }
        return metrics
    }

    /** Main thread only. Idempotent: the first outcome wins. */
    private fun finish(outcome: ScreenShareFlow.Outcome, file: File?) {
        if (done) {
            file?.delete()
            return
        }
        done = true
        release()
        Log.i(HmAssistService.TAG, "screen share ended: $outcome")
        AssistBus.screenShared(outcome, file)
        stopSelf()
    }

    private fun release() {
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        runCatching { projection?.stop() }
        projection = null
        worker?.removeCallbacksAndMessages(null)
        worker = null
        thread?.quitSafely()
        thread = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        finish(ScreenShareFlow.Outcome.CANCELLED, null)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (!done) {
            done = true
            release()
            AssistBus.screenShared(ScreenShareFlow.Outcome.CANCELLED, null)
        }
        super.onDestroy()
    }

    private fun goForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.assist_screen_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.assist_screen_channel_description)
                    setShowBadge(false)
                },
            )
        }
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, AssistScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_mobile_push)
            .setContentTitle(getString(R.string.assist_screen_notification_title))
            .setContentText(getString(R.string.assist_screen_notification_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.assist_screen_stop), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val ACTION_STOP = "com.hermesagent.hermes_android.assist.STOP_SCREEN_SHARE"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_ID = "hermes_assist_screen"
        private const val NOTIFICATION_ID = 4706
        private const val MAX_EDGE = 1600
        private const val SETTLE_MS = 450L
        private const val TIMEOUT_MS = 5_000L

        /** Only call with the result of [MediaProjectionManager.createScreenCaptureIntent]. */
        fun start(context: Context, resultCode: Int, data: Intent): Boolean = try {
            val intent = Intent(context, AssistScreenShareService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
            true
        } catch (e: RuntimeException) {
            Log.w(HmAssistService.TAG, "screen share service refused", e)
            false
        }

        /** Stops a running share; onDestroy releases the projection. */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AssistScreenShareService::class.java)) }
        }
    }
}
