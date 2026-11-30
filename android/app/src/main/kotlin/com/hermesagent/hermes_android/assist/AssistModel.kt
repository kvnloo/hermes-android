package com.hermesagent.hermes_android.assist

import android.content.ComponentName
import android.content.Context
import java.io.File

/**
 * Plain state for the system assistant, kept free of Android framework types
 * where possible so the rules can be unit tested.
 */

/** What the assistant knows about the screen it was opened over. */
internal data class AssistCapture(
    /** Package of the app on screen, when Android said. */
    val sourcePackage: String? = null,
    /** Visible text Android handed over (only if the user allows "use text from screen"). */
    val screenText: String? = null,
    /** PNG of the screen: Android's assist screenshot or a screen the user shared. */
    val screenshot: File? = null,
    /** True when [screenshot] came from the user's own screen share. */
    val shared: Boolean = false,
) {
    val hasScreen: Boolean get() = screenshot != null || !screenText.isNullOrBlank()

    companion object {
        val EMPTY = AssistCapture()
    }
}

/** A node of the screen tree, so text extraction can be tested without AssistStructure. */
internal interface ScreenNode {
    val text: CharSequence?
    val contentDescription: CharSequence?
    val isPassword: Boolean
    val children: List<ScreenNode>
}

internal object ScreenText {
    const val MAX_CHARS = 8_000
    private const val MAX_NODES = 4_000

    /** Password, web password, visible password and numeric PIN fields. */
    fun isPasswordInput(inputType: Int): Boolean {
        val cls = inputType and android.text.InputType.TYPE_MASK_CLASS
        val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
        return when (cls) {
            android.text.InputType.TYPE_CLASS_TEXT -> variation in setOf(
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            )
            android.text.InputType.TYPE_CLASS_NUMBER ->
                variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /**
     * Visible text in reading order, one line per distinct string. Password
     * fields are skipped even if a misbehaving app put their text in the tree.
     */
    fun extract(roots: List<ScreenNode>, maxChars: Int = MAX_CHARS): String? {
        val seen = LinkedHashSet<String>()
        var visited = 0
        var size = 0
        fun visit(node: ScreenNode) {
            if (visited++ >= MAX_NODES || size >= maxChars) return
            if (!node.isPassword) {
                val value = (node.text ?: node.contentDescription)?.toString()
                    ?.replace(Regex("\\s+"), " ")?.trim()
                if (!value.isNullOrEmpty() && seen.add(value)) size += value.length + 1
            }
            node.children.forEach(::visit)
        }
        roots.forEach(::visit)
        if (seen.isEmpty()) return null
        val joined = seen.joinToString("\n")
        return if (joined.length <= maxChars) joined else joined.take(maxChars).trimEnd() + "…"
    }
}

/**
 * The speech recognizer the assistant's own [HmAssistRecognitionService]
 * forwards to. Choosing Hermes as the digital assistant also makes that
 * service the system recognizer, so it must never pick itself.
 */
internal object RecognizerChoice {
    private val preferred = listOf(
        "com.google.android.tts",
        "com.google.android.as",
        "com.google.android.googlequicksearchbox",
        "com.samsung.android.bixby.agent",
    )

    fun pick(candidates: List<ComponentName>, ownPackage: String): ComponentName? {
        val others = candidates.filter { it.packageName != ownPackage }.distinct()
        return preferred.firstNotNullOfOrNull { pkg -> others.firstOrNull { it.packageName == pkg } }
            ?: others.sortedBy { it.flattenToString() }.firstOrNull()
    }
}

/**
 * Screen sharing is a one-shot: ask Android, take one frame, stop. The flow
 * guards every step so the foreground service can only start after the user
 * agreed in Android's own dialog, and so a late result after a cancel is
 * dropped instead of attaching a screen the user walked away from.
 */
internal class ScreenShareFlow {
    enum class State { IDLE, AWAITING_CONSENT, CAPTURING }
    enum class Outcome { CAPTURED, DENIED, CANCELLED, FAILED, UNAVAILABLE }

    var state: State = State.IDLE
        private set

    /** True when the consent dialog may be shown now. */
    fun request(available: Boolean): Boolean {
        if (!available || state != State.IDLE) return false
        state = State.AWAITING_CONSENT
        return true
    }

    /**
     * The consent dialog answered. Returns true only when the screen-share
     * service may start: the user agreed and the result came with its token.
     */
    fun consent(granted: Boolean, hasToken: Boolean): Boolean {
        if (state != State.AWAITING_CONSENT) return false
        return if (granted && hasToken) {
            state = State.CAPTURING
            true
        } else {
            state = State.IDLE
            false
        }
    }

    /** The service finished. Returns false when the result is stale (cancelled). */
    fun finish(): Boolean {
        if (state != State.CAPTURING) return false
        state = State.IDLE
        return true
    }

    /** The overlay closed or the user backed out. Returns true if a capture must be stopped. */
    fun cancel(): Boolean {
        val wasCapturing = state == State.CAPTURING
        state = State.IDLE
        return wasCapturing
    }
}

/** The assistant's own switches, read natively so the overlay opens without Flutter. */
internal class AssistPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var listensAtOnce: Boolean
        get() = prefs.getBoolean(LISTENS_AT_ONCE, false)
        set(value) { prefs.edit().putBoolean(LISTENS_AT_ONCE, value).apply() }

    var enterSends: Boolean
        get() = prefs.getBoolean(ENTER_SENDS, true)
        set(value) { prefs.edit().putBoolean(ENTER_SENDS, value).apply() }

    companion object {
        const val NAME = "hermes_assist"
        const val LISTENS_AT_ONCE = "listensAtOnce"
        const val ENTER_SENDS = "enterSends"
        val keys = setOf(LISTENS_AT_ONCE, ENTER_SENDS)
    }
}

/** Files the assistant writes; removed when it opens and when it is cancelled. */
internal object AssistFiles {
    fun dir(context: Context): File = File(context.cacheDir, "assist").apply { mkdirs() }

    fun clear(context: Context) {
        File(context.cacheDir, "assist").listFiles()?.forEach { it.delete() }
    }
}
