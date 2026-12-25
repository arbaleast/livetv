package com.livetv.android.vod

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket

/**
 * 纯 JDK 本机回环测试服务：绑定 127.0.0.1 随机端口，仅监听本机，不暴露局域网。
 *
 * 由测试用 [route] 编程每条路径的响应；记录每条请求的 Host、路径与全部请求头，
 * 维护活跃连接原子计数器 [activeConnections]，[close] 时可靠关闭监听与全部工作线程。
 */
class VodLoopbackServer(
    private val useTls: Boolean,
    private val tlsFactory: javax.net.ssl.SSLServerSocketFactory? = null,
) {
    /** 一条请求记录。 */
    data class Request(
        val method: String,
        val host: String,
        val path: String,
        val headers: Map<String, String>,
        /** 原始查询串（含签名参数），用于签名变更与新鲜度校验。 */
        val rawQuery: String = "",
    )

    /** 一条可编程响应。 */
    data class Response(
        val status: Int,
        val body: ByteArray = ByteArray(0),
        val headers: Map<String, String> = emptyMap(),
        /** 206 时可指定实际返回的区间 [start,end] 与 total，用于合法/非法 206 用例。 */
        val contentRange: String? = null,
        val location: String? = null,
        /** 为 true 时忽略 Range 请求头，整段 200 返回（用于 200 跳字节路径）。 */
        val ignoreRange: Boolean = false,
    ) {
        companion object {
            fun ok(body: ByteArray, contentType: String = "application/octet-stream") =
                Response(200, body, mapOf("Content-Type" to contentType))

            fun redirect(location: String, status: Int = 302) =
                Response(status, location = location, headers = mapOf("Location" to location))

            fun status(code: Int) = Response(code)
        }
    }

    private val routes = java.util.concurrent.ConcurrentHashMap<String, Response>()
    private val requests = CopyOnWriteArrayList<Request>()
    private val threads = CopyOnWriteArrayList<Thread>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val running = AtomicBoolean(false)
    val activeConnections = AtomicInteger(0)

    @Volatile
    var port: Int = -1
        private set

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** 基础 URL（根据 TLS 选择 http/https）。 */
    fun url(path: String): String =
        "${if (useTls) "https" else "http"}://127.0.0.1:$port$path"

    fun route(path: String, response: Response) {
        routes[path] = response
    }

    fun requests(): List<Request> = requests.toList()

    fun requestCount(path: String): Int = requests.count { it.path == path }

    fun requestsTo(path: String): List<Request> = requests.filter { it.path == path }

    /** 等待至多 [timeoutMs] 毫秒，直到 [predicate] 对已记录请求成立。 */
    fun awaitRequests(timeoutMs: Long = 8_000L, predicate: (List<Request>) -> Boolean): List<Request> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snapshot = requests.toList()
            if (predicate(snapshot)) return snapshot
            Thread.sleep(20L)
        }
        return requests.toList()
    }

    fun clearRequests() = requests.clear()

    fun start() {
        val server: ServerSocket = if (useTls) {
            val factory = tlsFactory ?: error("TLS factory required")
            (factory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
                needClientAuth = false
            }
        } else {
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        }
        port = server.localPort
        serverSocket = server
        running.set(true)
        val accept = Thread({
            while (running.get()) {
                try {
                    val socket = server.accept()
                    sockets.add(socket)
                    activeConnections.incrementAndGet()
                    val t = Thread({ handle(socket) }, "vod-loopback-conn")
                    threads.add(t)
                    t.start()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }, "vod-loopback-accept")
        threads.add(accept)
        accept.start()
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 20_000
            val inputStream = socket.getInputStream()
            val out = socket.getOutputStream()
            val requestLine = readLine(inputStream) ?: return
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(inputStream) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                        line.substring(idx + 1).trim()
                }
            }
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0) ?: "GET"
            val target = parts.getOrNull(1) ?: "/"
            val path = target.substringBefore('?')
            val rawQuery = target.substringAfter('?', "").takeIf { it != target }.orEmpty()
            requests.add(Request(method, headers["host"] ?: "", path, headers.toMap(), rawQuery))

            val response = routes[path] ?: Response(404)
            val range = headers["range"]
            val (status, body, extraHeaders) = if (response.status == 206 && !response.ignoreRange && range != null) {
                sliceRange(body = response.body, range = range, forcedRange = response.contentRange)
            } else if (response.status == 200 && !response.ignoreRange && range != null) {
                val sliced = sliceRange(response.body, range, null)
                Triple(sliced.first, sliced.second, sliced.third)
            } else {
                Triple(response.status, response.body, emptyMap())
            }
            val merged = LinkedHashMap<String, String>()
            merged["Content-Type"] = "application/octet-stream"
            merged.putAll(response.headers)
            merged.putAll(extraHeaders)
            response.location?.let { merged["Location"] = it }
            merged["Connection"] = "close"
            merged["Content-Length"] = body.size.toString()
            writeResponse(out, status, merged, body)
            out.flush()
        } catch (_: IOException) {
            // 客户端提前断开属正常测试现象
        } finally {
            try { socket.close() } catch (_: IOException) {}
            activeConnections.decrementAndGet()
            sockets.remove(socket)
        }
    }

    /** 解析 bytes=start-end，返回 [status, slicedBody, headers]。 */
    private fun sliceRange(body: ByteArray, range: String, forcedRange: String?): Triple<Int, ByteArray, Map<String, String>> {
        val spec = range.removePrefix("bytes=").trim()
        val dash = spec.indexOf('-')
        if (dash <= 0) return Triple(416, ByteArray(0), mapOf("Content-Range" to "bytes */${body.size}"))
        val start = spec.substring(0, dash).toLongOrNull() ?: return Triple(416, ByteArray(0), emptyMap())
        val endText = spec.substring(dash + 1).trim()
        val end = if (endText.isEmpty()) (body.size - 1L) else (endText.toLongOrNull() ?: return Triple(416, ByteArray(0), emptyMap()))
        if (start < 0 || start >= body.size || end < start) {
            return Triple(416, ByteArray(0), mapOf("Content-Range" to "bytes */${body.size}"))
        }
        val clampedEnd = minOf(end, body.size - 1L)
        val slice = body.copyOfRange(start.toInt(), clampedEnd.toInt() + 1)
        val cr = forcedRange ?: "bytes $start-$clampedEnd/${body.size}"
        return Triple(206, slice, mapOf("Content-Range" to cr, "Accept-Ranges" to "bytes"))
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else String(buf.toByteArray(), Charsets.ISO_8859_1)
            if (b == '\n'.code) {
                val s = String(buf.toByteArray(), Charsets.ISO_8859_1)
                return if (s.endsWith('\r')) s.dropLast(1) else s
            }
            buf.write(b)
        }
    }

    private fun writeResponse(out: OutputStream, status: Int, headers: Map<String, String>, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"; 206 -> "Partial Content"; 301 -> "Moved Permanently"
            302 -> "Found"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 410 -> "Gone"; 416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"; 500 -> "Internal Server Error"; else -> "Status"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
    }

    fun close() {
        running.set(false)
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        for (s in sockets) try { s.close() } catch (_: IOException) {}
        sockets.clear()
        threads.clear()
        activeConnections.set(0)
    }
}
