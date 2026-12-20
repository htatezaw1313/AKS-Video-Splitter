package com.aks.videosplitter

import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class LocalFileServer(private val projectsRoot: File) {

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    var port: Int = 0
        private set

    fun start() {
        if (running) return
        serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        port = serverSocket!!.localPort
        running = true
        Thread {
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }.start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    fun getFileUrl(projectId: String, fileName: String): String {
        return "http://127.0.0.1:$port/$projectId/$fileName"
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val rawPath = URLDecoder.decode(parts[1].substringBefore("?"), "UTF-8").trimStart('/')

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            if (rawPath.contains("..")) {
                sendSimple(socket, "403 Forbidden", "Forbidden")
                return
            }

            val file = File(projectsRoot, rawPath)
            if (!file.exists() || !file.isFile) {
                sendSimple(socket, "404 Not Found", "Not Found")
                return
            }

            val totalLen = file.length()
            val mime = when {
                file.name.endsWith(".mp4", true) -> "video/mp4"
                file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true) -> "image/jpeg"
                file.name.endsWith(".png", true) -> "image/png"
                else -> "application/octet-stream"
            }

            var start = 0L
            var end = totalLen - 1
            var isPartial = false

            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(",")
                val bounds = spec.split("-")
                val s = bounds.getOrNull(0)?.trim()?.toLongOrNull()
                val e = bounds.getOrNull(1)?.trim()?.toLongOrNull()
                if (s != null) {
                    start = s.coerceIn(0, (totalLen - 1).coerceAtLeast(0))
                    end = (e ?: (totalLen - 1)).coerceIn(start, (totalLen - 1).coerceAtLeast(start))
                    isPartial = true
                }
            }

            val contentLen = (end - start + 1).coerceAtLeast(0)
            val os = BufferedOutputStream(socket.getOutputStream(), 131072)
            val status = if (isPartial) "206 Partial Content" else "200 OK"
            val headers = StringBuilder().apply {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $mime\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $contentLen\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                if (isPartial) {
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            os.write(headers.toString().toByteArray(Charsets.US_ASCII))

            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(131072)
                var remaining = contentLen
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val r = raf.read(buf, 0, toRead)
                    if (r <= 0) break
                    os.write(buf, 0, r)
                    remaining -= r
                }
            }
            os.flush()
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun sendSimple(socket: Socket, status: String, body: String) {
        val resp = "HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        socket.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
    }
}
