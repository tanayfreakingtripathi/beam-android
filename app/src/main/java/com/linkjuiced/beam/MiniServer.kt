package com.linkjuiced.beam

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Tiny HTTP server that speaks the same protocol as the laptop's server.js,
 * so the projector page (assets/view.html) works unchanged:
 *   GET  /          projector page
 *   GET  /events    Server-Sent Events channel to the projector
 *   POST /signal    projector -> phone signalling messages
 */
class MiniServer(private val ctx: Context, private val port: Int, private val listener: Listener) {

    interface Listener {
        fun onViewerJoin(id: String)
        fun onViewerLeave(id: String)
        fun onSignal(from: String, data: JSONObject)
    }

    private class Viewer(val id: String, val out: OutputStream, val sock: Socket)

    private val viewers = ConcurrentHashMap<String, Viewer>()
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile private var alive = true

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        serverSocket = ss
        pool.execute {
            while (alive) {
                val client = try { ss.accept() } catch (e: IOException) { break }
                pool.execute { handle(client) }
            }
        }
        pool.execute {
            while (alive) {
                try { Thread.sleep(15000) } catch (e: InterruptedException) { break }
                for (v in viewers.values) write(v, ": ka\n\n")
            }
        }
    }

    fun stop() {
        alive = false
        runCatching { serverSocket?.close() }
        for (v in viewers.values) runCatching { v.sock.close() }
        viewers.clear()
        pool.shutdownNow()
    }

    fun viewerCount(): Int = viewers.size

    /** Send a message to every connected projector page; returns how many got it. */
    fun broadcast(msg: JSONObject): Int {
        val all = viewers.values.toList()
        for (v in all) write(v, "data: $msg\n\n")
        return all.size
    }

    fun send(id: String, msg: JSONObject) {
        viewers[id]?.let { write(it, "data: $msg\n\n") }
    }

    private fun write(v: Viewer, s: String) {
        try {
            synchronized(v) { v.out.write(s.toByteArray(Charsets.UTF_8)); v.out.flush() }
        } catch (e: IOException) {
            drop(v)
        }
    }

    private fun drop(v: Viewer) {
        if (viewers.remove(v.id, v)) {
            runCatching { v.sock.close() }
            listener.onViewerLeave(v.id)
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val requestLine = readLine(inp)
            if (requestLine == null) { sock.close(); return }
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) { sock.close(); return }
            val method = parts[0]
            val uri = Uri.parse("http://beam" + parts[1])
            val path = uri.path ?: "/"

            when {
                method == "GET" && (path == "/" || path == "/view") -> {
                    val body = ctx.assets.open("view.html").use { it.readBytes() }
                    respond(out, "200 OK", "text/html; charset=utf-8", body)
                    sock.close()
                }
                method == "GET" && path == "/events" -> {
                    val id = uri.getQueryParameter("id")
                    if (id == null || uri.getQueryParameter("role") != "viewer") {
                        respond(out, "400 Bad Request", "text/plain", ByteArray(0)); sock.close(); return
                    }
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\n" +
                        "Connection: keep-alive\r\n\r\n: connected\n\n").toByteArray())
                    out.flush()
                    val v = Viewer(id, out, sock)
                    viewers.put(id, v)?.let { old -> runCatching { old.sock.close() } }
                    listener.onViewerJoin(id)
                    // Hold the connection open until the projector goes away
                    try { while (inp.read() != -1) { } } catch (e: IOException) { }
                    drop(v)
                }
                method == "POST" && path == "/signal" -> {
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    if (len <= 0 || len > 256 * 1024) {
                        respond(out, "400 Bad Request", "text/plain", ByteArray(0)); sock.close(); return
                    }
                    val buf = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = inp.read(buf, read, len - read)
                        if (n < 0) break
                        read += n
                    }
                    respond(out, "204 No Content", null, ByteArray(0))
                    sock.close()
                    val json = JSONObject(String(buf, 0, read, Charsets.UTF_8))
                    if (json.optString("to") == "sender") {
                        listener.onSignal(json.optString("from"), json.getJSONObject("data"))
                    }
                }
                else -> {
                    respond(out, "404 Not Found", "text/plain", "not found".toByteArray())
                    sock.close()
                }
            }
        } catch (e: Exception) {
            runCatching { sock.close() }
        }
    }

    private fun respond(out: OutputStream, status: String, type: String?, body: ByteArray) {
        val head = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        if (type != null) head.append("Content-Type: ").append(type).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
        out.write(head.toString().toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readLine(inp: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) return null
        }
        return buf.toString("UTF-8")
    }
}
