package com.hermesagent.hermes_android.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * One current fix, foreground only. The app never asks for ACCESS_BACKGROUND_LOCATION, so a
 * request that arrives while z0 Agent is not on screen is answered "unavailable", as Android
 * would refuse it anyway.
 */
internal class DeviceLocation(private val context: Context) {
    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun current(foreground: Boolean, timeoutMillis: Long = 15_000): Map<String, Any?> {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = fine || granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!coarse) {
            throw DeviceFailure.unavailable("permission_denied", "Allow location access in Android Settings.", "app")
        }
        if (!foreground) {
            throw DeviceFailure.unavailable("background_restricted",
                "Open z0 Agent for a fresh location. Background location is not enabled.")
        }
        val manager = context.getSystemService(LocationManager::class.java)
            ?: throw DeviceFailure.unavailable("location_unavailable", "This device has no location service.")
        if (!LocationManagerCompat.isLocationEnabled(manager)) {
            throw DeviceFailure.unavailable("location_disabled", "Turn on Location in Android Settings.", "location")
        }
        val providers = manager.getProviders(true)
        val provider = when {
            fine && LocationManager.GPS_PROVIDER in providers -> LocationManager.GPS_PROVIDER
            LocationManager.NETWORK_PROVIDER in providers -> LocationManager.NETWORK_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in providers -> LocationManager.FUSED_PROVIDER
            else -> providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
        } ?: throw DeviceFailure.unavailable("location_disabled", "Turn on Location in Android Settings.", "location")

        val found = AtomicReference<Location?>()
        val latch = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        val cancel = CancellationSignal()
        var listener: LocationListener? = null
        main.post {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.getCurrentLocation(provider, cancel, context.mainExecutor) { found.set(it); latch.countDown() }
            } else {
                listener = LocationListener { found.set(it); latch.countDown() }
                @Suppress("DEPRECATION")
                manager.requestSingleUpdate(provider, listener!!, Looper.getMainLooper())
            }
        }
        val arrived = latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
        cancel.cancel()
        listener?.let { l -> main.post { manager.removeUpdates(l) } }
        var fix = found.get()
        var stale = false
        if (!arrived || fix == null) {
            // A recent last-known fix is better than nothing; its timestamp says how old it is.
            fix = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            stale = true
            if (fix == null) throw DeviceFailure.unavailable("location_timeout", "Location could not be refreshed in time.")
        }
        return buildMap {
            put("latitude", fix.latitude)
            put("longitude", fix.longitude)
            put("accuracy_m", if (fix.hasAccuracy()) fix.accuracy.toDouble() else null)
            put("altitude_m", if (fix.hasAltitude()) fix.altitude else null)
            put("timestamp", DeviceTime.format(Instant.ofEpochMilli(fix.time)))
            put("provider", fix.provider)
            put("precise", fine)
            put("stale", stale)
        }
    }
}
