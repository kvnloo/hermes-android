package com.hermesagent.hermes_android.appfunctions

import android.content.Intent
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import com.hermesagent.hermes_android.AndroidEntry
import com.hermesagent.hermes_android.MainActivity

/**
 * z0 Agent's AppFunctions (Android 16+): lets an authorized system agent ask
 * about the user's Hermes bots, run their routines, add Kanban tasks, check
 * the servers and open a new chat. The KSP compiler generates the concrete
 * `HermesAppFunctionService` and its schema asset from this class.
 *
 * Security: the platform binds the service only with
 * BIND_APP_FUNCTION_SERVICE and only lets callers holding
 * EXECUTE_APP_FUNCTIONS reach it. On top of that, every server-backed
 * function refuses while z0 Agent's App Lock is on, and acts only through the
 * app's saved sign-ins, exactly as the app's own screens do.
 */
@RequiresApi(36)
@AppFunctionServiceEntryPoint(
    serviceName = "HermesAppFunctionService",
    appFunctionXmlFileName = "hermes_app_functions",
)
abstract class BaseHermesAppFunctionService : AppFunctionService() {

    override fun onDestroy() {
        AppFunctionsDartBridge.release()
        super.onDestroy()
    }

    /**
     * Lists the Hermes bots on every server set up in z0 Agent. Each bot is a
     * profile on a Hermes server. Call this before any function that takes a
     * botId.
     *
     * @return Every bot, with the botId other functions take.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listBots(): List<BotInfo> =
        AppFunctionReplies.rows(AppFunctionsDartBridge.call(this, "listBots"))
            .map(AppFunctionReplies::bot)

    /**
     * Lists the routines (scheduled jobs) Hermes bots run, with their
     * schedules. Omit botId to list the routines of every bot.
     *
     * @param botId Optional: a botId from listBots, to list only that bot's
     *   routines.
     * @return The routines, with the routineId runRoutine takes.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listRoutines(botId: String?): List<RoutineInfo> {
        val id = AppFunctionReplies.optional(botId)
        AppFunctionReplies.checkLength("botId", id, AppFunctionReplies.MAX_ID)
        return AppFunctionReplies.rows(
            AppFunctionsDartBridge.call(this, "listRoutines", mapOf("botId" to id))
        ).map(AppFunctionReplies::routine)
    }

    /**
     * Runs one routine now, outside its schedule. The routine runs on its
     * Hermes server; its result shows in z0 Agent like a scheduled run.
     *
     * @param routineId A routineId from listRoutines.
     * @return The routine that was started.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun runRoutine(routineId: String): RoutineRunStarted {
        val id = AppFunctionReplies.requiredId("routineId", routineId, "listRoutines")
        return AppFunctionReplies.routineRun(
            AppFunctionReplies.row(AppFunctionsDartBridge.call(this, "runRoutine", mapOf("routineId" to id)))
        )
    }

    /**
     * Lists the Kanban boards on the user's Hermes servers.
     *
     * @return Every board that is not archived, with the boardId
     *   addKanbanTask takes.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun listKanbanBoards(): List<KanbanBoardInfo> =
        AppFunctionReplies.rows(AppFunctionsDartBridge.call(this, "listKanbanBoards"))
            .map(AppFunctionReplies::board)

    /**
     * Adds a task to a Hermes Kanban board.
     *
     * @param title What the task is, in a few words (at most 200
     *   characters).
     * @param body Optional: the detail of the task (at most 8000
     *   characters).
     * @param boardId Optional: a boardId from listKanbanBoards. When omitted,
     *   the task goes to the server's current board; this works only when a
     *   single server has boards.
     * @return The task that was added.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun addKanbanTask(title: String, body: String?, boardId: String?): KanbanTaskAdded {
        val t = AppFunctionReplies.optional(title)
            ?: throw androidx.appfunctions.AppFunctionInvalidArgumentException(
                "title is required: say what the task is in a few words."
            )
        AppFunctionReplies.checkLength("title", t, AppFunctionReplies.MAX_TITLE)
        val b = AppFunctionReplies.optional(body)
        AppFunctionReplies.checkLength("body", b, AppFunctionReplies.MAX_BODY)
        val board = AppFunctionReplies.optional(boardId)
        AppFunctionReplies.checkLength("boardId", board, AppFunctionReplies.MAX_ID)
        return AppFunctionReplies.taskAdded(
            AppFunctionReplies.row(
                AppFunctionsDartBridge.call(
                    this, "addKanbanTask", mapOf("title" to t, "body" to b, "boardId" to board)
                )
            )
        )
    }

    /**
     * Checks each Hermes server set up in z0 Agent: whether it answers, its
     * Hermes version, whether its gateway is running and how many sessions
     * are active.
     *
     * @return One status per server.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getServerStatus(): List<ServerStatus> =
        AppFunctionReplies.rows(AppFunctionsDartBridge.call(this, "getServerStatus"))
            .map(AppFunctionReplies::status)

    /**
     * Opens z0 Agent on a new chat. With a prompt, the prompt is placed in the
     * new chat's message box for the user to review and send; nothing is
     * sent without the user.
     *
     * @param prompt Optional: text to place in the new chat's message box (at
     *   most 8000 characters).
     * @return Whether z0 Agent was opened, and whether a draft was placed.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    fun openNewChat(prompt: String?): NewChatOpened {
        val text = AppFunctionReplies.optional(prompt)
        AppFunctionReplies.checkLength("prompt", text, AppFunctionReplies.MAX_PROMPT)
        // The share target is the app's existing path from outside text to a
        // new-chat draft; without text, the Quick Chat shortcut's action.
        val intent = if (text == null) {
            AndroidEntry.intent(this, AndroidEntry.NEW_CHAT)
        } else {
            Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            startActivity(intent)
        } catch (e: RuntimeException) {
            throw AppFunctionAppUnknownException("z0 Agent could not open: ${e.message}")
        }
        return NewChatOpened(opened = true, hasDraft = text != null)
    }
}

/** A Hermes bot: one profile on one of the user's Hermes servers. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class BotInfo(
    /** The id other functions take as botId. */
    val botId: String,
    /** The bot's name as z0 Agent shows it. */
    val name: String,
    /** The name of the server the bot runs on. */
    val serverName: String,
    /** The model the bot uses, when the server reports it. */
    val model: String?,
    /** Whether this is the server's main profile. */
    val isDefault: Boolean,
)

