package com.hermesagent.hermes_android

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.CalendarContract.Instances
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Executes requests of the host's hermes-mobile-device-access protocol
 * (protocol_version 2; see docs/device-tools.md). The Dart side claims a
 * request from the host, calls [execute], and posts the returned map as the
 * request's result. Every result is `{"status": "succeeded"|"unavailable"|
 * "failed", ...}`; failures carry `code` and a human `error`, never data.
 */
internal class DeviceBridge(
    private val context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val access = DeviceAccess(context)
    private val alarms = DeviceAlarms(context, clock, zone)
    private val ledger = context.getSharedPreferences("device_bridge_ledger", Context.MODE_PRIVATE)

    fun capabilities(): Map<String, Any?> = access.capabilities()

    suspend fun execute(requestId: String, operation: String, arguments: Map<String, Any?>): Map<String, Any?> {
        val source = SOURCES[operation]
            ?: return unavailable("unsupported", "This Android phone does not support $operation.")
        // A write the phone already did (its result was lost on the way to the
        // host and the request was claimed again) answers from the ledger.
        if (operation in WRITES) done(requestId)?.let { return it }
        if (!access.enabled(source)) {
            return unavailable("disabled", "${source.label} is turned off in Hermes Device access on the phone.")
        }
        val result = try {
            if (!access.available(source)) {
                unavailable("unavailable", "${source.label} is not available on this phone.")
            } else if (!access.granted(source)) {
                unavailable("permission_denied", "Android has not granted ${source.label} to Hermes, or it was revoked.")
            } else withContext(Dispatchers.IO) { succeeded(run(operation, arguments)) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: SecurityException) {
            unavailable("permission_denied", "Android has not granted ${source.label} to Hermes, or it was revoked.")
        } catch (e: IllegalArgumentException) {
            failed(e.message ?: "Invalid arguments.", "invalid_arguments")
        } catch (e: Unavailable) {
            unavailable("unavailable", e.message ?: "${source.label} is not available right now.")
        } catch (_: Exception) {
            failed("${source.label} failed on the phone.")
        }
        if (operation in WRITES && result["status"] == "succeeded") remember(requestId, result)
        return result
    }

    /**
     * Undoes a write whose result the host refused (the request expired or
     * was cancelled while the phone ran it), so the agent's "expired" stays true.
     */
    fun rollback(requestId: String) {
        val result = done(requestId) ?: return
        ledger.edit().remove(requestId).apply()
        val created = (result["alarm"] as? Map<*, *>)?.get("id") as? String
        if (created != null) alarms.cancel(created)
    }

    private suspend fun run(operation: String, a: Map<String, Any?>): Map<String, Any?> = when (operation) {
        "calendar.events" -> calendarEvents(a)
        "contacts.search" -> contactsSearch(a)
        "location.current" -> location()
        "health.summary" -> healthSummary(a)
        "alarms.list" -> mapOf("alarms" to alarms.list())
        "alarms.create" -> mapOf("alarm" to alarms.create(a))
        "timers.start" -> mapOf("alarm" to alarms.startTimer(a))
        "alarms.cancel" -> {
            val id = a["id"] as? String ?: throw IllegalArgumentException("Cancelling needs an alarm id.")
            if (!alarms.cancel(id)) throw IllegalArgumentException("No alarm or timer with this id is set.")
            mapOf("cancelled" to id)
        }
        else -> throw IllegalArgumentException("Unsupported operation.")
    }

    // ── Calendar ────────────────────────────────────────────────────────

    private fun calendarEvents(a: Map<String, Any?>): Map<String, Any?> {
        val start = instant(a["start"], "start")
        val end = instant(a["end"], "end")
        require(end.isAfter(start)) { "end must be after start." }
        require(Duration.between(start, end) <= Duration.ofDays(31)) { "A calendar range is at most 31 days." }
        val shared = access.visibleCalendars().associate { it["id"] as String to it["title"] as String }
        val requested = (a["calendar_ids"] as? List<*>)?.map { it as? String ?: "" } ?: shared.keys.toList()
        require(requested.all(shared::containsKey)) { "One or more calendars are not shared." }
        val events = mutableListOf<Map<String, Any?>>()
        var truncated = false
        if (requested.isNotEmpty()) {
            val uri = Instances.CONTENT_URI.buildUpon()
                .appendPath(start.toEpochMilli().toString()).appendPath(end.toEpochMilli().toString()).build()
            val selection = "${Instances.CALENDAR_ID} IN (${requested.joinToString(",") { "?" }})"
            context.contentResolver.query(uri,
                arrayOf(Instances.EVENT_ID, Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY,
                    Instances.CALENDAR_ID, Instances.EVENT_LOCATION),
                selection, requested.toTypedArray(), "${Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext()) {
                    if (events.size == MAX_EVENTS) { truncated = true; break }
                    val allDay = c.getInt(4) == 1
                    val calendar = c.getLong(5).toString()
                    events += mapOf(
                        "id" to "${c.getLong(0)}:${c.getLong(2)}",
                        "title" to (c.getString(1) ?: "").take(300),
                        "start" to if (allDay) utcDate(c.getLong(2)) else iso(c.getLong(2)),
                        "end" to if (allDay) utcDate(c.getLong(3)) else iso(c.getLong(3)),
                        "all_day" to allDay,
                        "calendar_id" to calendar,
                        "calendar" to shared[calendar],
                        "location" to c.getString(6)?.take(300)?.ifBlank { null },
                    )
                }
            } ?: throw Unavailable("The calendar provider is not available.")
        }
        return mapOf("events" to events, "truncated" to truncated, "time_zone" to zone().id)
    }

    // ── Contacts ────────────────────────────────────────────────────────

    private fun contactsSearch(a: Map<String, Any?>): Map<String, Any?> {
        val query = (a["query"] as? String)?.trim().orEmpty()
        require(query.length in 1..200) { "A contacts search needs a name, email address or phone number." }
        val limit = (a["limit"] as? Number)?.toInt() ?: 5
        require(limit in 1..10) { "limit is 1 to 10." }
        val fields = (a["fields"] as? List<*>)?.map { it as? String ?: "" } ?: CONTACT_FIELDS
        require(fields.all { it in CONTACT_FIELDS }) { "One or more contact details are not shared." }
        val resolver = context.contentResolver
        val digits = query.count(Char::isDigit)
        val (uri, column) = when {
            '@' in query -> Email.CONTENT_FILTER_URI.buildUpon().appendPath(query).build() to Email.CONTACT_ID
            digits >= 3 && query.all { it.isDigit() || it in "+-() ." } ->
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(query).build() to
                    ContactsContract.PhoneLookup._ID
            else -> ContactsContract.Contacts.CONTENT_FILTER_URI.buildUpon().appendPath(query).build() to
                ContactsContract.Contacts._ID
        }
        val ids = LinkedHashSet<Long>()
        resolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
            while (ids.size < limit && c.moveToNext()) ids += c.getLong(0)
        } ?: throw Unavailable("The contacts provider is not available.")
        val contacts = ids.mapNotNull { id ->
            val name = resolver.query(ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY), "${ContactsContract.Contacts._ID}=?",
                arrayOf(id.toString()), null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                ?: return@mapNotNull null
            val out = linkedMapOf<String, Any?>("id" to id.toString(), "name" to name.take(200))
            if ("phone" in fields) out["phones"] = details(Phone.CONTENT_URI, Phone.CONTACT_ID, Phone.NUMBER,
                Phone.TYPE, Phone.LABEL, id) { type, label -> Phone.getTypeLabel(context.resources, type, label) }
                .map { mapOf("label" to it.first, "number" to it.second) }
            if ("email" in fields) out["emails"] = details(Email.CONTENT_URI, Email.CONTACT_ID, Email.ADDRESS,
                Email.TYPE, Email.LABEL, id) { type, label -> Email.getTypeLabel(context.resources, type, label) }
                .map { mapOf("label" to it.first, "address" to it.second) }
            out
        }
        return mapOf("contacts" to contacts)
    }

    private fun details(
        uri: Uri, contactColumn: String, valueColumn: String, typeColumn: String, labelColumn: String, id: Long,
        typeLabel: (Int, String?) -> CharSequence,
    ): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(uri, arrayOf(valueColumn, typeColumn, labelColumn), "$contactColumn=?",
            arrayOf(id.toString()), null)?.use { c ->
            while (out.size < 10 && c.moveToNext()) {
                val value = c.getString(0)?.take(200) ?: continue
                if (out.none { it.second == value }) out += typeLabel(c.getInt(1), c.getString(2)).toString() to value
            }
        }
        return out
    }

    // ── Location ────────────────────────────────────────────────────────

    private suspend fun location(): Map<String, Any?> {
        val manager = context.getSystemService(LocationManager::class.java)
            ?: throw Unavailable("Location is not available on this phone.")
        if (Build.VERSION.SDK_INT >= 28 && !manager.isLocationEnabled) {
            throw Unavailable("Location is turned off in Android settings.")
        }
        val provider = if (Build.VERSION.SDK_INT >= 31 && manager.hasProvider(LocationManager.FUSED_PROVIDER))
            LocationManager.FUSED_PROVIDER else LocationManager.NETWORK_PROVIDER
        val now = clock()
        val fresh = if (Build.VERSION.SDK_INT >= 30 && manager.isProviderEnabled(provider)) {
            withTimeoutOrNull(LOCATION_TIMEOUT_MS) { currentLocation(manager, provider) }
        } else null
        val fix = fresh ?: listOf(provider, LocationManager.NETWORK_PROVIDER).distinct()
            .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .filter { now - it.time in 0..MAX_LOCATION_AGE_MS }
            .maxByOrNull { it.time }
            ?: throw Unavailable("No recent approximate location is available; open a map app or try again outdoors.")
        return mapOf(
            "latitude" to DeviceAccess.roundedCoordinate(fix.latitude),
            "longitude" to DeviceAccess.roundedCoordinate(fix.longitude),
            "accuracy_m" to maxOf(fix.accuracy.toDouble(), 1000.0),
            "timestamp" to iso(fix.time),
            "precision" to "approximate",
        )
    }

    @androidx.annotation.RequiresApi(30)
    @Suppress("MissingPermission") // Checked by DeviceAccess.granted before run().
    private suspend fun currentLocation(manager: LocationManager, provider: String): Location? =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            manager.getCurrentLocation(provider, signal, context.mainExecutor) { continuation.resume(it) }
        }

    // ── Health Connect ──────────────────────────────────────────────────

    private suspend fun healthSummary(a: Map<String, Any?>): Map<String, Any?> {
        if (Build.VERSION.SDK_INT < 34) throw Unavailable("Health Connect needs Android 14 or later.")
        val start = instant(a["start"], "start")
        val end = instant(a["end"], "end")
        val metrics = (a["metrics"] as? List<*>)?.map { it as? String ?: "" } ?: HEALTH_METRICS
        require(metrics.isNotEmpty() && metrics.all { it in HEALTH_METRICS }) {
            "Only steps are shared from Health Connect on this phone."
        }
        val buckets = healthBuckets(start, end, a["interval"] as? String, zone())
        val series = buckets.map { (from, to) -> PlatformHealth.steps(context, from, to) }
        val known = series.filterNotNull()
        return mapOf(
            "interval" to healthInterval(start, end, a["interval"] as? String),
            "time_zone" to zone().id,
            "buckets" to buckets.map { (from, to) -> mapOf("start" to iso(from.toEpochMilli()), "end" to iso(to.toEpochMilli())) },
            "metrics" to mapOf("steps" to if (known.isEmpty()) null else mapOf(
                "unit" to "count", "total" to known.sum(), "series" to series,
            )),
            "source" to "health_connect",
        )
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private fun iso(ms: Long) = OffsetDateTime.ofInstant(Instant.ofEpochMilli(ms), zone())
        .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun utcDate(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.of("UTC")).toLocalDate().toString()

    private fun done(requestId: String): Map<String, Any?>? {
        prune()
        val raw = ledger.getString(requestId, null) ?: return null
        return runCatching { jsonToMap(JSONObject(raw).getJSONObject("result")) }.getOrNull()
    }

    private fun remember(requestId: String, result: Map<String, Any?>) {
        ledger.edit().putString(requestId, JSONObject().put("t", clock()).put("result", JSONObject(result)).toString()).apply()
    }

    private fun prune() {
        val cutoff = clock() - LEDGER_MS
        val stale = ledger.all.filter { (_, v) ->
            runCatching { JSONObject(v as String).getLong("t") < cutoff }.getOrDefault(true)
        }.keys
        if (stale.isNotEmpty()) ledger.edit().apply { stale.forEach(::remove) }.apply()
    }

    class Unavailable(message: String) : Exception(message)

    companion object {
        val HEALTH_METRICS = listOf("steps")
        val CONTACT_FIELDS = listOf("email", "phone")
        val SOURCES = mapOf(
            "calendar.events" to DeviceSource.CALENDAR,
            "contacts.search" to DeviceSource.CONTACTS,
            "location.current" to DeviceSource.LOCATION,
            "health.summary" to DeviceSource.HEALTH,
            "alarms.list" to DeviceSource.ALARM,
            "alarms.create" to DeviceSource.ALARM,
            "timers.start" to DeviceSource.ALARM,
            "alarms.cancel" to DeviceSource.ALARM,
        )
        val WRITES = setOf("alarms.create", "timers.start", "alarms.cancel")
        private const val MAX_EVENTS = 200
        private const val LOCATION_TIMEOUT_MS = 10_000L
        private const val MAX_LOCATION_AGE_MS = 300_000L
        private const val LEDGER_MS = 86_400_000L

        fun succeeded(data: Map<String, Any?>): Map<String, Any?> =
            linkedMapOf<String, Any?>("status" to "succeeded", "observed_at" to Instant.now().toString()) + data
        fun unavailable(code: String, error: String): Map<String, Any?> =
            mapOf("status" to "unavailable", "code" to code, "error" to error)
        fun failed(error: String, code: String = "failed"): Map<String, Any?> =
            mapOf("status" to "failed", "code" to code, "error" to error)

        internal fun instant(value: Any?, name: String): Instant = try {
            OffsetDateTime.parse(value as String).toInstant()
        } catch (_: Exception) {
            throw IllegalArgumentException("$name is an ISO 8601 date and time with timezone.")
        }

        internal fun healthInterval(start: Instant, end: Instant, interval: String?): String =
            interval ?: if (Duration.between(start, end) <= Duration.ofDays(92)) "day" else "week"

        /** Buckets aligned to the interval in [zone], clipped to [start, end). */
        internal fun healthBuckets(start: Instant, end: Instant, interval: String?, zone: ZoneId): List<Pair<Instant, Instant>> {
            require(end.isAfter(start)) { "end must be after start." }
            val span = Duration.between(start, end)
            val unit = healthInterval(start, end, interval)
            val limit = when (unit) {
                "hour" -> Duration.ofDays(4)
                "day" -> Duration.ofDays(92)
                "week", "month" -> Duration.ofDays(731)
                else -> throw IllegalArgumentException("interval is hour, day, week or month.")
            }
            require(span <= limit) { "The range is too long for interval $unit." }
            val first = start.atZone(zone).let {
                when (unit) {
                    "hour" -> it.truncatedTo(ChronoUnit.HOURS)
                    "day" -> it.truncatedTo(ChronoUnit.DAYS)
                    "week" -> it.truncatedTo(ChronoUnit.DAYS).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    else -> it.truncatedTo(ChronoUnit.DAYS).withDayOfMonth(1)
                }
            }
            val out = mutableListOf<Pair<Instant, Instant>>()
            var cursor: ZonedDateTime = first
            while (cursor.toInstant().isBefore(end)) {
                val next = when (unit) {
                    "hour" -> cursor.plusHours(1)
                    "day" -> cursor.plusDays(1)
                    "week" -> cursor.plusWeeks(1)
                    else -> cursor.plusMonths(1)
                }
                out += maxOf(cursor.toInstant(), start) to minOf(next.toInstant(), end)
                cursor = next
            }
            return out
        }

        internal fun jsonToMap(o: JSONObject): Map<String, Any?> =
            o.keys().asSequence().associateWith { jsonValue(o.get(it)) }

        private fun jsonValue(v: Any?): Any? = when (v) {
            JSONObject.NULL -> null
            is JSONObject -> jsonToMap(v)
            is JSONArray -> (0 until v.length()).map { jsonValue(v.get(it)) }
            is Int -> v.toLong()
            else -> v
        }
    }
}

/**
 * Alarms and timers the host set on this phone. They ring as alarm-category
 * notifications on the alarm audio stream (heard in Silent mode; Do Not Disturb
 * lets alarms through by default), survive reboots and app updates, and
 * reschedule when exact-alarm access is granted again.
 */
internal class DeviceAlarms(
    private val context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val prefs = context.getSharedPreferences("device_alarms", Context.MODE_PRIVATE)

    fun list(): List<Map<String, Any?>> = load().map(::public)

    fun create(a: Map<String, Any?>): Map<String, Any?> {
        val label = label(a)
        val at = a["at"]
        val time = a["time"] as? String
        require((at == null) != (time == null)) { "An alarm needs either at or time, not both." }
        val weekdays = (a["weekdays"] as? List<*>)?.map { (it as? String)?.lowercase() ?: "" }
        if (weekdays != null) {
            require(time != null) { "weekdays repeats an alarm set with time." }
            require(weekdays.isNotEmpty() && weekdays.all { it in WEEKDAYS }) { "weekdays lists days such as monday." }
        }
        val alarm = JSONObject().put("id", newId()).put("kind", "alarm").put("label", label)
        if (at != null) {
            val fire = DeviceBridge.instant(at, "at").toEpochMilli()
            require(fire > clock()) { "at must be in the future." }
            require(fire - clock() <= MAX_AHEAD_MS) { "at is at most a year ahead." }
            alarm.put("fire_at", fire)
        } else {
            val local = parseTime(time!!)
            alarm.put("time", time)
            if (weekdays != null) alarm.put("weekdays", JSONArray(weekdays.distinct()))
            alarm.put("fire_at", nextOccurrence(local, weekdays, clock(), zone()))
        }
        return add(alarm)
    }

    fun startTimer(a: Map<String, Any?>): Map<String, Any?> {
        val seconds = (a["duration_seconds"] as? Number)?.toDouble()
        require(seconds != null && seconds in 1.0..86_400.0) { "A timer needs duration_seconds between 1 and 86400." }
        val alarm = JSONObject().put("id", newId()).put("kind", "timer").put("label", label(a))
            .put("duration_seconds", seconds).put("fire_at", clock() + (seconds * 1000).toLong())
        return add(alarm)
    }

    fun cancel(id: String): Boolean {
        val all = load()
        val alarm = all.firstOrNull { it.getString("id") == id } ?: return false
        manager()?.cancel(fireIntent(alarm.getString("id")))
        context.getSystemService(NotificationManager::class.java)?.cancel(notificationId(id))
        save(all.filter { it !== alarm })
        return true
    }

    fun cancelAll() {
        load().forEach { manager()?.cancel(fireIntent(it.getString("id"))) }
        save(emptyList())
    }

    /** After a reboot, update, clock change or regained exact-alarm access. */
    fun rescheduleAll() {
        val now = clock()
        val kept = mutableListOf<JSONObject>()
        for (alarm in load()) {
            if (alarm.has("weekdays")) {
                alarm.put("fire_at", nextOccurrence(parseTime(alarm.getString("time")), weekdays(alarm), now, zone()))
            } else if (alarm.getLong("fire_at") < now - MISSED_GRACE_MS) {
                continue // A one-off alarm that passed while the phone was off is dropped, not rung late.
            }
            kept += alarm
        }
        save(kept)
        kept.forEach { runCatching { schedule(it) } }
    }

    /** The alarm rang: ring it, then reschedule a repeating one or forget a one-off. */
    fun fired(id: String): JSONObject? {
        val all = load()
        val alarm = all.firstOrNull { it.getString("id") == id } ?: return null
        if (alarm.has("weekdays")) {
            alarm.put("fire_at", nextOccurrence(parseTime(alarm.getString("time")), weekdays(alarm), clock() + 60_000, zone()))
            save(all)
            runCatching { schedule(alarm) }
        } else {
            save(all.filter { it !== alarm })
        }
        return alarm
    }

    fun snooze(label: String) {
        val alarm = JSONObject().put("id", newId()).put("kind", "alarm").put("label", label)
            .put("fire_at", clock() + SNOOZE_MS).put("snoozed", true)
        runCatching { add(alarm) }
    }

    private fun add(alarm: JSONObject): Map<String, Any?> {
        val all = load()
        require(all.size < MAX_ALARMS) { "At most $MAX_ALARMS Hermes alarms and timers can be set." }
        schedule(alarm) // Throws SecurityException when exact-alarm access was revoked.
        save(all + alarm)
        return public(alarm)
    }

    private fun schedule(alarm: JSONObject) {
        val manager = manager() ?: throw DeviceBridge.Unavailable("Alarms are not available on this phone.")
        if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) {
            throw SecurityException("exact alarms not allowed")
        }
        val show = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        manager.setAlarmClock(AlarmManager.AlarmClockInfo(alarm.getLong("fire_at"), show), fireIntent(alarm.getString("id")))
    }

    private fun fireIntent(id: String) = PendingIntent.getBroadcast(context, 0,
        Intent(context, DeviceAlarmReceiver::class.java).setAction(DeviceAlarmReceiver.ACTION_FIRE)
            .setData(Uri.parse("hermes-alarm:$id")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun manager() = context.getSystemService(AlarmManager::class.java)

    private fun public(alarm: JSONObject): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>(
            "id" to alarm.getString("id"),
            "kind" to alarm.getString("kind"),
            "label" to alarm.optString("label").ifEmpty { null },
            "state" to "scheduled",
            "fire_at" to OffsetDateTime.ofInstant(Instant.ofEpochMilli(alarm.getLong("fire_at")), zone())
                .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
        if (alarm.has("time")) out["time"] = alarm.getString("time")
        if (alarm.has("weekdays")) out["weekdays"] = weekdays(alarm)
        if (alarm.has("duration_seconds")) out["duration_seconds"] = alarm.getDouble("duration_seconds")
        return out
    }

    private fun load(): List<JSONObject> = runCatching {
        val array = JSONArray(prefs.getString(KEY, "[]"))
        (0 until array.length()).map { array.getJSONObject(it) }
    }.getOrDefault(emptyList())

    private fun save(all: List<JSONObject>) {
        prefs.edit().putString(KEY, JSONArray(all).toString()).commit()
    }

    private fun label(a: Map<String, Any?>): String {
        val label = a["label"]
        require(label == null || (label is String && label.length <= 100)) { "A label is at most 100 characters." }
        return (label as? String)?.trim().orEmpty()
    }

    private fun newId() = UUID.randomUUID().toString()

    companion object {
        private const val KEY = "alarms"
        private const val MAX_ALARMS = 32
        private const val MAX_AHEAD_MS = 366L * 86_400_000L
        private const val MISSED_GRACE_MS = 10 * 60_000L
        const val SNOOZE_MS = 10 * 60_000L
        val WEEKDAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")

        fun notificationId(id: String) = 0x4800_0000 or (id.hashCode() and 0x00FF_FFFF)

        internal fun parseTime(time: String): LocalTime {
            val parts = time.split(":")
            require(parts.size == 2 && parts.all { it.length == 2 && it.all(Char::isDigit) } &&
                parts[0].toInt() <= 23 && parts[1].toInt() <= 59) { "time is a 24-hour HH:MM time." }
            return LocalTime.of(parts[0].toInt(), parts[1].toInt())
        }

        private fun weekdays(alarm: JSONObject): List<String>? = alarm.optJSONArray("weekdays")?.let { a ->
            (0 until a.length()).map { a.getString(it) }
        }

        /** The next time [time] occurs after [now] in [zone], on one of [weekdays] when given. */
        internal fun nextOccurrence(time: LocalTime, weekdays: List<String>?, now: Long, zone: ZoneId): Long {
            val from = Instant.ofEpochMilli(now).atZone(zone)
            val days = weekdays?.map { DayOfWeek.valueOf(it.uppercase()) }?.toSet()
            var date: LocalDate = from.toLocalDate()
            repeat(8) {
                val candidate = ZonedDateTime.of(date, time, zone)
                if (candidate.isAfter(from) && (days == null || candidate.dayOfWeek in days)) {
                    return candidate.toInstant().toEpochMilli()
                }
                date = date.plusDays(1)
            }
            throw IllegalArgumentException("No next occurrence.")
        }
    }
}

/** Rings host alarms and keeps them scheduled across reboots, updates and permission changes. */
class DeviceAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val access = DeviceAccess(context)
        val alarms = DeviceAlarms(context)
        when (intent.action) {
            ACTION_FIRE -> {
                val id = intent.data?.schemeSpecificPart ?: return
                val alarm = alarms.fired(id) ?: return
                if (!access.enabled(DeviceSource.ALARM)) return
                ring(context, id, alarm.optString("label"), alarm.optString("kind"))
            }
            ACTION_SNOOZE -> {
                val id = intent.data?.schemeSpecificPart ?: return
                context.getSystemService(NotificationManager::class.java)?.cancel(DeviceAlarms.notificationId(id))
                if (access.enabled(DeviceSource.ALARM)) alarms.snooze(intent.getStringExtra(EXTRA_LABEL).orEmpty())
            }
            ACTION_DISMISS -> {
                val id = intent.data?.schemeSpecificPart ?: return
                context.getSystemService(NotificationManager::class.java)?.cancel(DeviceAlarms.notificationId(id))
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED, AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                if (access.enabled(DeviceSource.ALARM)) alarms.rescheduleAll()
            }
        }
    }

    private fun ring(context: Context, id: String, label: String, kind: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            manager.deleteNotificationChannel("device_alarm") // Earlier builds' channel used the notification sound.
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Hermes alarms and timers",
                NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
                setBypassDnd(true)
            })
            Notification.Builder(context, CHANNEL)
        } else Notification.Builder(context)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM).build())
            .setPriority(Notification.PRIORITY_MAX)
        fun action(action: String, title: String) = Notification.Action.Builder(null, title,
            PendingIntent.getBroadcast(context, 0, Intent(context, DeviceAlarmReceiver::class.java)
                .setAction(action).setData(Uri.parse("hermes-alarm:$id")).putExtra(EXTRA_LABEL, label),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        val title = label.ifBlank { if (kind == "timer") "Hermes timer" else "Hermes alarm" }
        val notification = builder.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(if (kind == "timer") "Timer finished" else "Alarm")
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
            .addAction(action(ACTION_SNOOZE, "Snooze 10 min"))
            .addAction(action(ACTION_DISMISS, "Dismiss"))
            .build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        manager.notify(DeviceAlarms.notificationId(id), notification)
    }

    companion object {
        const val ACTION_FIRE = "com.hermesagent.hermes_android.device_alarm.FIRE"
        const val ACTION_SNOOZE = "com.hermesagent.hermes_android.device_alarm.SNOOZE"
        const val ACTION_DISMISS = "com.hermesagent.hermes_android.device_alarm.DISMISS"
        const val EXTRA_LABEL = "label"
        const val CHANNEL = "device_alarm_ring"
    }
}
