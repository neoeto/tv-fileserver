package com.tvfileserver.server

import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight embedded HTTP/1.1 server built on ServerSocket.
 * Designed for low-RAM smart TVs: zero third-party deps, streaming I/O, automatic port fallback.
 */
class LocalHttpServer(
    val fileRepository: FileRepository,
    val pinAuth: PinAuth,
    private val callbacks: ServerCallbacks
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ThreadPoolExecutor? = null
    private val activeSockets = Collections.synchronizedSet(HashSet<Socket>())

    @Volatile
    var boundPort: Int = 0
        private set

    private val router = ApiRouter(
        fileRepository = fileRepository,
        pinAuth = pinAuth,
        callbacks = callbacks,
        portProvider = { boundPort }
    )

    fun isRunning(): Boolean = running.get()

    @Synchronized
    fun start(preferredPort: Int = 8080, maxPortFallback: Int = 10): Int {
        if (running.get()) return boundPort

        fileRepository.cleanupTempFiles()
        val socket = bindWithFallback(preferredPort, maxPortFallback)
        serverSocket = socket
        boundPort = socket.localPort
        running.set(true)

        executor = (Executors.newFixedThreadPool(8) as ThreadPoolExecutor).apply {
            setThreadFactory { runnable ->
                Thread(runnable, "TvFs-Worker").apply { isDaemon = true }
            }
        }

        acceptThread = Thread({ acceptLoop(socket) }, "TvFs-Accept").apply {
            isDaemon = true
            start()
        }

        callbacks.onServerStarted(boundPort)
        return boundPort
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null

        synchronized(activeSockets) {
            activeSockets.forEach { runCatching { it.close() } }
            activeSockets.clear()
        }

        executor?.shutdownNow()
        executor = null
        acceptThread = null
        boundPort = 0
        callbacks.onServerStopped()
    }

    private fun bindWithFallback(preferredPort: Int, maxFallback: Int): ServerSocket {
        if (preferredPort == 0) {
            return ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", 0), 32)
            }
        }
        var lastError: IOException? = null
        val startPort = preferredPort.coerceIn(1024, 65535)
        for (offset in 0..maxFallback) {
            val candidate = startPort + offset
            if (candidate > 65535) break
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", candidate), 32)
                }
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Unable to bind server socket")
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            try {
                val client = server.accept()
                activeSockets.add(client)
                val pool = executor
                if (pool == null || pool.isShutdown) {
                    activeSockets.remove(client)
                    runCatching { client.close() }
                    break
                }
                pool.execute { handleClient(client) }
            } catch (_: SocketException) {
                if (!running.get()) break
            } catch (_: IOException) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            // Generous read timeout for slow Wi-Fi large uploads, without hanging forever
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)

            val request = try {
                HttpParser.parseRequest(input)
            } catch (e: IllegalArgumentException) {
                writeResponse(output, HttpResponse.error(400, e.message ?: "Bad Request"))
                return
            } ?: return

            // Support HTTP/1.1 Expect: 100-continue (used by curl and some clients for large uploads)
            if (request.header("expect")?.lowercase()?.contains("100-continue") == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
            }

            val response = try {
                router.route(request)
            } catch (e: Throwable) {
                HttpResponse.error(500, e.message ?: "服务器内部错误")
            }
            writeResponse(output, response)
        } catch (_: SocketTimeoutException) {
            // Client idle/stalled
        } catch (_: IOException) {
            // Client disconnected
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun writeResponse(output: OutputStream, response: HttpResponse) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(response.statusCode).append(' ').append(response.reasonPhrase).append("\r\n")
        sb.append("Content-Type: ").append(response.contentType).append("\r\n")
        if (response.contentLength >= 0L) {
            sb.append("Content-Length: ").append(response.contentLength).append("\r\n")
        }
        sb.append("Connection: close\r\n")
        for ((key, value) in response.headers) {
            sb.append(key).append(": ").append(value).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

        val bodyBytes = response.bodyBytes
        val bodyStream = response.bodyStream
        when {
            bodyBytes != null -> {
                if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
            }
            bodyStream != null -> {
                try {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = bodyStream.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                    }
                } finally {
                    if (response.closeStreamAfterSend) {
                        runCatching { bodyStream.close() }
                    }
                }
            }
        }
        output.flush()
    }
}
