package com.salajuegos.ejocoverlay

import org.json.JSONObject
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class ServidorLocalTv(
    private val puerto: Int = 8765,
    private val procesarPeticion: (ruta: String, metodo: String, body: JSONObject) -> JSONObject
) {
    @Volatile
    private var activo = false
    private var serverSocket: ServerSocket? = null
    private val poolHilos = Executors.newCachedThreadPool()

    fun iniciar() {
        if (activo) return
        activo = true
        Thread({
            while (activo) {
                try {
                    val srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(puerto), 50)
                    }
                    serverSocket = srv

                    while (activo && !srv.isClosed) {
                        val cliente = srv.accept()
                        cliente.tcpNoDelay = true
                        cliente.soTimeout = 3000 // Evita que un socket colgado bloquee hilos
                        poolHilos.execute { atenderCliente(cliente) }
                    }
                } catch (_: Exception) {
                    if (activo) {
                        try { Thread.sleep(1000) } catch (_: InterruptedException) {}
                    }
                } finally {
                    cerrarServerSocketSeguro()
                }
            }
        }, "HiloServidorLocalTv").start()
    }

    private fun atenderCliente(socket: Socket) {
        try {
            val input = socket.getInputStream()
            val lineaPeticion = leerLineaCrLf(input) ?: return

            var contentLength = 0
            while (true) {
                val header = leerLineaCrLf(input) ?: break
                if (header.isEmpty()) break
                if (header.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = header.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val partes = lineaPeticion.split(" ")
            val metodo = if (partes.isNotEmpty()) partes[0].uppercase() else "GET"
            val rutaCompleta = if (partes.size >= 2) partes[1] else "/estado"
            val (ruta, params) = parsearRutaYParametros(rutaCompleta)

            val bodyJson = JSONObject()
            params.forEach { (k, v) -> bodyJson.put(k, v) }
            if (params.containsKey("tipo") && !bodyJson.has("accion")) {
                bodyJson.put("accion", params["tipo"])
            }
            if (params.containsKey("minutos")) {
                params["minutos"]?.toIntOrNull()?.let { bodyJson.put("minutos", it) }
            }
            if (params.containsKey("ts")) {
                params["ts"]?.toLongOrNull()?.let { bodyJson.put("ts", it) }
            }

            if (contentLength > 0 && contentLength <= 65536) {
                val buffer = ByteArray(contentLength)
                var leidos = 0
                while (leidos < contentLength) {
                    val n = input.read(buffer, leidos, contentLength - leidos)
                    if (n <= 0) break
                    leidos += n
                }
                if (leidos > 0) {
                    val textoBody = String(buffer, 0, leidos, Charsets.UTF_8).trim()
                    if (textoBody.startsWith("{")) {
                        try {
                            val jsonRecibido = JSONObject(textoBody)
                            val keys = jsonRecibido.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                bodyJson.put(k, jsonRecibido.get(k))
                            }
                        } catch (_: Exception) {}
                    }
                }
            }

            val respuestaObj = procesarPeticion(ruta, metodo, bodyJson)
            val bytesJson = respuestaObj.toString().toByteArray(Charsets.UTF_8)

            val cabeceras = (
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytesJson.size}\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)

            val out = socket.getOutputStream()
            out.write(cabeceras)
            out.write(bytesJson)
            out.flush()
        } catch (_: Exception) {
            // Ignorar cortes abruptos del cliente sin afectar otros hilos
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun leerLineaCrLf(input: InputStream): String? {
        val sb = StringBuilder()
        var leyoAlgo = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (leyoAlgo) sb.toString() else null
            leyoAlgo = true
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun parsearRutaYParametros(rutaCompleta: String): Pair<String, Map<String, String>> {
        val idx = rutaCompleta.indexOf('?')
        if (idx == -1) return rutaCompleta to emptyMap()

        val ruta = rutaCompleta.substring(0, idx)
        val query = rutaCompleta.substring(idx + 1)
        val mapa = mutableMapOf<String, String>()

        query.split("&").forEach { par ->
            val kv = par.split("=", limit = 2)
            if (kv.size == 2) {
                val k = URLDecoder.decode(kv[0], "UTF-8")
                val v = URLDecoder.decode(kv[1], "UTF-8")
                mapa[k] = v
            }
        }
        return ruta to mapa
    }

    fun detener() {
        activo = false
        cerrarServerSocketSeguro()
        poolHilos.shutdownNow()
    }

    private fun cerrarServerSocketSeguro() {
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }
}
