package com.hermesagent.hermes_android.device

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.time.Duration
import java.time.Instant
import java.util.TimeZone

/** Calendar through Android's CalendarContract provider. Only calendars the user shared are read or written. */
internal class DeviceCalendar(private val context: Context) {
    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun requireRead() {
        if (!granted(Manifest.permission.READ_CALENDAR)) {
            throw DeviceFailure.unavailable("permission_denied", "Calendar access is not allowed. Allow Calendar for z0 Agent in Android Settings.", "app")
        }
    }

    /** Every calendar on the phone, for the sharing picker. */
    fun calendars(): List<Map<String, Any?>> {
        requireRead()
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.VISIBLE,
        )
        val out = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val level = c.getInt(3)
                out += mapOf(
                    "id" to c.getLong(0).toString(),
                    "title" to (c.getString(1) ?: "Calendar"),
                    "account" to c.getString(2),
                    "writable" to (level >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR),
                    "visible" to (c.getInt(4) == 1),
                )
            }
        }
        return out
    }

    fun events(arguments: Map<*, *>, shared: List<String>): Map<String, Any?> {
        requireRead()
        val start = DeviceTime.parse(arguments["start"], "start")
        val end = DeviceTime.parse(arguments["end"], "end")
        if (!end.isAfter(start)) throw DeviceFailure.invalid("end must be after start")
        if (Duration.between(start, end) > Duration.ofDays(31)) throw DeviceFailure.invalid("A calendar range is at most 31 days")
        val requested = arguments.stringList("calendar_ids") ?: shared
        if (!shared.containsAll(requested)) {
            throw DeviceFailure.unavailable("not_shared", "This calendar is no longer shared with this agent.")
        }
        if (requested.isEmpty()) return mapOf("events" to emptyList<Any>(), "calendar_ids" to emptyList<String>())
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, start.toEpochMilli())
            ContentUris.appendId(it, end.toEpochMilli())
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val selection = "${CalendarContract.Instances.CALENDAR_ID} IN (${requested.joinToString(",") { "?" }})"
        val events = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(uri, projection, selection, requested.toTypedArray(),
            "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext() && events.size < 500) {
                val allDay = c.getInt(5) == 1
                // All-day instances are stored at UTC midnight; report them as that day.
                val zone = if (allDay) java.time.ZoneOffset.UTC else java.time.ZoneId.systemDefault()
                events += mapOf(
                    "id" to c.getLong(0).toString(),
                    "calendar_id" to c.getLong(1).toString(),
                    "calendar" to c.getString(8),
                    "title" to (c.getString(2) ?: ""),
                    "start" to DeviceTime.format(Instant.ofEpochMilli(c.getLong(3)), zone),
                    "end" to DeviceTime.format(Instant.ofEpochMilli(c.getLong(4)), zone),
                    "all_day" to allDay,
                    "location" to c.getString(6)?.takeIf { it.isNotBlank() },
                    "notes" to c.getString(7)?.takeIf { it.isNotBlank() }?.take(2000),
                )
            }
        }
        return mapOf("events" to events, "calendar_ids" to requested, "truncated" to (events.size >= 500))
    }

    fun create(arguments: Map<*, *>, shared: List<String>): Map<String, Any?> {
        if (!granted(Manifest.permission.WRITE_CALENDAR)) {
            throw DeviceFailure.unavailable("permission_denied", "Calendar access is not allowed. Allow Calendar for z0 Agent in Android Settings.", "app")
        }
        val title = (arguments["title"] as? String)?.trim()
        if (title.isNullOrEmpty() || title.length > 1000) throw DeviceFailure.invalid("An event needs a title of at most 1000 characters")
        val start = DeviceTime.parse(arguments["start"], "start")
        val end = DeviceTime.parse(arguments["end"], "end")
        if (!end.isAfter(start)) throw DeviceFailure.invalid("end must be after start")
        val writable = calendars().filter { it["writable"] == true && it["id"] in shared }.map { it["id"] as String }
        val calendarId = (arguments["calendar_id"] as? String) ?: writable.singleOrNull()
            ?: throw DeviceFailure.unavailable(
                if (writable.isEmpty()) "no_writable_calendar" else "calendar_required",
                if (writable.isEmpty()) "Choose a writable calendar first." else "Pass calendar_id: more than one shared calendar is writable.",
            )
        if (calendarId !in shared) throw DeviceFailure.unavailable("not_shared", "This calendar is no longer shared with this agent.")
        if (calendarId !in writable) throw DeviceFailure.unavailable("read_only_calendar", "This calendar is read-only on the phone.")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId.toLong())
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, start.toEpochMilli())
            put(CalendarContract.Events.DTEND, end.toEpochMilli())
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            (arguments["notes"] as? String)?.let { put(CalendarContract.Events.DESCRIPTION, it.take(4000)) }
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw DeviceFailure("failed", "platform_error", "The calendar provider did not save the event.")
        return mapOf(
            "event" to mapOf(
                "id" to ContentUris.parseId(uri).toString(),
                "calendar_id" to calendarId,
                "title" to title,
                "start" to DeviceTime.format(start),
                "end" to DeviceTime.format(end),
            ),
        )
    }
}