/** A routine: a job a Hermes bot runs on a schedule. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class RoutineInfo(
    /** The id runRoutine takes. */
    val routineId: String,
    /** The routine's name. */
    val name: String,
    /** The schedule in words, such as "every monday 9am". */
    val schedule: String?,
    /** Whether the routine runs on its schedule (false when paused). */
    val enabled: Boolean,
    /** The botId of the bot that runs it. */
    val botId: String,
    /** The name of the bot that runs it. */
    val botName: String,
    /** The next scheduled run, ISO 8601 in the server's time zone. */
    val nextRunAt: String?,
    /** The last run, ISO 8601 in the server's time zone. */
    val lastRunAt: String?,
)

/** A routine that runRoutine started. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class RoutineRunStarted(
    /** The routine's id. */
    val routineId: String,
    /** The routine's name. */
    val name: String,
    /** The bot running it. */
    val botName: String,
)

/** A Hermes Kanban board. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class KanbanBoardInfo(
    /** The id addKanbanTask takes. */
    val boardId: String,
    /** The board's name. */
    val name: String,
    /** The server the board is on. */
    val serverName: String,
    /** How many tasks the board holds, archived ones excluded. */
    val taskCount: Int,
    /** Whether this is the server's current board. */
    val isCurrent: Boolean,
)

/** A task that addKanbanTask added. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class KanbanTaskAdded(
    /** The new task's id on its board. */
    val taskId: String,
    /** The task's title. */
    val title: String,
    /** The column the task landed in, such as "ready" or "todo". */
    val status: String?,
    /** The board the task was added to. */
    val boardId: String,
    /** The server the board is on. */
    val serverName: String,
)

/** The state of one Hermes server. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ServerStatus(
    /** The server's id in z0 Agent. */
    val serverId: String,
    /** The server's name in z0 Agent. */
    val serverName: String,
    /** Whether the server answered. */
    val reachable: Boolean,
    /** The Hermes version the server runs. */
    val version: String?,
    /** Whether the server's gateway (which runs the bots) is running. */
    val gatewayRunning: Boolean,
    /** How many sessions are active on the server. */
    val activeSessions: Int,
    /** Why the server could not be checked, when it was not reachable. */
    val problem: String?,
)

/** The result of openNewChat. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class NewChatOpened(
    /** Whether z0 Agent was asked to open. */
    val opened: Boolean,
    /** Whether the prompt was placed in the new chat's message box. */
    val hasDraft: Boolean,
)
