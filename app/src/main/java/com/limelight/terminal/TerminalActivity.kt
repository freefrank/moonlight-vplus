package com.limelight.terminal

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.InputMethodManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.binding.PlatformBinding
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvHTTP
import com.limelight.ui.ThemedActivity
import com.limelight.utils.AppDialogStyler
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.concurrent.thread

/**
 * Shells on the host, drawn here. The bytes go through the host's paired
 * HTTPS port ([RemoteTerminalTransport]); the screen is Termux's terminal view.
 *
 * Each shell is a tab. When the host can list its shells, leaving keeps them
 * running there and the next visit reattaches to them.
 */
class TerminalActivity : ThemedActivity() {

    /** One shell on the host and the emulator that draws it. */
    private class Tab(
        val transport: RemoteTerminalTransport,
        val session: TerminalSession,
        var id: String?,
        var number: Int,
        var title: String,
    ) {
        var finished = false
    }

    private lateinit var terminalView: TerminalView
    private lateinit var tabRow: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var topBar: LinearLayout
    private val tabs = mutableListOf<Tab>()
    private var current: Tab? = null
    private var client: okhttp3.OkHttpClient? = null
    private var baseUrl: okhttp3.HttpUrl? = null
    /** The host keeps a shell running after we leave, so leaving does not end it. */
    private var persistent = false
    private var hostKey = ""
    private var fontSizePx = 0
    private var ctrlDown = false
    private var altDown = false
    private var ctrlButton: TextView? = null
    private var altButton: TextView? = null
    private lateinit var prefs: SharedPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        val host = intent.getStringExtra(EXTRA_HOST)
        val certDer = intent.getByteArrayExtra(EXTRA_SERVER_CERT)
        val uniqueId = intent.getStringExtra(EXTRA_UNIQUE_ID)
        if (host == null || certDer == null || uniqueId == null) {
            finish()
            return
        }
        title = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.terminal_title)
        hostKey = "$host|$uniqueId"

        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fontSizePx = prefs.getInt(PREF_FONT_SIZE_PX, 0).takeIf { it > 0 } ?: defaultFontSizePx()

        terminalView = TerminalView(this, null).apply {
            setTerminalViewClient(viewClient)
            setTextSize(fontSizePx)
            setTypeface(loadTypeface())
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(Color.BLACK)
        }

        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow)
        }
        // Tabs scroll; the close button stays at the right edge.
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(BAR_COLOR)
            visibility = View.GONE
            addView(tabScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(barButton("✕").apply {
                contentDescription = getString(R.string.terminal_leave)
                setOnClickListener { leave() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(terminalView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(buildExtraKeys(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // Keep the terminal above the soft keyboard and clear of the system bars.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)

        val httpPort = intent.getIntExtra(EXTRA_HTTP_PORT, NvHTTP.DEFAULT_HTTP_PORT)
        val httpsPort = intent.getIntExtra(EXTRA_HTTPS_PORT, 0)
        thread(name = "terminal-connect", isDaemon = true) {
            try {
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
                val http = NvHTTP(
                    ComputerDetails.AddressTuple(host, httpPort), httpsPort, uniqueId, "", cert,
                    PlatformBinding.getCryptoProvider(this)
                )
                val (client, url) = http.terminalEndpoint()
                val existing = RemoteTerminalTransport.listSessions(client, url)
                runOnUiThread { onConnected(client, url, existing) }
            } catch (e: Exception) {
                LimeLog.warning("Terminal: could not reach the host: ${e.message}")
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.terminal_start_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    /** [existing] is null when the host cannot keep shells; otherwise the shells we left there. */
    private fun onConnected(
        client: okhttp3.OkHttpClient,
        url: okhttp3.HttpUrl,
        existing: List<RemoteTerminalTransport.RemoteSession>?,
    ) {
        if (isFinishing || isDestroyed) return
        this.client = client
        this.baseUrl = url
        persistent = existing != null
        topBar.visibility = View.VISIBLE
        val running = existing.orEmpty().filter { !it.exited }
        if (running.isEmpty()) {
            newTab()
        } else {
            running.forEach { addTab(it) }
            val last = prefs.getString(PREF_LAST_SESSION + hostKey, null)
            select(tabs.firstOrNull { it.id == last } ?: tabs.first())
        }
        showKeyboard()
    }

    // ---- Tabs ----

    private fun addTab(existing: RemoteTerminalTransport.RemoteSession?): Tab? {
        val client = client ?: return null
        val url = baseUrl ?: return null
        val transport = RemoteTerminalTransport(
            client, url,
            RemoteTerminalTransport.Messages(
                startFailed = { reason -> getString(R.string.terminal_start_failed, describe(reason)) },
                sessionLost = getString(R.string.terminal_session_lost),
            ),
            existingId = existing?.id,
        )
        val session = TerminalSession(transport, TRANSCRIPT_ROWS, sessionClient)
        val tab = Tab(transport, session, existing?.id, existing?.number ?: 0, existing?.title.orEmpty())
        transport.onCreated = { id, number ->
            runOnUiThread {
                tab.id = id
                tab.number = number
                if (current === tab) rememberCurrent()
                refreshTabs()
            }
        }
        tabs += tab
        refreshTabs()
        return tab
    }

    private fun newTab() {
        if (tabs.size >= MAX_TABS) {
            Toast.makeText(this, getString(R.string.terminal_start_failed, getString(R.string.terminal_too_many)), Toast.LENGTH_SHORT).show()
            return
        }
        addTab(null)?.let { select(it) }
    }

    private fun select(tab: Tab) {
        current = tab
        terminalView.attachSession(tab.session)
        terminalView.requestFocus()
        rememberCurrent()
        refreshTabs()
    }

    private fun rememberCurrent() {
        val id = current?.id ?: return
        prefs.edit().putString(PREF_LAST_SESSION + hostKey, id).apply()
    }

    /** Remove a tab; [endShell] ends its shell on the host, otherwise it is only let go. */
    private fun closeTab(tab: Tab, endShell: Boolean) {
        if (endShell) tab.session.finishIfRunning() else tab.transport.detach()
        val index = tabs.indexOf(tab)
        tabs.remove(tab)
        if (tabs.isEmpty()) {
            current = null
            finish()
            return
        }
        if (current === tab) select(tabs[index.coerceAtMost(tabs.size - 1)]) else refreshTabs()
    }

    private fun confirmEnd(tab: Tab) {
        if (tab.finished) {
            closeTab(tab, endShell = false)
            return
        }
        val dialog = AlertDialog.Builder(this, R.style.AppDialogStyle)
            .setMessage(getString(R.string.terminal_end_confirm, tabLabel(tab)))
            .setPositiveButton(R.string.terminal_end) { _, _ -> closeTab(tab, endShell = true) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        AppDialogStyler.apply(dialog, this)
    }

    private fun tabLabel(tab: Tab): String {
        // Shells set titles like "C:\WINDOWS\System32\WindowsPowerShell\v1.0\powershell.exe".
        val name = tab.title.trim().substringAfterLast('\\').substringAfterLast('/')
            .removeSuffix(".exe").removeSuffix(".EXE")
            .ifEmpty { getString(R.string.terminal_tab_default) }
            .let { if (it.length > MAX_TAB_TITLE) it.take(MAX_TAB_TITLE - 1) + "…" else it }
        return if (tab.number > 0) "${tab.number} $name" else name
    }

    private fun refreshTabs() {
        tabRow.removeAllViews()
        for (tab in tabs) {
            val active = tab === current
            tabRow.addView(barButton(tabLabel(tab) + if (tab.finished) " ✕" else "").apply {
                setBackgroundColor(if (active) ACTIVE_COLOR else Color.TRANSPARENT)
                alpha = if (tab.finished && !active) 0.5f else 1f
                setOnClickListener { if (current !== tab) select(tab) }
                setOnLongClickListener { confirmEnd(tab); true }
            })
        }
        tabRow.addView(barButton("+").apply {
            contentDescription = getString(R.string.terminal_new_session)
            setOnClickListener { newTab() }
        })
        current?.let { tab ->
            val index = tabs.indexOf(tab)
            tabScroll.post { tabRow.getChildAt(index)?.let { tabScroll.smoothScrollTo(it.left - dp(24), 0) } }
        }
    }

    private fun barButton(label: String) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER
        minWidth = dp(44)
        isSingleLine = true
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun tabOf(session: TerminalSession) = tabs.firstOrNull { it.session === session }

    private fun describe(reason: String) = when (reason) {
        "disabled" -> getString(R.string.terminal_host_disabled)
        "no_user" -> getString(R.string.terminal_no_user)
        "too_many_sessions" -> getString(R.string.terminal_too_many)
        else -> reason
    }

    override fun onDestroy() {
        for (tab in tabs) {
            if (persistent || tab.finished) tab.transport.detach() else tab.session.finishIfRunning()
        }
        tabs.clear()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = leave()

    /** Back to the app list. Shells the host keeps stay running; otherwise ask before ending them. */
    private fun leave() {
        val running = tabs.any { !it.finished }
        if (!running || persistent) {
            if (running) Toast.makeText(this, R.string.terminal_left_running, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val dialog = AlertDialog.Builder(this, R.style.AppDialogStyle)
            .setMessage(R.string.terminal_close_confirm)
            .setPositiveButton(R.string.terminal_close) { _, _ -> finish() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        AppDialogStyler.apply(dialog, this)
    }

    // ---- Font ----

    private fun defaultFontSizePx() = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, DEFAULT_FONT_SP, resources.displayMetrics
    ).toInt()

    private fun customFontFile() = File(filesDir, CUSTOM_FONT_PATH)

    /** The chosen font, falling back to the bundled one if it cannot be loaded. */
    private fun loadTypeface(): Typeface {
        when (prefs.getString(PREF_FONT, FONT_BUNDLED)) {
            FONT_SYSTEM -> return Typeface.MONOSPACE
            FONT_CUSTOM -> readFontFile(customFontFile())?.let { return it }
        }
        return runCatching { Typeface.createFromAsset(assets, BUNDLED_FONT_ASSET) }.getOrDefault(Typeface.MONOSPACE)
    }

    /** Null when the file is missing or is not a font Android can read. */
    private fun readFontFile(file: File): Typeface? {
        if (!file.isFile) return null
        val typeface = runCatching { Typeface.createFromFile(file) }.getOrNull()
        // Newer Android versions return the default face instead of throwing.
        return typeface?.takeIf { it != Typeface.DEFAULT }
    }

    private fun setFont(choice: String) {
        prefs.edit().putString(PREF_FONT, choice).apply()
        terminalView.setTypeface(loadTypeface())
    }

    private fun setFontSize(px: Int) {
        val min = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 6f, resources.displayMetrics).toInt()
        val max = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 40f, resources.displayMetrics).toInt()
        fontSizePx = px.coerceIn(min, max)
        terminalView.setTextSize(fontSizePx)
        prefs.edit().putInt(PREF_FONT_SIZE_PX, fontSizePx).apply()
    }

    private fun showFontDialog() {
        val customName = prefs.getString(PREF_CUSTOM_FONT_NAME, null)?.takeIf { customFontFile().isFile }
        val choices = buildList {
            add(FONT_BUNDLED to getString(R.string.terminal_font_bundled))
            add(FONT_SYSTEM to getString(R.string.terminal_font_system))
            if (customName != null) add(FONT_CUSTOM to customName)
            add(FONT_IMPORT to getString(R.string.terminal_font_import))
        }
        val current = prefs.getString(PREF_FONT, FONT_BUNDLED)
        val checked = choices.indexOfFirst { it.first == current }.coerceAtLeast(0)
        val dialog = AlertDialog.Builder(this, R.style.AppDialogStyle)
            .setTitle(R.string.terminal_font_title)
            .setSingleChoiceItems(choices.map { it.second }.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                val choice = choices[which].first
                if (choice == FONT_IMPORT) pickFontFile() else setFont(choice)
            }
            .setNeutralButton(R.string.terminal_font_smaller) { _, _ -> setFontSize(fontSizePx - 2) }
            .setPositiveButton(R.string.terminal_font_larger) { _, _ -> setFontSize(fontSizePx + 2) }
            .setNegativeButton(R.string.terminal_font_reset_size) { _, _ -> setFontSize(defaultFontSizePx()) }
            .show()
        AppDialogStyler.apply(dialog, this)
    }

    private fun pickFontFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("font/ttf", "font/otf", "font/*", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_FONT_FILE)
        } catch (e: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.terminal_font_invalid, Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FONT_FILE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        thread(name = "terminal-font", isDaemon = true) {
            val name = importFont(uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (name == null) {
                    Toast.makeText(this, R.string.terminal_font_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    prefs.edit().putString(PREF_CUSTOM_FONT_NAME, name).apply()
                    setFont(FONT_CUSTOM)
                }
            }
        }
    }

    /** Copy the picked font into app storage; returns its display name, or null if it is not usable. */
    private fun importFont(uri: Uri): String? {
        val target = customFontFile()
        val staging = File(target.parentFile, "import.tmp")
        return try {
            target.parentFile?.mkdirs()
            contentResolver.openInputStream(uri)?.use { input ->
                staging.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            if (staging.length() > MAX_FONT_BYTES || readFontFile(staging) == null) {
                staging.delete()
                return null
            }
            if (!staging.renameTo(target)) {
                staging.copyTo(target, overwrite = true)
                staging.delete()
            }
            displayName(uri) ?: getString(R.string.terminal_font_custom)
        } catch (e: Exception) {
            LimeLog.warning("Terminal: could not import a font: ${e.message}")
            staging.delete()
            null
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun showKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        terminalView.post { imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0)
    }

    // ---- Extra keys: what a phone keyboard lacks ----

    private fun buildExtraKeys(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1E1E1E.toInt())
        }
        fun key(label: String, onClick: (TextView) -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            minWidth = dp(46)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onClick(this) }
            row.addView(this)
        }
        key("ESC") { sendKey(KeyEvent.KEYCODE_ESCAPE) }
        key("TAB") { sendKey(KeyEvent.KEYCODE_TAB) }
        ctrlButton = key("CTRL") { ctrlDown = !ctrlDown; refreshModifiers() }
        altButton = key("ALT") { altDown = !altDown; refreshModifiers() }
        key("←") { sendKey(KeyEvent.KEYCODE_DPAD_LEFT) }
        key("↓") { sendKey(KeyEvent.KEYCODE_DPAD_DOWN) }
        key("↑") { sendKey(KeyEvent.KEYCODE_DPAD_UP) }
        key("→") { sendKey(KeyEvent.KEYCODE_DPAD_RIGHT) }
        key("HOME") { sendKey(KeyEvent.KEYCODE_MOVE_HOME) }
        key("END") { sendKey(KeyEvent.KEYCODE_MOVE_END) }
        key("PGUP") { sendKey(KeyEvent.KEYCODE_PAGE_UP) }
        key("PGDN") { sendKey(KeyEvent.KEYCODE_PAGE_DOWN) }
        key("Aa") { showFontDialog() }
        key("⌨") { toggleKeyboard() }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun sendKey(keyCode: Int) {
        var meta = 0
        if (readCtrl()) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (readAlt()) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        val now = android.os.SystemClock.uptimeMillis()
        terminalView.onKeyDown(keyCode, KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
    }

    private fun readCtrl(): Boolean = ctrlDown.also { if (it) { ctrlDown = false; refreshModifiers() } }

    private fun readAlt(): Boolean = altDown.also { if (it) { altDown = false; refreshModifiers() } }

    private fun refreshModifiers() {
        val active = 0xFF3D7BD9.toInt()
        ctrlButton?.setBackgroundColor(if (ctrlDown) active else Color.TRANSPARENT)
        altButton?.setBackgroundColor(if (altDown) active else Color.TRANSPARENT)
    }

    // ---- Termux callbacks ----

    private val viewClient = object : TerminalViewClient {
        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                setFontSize(fontSizePx + if (scale > 1f) 2 else -2)
                return 1f
            }
            return scale
        }

        override fun onSingleTapUp(e: MotionEvent) {
            val tab = current
            if (tab != null && tab.finished) closeTab(tab, endShell = false) else showKeyboard()
        }

        override fun shouldBackButtonBeMappedToEscape() = false
        override fun shouldEnforceCharBasedInput() = false
        override fun shouldUseCtrlSpaceWorkaround() = false
        override fun isTerminalViewSelected() = true
        override fun copyModeChanged(copyMode: Boolean) = Unit

        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
            // Ctrl+Shift+Q on a hardware keyboard leaves the terminal, like the ✕ button.
            if (keyCode == KeyEvent.KEYCODE_Q && e.isCtrlPressed && e.isShiftPressed) {
                leave()
                return true
            }
            val tab = current
            if (tab != null && tab.finished && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                closeTab(tab, endShell = false)
                return true
            }
            return false
        }

        override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
        override fun onLongPress(event: MotionEvent) = false
        override fun readControlKey() = readCtrl()
        override fun readAltKey() = readAlt()
        override fun readShiftKey() = false
        override fun readFnKey() = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false
        override fun onEmulatorSet() = Unit
        override fun logError(tag: String, message: String) = LimeLog.severe("$tag: $message")
        override fun logWarn(tag: String, message: String) = LimeLog.warning("$tag: $message")
        override fun logInfo(tag: String, message: String) = LimeLog.info("$tag: $message")
        override fun logDebug(tag: String, message: String) = Unit
        override fun logVerbose(tag: String, message: String) = Unit
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) =
            LimeLog.warning("$tag: $message: $e")
        override fun logStackTrace(tag: String, e: Exception) = LimeLog.warning("$tag: $e")
    }

    private val sessionClient = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            if (changedSession === terminalView.currentSession) terminalView.onScreenUpdated()
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            val tab = tabOf(changedSession) ?: return
            val title = changedSession.title ?: return
            if (title == tab.title) return
            tab.title = title
            refreshTabs()
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {
            val tab = tabOf(finishedSession) ?: return
            tab.finished = true
            refreshTabs()
            if (tab === current) {
                Toast.makeText(this@TerminalActivity, R.string.terminal_finished_hint, Toast.LENGTH_SHORT).show()
            }
        }

        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text))
        }

        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this@TerminalActivity)?.toString()
            if (!text.isNullOrEmpty()) session.emulator?.paste(text)
        }

        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String, message: String) = LimeLog.severe("$tag: $message")
        override fun logWarn(tag: String, message: String) = LimeLog.warning("$tag: $message")
        override fun logInfo(tag: String, message: String) = LimeLog.info("$tag: $message")
        override fun logDebug(tag: String, message: String) = Unit
        override fun logVerbose(tag: String, message: String) = Unit
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) =
            LimeLog.warning("$tag: $message: $e")
        override fun logStackTrace(tag: String, e: Exception) = LimeLog.warning("$tag: $e")
    }

    companion object {
        private const val EXTRA_HOST = "com.limelight.terminal.HOST"
        private const val EXTRA_HTTP_PORT = "com.limelight.terminal.HTTP_PORT"
        private const val EXTRA_HTTPS_PORT = "com.limelight.terminal.HTTPS_PORT"
        private const val EXTRA_UNIQUE_ID = "com.limelight.terminal.UNIQUE_ID"
        private const val EXTRA_SERVER_CERT = "com.limelight.terminal.SERVER_CERT"
        private const val EXTRA_TITLE = "com.limelight.terminal.TITLE"
        private const val DEFAULT_FONT_SP = 12f
        private const val TRANSCRIPT_ROWS = 5000
        private const val MAX_TABS = 8
        private const val MAX_TAB_TITLE = 18
        private const val PREF_LAST_SESSION = "last_session|"
        private val BAR_COLOR = 0xFF1E1E1E.toInt()
        private val ACTIVE_COLOR = 0xFF3D7BD9.toInt()
        private const val REQUEST_FONT_FILE = 0x7e01
        private const val PREFS = "terminal"
        private const val PREF_FONT = "font"
        private const val PREF_FONT_SIZE_PX = "font_size_px"
        private const val PREF_CUSTOM_FONT_NAME = "custom_font_name"
        private const val FONT_BUNDLED = "bundled"
        private const val FONT_SYSTEM = "system"
        private const val FONT_CUSTOM = "custom"
        private const val FONT_IMPORT = "import"
        private const val BUNDLED_FONT_ASSET = "terminal/JetBrainsMono-Regular.ttf"
        private const val CUSTOM_FONT_PATH = "terminal/custom-font"
        private const val MAX_FONT_BYTES = 64L * 1024 * 1024

        @JvmStatic
        fun createIntent(
            context: Context,
            address: ComputerDetails.AddressTuple,
            httpsPort: Int,
            uniqueId: String,
            serverCert: X509Certificate,
            title: String?,
        ): Intent = Intent(context, TerminalActivity::class.java).apply {
            putExtra(EXTRA_HOST, address.address)
            putExtra(EXTRA_HTTP_PORT, address.port)
            putExtra(EXTRA_HTTPS_PORT, httpsPort)
            putExtra(EXTRA_UNIQUE_ID, uniqueId)
            putExtra(EXTRA_SERVER_CERT, serverCert.encoded)
            if (title != null) putExtra(EXTRA_TITLE, title)
        }
    }
}
