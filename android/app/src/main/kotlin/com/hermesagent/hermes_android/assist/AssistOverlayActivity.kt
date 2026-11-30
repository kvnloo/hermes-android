package com.hermesagent.hermes_android.assist

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import com.hermesagent.hermes_android.MainActivity
import com.hermesagent.hermes_android.R
import java.io.File
import java.io.FileOutputStream

/**
 * The assistant's bar, drawn over whatever app the user was in. It holds the
 * question, what the assistant may attach (Android's assist screenshot and
 * screen text, a screen the user shares, a picked file), the mic and Send.
 * Sending opens the question in a new chat with the default bot, already
 * sent; closing removes everything the assistant wrote.
 */
class AssistOverlayActivity : Activity() {
    private lateinit var prefs: AssistPrefs
    private lateinit var root: View
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var chip: View
    private lateinit var chipLabel: TextView
    private lateinit var chipThumb: ImageView
    private lateinit var mic: ImageButton
    private lateinit var send: ImageButton

    private val flow = ScreenShareFlow()
    private var capture = AssistCapture.EMPTY
    private var picked: AssistAttachment? = null
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var autoListenTried = false
    private var handedOff = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AssistPrefs(this)
        if (!intent.getBooleanExtra(EXTRA_FROM_SESSION, false)) {
            // Opened through ACTION_ASSIST (no voice-interaction session): no
            // screen comes with it, and stale files from an earlier run go.
            AssistFiles.clear(this)
        }
        setContentView(R.layout.assist_overlay)
        root = findViewById(R.id.assist_root)
        input = findViewById(R.id.assist_input)
        status = findViewById(R.id.assist_status)
        chip = findViewById(R.id.assist_chip)
        chipLabel = findViewById(R.id.assist_chip_label)
        chipThumb = findViewById(R.id.assist_chip_thumb)
        mic = findViewById(R.id.assist_mic)
        send = findViewById(R.id.assist_send)
        findViewById<TextView>(R.id.assist_title).text =
            getString(R.string.assist_title, applicationInfo.loadLabel(packageManager))

