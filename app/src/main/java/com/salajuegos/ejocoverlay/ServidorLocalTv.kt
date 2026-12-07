package com.salajuegos.ejocoverlay

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class ServidorTvHttp(
    private val puerto: Int = 8765,
    private val procesarComando: (accion: String, parametros: Map<String, String>) -> String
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
        }, "HiloServidorTvHttp").start()
    }

    private fun atenderCliente(socket: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val lineaPeticion = reader.readLine() ?: return

            // Consumir cabeceras HTTP hasta la línea vacía para liberar el buffer TCP
            var header: String?
            while (reader.readLine().also { header = it } != null && header!!.isNotEmpty()) {
                // Descartar cabeceras
            }

            val partes = lineaPeticion.split(" ")
            val rutaCompleta = if (partes.size >= 2) partes[1] else "/estado"
            val (ruta, params) = parsearRutaYParametros(rutaCompleta)

            val accion = when {
                ruta.startsWith("/estado") -> "ESTADO"
                ruta.startsWith("/accion") -> (params["tipo"] ?: "ESTADO").uppercase()
                else -> "ESTADO"
            }

            val jsonRespuesta = procesarComando(accion, params)
            val bytesJson = jsonRespuesta.toByteArray(Charsets.UTF_8)

            val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), false)
            writer.print("HTTP/1.1 200 OK\r\n")
            writer.print("Content-Type: application/json; charset=utf-8\r\n")
            writer.print("Content-Length: ${bytesJson.size}\r\n")
            writer.print("Connection: close\r\n\r\n")
            writer.print(jsonRespuesta)
            writer.flush()
        } catch (_: Exception) {
            // Ignorar cortes abruptos del cliente sin afectar otros hilos
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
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
