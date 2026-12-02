package com.hermesagent.hermes_android

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.health.connect.AggregateRecordsRequest
import android.health.connect.AggregateRecordsResponse
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.TimeInstantRangeFilter
import android.health.connect.datatypes.StepsRecord
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.provider.CalendarContract
import android.provider.Settings
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.Instant
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The five on-device sources. Each maps to one grant of the host's
 * hermes-mobile-device-access protocol (see docs/device-tools.md).
 */
internal enum class DeviceSource(val label: String, val grant: String, val permission: String? = null) {
    HEALTH("Health Connect steps", "health.read", "android.permission.health.READ_STEPS"),
    CALENDAR("Calendar", "calendar.read", Manifest.permission.READ_CALENDAR),
    CONTACTS("Contacts", "contacts.read", Manifest.permission.READ_CONTACTS),
    LOCATION("Approximate location", "location.read", Manifest.permission.ACCESS_COARSE_LOCATION),
    ALARM("Exact alarms", "alarms.manage"),
}

internal class DeviceAccess(private val context: Context) {
    private val prefs = context.getSharedPreferences("device_access", Context.MODE_PRIVATE)
    fun enabled(source: DeviceSource) = prefs.getBoolean(source.name, false)
    fun setEnabled(source: DeviceSource, value: Boolean) {
        prefs.edit().putBoolean(source.name, value).apply()
        // Turning alarms off removes every alarm and timer the host set.
        if (source == DeviceSource.ALARM && !value) DeviceAlarms(context).cancelAll()
    }

    fun available(source: DeviceSource): Boolean = when (source) {
        DeviceSource.HEALTH -> Build.VERSION.SDK_INT >= 34 && PlatformHealth.available(context)
        DeviceSource.LOCATION -> context.getSystemService(LocationManager::class.java) != null
        DeviceSource.ALARM -> context.getSystemService(AlarmManager::class.java) != null
        else -> true
    }

    fun granted(source: DeviceSource): Boolean = when (source) {
        DeviceSource.ALARM -> {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val notifications = context.getSystemService(NotificationManager::class.java)
            alarms != null && (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) &&
                notifications?.areNotificationsEnabled() == true
        }
        else -> context.checkSelfPermission(requireNotNull(source.permission)) == PackageManager.PERMISSION_GRANTED
    }

    /** On, supported and allowed by Android right now: the only state that is shared with a host. */
    fun usable(source: DeviceSource): Boolean =
        enabled(source) && runCatching { available(source) && granted(source) }.getOrDefault(false)

    /**
     * What this phone offers the host: grants plus the scope the host checks
     * requests against. Only usable sources appear, so a source that is off,
     * unsupported, denied or revoked is withdrawn on the next registration.
     */
    fun capabilities(): Map<String, Any?> {
        val usable = DeviceSource.entries.filter(::usable)
        val calendars = if (DeviceSource.CALENDAR in usable) visibleCalendars() else emptyList()
        val grants = usable.map { it.grant }.filter { it != "calendar.read" || calendars.isNotEmpty() }
        return mapOf(
            "grants" to grants,
            "scope" to mapOf(
                "calendar_ids" to calendars.map { it["id"] },
                "calendars" to calendars,
                "health_metrics" to if (DeviceSource.HEALTH in usable) DeviceBridge.HEALTH_METRICS else emptyList(),
                "health_write_metrics" to emptyList<String>(),
                "contact_fields" to if (DeviceSource.CONTACTS in usable) DeviceBridge.CONTACT_FIELDS else emptyList(),
            ),
            "features" to emptyList<String>(),
            "device_name" to "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(128),
        )
    }

    /** Synced calendars the user shows in their calendar app; read-only from the host's view. */
    fun visibleCalendars(): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        try {
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
                "${CalendarContract.Calendars.VISIBLE}=1", null, CalendarContract.Calendars._ID,
            )?.use { cursor ->
                while (out.size < 128 && cursor.moveToNext()) {
                    out += mapOf("id" to cursor.getLong(0).toString(),
                        "title" to (cursor.getString(1) ?: "Calendar").take(300), "writable" to false)
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        }
        return out
    }

    companion object {
        internal fun roundedCoordinate(value: Double) = Math.round(value * 100) / 100.0
    }
}

// Keep platform Health Connect types out of paths used on API 24–33.
@RequiresApi(34)
internal object PlatformHealth {
    fun available(context: Context) = context.getSystemService(HealthConnectManager::class.java) != null

    /** Total steps in [start, end), or null when Health Connect holds no records there. */
    suspend fun steps(context: Context, start: Instant, end: Instant): Long? = suspendCancellableCoroutine { continuation ->
        val manager = requireNotNull(context.getSystemService(HealthConnectManager::class.java))
        val period = TimeInstantRangeFilter.Builder().setStartTime(start).setEndTime(end).build()
        val metric = StepsRecord.STEPS_COUNT_TOTAL
        manager.aggregate(AggregateRecordsRequest.Builder<Long>(period).addAggregationType(metric).build(),
            context.mainExecutor, object : OutcomeReceiver<AggregateRecordsResponse<Long>, HealthConnectException> {
                override fun onResult(result: AggregateRecordsResponse<Long>) {
                    continuation.resume(result.get(metric))
                }

                override fun onError(error: HealthConnectException) {
                    continuation.resumeWithException(
                        if (error.errorCode == HealthConnectException.ERROR_SECURITY) SecurityException(error)
                        else error
                    )
                }
            })
    }
}

/**
 * Backend of Settings → Device access. The page itself is Flutter
 * (HmDeviceAccessScreen) so it follows the app theme and has the shared top
 * bar with back; this class keeps the native state, toggle and permission
 * logic and serves it over [CHANNEL].
 */