        root.setOnClickListener { cancel() }
        findViewById<View>(R.id.assist_close).setOnClickListener { cancel() }
        findViewById<View>(R.id.assist_chip_remove).setOnClickListener { removeAttachments() }
        findViewById<View>(R.id.assist_add).setOnClickListener(::showAddMenu)
        mic.setOnClickListener { if (listening) stopListening() else startListening() }
        send.setOnClickListener { submit() }
        configureInput()
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE,
        )
        input.requestFocus()
        AssistBus.attachOverlay(bus)
        updateSend()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Invoked again while open: pick up the new session's screen.
        AssistBus.attachOverlay(bus)
    }

    override fun onResume() {
        super.onResume()
        if (!autoListenTried && prefs.listensAtOnce) {
            autoListenTried = true
            if (hasMicPermission()) startListening()
        }
    }

    override fun onPause() {
        if (listening) stopListening()
        super.onPause()
    }

    override fun onDestroy() {
        releaseRecognizer()
        if (flow.cancel()) AssistScreenShareService.stop(this)
        AssistBus.detachOverlay(bus)
        if (!handedOff && isFinishing) AssistFiles.clear(this)
        super.onDestroy()
    }

    @Deprecated("Activity API")
    override fun onBackPressed() {
        cancel()
    }

    private fun cancel() {
        handedOff = false
        finish()
    }

    // --- AssistBus.Overlay -------------------------------------------------

    private val bus = object : AssistBus.Overlay {
        override fun onCaptureChanged(capture: AssistCapture) = captureChanged(capture)
        override fun onSessionHidden() = sessionHidden()
        override fun onScreenShared(outcome: ScreenShareFlow.Outcome, file: File?) = screenShared(outcome, file)
    }

    private fun captureChanged(capture: AssistCapture) {
        if (this.capture.shared && !capture.shared && this.capture.screenshot != null) {
            // Keep a screen the user shared on purpose.
            return
        }
        this.capture = capture
        renderChip()
    }

    private fun sessionHidden() {
        // Home, the lock screen or another app took over: the assistant goes too.
        if (!isFinishing && flow.state != ScreenShareFlow.State.AWAITING_CONSENT) finish()
    }

    private fun screenShared(outcome: ScreenShareFlow.Outcome, file: File?) {
        if (!flow.finish()) {
            file?.delete()
            return
        }
        showAfterCapture()
        when (outcome) {
            ScreenShareFlow.Outcome.CAPTURED -> if (file != null) {
                capture.screenshot?.takeIf { it != file }?.delete()
                capture = capture.copy(screenshot = file, shared = true)
                renderChip()
                showStatus(null)
            }
            ScreenShareFlow.Outcome.CANCELLED -> showStatus(getString(R.string.assist_screen_stopped))
            else -> showStatus(getString(R.string.assist_screen_failed))
        }
    }

    // --- Attachments -------------------------------------------------------

    private fun showAddMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, MENU_SCREEN, 0, R.string.assist_share_screen)
        menu.menu.add(0, MENU_FILE, 1, R.string.assist_pick_file)
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                MENU_SCREEN -> requestScreenShare()
                MENU_FILE -> pickFile()
            }
            true
        }
        menu.show()
    }

    private fun requestScreenShare() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (!flow.request(available = manager != null)) {
            if (manager == null) showStatus(getString(R.string.assist_screen_unavailable))
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(manager!!.createScreenCaptureIntent(), REQUEST_SCREEN)
        } catch (e: RuntimeException) {
            Log.w(HmAssistService.TAG, "no screen-capture dialog", e)
            flow.consent(granted = false, hasToken = false)
            showStatus(getString(R.string.assist_screen_unavailable))
        }
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "application/pdf", "text/*"))
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_FILE)
        } catch (_: RuntimeException) {
            showStatus(getString(R.string.assist_file_failed))
        }
    }

    @Deprecated("Activity API")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            REQUEST_SCREEN -> {
                val granted = resultCode == RESULT_OK
                if (!flow.consent(granted, hasToken = data != null)) {
                    showStatus(getString(R.string.assist_screen_denied))
                    return
                }
                hideForCapture()
                if (!AssistScreenShareService.start(this, resultCode, data!!)) {
                    flow.finish()
                    showAfterCapture()
                    showStatus(getString(R.string.assist_screen_failed))
                }
            }
            REQUEST_FILE -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) copyPicked(uri)
            }
            else -> super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun copyPicked(uri: Uri) {
        Thread {
            val attachment = runCatching {
                val type = contentResolver.getType(uri) ?: "application/octet-stream"
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    ?.let(AssistHandoff::safeName) ?: "file"
                val out = File(AssistFiles.dir(this), "picked-${System.currentTimeMillis()}-$name")
                var total = 0L
                contentResolver.openInputStream(uri)!!.use { src ->
                    FileOutputStream(out).use { dst ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val n = src.read(buffer)
                            if (n < 0) break
                            total += n
                            require(total <= AssistHandoff.MAX_FILE_BYTES)
                            dst.write(buffer, 0, n)
                        }
                    }
                }
                AssistAttachment(out, name, type)
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed) {
                    attachment?.file?.delete()
                    return@runOnUiThread
                }
                if (attachment == null) {
                    showStatus(getString(R.string.assist_file_failed))
                } else {
                    picked?.file?.delete()
                    picked = attachment
                    renderChip()
                }
            }
        }.start()
    }

    private fun removeAttachments() {
        capture.screenshot?.delete()
        capture = capture.copy(screenshot = null, screenText = null, shared = false)
        picked?.file?.delete()
        picked = null
        renderChip()
        // Late screen data from this session must not bring it back.
        AssistBus.updateCapture { AssistCapture(sourcePackage = it.sourcePackage) }
    }

    private fun renderChip() {
        val labels = buildList {
            when {
                capture.screenshot != null && capture.shared -> add(getString(R.string.assist_screen_shared))
                capture.screenshot != null -> add(getString(R.string.assist_screen_attached))
                !capture.screenText.isNullOrBlank() -> add(getString(R.string.assist_screen_text_attached))
            }
            picked?.let { add(getString(R.string.assist_file_attached, it.name)) }
        }
        chip.visibility = if (labels.isEmpty()) View.GONE else View.VISIBLE
        chipLabel.text = labels.joinToString(" · ")
        val shot = capture.screenshot
        if (shot != null) {
            val options = BitmapFactory.Options().apply { inSampleSize = 8 }
            chipThumb.setImageBitmap(BitmapFactory.decodeFile(shot.path, options))
            chipThumb.visibility = View.VISIBLE
        } else {
            chipThumb.setImageDrawable(null)
            chipThumb.visibility = View.GONE
        }
    }

    // While the screen is taken, the overlay must not be in the picture.
    private fun hideForCapture() {
        root.visibility = View.INVISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        currentFocus?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
    }

    private fun showAfterCapture() {
        root.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    }

    // --- Input and mic -----------------------------------------------------

    private fun configureInput() {
        val base = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        if (prefs.enterSends) {
            input.inputType = base
            input.imeOptions = EditorInfo.IME_ACTION_SEND
            input.setHorizontallyScrolling(false)
            input.maxLines = 5
            input.setOnEditorActionListener { _, actionId, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                    submit()
                    true
                } else {
                    false
                }
            }
        } else {
            input.inputType = base or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateSend()
        })
    }

    private fun updateSend() {
        val ready = input.text.isNotBlank()
        send.isEnabled = ready
        send.alpha = if (ready) 1f else 0.4f
    }

    private fun hasMicPermission() = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startListening() {
        if (!hasMicPermission()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            }
            return
        }
        val r = recognizer ?: AssistSpeech.create(this)?.also { recognizer = it }
        if (r == null) {
            showStatus(getString(R.string.assist_mic_unavailable))
            mic.isEnabled = false
            mic.alpha = 0.4f
            return
        }
        r.setRecognitionListener(listener)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        listening = true
        renderMic()
        showStatus(getString(R.string.assist_listening))
        runCatching { r.startListening(intent) }.onFailure {
            listening = false
            renderMic()
            showStatus(getString(R.string.assist_mic_failed))
        }
    }

    private fun stopListening() {
        runCatching { recognizer?.stopListening() }
        listening = false
        renderMic()
        showStatus(null)
    }

    private fun releaseRecognizer() {
        recognizer?.let { runCatching { it.cancel() }; runCatching { it.destroy() } }
        recognizer = null
        listening = false
    }

    private fun renderMic() {
        mic.contentDescription = getString(if (listening) R.string.assist_mic_stop else R.string.assist_mic)
        mic.alpha = if (listening) 0.55f else 1f
    }

    private var dictationBase = ""

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            dictationBase = input.text.toString().trimEnd()
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onError(error: Int) {
            listening = false
            renderMic()
            showStatus(
                getString(
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) R.string.assist_mic_denied
                    else R.string.assist_mic_failed,
                ),
            )
        }
        override fun onResults(results: Bundle?) {
            listening = false
            renderMic()
            showStatus(null)
            dictated(results)
        }
        override fun onPartialResults(partialResults: Bundle?) = dictated(partialResults)
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun dictated(bundle: Bundle?) {
        val heard = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
        if (heard.isNullOrEmpty()) return
        val text = if (dictationBase.isEmpty()) heard else "$dictationBase $heard"
        input.setText(text)
        input.setSelection(text.length)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startListening()
        } else {
            showStatus(getString(R.string.assist_mic_denied))
        }
    }

    private fun showStatus(text: String?) {
        status.text = text
        status.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // --- Send --------------------------------------------------------------

    private fun submit() {
        val question = input.text.toString().trim()
        if (question.isEmpty()) return
        if (listening) stopListening()
        val screenTextFile = capture.screenText?.takeIf { it.isNotBlank() }?.let { text ->
            runCatching {
                File(AssistFiles.dir(this), "screen-text.txt").apply { writeText(text) }
            }.getOrNull()
        }
        val files = AssistHandoff.files(capture.screenshot, screenTextFile, picked)
        val intent = Intent(this, MainActivity::class.java)
            .setAction(AssistHandoff.ACTION_ASK)
            .putExtra(AssistHandoff.EXTRA_TOKEN, AssistHandoff.issueToken())
            .putExtra(AssistHandoff.EXTRA_TEXT, question)
            .putExtra(AssistHandoff.EXTRA_PATHS, files.map { it.file.absolutePath }.toTypedArray())
            .putExtra(AssistHandoff.EXTRA_NAMES, files.map { it.name }.toTypedArray())
            .putExtra(AssistHandoff.EXTRA_TYPES, files.map { it.mediaType }.toTypedArray())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            startActivity(intent)
            handedOff = true
            finish()
        } catch (e: RuntimeException) {
            Log.w(HmAssistService.TAG, "couldn't open the chat", e)
            showStatus(getString(R.string.assist_screen_failed))
        }
    }

    companion object {
        const val EXTRA_FROM_SESSION = "com.hermesagent.hermes_android.assist.FROM_SESSION"
        private const val REQUEST_SCREEN = 41
        private const val REQUEST_FILE = 42
        private const val REQUEST_MIC = 43
        private const val MENU_SCREEN = 1
        private const val MENU_FILE = 2
    }
}

