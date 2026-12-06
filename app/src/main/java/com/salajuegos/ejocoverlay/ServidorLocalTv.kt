package com.salajuegos.ejocoverlay

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ServidorLocalTv(
    private val puerto: Int = 8765,
    private val manejarPeticion: (ruta: String, metodo: String, body: JSONObject) -> JSONObject
) {
    private val activo = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4)
    private var hiloAceptador: Thread? = null

    fun iniciar() {
        if (activo.getAndSet(true)) return
        hiloAceptador = Thread({
            while (activo.get()) {
                try {
                    val srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", puerto), 16)
                    }
                    serverSocket = srv

                    while (activo.get() && !srv.isClosed) {
                        val cliente = srv.accept()
                        pool.execute { atenderCliente(cliente) }
                    }
                } catch (_: Exception) {
                    if (activo.get()) {
                        try { Thread.sleep(1000) } catch (_: InterruptedException) {}
                    }
                }
            }
        }, "EjocHttpServer").apply {
            isDaemon = true
            start()
        }
    }

    fun detener() {
        activo.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun atenderCliente(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 1500

            val input = BufferedInputStream(socket.getInputStream())
            val headerBuffer = ByteArrayOutputStream()
            var estadoFinHeader = 0

            while (true) {
                val b = input.read()
                if (b == -1) return
                headerBuffer.write(b)
                if (headerBuffer.size() > 8192) return

                estadoFinHeader = when {
                    estadoFinHeader == 0 && b == '\r'.code -> 1
                    estadoFinHeader == 1 && b == '\n'.code -> 2
                    estadoFinHeader == 2 && b == '\r'.code -> 3
                    estadoFinHeader == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (estadoFinHeader == 4) break
            }

            val rawHeaders = headerBuffer.toString(StandardCharsets.UTF_8.name())
            val lineas = rawHeaders.split("\r\n")
            val primeraLinea = lineas.firstOrNull()?.split(" ") ?: return
            if (primeraLinea.size < 2) return

            val metodo = primeraLinea[0].uppercase()
            val ruta = primeraLinea[1].substringBefore("?")

            var contentLength = 0
            for (i in 1 until lineas.size) {
                val linea = lineas[i]
                if (linea.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = linea.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val bodyJson = if (contentLength in 1..16384) {
                val bodyBytes = ByteArray(contentLength)
                var leidos = 0
                while (leidos < contentLength) {
                    val n = input.read(bodyBytes, leidos, contentLength - leidos)
                    if (n <= 0) break
                    leidos += n
                }
                val textoBody = String(bodyBytes, 0, leidos, StandardCharsets.UTF_8)
                try { JSONObject(textoBody) } catch (_: Exception) { JSONObject() }
            } else {
                JSONObject()
            }

            val respuestaJson = manejarPeticion(ruta, metodo, bodyJson)
            val payload = respuestaJson.toString().toByteArray(StandardCharsets.UTF_8)

            val respuestaHttp = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${payload.size}\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            val out = socket.getOutputStream()
            out.write(respuestaHttp)
            out.write(payload)
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }
}
