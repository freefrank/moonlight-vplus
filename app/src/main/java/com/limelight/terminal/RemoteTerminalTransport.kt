package com.limelight.terminal

import android.util.Base64
import com.limelight.LimeLog
import com.termux.terminal.TerminalSession
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Carries a [TerminalSession] to a shell on a Sunshine host (`/api/v1/terminal`).
 *
 * Requests that change the shell (create, input, resize, close) run one at a
 * time on [control], so keystrokes arrive in order. Output comes from a
 * server-sent event stream on its own thread. When that stream drops, it is
 * reopened from the last byte offset received, so a network blip loses nothing.
 *
 * With [existingId] it attaches to a shell that is already running on the host
 * (one this client left earlier) instead of starting a new one.
 */
class RemoteTerminalTransport(
    client: OkHttpClient,
    private val baseUrl: HttpUrl,
    private val messages: Messages,
    private val existingId: String? = null,
) : TerminalSession.Transport {

    /** A shell this client has on the host, from [listSessions]. */
    data class RemoteSession(
        val id: String,
        val number: Int,
        val title: String,
        val exited: Boolean,
    )

    /** Called on a background thread once the host has started a new shell. */
    @Volatile var onCreated: ((id: String, number: Int) -> Unit)? = null

    /** User-facing texts for the failures the terminal shows inline. */
    data class Messages(
        val startFailed: (String) -> String,
        val sessionLost: String,
    )

    private val controlClient = client.newBuilder()
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    /** The host sends a keepalive every 15 s, so a silent stream is a dead one. */
    private val streamClient = client.newBuilder()
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val control: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "terminal-control").apply { isDaemon = true }
    }

    private val lock = Any()
    private val pendingInput = ByteArrayOutputStream()
    private var inputQueued = false
    private var pendingSize: Pair<Int, Int>? = null

    @Volatile private var sink: TerminalSession.Sink? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var closed = false
    @Volatile private var finished = false
    @Volatile private var streamCall: Call? = null

    override fun start(columns: Int, rows: Int, sink: TerminalSession.Sink) {
        this.sink = sink
        control.execute {
            try {
                val id = existingId ?: createSession(columns, rows)
                sessionId = id
                Thread({ readOutput(id) }, "terminal-output").apply { isDaemon = true }.start()
                if (existingId != null) {
                    // The host replays what it kept, then a size change makes it repaint the
                    // whole screen, which corrects anything the replay cut off.
                    synchronized(lock) { if (pendingSize == null) pendingSize = columns to rows }
                    sendResize(id, columns, (rows - 1).coerceAtLeast(2))
                }
                flushInput()
                flushResize()
            } catch (e: IOException) {
                LimeLog.warning("Terminal: could not start a session: ${e.message}")
                finish { it.onFailure(messages.startFailed(e.message ?: "")) }
            }
        }
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        synchronized(lock) {
            pendingInput.write(data, offset, count)
            if (inputQueued) return
            inputQueued = true
        }
        submit { flushInput() }
    }

    override fun resize(columns: Int, rows: Int) {
        synchronized(lock) { pendingSize = columns to rows }
        submit { flushResize() }
    }

    /** Stop following the shell but leave it running on the host, to come back to later. */
    fun detach() {
        if (closed) return
        closed = true
        streamCall?.cancel()
        control.shutdown()
    }

    override fun close() {
        if (closed) return
        closed = true
        streamCall?.cancel()
        submit {
            sessionId?.let { id ->
                try {
                    execute(Request.Builder().url(sessionUrl(id)).delete().build()).close()
                } catch (e: IOException) {
                    LimeLog.info("Terminal: closing the session failed: ${e.message}")
                }
            }
        }
        control.shutdown()
    }

    private fun submit(task: () -> Unit) {
        if (control.isShutdown) return
        try {
            control.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun sessionUrl(id: String): HttpUrl =
        baseUrl.newBuilder().addPathSegment("sessions").addPathSegment(id).build()

    private fun execute(request: Request) = controlClient.newCall(request).execute()

    private fun createSession(columns: Int, rows: Int): String {
        val body = JSONObject().put("cols", columns).put("rows", rows).toString()
            .toRequestBody(JSON)
        val request = Request.Builder()
            .url(baseUrl.newBuilder().addPathSegment("sessions").build())
            .post(body)
            .build()
        execute(request).use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                val error = runCatching { JSONObject(text).optString("error") }.getOrNull()
                throw IOException(error?.takeIf { it.isNotEmpty() } ?: "HTTP ${response.code}")
            }
            val json = JSONObject(text)
            val id = json.getString("id")
            onCreated?.invoke(id, json.optInt("number"))
            return id
        }
    }

    /** Send everything typed so far. Retries a dropped connection a few times so keys are not lost. */
    private fun flushInput() {
        val id = sessionId ?: return
        val bytes = synchronized(lock) {
            inputQueued = false
            pendingInput.toByteArray().also { pendingInput.reset() }
        }
        if (bytes.isEmpty() || closed) return
        val request = Request.Builder()
            .url(sessionUrl(id).newBuilder().addPathSegment("input").build())
            .post(bytes.toRequestBody(OCTETS))
            .build()
        repeat(INPUT_ATTEMPTS) { attempt ->
            try {
                execute(request).close()
                return
            } catch (e: IOException) {
                if (closed || finished) return
                LimeLog.info("Terminal: input attempt ${attempt + 1} failed: ${e.message}")
                Thread.sleep(RETRY_DELAY_MS)
            }
        }
    }

    private fun flushResize() {
        val id = sessionId ?: return
        val size = synchronized(lock) { pendingSize.also { pendingSize = null } } ?: return
        sendResize(id, size.first, size.second)
    }

    private fun sendResize(id: String, columns: Int, rows: Int) {
        val body = JSONObject().put("cols", columns).put("rows", rows).toString().toRequestBody(JSON)
        try {
            execute(
                Request.Builder()
                    .url(sessionUrl(id).newBuilder().addPathSegment("resize").build())
                    .post(body)
                    .build()
            ).close()
        } catch (e: IOException) {
            LimeLog.info("Terminal: resize failed: ${e.message}")
        }
    }

    /** Follow the output stream, reopening it after a drop, until the shell exits or we close. */
    private fun readOutput(id: String) {
        var offset = 0L
        var failures = 0
        while (!closed && !finished) {
            val request = Request.Builder()
                .url(sessionUrl(id).newBuilder()
                    .addPathSegment("output")
                    .addQueryParameter("offset", offset.toString())
                    .build())
                .header("Accept", "text/event-stream")
                .build()
            val call = streamClient.newCall(request)
            streamCall = call
            try {
                call.execute().use { response ->
                    if (response.code == 404 || response.code == 401 || response.code == 403) {
                        finish { it.onFailure(messages.sessionLost) }
                        return
                    }
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    failures = 0
                    val source = response.body.source()
                    var event = ""
                    var eventId: Long? = null
                    val data = StringBuilder()
                    while (!closed) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.isEmpty() -> {
                                offset = dispatch(event, eventId, data.toString(), offset)
                                if (finished) return
                                event = ""
                                eventId = null
                                data.setLength(0)
                            }
                            line.startsWith(":") -> Unit
                            line.startsWith("event:") -> event = line.substring(6).trim()
                            line.startsWith("id:") -> eventId = line.substring(3).trim().toLongOrNull()
                            line.startsWith("data:") -> data.append(line.substring(5).trimStart())
                        }
                    }
                }
            } catch (e: IOException) {
                if (closed) return
                failures++
                LimeLog.info("Terminal: output stream dropped (${e.message}), reconnecting")
            }
            if (!closed && !finished) Thread.sleep(minOf(RETRY_DELAY_MS * failures, MAX_RETRY_DELAY_MS).coerceAtLeast(RETRY_DELAY_MS))
        }
    }

    /** Handle one server-sent event and return the offset after it. */
    private fun dispatch(event: String, eventId: Long?, data: String, offset: Long): Long = when (event) {
        "data" -> {
            val bytes = Base64.decode(data, Base64.DEFAULT)
            if (bytes.isNotEmpty()) sink?.onOutput(bytes, 0, bytes.size)
            eventId ?: (offset + bytes.size)
        }
        // The host may have dropped output older than its replay buffer; carry on from where it starts.
        "start" -> data.toLongOrNull()?.let { maxOf(it, offset) } ?: offset
        "exit" -> {
            finish { it.onExit(data.toIntOrNull() ?: 0) }
            offset
        }
        else -> offset
    }

    private fun finish(report: (TerminalSession.Sink) -> Unit) {
        if (finished) return
        finished = true
        sink?.let(report)
    }

    companion object {
        /**
         * The shells this client has on the host, or null when the host's Sunshine
         * cannot list them (it ends a shell once the client leaves). Blocks.
         */
        @JvmStatic
        @Throws(IOException::class)
        fun listSessions(client: OkHttpClient, baseUrl: HttpUrl): List<RemoteSession>? {
            val request = Request.Builder()
                .url(baseUrl.newBuilder().addPathSegment("sessions").build())
                .get()
                .build()
            client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build().newCall(request).execute().use { response ->
                if (response.code == 404 || response.code == 405) return null
                // Turned off on the host: let starting a shell report why.
                if (response.code == 401 || response.code == 403) return emptyList()
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val sessions = JSONObject(response.body.string()).optJSONArray("sessions") ?: return emptyList()
                return (0 until sessions.length()).map { i ->
                    val item = sessions.getJSONObject(i)
                    RemoteSession(
                        id = item.getString("id"),
                        number = item.optInt("number"),
                        title = item.optString("title"),
                        exited = item.optBoolean("exited"),
                    )
                }
            }
        }

        private val JSON = "application/json".toMediaType()
        private val OCTETS = "application/octet-stream".toMediaType()
        private const val INPUT_ATTEMPTS = 5
        private const val RETRY_DELAY_MS = 1000L
        private const val MAX_RETRY_DELAY_MS = 5000L
    }
}