internal data class AssistAttachment(val file: File, val name: String, val mediaType: String)

/** What the assistant hands to the chat. */
internal object AssistHandoff {
    const val ACTION_ASK = "com.hermesagent.hermes_android.action.ASSIST_ASK"
    const val EXTRA_TEXT = "assistText"
    const val EXTRA_PATHS = "assistPaths"
    const val EXTRA_NAMES = "assistNames"
    const val EXTRA_TYPES = "assistTypes"
    const val EXTRA_TOKEN = "assistToken"
    const val MAX_FILE_BYTES = 32L * 1024L * 1024L

    // MainActivity is exported, so anyone could send it ACTION_ASK. Only a
    // question carrying the token this process just issued is sent for the user.
    private var token: String? = null

    @Synchronized
    fun issueToken(): String = java.util.UUID.randomUUID().toString().also { token = it }

    @Synchronized
    fun consumeToken(candidate: String?): Boolean {
        val expected = token ?: return false
        if (candidate != expected) return false
        token = null
        return true
    }

    fun files(screenshot: File?, screenText: File?, picked: AssistAttachment?): List<AssistAttachment> =
        listOfNotNull(
            screenshot?.let { AssistAttachment(it, "screen.png", "image/png") },
            screenText?.let { AssistAttachment(it, "screen-text.txt", "text/plain") },
            picked,
        ).filter { it.file.isFile && it.file.length() > 0 }

    fun safeName(value: String): String =
        value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._() -]"), "_")
            .take(120)
            .ifEmpty { "file" }

    /**
     * The share payload MainActivity forwards to Flutter for an assistant
     * question. Only files inside the assistant's own cache folder pass, so a
     * crafted intent can't make the app upload another of its files.
     */
    fun payload(
        text: String?,
        paths: Array<String>?,
        names: Array<String>?,
        types: Array<String>?,
        assistDir: File,
    ): Map<String, Any?>? {
        val question = text?.trim().orEmpty()
        if (question.isEmpty()) return null
        val root = assistDir.canonicalFile
        val files = paths.orEmpty().mapIndexedNotNull { i, path ->
            val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return@mapIndexedNotNull null
            if (file.parentFile != root || !file.isFile || file.length() <= 0L) return@mapIndexedNotNull null
            mapOf(
                "path" to file.absolutePath,
                "name" to safeName(names?.getOrNull(i) ?: file.name),
                "mediaType" to (types?.getOrNull(i) ?: "application/octet-stream"),
                "byteLength" to file.length(),
            )
        }
        return mapOf("text" to question, "files" to files, "send" to true, "source" to "assist")
    }
}
