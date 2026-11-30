package com.hermesagent.hermes_android.appfunctions

import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionDeniedException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionFunctionNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException

/**
 * The plain-Kotlin half of the AppFunctions service: argument checks, the
 * Dart reply contract, and the mapping from Dart's reply rows to the
 * serializable types. Kept free of Android framework calls so it runs in
 * JVM unit tests.
 */
internal object AppFunctionReplies {
    const val MAX_TITLE = 200
    const val MAX_BODY = 8000
    const val MAX_PROMPT = 8000
    const val MAX_ID = 512

    /** A blank optional string arrives from an agent as "" or null; both mean absent. */
    fun optional(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    fun checkLength(name: String, value: String?, max: Int) {
        if (value != null && value.length > max) {
            throw AppFunctionInvalidArgumentException("$name is longer than $max characters.")
        }
    }

    fun requiredId(name: String, value: String?, source: String): String =
        optional(value)?.also { checkLength(name, it, MAX_ID) }
            ?: throw AppFunctionInvalidArgumentException("$name is required: pass an id that $source returned.")

    /** Turns the Dart host's reply into its value, or throws the matching AppFunctionException. */
    fun value(reply: Any?): Any? {
        val map = reply as? Map<*, *>
            ?: throw AppFunctionAppUnknownException("z0 Agent returned no answer.")
        val error = map["error"] as? Map<*, *>
        if (error != null) throw failure(error["kind"] as? String, error["message"] as? String)
        return map["value"]
    }

    fun failure(kind: String?, message: String?): AppFunctionException {
        val text = message?.takeIf { it.isNotBlank() } ?: "z0 Agent could not finish this request."
        return when (kind) {
            "invalid_argument" -> AppFunctionInvalidArgumentException(text)
            "not_found" -> AppFunctionElementNotFoundException(text)
            "denied" -> AppFunctionDeniedException(text)
            "unsupported" -> AppFunctionFunctionNotFoundException(text)
            else -> AppFunctionAppUnknownException(text)
        }
    }

    fun rows(value: Any?): List<Map<*, *>> =
        (value as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?: throw AppFunctionAppUnknownException("z0 Agent returned an unexpected answer.")

    fun row(value: Any?): Map<*, *> =
        value as? Map<*, *> ?: throw AppFunctionAppUnknownException("z0 Agent returned an unexpected answer.")

    private fun Map<*, *>.str(key: String): String =
        (this[key] as? String) ?: throw AppFunctionAppUnknownException("z0 Agent's answer is missing $key.")

    private fun Map<*, *>.opt(key: String): String? = this[key] as? String
    private fun Map<*, *>.bool(key: String): Boolean = this[key] == true
    private fun Map<*, *>.int(key: String): Int = (this[key] as? Number)?.toInt() ?: 0

    fun bot(m: Map<*, *>) = BotInfo(
        botId = m.str("botId"),
        name = m.str("name"),
        serverName = m.str("serverName"),
        model = m.opt("model"),
        isDefault = m.bool("isDefault"),
    )

    fun routine(m: Map<*, *>) = RoutineInfo(
        routineId = m.str("routineId"),
        name = m.str("name"),
        schedule = m.opt("schedule"),
        enabled = m.bool("enabled"),
        botId = m.str("botId"),
        botName = m.str("botName"),
        nextRunAt = m.opt("nextRunAt"),
        lastRunAt = m.opt("lastRunAt"),
    )

    fun routineRun(m: Map<*, *>) = RoutineRunStarted(
        routineId = m.str("routineId"),
        name = m.str("name"),
        botName = m.str("botName"),
    )

    fun board(m: Map<*, *>) = KanbanBoardInfo(
        boardId = m.str("boardId"),
        name = m.str("name"),
        serverName = m.str("serverName"),
        taskCount = m.int("taskCount"),
        isCurrent = m.bool("isCurrent"),
    )

    fun taskAdded(m: Map<*, *>) = KanbanTaskAdded(
        taskId = m.str("taskId"),
        title = m.str("title"),
        status = m.opt("status"),
        boardId = m.str("boardId"),
        serverName = m.str("serverName"),
    )

    fun status(m: Map<*, *>) = ServerStatus(
        serverId = m.str("serverId"),
        serverName = m.str("serverName"),
        reachable = m.bool("reachable"),
        version = m.opt("version"),
        gatewayRunning = m.bool("gatewayRunning"),
        activeSessions = m.int("activeSessions"),
        problem = m.opt("problem"),
    )
}
