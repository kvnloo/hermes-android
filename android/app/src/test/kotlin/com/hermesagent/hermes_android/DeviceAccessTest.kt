package com.hermesagent.hermes_android

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceAccessTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val now = Instant.parse("2026-12-02T15:00:00Z").toEpochMilli()
    private val chicago = ZoneId.of("America/Chicago")
    private fun bridge() = DeviceBridge(app, { now }, { chicago })
    private fun scheduled() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.size

    @Test fun defaultOffSharesNothingAndFailsClosed() = runBlocking {
        val access = DeviceAccess(app)
        DeviceSource.entries.forEach { assertFalse(access.enabled(it)) }
        val caps = bridge().capabilities()
        assertEquals(emptyList<String>(), caps["grants"])
        val scope = caps["scope"] as Map<*, *>
        assertEquals(emptyList<String>(), scope["calendar_ids"])
        assertEquals(emptyList<String>(), scope["contact_fields"])
        assertEquals(emptyList<String>(), scope["health_metrics"])
        val off = bridge().execute("r1", "contacts.search", mapOf("query" to "Alex"))
        assertEquals("unavailable", off["status"])
        assertEquals("disabled", off["code"])
        val unknown = bridge().execute("r2", "reminders.list", emptyMap())
        assertEquals("unavailable", unknown["status"])
        assertEquals("unsupported", unknown["code"])
    }

    @Test fun optedInSourceStillNeedsSystemPermission() = runBlocking {
        val access = DeviceAccess(app)
        access.setEnabled(DeviceSource.CONTACTS, true)
        assertEquals(emptyList<String>(), bridge().capabilities()["grants"])
        val denied = bridge().execute("r1", "contacts.search", mapOf("query" to "Alex"))
        assertEquals("permission_denied", denied["code"])
        assertFalse(access.enabled(DeviceSource.CALENDAR))
    }

    @Test fun grantedContactsAreAdvertisedWithOnlyPhoneAndEmail() = runBlocking {
        DeviceAccess(app).setEnabled(DeviceSource.CONTACTS, true)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val caps = bridge().capabilities()
        assertEquals(listOf("contacts.read"), caps["grants"])
        assertEquals(listOf("email", "phone"), (caps["scope"] as Map<*, *>)["contact_fields"])
        val bad = bridge().execute("r1", "contacts.search", mapOf("query" to " "))
        assertEquals("failed", bad["status"])
        assertEquals("invalid_arguments", bad["code"])
        val unshared = bridge().execute("r2", "contacts.search", mapOf("query" to "Alex", "fields" to listOf("address")))
        assertEquals("invalid_arguments", unshared["code"])
    }

    @Test fun revocationWithdrawsTheGrant() = runBlocking {
        DeviceAccess(app).setEnabled(DeviceSource.LOCATION, true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(listOf("location.read"), bridge().capabilities()["grants"])
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(emptyList<String>(), bridge().capabilities()["grants"])
        assertEquals("permission_denied", bridge().execute("r1", "location.current", emptyMap())["code"])
    }

    @Test fun healthConnectIsUnavailableBelowAndroid14() = runBlocking {
        DeviceAccess(app).setEnabled(DeviceSource.HEALTH, true)
        assertEquals(emptyList<String>(), bridge().capabilities()["grants"])
        val result = bridge().execute("r1", "health.summary",
            mapOf("start" to "2026-12-01T00:00:00-06:00", "end" to "2026-12-02T00:00:00-06:00"))
        assertEquals("unavailable", result["status"])
        assertEquals("unavailable", result["code"])
    }

    @Test fun alarmCreateListCancelAndRingOnce() = runBlocking {
        DeviceAccess(app).setEnabled(DeviceSource.ALARM, true)
        val bridge = bridge()
        assertEquals(listOf("alarms.manage"), bridge.capabilities()["grants"])
        val created = bridge.execute("req-a", "alarms.create",
            mapOf("at" to "2026-12-02T10:30:00-06:00", "label" to "Stand-up"))
        assertEquals("succeeded", created["status"])
        val alarm = created["alarm"] as Map<*, *>
        assertEquals("2026-12-02T10:30:00-06:00", alarm["fire_at"])
        assertEquals("Stand-up", alarm["label"])
        assertEquals(1, scheduled())

        // A request claimed again after a lost result does not set a second alarm.
        val again = bridge.execute("req-a", "alarms.create",
            mapOf("at" to "2026-12-02T10:30:00-06:00", "label" to "Stand-up"))
        assertEquals(alarm["id"], (again["alarm"] as Map<*, *>)["id"])
        assertEquals(1, scheduled())
        val listed = bridge.execute("req-l", "alarms.list", emptyMap())["alarms"] as List<*>
        assertEquals(1, listed.size)

        // The receiver rings it once and forgets a one-off alarm.
        DeviceAlarmReceiver().onReceive(app, Intent(app, DeviceAlarmReceiver::class.java)
            .setAction(DeviceAlarmReceiver.ACTION_FIRE).setData(android.net.Uri.parse("hermes-alarm:${alarm["id"]}")))
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals(1, notifications.size)
        assertEquals("Stand-up", notifications[0].extras.getString("android.title"))
        assertEquals(0, (bridge.execute("req-l2", "alarms.list", emptyMap())["alarms"] as List<*>).size)

        val missing = bridge.execute("req-c", "alarms.cancel", mapOf("id" to "nope"))
        assertEquals("invalid_arguments", missing["code"])
    }

    @Test fun rollbackUndoesAWriteTheHostRefused() = runBlocking {
        DeviceAccess(app).setEnabled(DeviceSource.ALARM, true)
        val bridge = bridge()
        assertEquals("succeeded", bridge.execute("req-t", "timers.start", mapOf("duration_seconds" to 300))["status"])
        assertEquals(1, (bridge.execute("l1", "alarms.list", emptyMap())["alarms"] as List<*>).size)
        bridge.rollback("req-t")
        assertEquals(0, (bridge.execute("l2", "alarms.list", emptyMap())["alarms"] as List<*>).size)
        assertEquals(0, scheduled())
    }

    @Test fun turningAlarmsOffCancelsEveryAlarm() = runBlocking {
        val access = DeviceAccess(app)
        access.setEnabled(DeviceSource.ALARM, true)
        bridge().execute("req-w", "alarms.create", mapOf("time" to "07:00", "weekdays" to listOf("monday")))
        assertEquals(1, scheduled())
        access.setEnabled(DeviceSource.ALARM, false)
        assertEquals(0, scheduled())
        assertEquals("disabled", bridge().execute("l", "alarms.list", emptyMap())["code"])
    }

    @Test fun alarmArgumentsAreValidated() = runBlocking {
        DeviceAccess(app).setEnabled(DeviceSource.ALARM, true)
        val bridge = bridge()
        listOf(
            mapOf("at" to "2026-12-02T10:30:00-06:00", "time" to "07:00"),
            mapOf("at" to "2026-12-01T10:30:00-06:00"),
            mapOf("at" to "tomorrow"),
            mapOf("time" to "7:00"),
            mapOf("at" to "2026-12-02T10:30:00-06:00", "weekdays" to listOf("monday")),
            mapOf("time" to "07:00", "label" to "x".repeat(101)),
        ).forEachIndexed { i, args ->
            assertEquals("case $i", "invalid_arguments", bridge.execute("bad-$i", "alarms.create", args)["code"])
        }
        assertEquals("invalid_arguments", bridge.execute("t0", "timers.start", mapOf("duration_seconds" to 0))["code"])
        assertEquals(0, scheduled())
    }

    @Test fun nextOccurrenceHonoursWeekdaysAndZone() {
        // 2026-12-02 is a Wednesday; 15:00Z is 09:00 in Chicago.
        val wed0900 = Instant.parse("2026-12-02T15:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-12-03T15:00:00Z").toEpochMilli(),
            DeviceAlarms.nextOccurrence(LocalTime.of(9, 0), null, wed0900, chicago))
        assertEquals(Instant.parse("2026-12-07T13:00:00Z").toEpochMilli(),
            DeviceAlarms.nextOccurrence(LocalTime.of(7, 0), listOf("monday"), wed0900, chicago))
    }

    @Test fun healthBucketsAlignToTheDeviceZone() {
        val start = Instant.parse("2026-11-30T12:00:00Z")
        val end = Instant.parse("2026-12-02T12:00:00Z")
        val days = DeviceBridge.healthBuckets(start, end, null, chicago)
        assertEquals(3, days.size)
        assertEquals(start, days.first().first)
        assertEquals(Instant.parse("2026-12-01T06:00:00Z"), days[1].first)
        assertEquals(end, days.last().second)
        assertEquals(48, DeviceBridge.healthBuckets(start, end, "hour", chicago).size)
        assertEquals("week", DeviceBridge.healthInterval(start, start.plusSeconds(100L * 86400), null))
        assertTrue(runCatching { DeviceBridge.healthBuckets(start, start.plusSeconds(5L * 86400), "hour", chicago) }.isFailure)
    }

    @Test fun locationCoordinatesAreCoarsened() {
        assertEquals(12.35, DeviceAccess.roundedCoordinate(12.3456), 0.0)
    }
}

@RunWith(RobolectricTestRunner::class)
// sdk 33: CI cannot fetch Robolectric's android-all 34 jar (GlassWindowRelaunchTest fails the same way).
@Config(sdk = [33])
class DeviceAlarmAccessTest {
    @Test fun revokedExactAlarmAccessIsPermissionDenied() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        DeviceAccess(app).setEnabled(DeviceSource.ALARM, true)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        try {
            val bridge = DeviceBridge(app)
            assertEquals(emptyList<String>(), bridge.capabilities()["grants"])
            assertEquals("permission_denied",
                bridge.execute("r", "timers.start", mapOf("duration_seconds" to 60))["code"])
        } finally {
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
        }
    }
}
