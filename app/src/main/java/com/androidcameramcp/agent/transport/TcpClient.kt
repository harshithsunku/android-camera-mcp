package com.androidcameramcp.agent.transport

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.random.Random

/**
 * Persistent TCP client with reconnect, framing and JSON helpers.
 */
class TcpClient(
    private val scope: CoroutineScope,
    private val onControlMessage: (JSONObject) -> Unit,
    private val onConnectionState: (State, String?) -> Unit,
) {
    enum class State { DISCONNECTED, CONNECTING, CONNECTED, REGISTERED }

    private val tag = "TcpClient"
    private val encoder = FrameEncoder()
    private val decoder = FrameDecoder()

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var readerJob: Job? = null
    private var reconnectJob: Job? = null

    private val intentionalClose = AtomicBoolean(false)
    @Volatile var state: State = State.DISCONNECTED
        private set

    private var host: String = ""
    private var port: Int = 8765
    private var backoffMs = 1000L
    private val maxBackoffMs = 30_000L

    fun connect(host: String, port: Int) {
        this.host = host
        this.port = port
        intentionalClose.set(false)
        backoffMs = 1000L
        reconnectJob?.cancel()
        scope.launch { connectOnce() }
    }

    fun disconnect() {
        intentionalClose.set(true)
        reconnectJob?.cancel()
        readerJob?.cancel()
        closeSocket()
        setState(State.DISCONNECTED, null)
    }

    suspend fun sendJson(obj: JSONObject) = withContext(Dispatchers.IO) {
        val bytes = encoder.encodeJson(obj.toString().toByteArray(Charsets.UTF_8))
        val out = output ?: throw IllegalStateException("Not connected")
        out.write(bytes)
        out.flush()
    }

    suspend fun sendJpeg(jpeg: ByteArray) = withContext(Dispatchers.IO) {
        val bytes = encoder.encodeJpeg(jpeg)
        val out = output ?: throw IllegalStateException("Not connected")
        out.write(bytes)
        out.flush()
    }

    private suspend fun connectOnce() {
        if (intentionalClose.get()) return
        setState(State.CONNECTING, "Connecting to $host:$port…")
        try {
            withContext(Dispatchers.IO) {
                closeSocket()
                val s = Socket()
                s.tcpNoDelay = true
                s.keepAlive = true
                s.connect(InetSocketAddress(host, port), 10_000)
                socket = s
                input = s.getInputStream()
                output = s.getOutputStream()
                decoder.reset()
            }
            setState(State.CONNECTED, "TCP connected")
            backoffMs = 1000L
            startReader()
        } catch (e: Exception) {
            Log.w(tag, "Connect failed: ${e.message}")
            setState(State.DISCONNECTED, e.message)
            scheduleReconnect()
        }
    }

    private fun startReader() {
        readerJob?.cancel()
        readerJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(64 * 1024)
            try {
                while (isActive) {
                    val n = input?.read(buf) ?: -1
                    if (n < 0) break
                    decoder.feed(buf, 0, n)
                    while (true) {
                        val frame = try {
                            decoder.decodeOne()
                        } catch (e: Exception) {
                            Log.w(tag, "Decode error: ${e.message}")
                            null
                        } ?: break
                        val (kind, content) = frame
                        if (kind == MessageKind.JSON) {
                            try {
                                val json = JSONObject(String(content, Charsets.UTF_8))
                                withContext(Dispatchers.Main) {
                                    onControlMessage(json)
                                }
                            } catch (e: Exception) {
                                Log.w(tag, "Bad JSON: ${e.message}")
                            }
                        }
                        // JPEG from server is unexpected in MVP; ignore
                    }
                }
            } catch (e: Exception) {
                if (!intentionalClose.get()) {
                    Log.w(tag, "Read error: ${e.message}")
                }
            } finally {
                if (!intentionalClose.get()) {
                    setState(State.DISCONNECTED, "Connection lost")
                    scheduleReconnect()
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (intentionalClose.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val jitter = Random.nextLong(0, backoffMs / 4 + 1)
            val wait = backoffMs + jitter
            Log.i(tag, "Reconnecting in ${wait}ms")
            delay(wait)
            backoffMs = min(backoffMs * 2, maxBackoffMs)
            connectOnce()
        }
    }

    private fun closeSocket() {
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            output?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        input = null
        output = null
        socket = null
    }

    private fun setState(s: State, detail: String?) {
        state = s
        scope.launch(Dispatchers.Main) {
            onConnectionState(s, detail)
        }
    }

    fun markRegistered() {
        if (state == State.CONNECTED || state == State.REGISTERED) {
            setState(State.REGISTERED, "Registered with gateway")
        }
    }
}