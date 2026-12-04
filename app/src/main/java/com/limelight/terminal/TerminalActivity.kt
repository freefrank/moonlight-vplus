package com.limelight.terminal

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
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
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.concurrent.thread

/**
 * A shell on the host, drawn here. The bytes go through the host's paired
 * HTTPS port ([RemoteTerminalTransport]); the screen is Termux's terminal view.
 */
class TerminalActivity : ThemedActivity() {

    private lateinit var terminalView: TerminalView
    private var session: TerminalSession? = null
    private var transport: RemoteTerminalTransport? = null
    private var fontSizePx = 0
    private var ctrlDown = false
    private var altDown = false
    private var ctrlButton: TextView? = null
    private var altButton: TextView? = null
    private var sessionFinished = false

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

        fontSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, DEFAULT_FONT_SP, resources.displayMetrics
        ).toInt()

        terminalView = TerminalView(this, null).apply {
            setTerminalViewClient(viewClient)
            setTextSize(fontSizePx)
            setTypeface(Typeface.MONOSPACE)
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(Color.BLACK)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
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
                runOnUiThread { attach(client, url) }
            } catch (e: Exception) {
                LimeLog.warning("Terminal: could not reach the host: ${e.message}")
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.terminal_start_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    private fun attach(client: okhttp3.OkHttpClient, url: okhttp3.HttpUrl) {
        if (isFinishing || isDestroyed) return
        val transport = RemoteTerminalTransport(
            client, url,
            RemoteTerminalTransport.Messages(
                startFailed = { reason -> getString(R.string.terminal_start_failed, describe(reason)) },
                sessionLost = getString(R.string.terminal_session_lost),
            )
        )
        this.transport = transport
        val session = TerminalSession(transport, TRANSCRIPT_ROWS, sessionClient)
        this.session = session
        terminalView.attachSession(session)
        terminalView.requestFocus()
        showKeyboard()
    }

    private fun describe(reason: String) = when (reason) {
        "disabled" -> getString(R.string.terminal_host_disabled)
        "no_user" -> getString(R.string.terminal_no_user)
        "too_many_sessions" -> getString(R.string.terminal_too_many)
        else -> reason
    }

    override fun onDestroy() {
        session?.finishIfRunning()
        transport?.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (sessionFinished || session == null) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        val dialog = AlertDialog.Builder(this, R.style.AppDialogStyle)
            .setMessage(R.string.terminal_close_confirm)
            .setPositiveButton(R.string.terminal_close) { _, _ -> finish() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        AppDialogStyler.apply(dialog, this)
    }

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
                val step = if (scale > 1f) 2 else -2
                val min = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 6f, resources.displayMetrics).toInt()
                val max = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 40f, resources.displayMetrics).toInt()
                fontSizePx = (fontSizePx + step).coerceIn(min, max)
                terminalView.setTextSize(fontSizePx)
                return 1f
            }
            return scale
        }

        override fun onSingleTapUp(e: MotionEvent) {
            if (sessionFinished) finish() else showKeyboard()
        }

        override fun shouldBackButtonBeMappedToEscape() = false
        override fun shouldEnforceCharBasedInput() = false
        override fun shouldUseCtrlSpaceWorkaround() = false
        override fun isTerminalViewSelected() = true
        override fun copyModeChanged(copyMode: Boolean) = Unit

        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
            if (sessionFinished && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                finish()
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
        override fun onTextChanged(changedSession: TerminalSession) = terminalView.onScreenUpdated()
        override fun onTitleChanged(changedSession: TerminalSession) = Unit

        override fun onSessionFinished(finishedSession: TerminalSession) {
            sessionFinished = true
            Toast.makeText(this@TerminalActivity, R.string.terminal_finished_hint, Toast.LENGTH_SHORT).show()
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
