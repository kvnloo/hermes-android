package com.hermesagent.hermes_android.device

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A device request that cannot run. [status] is the host plugin's result status:
 * "unavailable" when the user or the device must change something first (a
 * permission, Health Connect, exact-alarm access), "failed" when the request
 * itself is wrong or the platform errored. [code] is the stable machine-readable
 * reason documented in docs/DEVICE_ACCESS.md.
 */
class DeviceFailure(
    val status: String,
    val code: String,
    override val message: String,
    val settings: String? = null,
) : Exception(message) {
    fun toResult(): Map<String, Any?> = buildMap {
        put("status", status)
        put("code", code)
        put("error", message)
        put("retryable", code in RETRYABLE)
        if (settings != null) put("settings", settings)
        put("observed_at", DeviceTime.now())
    }

    companion object {
        private val RETRYABLE = setOf("timeout", "location_timeout", "platform_busy", "background_restricted")

        fun unavailable(code: String, message: String, settings: String? = null) =
            DeviceFailure("unavailable", code, message, settings)

        fun invalid(message: String) = DeviceFailure("failed", "invalid_arguments", message)
    }
}

object DeviceTime {
    private val format = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    fun now(): String = format(Instant.now())

    fun format(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        OffsetDateTime.ofInstant(instant, zone).format(format)

    /** An ISO 8601 date and time with an offset or Z, as the host sends them. */
    fun parse(value: Any?, name: String): Instant {
        val text = value as? String ?: throw DeviceFailure.invalid("$name is an ISO 8601 date and time with timezone")
        return try {
            OffsetDateTime.parse(text, format).toInstant()
        } catch (_: Exception) {
            throw DeviceFailure.invalid("$name is an ISO 8601 date and time with timezone")
        }
    }
}

internal fun Map<*, *>.stringList(key: String): List<String>? =
    (this[key] as? List<*>)?.map { it as? String ?: throw DeviceFailure.invalid("$key lists text values") }