internal class DeviceAccessSettings(
    private val activity: Activity,
    private val launchPermission: (permission: String, done: () -> Unit) -> Unit,
) {
    private val access = DeviceAccess(activity)
    // The former DeviceAccessActivity kept "already asked" in getPreferences(),
    // whose file is named after that activity. Reuse it so returning users keep it.
    private val asked = activity.getSharedPreferences("DeviceAccessActivity", Context.MODE_PRIVATE)

    fun state(source: DeviceSource): String =
        if (!access.enabled(source)) "Off"
        else try {
            if (!access.available(source)) "Unavailable on this device"
            else if (access.granted(source)) "Permission granted"
            else "Permission denied or not yet granted"
        } catch (_: Exception) { "Unavailable on this device" }

    /** One entry per source, in [DeviceSource] order. */
    fun states(): List<Map<String, Any>> = DeviceSource.entries.map { source ->
        val state = state(source)
        val enabled = access.enabled(source)
        val available = runCatching { access.available(source) }.getOrDefault(false)
        mapOf(
            "source" to source.name,
            "label" to source.label,
            "enabled" to enabled,
            "state" to state,
            "canRequest" to (enabled && available && state != "Permission granted"),
        )
    }

    fun setEnabled(source: DeviceSource, value: Boolean) = access.setEnabled(source, value)

    /** Opens the permission prompt or settings page; [done] runs once it is up or answered. */
    fun request(source: DeviceSource, done: (Boolean) -> Unit) {
        val packageUri = Uri.parse("package:${activity.packageName}")
        try {
            when (source) {
                DeviceSource.ALARM -> {
                    val alarms = activity.getSystemService(AlarmManager::class.java)
                    if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) {
                        activity.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri))
                    } else if (Build.VERSION.SDK_INT >= 33 &&
                        activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        launchPermission(Manifest.permission.POST_NOTIFICATIONS) { done(true) }
                        return
                    } else {
                        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
                    }
                }
                else -> {
                    val permission = requireNotNull(source.permission)
                    if (asked.getBoolean(permission, false) && !activity.shouldShowRequestPermissionRationale(permission)) {
                        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
                    } else {
                        asked.edit().putBoolean(permission, true).apply()
                        launchPermission(permission) { done(true) }
                        return
                    }
                }
            }
            done(true)
        } catch (_: RuntimeException) {
            done(false)
        }
    }

    companion object {
        const val CHANNEL = "com.hermesagent.hermes_android/device_access"
    }
}

/**
 * Serves Device access to Flutter: states, setEnabled, requestSource for the
 * settings page; capabilities, execute and rollback for the host bridge
 * (lib/core/services/device_bridge_service.dart).
 */
internal class DeviceAccessChannel(
    messenger: io.flutter.plugin.common.BinaryMessenger,
    private val settings: DeviceAccessSettings,
    private val bridge: DeviceBridge,
) {
    private val scope = kotlinx.coroutines.MainScope()
    private val channel = io.flutter.plugin.common.MethodChannel(messenger, DeviceAccessSettings.CHANNEL)

    init {
        channel.setMethodCallHandler { call, result ->
            val source = call.argument<String>("source")?.let { name ->
                DeviceSource.entries.firstOrNull { it.name == name }
            }
            when (call.method) {
                "states" -> try { result.success(settings.states()) }
                    catch (e: Exception) { result.error("unavailable", e.message, null) }
                "setEnabled" -> {
                    val value = call.argument<Boolean>("enabled")
                    if (source == null || value == null) result.error("bad_args", null, null)
                    else { settings.setEnabled(source, value); result.success(null) }
                }
                "requestSource" -> {
                    if (source == null) result.error("bad_args", null, null)
                    else settings.request(source) { ok -> result.success(ok) }
                }
                "capabilities" -> scope.launch {
                    try { result.success(bridge.capabilities()) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { result.error("unavailable", e.message, null) }
                }
                "execute" -> {
                    val id = call.argument<String>("id")
                    val operation = call.argument<String>("operation")
                    val arguments = call.argument<Map<String, Any?>>("arguments")
                    if (id == null || operation == null || arguments == null) result.error("bad_args", null, null)
                    else scope.launch {
                        try { result.success(bridge.execute(id, operation, arguments)) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { result.success(DeviceBridge.failed("Device access failed on the phone.")) }
                    }
                }
                "rollback" -> {
                    val id = call.argument<String>("id")
                    if (id == null) result.error("bad_args", null, null)
                    else { bridge.rollback(id); result.success(null) }
                }
                else -> result.notImplemented()
            }
        }
    }

    fun close() { channel.setMethodCallHandler(null); scope.cancel() }
}

class HealthPermissionRationaleActivity : android.app.Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        actionBar?.hide()
        setContentView(TextView(this).apply {
            setPadding(32, 32, 32, 32)
            padForSystemBars(this)
            text = "Hermes requests read-only access to step totals. " +
                "Device access defaults off. When you turn on Health Connect steps in Hermes settings, " +
                "the Hermes host you are connected to can ask for step totals while Hermes is open; " +
                "nothing is sent while the source is off. " +
                "You can turn it off in Hermes settings or revoke it in Health Connect at any time."
        })
    }
}

/** Adds the system-bar and cutout insets to [view]'s own padding (edge-to-edge). */
private fun padForSystemBars(view: android.view.View) {
    val base = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
    ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        v.setPadding(base[0] + bars.left, base[1] + bars.top, base[2] + bars.right, base[3] + bars.bottom)
        insets
    }
}
