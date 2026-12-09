package com.salajuegos.ejocoverlay

import android.app.Instrumentation
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager
    private var servidorHttp: ServidorLocalTv? = null
    private val hardwareExecutor = Executors.newSingleThreadExecutor()

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiHighPerfLock: WifiManager.WifiLock? = null

    private var rootBloqueoView: FrameLayout? = null
    private var tarjetaOverlayView: LinearLayout? = null
    private var txtMensaje: TextView? = null
    private var txtReloj: TextView? = null

    private val handler = Handler(Looper.getMainLooper())
    private var bucleActivo: Boolean = false

    private var ultimoFinRegistrado: Long = 0L
    private var ultimoLibreRegistrado: Long = 0L
    private var ocultarEnMillis: Long = 0L
    private var ruidoHastaMillis: Long = 0L
    private var modoBannerGrande: Boolean = false
    private var urlOtaPendiente: String = ""

    @Volatile private var otaEstado: String = "IDLE"
    @Volatile private var otaDetalle: String = ""

    @Volatile private var memModo: String = "NONE"
    @Volatile private var memFin: Long = 0L
    @Volatile private var memInicioLibre: Long = 0L

    private var estiloActual: String = "INICIAL"

    @Volatile private var bloqueoPantallaActivo: Boolean = false
    @Volatile private var autorizadoHastaMillis: Long = 0L
    private var audioSilenciadoPorBloqueo: Boolean = false
    private var ultimoEstadoDisplay: Int = Display.STATE_UNKNOWN

    private val DURACION_TIMER_MS = 5000L
    private val DURACION_LIBRE_MS = 10000L
    private val DURACION_RUIDO_MS = 10000L
    private val INTERVALO_VISIBLE_MS = 1000L
    private val INTERVALO_SEGUNDO_PLANO_MS = 3000L

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val estadoActual = obtenerEstadoDisplayPrincipal()
            if (estadoActual == ultimoEstadoDisplay) return
            ultimoEstadoDisplay = estadoActual

            if (estadoActual == Display.STATE_ON) {
                evaluarBloqueoAlEncender()
            } else if (estadoActual == Display.STATE_OFF || estadoActual == Display.STATE_DOZE) {
                prepararEstadoEnReposo()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    ultimoEstadoDisplay = Display.STATE_ON
                    evaluarBloqueoAlEncender()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    ultimoEstadoDisplay = Display.STATE_OFF
                    prepararEstadoEnReposo()
                }
            }
        }
    }

    private val bucleVigilancia = object : Runnable {
        override fun run() {
            val estadoTick = procesarTickActivo()
            when (estadoTick) {
                EstadoTick.VISIBLE_1S -> {
                    bucleActivo = true
                    handler.postDelayed(this, INTERVALO_VISIBLE_MS)
                }
                EstadoTick.SESION_OCULTA_3S -> {
                    bucleActivo = true
                    handler.postDelayed(this, INTERVALO_SEGUNDO_PLANO_MS)
                }
                EstadoTick.REPOSO_DETENER -> {
                    bucleActivo = false
                }
            }
        }
    }

    private enum class EstadoTick {
        VISIBLE_1S,
        SESION_OCULTA_3S,
        REPOSO_DETENER
    }

    override fun onCreate() {
        super.onCreate()
        iniciarNotificacionServicio()
        adquirirBloqueosRedYHardware()
        intentarCrearVentanas()
        restaurarEstadoPersistido()

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager.registerDisplayListener(displayListener, handler)

        val filtro = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filtro)

        ultimoEstadoDisplay = obtenerEstadoDisplayPrincipal()
        if (ultimoEstadoDisplay == Display.STATE_ON) {
            evaluarBloqueoAlEncender()
        }

        servidorHttp = ServidorLocalTv(8765) { ruta, metodo, body ->
            procesarPeticionHttp(ruta, metodo, body)
        }.also { it.iniciar() }

        arrancarBucleSiNecesario()
    }

    private fun adquirirBloqueosRedYHardware() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EjocOverlay::CpuLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiHighPerfLock = wm.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "EjocOverlay::WifiHighPerfLock"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun liberarBloqueosRedYHardware() {
        try { if (wifiHighPerfLock?.isHeld == true) wifiHighPerfLock?.release() } catch (_: Exception) {}
        wifiHighPerfLock = null
        try { if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release() } catch (_: Exception) {}
        cpuWakeLock = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intentarCrearVentanas()

        val accion = intent?.getStringExtra("accion")
        val valorTs = intent?.getLongExtra("ts", 0L) ?: 0L
        if (accion != null) {
            aplicarAccionEstado(accion, valorTs, 0)
        }

        arrancarBucleSiNecesario()
        return START_STICKY
    }

    // ==================== MOTOR DE COMANDOS HTTP / JSON ====================

    private fun procesarPeticionHttp(ruta: String, metodo: String, body: JSONObject): JSONObject {
        if (metodo == "POST" || ruta.startsWith("/accion")) {
            val accion = body.optString("accion", "").uppercase()
            val minutos = body.optInt("minutos", 0)
            val ts = body.optLong("ts", 0L)
            if (body.has("url")) {
                urlOtaPendiente = body.optString("url", "")
            }

            if (accion.isNotEmpty()) {
                aplicarAccionEstado(accion, ts, minutos)
            }
        }
        return construirJsonEstadoActual()
    }

    private fun aplicarAccionEstado(accion: String, tsExplicito: Long, minutos: Int) {
        val ahoraSeg = System.currentTimeMillis() / 1000L

        when (accion) {
            "TIMER" -> {
                val finFinal = if (tsExplicito > 1700000000L) tsExplicito else (ahoraSeg + (minutos * 60L))
                autorizadoHastaMillis = System.currentTimeMillis() + 15000L
                memModo = "TIMER"
                memFin = finFinal
                memInicioLibre = 0L
                ultimoLibreRegistrado = 0L
                persistirEstado("TIMER", finFinal, 0L)
                handler.post {
                    desactivarBloqueoPantalla()
                    if (obtenerEstadoDisplayPrincipal() != Display.STATE_ON) despertarPantallaRapido()
                    arrancarBucleSiNecesario()
                }
            }
            "SUMAR" -> {
                val baseSeg = if (memModo == "TIMER" && memFin > ahoraSeg) (memFin - ahoraSeg) else 0L
                val segYaJugadosEnLibre = if ((memModo == "LIBRE" || memModo == "ESPERA") && memInicioLibre > 1700000000L && ahoraSeg >= memInicioLibre) {
                    (ahoraSeg - memInicioLibre)
                } else {
                    0L
                }
                val totalSeg = (baseSeg + (minutos * 60L) - segYaJugadosEnLibre).coerceAtLeast(0L)
                val nuevoFin = ahoraSeg + totalSeg

                autorizadoHastaMillis = System.currentTimeMillis() + 15000L
                memModo = "TIMER"
                memFin = nuevoFin
                memInicioLibre = 0L
                ultimoLibreRegistrado = 0L
                persistirEstado("TIMER", nuevoFin, 0L)
                handler.post {
                    desactivarBloqueoPantalla()
                    if (obtenerEstadoDisplayPrincipal() != Display.STATE_ON) despertarPantallaRapido()
                    arrancarBucleSiNecesario()
                }
            }
            "LIBRE" -> {
                val inicio = if (tsExplicito > 1700000000L) tsExplicito else ahoraSeg
                autorizadoHastaMillis = System.currentTimeMillis() + 15000L
                memModo = "LIBRE"
                memInicioLibre = inicio
                memFin = 0L
                ultimoFinRegistrado = 0L
                ultimoLibreRegistrado = inicio
                ocultarEnMillis = System.currentTimeMillis() + DURACION_LIBRE_MS
                persistirEstado("LIBRE", 0L, inicio)
                handler.post {
                    desactivarBloqueoPantalla()
                    if (obtenerEstadoDisplayPrincipal() != Display.STATE_ON) despertarPantallaRapido()
                    arrancarBucleSiNecesario()
                }
            }
            "ESPERA" -> {
                val inicio = if (tsExplicito > 1700000000L) tsExplicito else ahoraSeg
                autorizadoHastaMillis = System.currentTimeMillis() + 15000L
                memModo = "ESPERA"
                memInicioLibre = inicio
                memFin = 0L
                ultimoFinRegistrado = 0L
                persistirEstado("ESPERA", 0L, inicio)
                handler.post {
                    desactivarBloqueoPantalla()
                    arrancarBucleSiNecesario()
                }
            }
            "RUIDO" -> {
                ruidoHastaMillis = System.currentTimeMillis() + DURACION_RUIDO_MS
                handler.post { arrancarBucleSiNecesario() }
            }
            "PERMITIR", "ENCENDER" -> {
                autorizadoHastaMillis = System.currentTimeMillis() + 25000L
                handler.post {
                    desactivarBloqueoPantalla()
                    despertarYCambiarHdmi1()
                }
            }
            "HDMI1" -> {
                handler.post { saltarAHdmi1Nativo() }
            }
            "VOL_UP" -> {
                ajustarVolumenNativo(subir = true)
            }
            "VOL_DOWN" -> {
                ajustarVolumenNativo(subir = false)
            }
            "MUTE" -> {
                alternarMuteNativo()
            }
            "ACTUALIZAR_OTA" -> {
                if (urlOtaPendiente.isNotBlank() && otaEstado != "DESCARGANDO") {
                    descargarOtaEnTv(urlOtaPendiente)
                }
            }
            "APAGAR" -> {
                ruidoHastaMillis = 0L
                memModo = "NONE"
                memFin = 0L
                memInicioLibre = 0L
                ultimoFinRegistrado = 0L
                ultimoLibreRegistrado = 0L
                persistirEstado("NONE", 0L, 0L)
                handler.post {
                    tarjetaOverlayView?.visibility = View.GONE
                    apagarTvFisicamente()
                }
            }
            "CLEAR" -> {
                ruidoHastaMillis = 0L
                memModo = "NONE"
                memFin = 0L
                memInicioLibre = 0L
                ultimoFinRegistrado = 0L
                ultimoLibreRegistrado = 0L
                persistirEstado("NONE", 0L, 0L)
                handler.post {
                    desactivarBloqueoPantalla()
                    arrancarBucleSiNecesario()
                }
            }
        }
    }

    private fun construirJsonEstadoActual(): JSONObject {
        val ahoraSeg = System.currentTimeMillis() / 1000L
        val pantallaOn = (obtenerEstadoDisplayPrincipal() == Display.STATE_ON)

        val modoActual: String
        val segundosValor: Int

        when {
            (memModo == "LIBRE" || memModo == "ESPERA") && memInicioLibre > 1700000000L && ahoraSeg >= memInicioLibre -> {
                modoActual = memModo
                segundosValor = (ahoraSeg - memInicioLibre).toInt()
            }
            memModo == "TIMER" && memFin > ahoraSeg -> {
                modoActual = "TIMER"
                segundosValor = (memFin - ahoraSeg).toInt()
            }
            else -> {
                modoActual = "NONE"
                segundosValor = 0
            }
        }

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val muteado = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        } else {
            audioSilenciadoPorBloqueo
        }

        return JSONObject().apply {
            put("ok", true)
            put("encendida", pantallaOn)
            put("modo", modoActual)
            put("segundos", segundosValor)
            put("mute", muteado)
            put("bloqueoVisible", bloqueoPantallaActivo)
            put("otaEstado", otaEstado)
            put("otaDetalle", otaDetalle)
            put("serverTs", ahoraSeg)
        }
    }

    // ==================== CONTROL NATIVO DE HARDWARE Y OTA EN EL TV ====================

    private fun apagarTvFisicamente() {
        // 1. Pre-armar bloqueo y silencio en caso de que alguien encienda el TV manualmente luego
        prepararEstadoEnReposo()

        // 2. Enviar KEYCODE_SLEEP (apagado estricto, nunca enciende por error)
        enviarKeyEventHardware(KeyEvent.KEYCODE_SLEEP)

        // 3. Si a los 900 ms la pantalla sigue encendida (modelos que solo aceptan POWER), enviar KEYCODE_POWER
        handler.postDelayed({
            if (obtenerEstadoDisplayPrincipal() == Display.STATE_ON && !tieneSesionActiva()) {
                enviarKeyEventHardware(KeyEvent.KEYCODE_POWER)
            }
        }, 900L)
    }

    private fun ajustarVolumenNativo(subir: Boolean) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val direccion = if (subir) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direccion, AudioManager.FLAG_SHOW_UI)
        } catch (_: Exception) {}

        val key = if (subir) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN
        enviarKeyEventHardware(key)
    }

    private fun alternarMuteNativo() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val estaMute = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
                val adj = if (estaMute) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, adj, AudioManager.FLAG_SHOW_UI)
            } else {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
            }
        } catch (_: Exception) {
            enviarKeyEventHardware(KeyEvent.KEYCODE_VOLUME_MUTE)
        }
    }

    private fun descargarOtaEnTv(urlApk: String) {
        otaEstado = "DESCARGANDO"
        otaDetalle = "Iniciando descarga..."
        hardwareExecutor.execute {
            try {
                val archivoDestino = File("/sdcard/Download/ejoc_overlay_update.apk")
                if (archivoDestino.exists()) archivoDestino.delete()

                val conn = (URL(urlApk).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 10000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "EjocOverlay-TV")
                }

                if (conn.responseCode == 200) {
                    val totalBytes = conn.contentLength
                    conn.inputStream.use { input ->
                        FileOutputStream(archivoDestino).use { output ->
                            val buffer = ByteArray(8192)
                            var leidos = 0
                            var n: Int
                            while (input.read(buffer).also { n = it } != -1) {
                                output.write(buffer, 0, n)
                                leidos += n
                                if (totalBytes > 0) {
                                    val pct = ((leidos * 100L) / totalBytes).toInt()
                                    otaDetalle = "Descargando $pct%"
                                }
                            }
                        }
                    }
                    conn.disconnect()

                    if (archivoDestino.exists() && archivoDestino.length() > 100_000L) {
                        otaEstado = "DESCARGADO"
                        otaDetalle = "APK listo (${archivoDestino.length() / 1024} KB)"
                    } else {
                        otaEstado = "ERROR"
                        otaDetalle = "Archivo incompleto"
                    }
                } else {
                    otaEstado = "ERROR"
                    otaDetalle = "HTTP ${conn.responseCode}"
                }
            } catch (e: Exception) {
                otaEstado = "ERROR"
                otaDetalle = e.message ?: "Error de red"
            }
        }
    }

    private fun despertarPantallaRapido() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "EjocOverlay:WakeTv"
            )
            wl.acquire(3000L)
        } catch (_: Exception) {}
        enviarKeyEventHardware(KeyEvent.KEYCODE_WAKEUP)
    }

    private fun despertarYCambiarHdmi1() {
        despertarPantallaRapido()
        handler.postDelayed({ saltarAHdmi1Nativo() }, 1600L)
        handler.postDelayed({ saltarAHdmi1Nativo() }, 3200L)
    }

    private fun saltarAHdmi1Nativo() {
        try {
            val tvManager = getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
            val listaInputs = tvManager?.tvInputList ?: emptyList()

            val hdmi1 = listaInputs
                .filter { it.type == TvInputInfo.TYPE_HDMI }
                .minByOrNull { info ->
                    val id = info.id
                    val num = Regex("""[Hh][Dd][Mm][Ii][_\s]?(\d+)|HW(\d+)""")
                        .find(id)
                        ?.groupValues
                        ?.drop(1)
                        ?.firstOrNull { it.isNotEmpty() }
                        ?.toIntOrNull() ?: 99
                    num
                }

            if (hdmi1 != null) {
                val uriPassthrough = TvContract.buildChannelUriForPassthroughInput(hdmi1.id)
                val intentHdmi = Intent(Intent.ACTION_VIEW, uriPassthrough).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                startActivity(intentHdmi)
                return
            }
        } catch (_: Exception) {
        }
        enviarKeyEventHardware(KeyEvent.KEYCODE_TV_INPUT_HDMI_1)
    }

    private fun enviarKeyEventHardware(keyCode: Int) {
        hardwareExecutor.execute {
            try {
                Instrumentation().sendKeyDownUpSync(keyCode)
            } catch (_: Exception) {
                try {
                    Runtime.getRuntime().exec(arrayOf("input", "keyevent", keyCode.toString()))
                } catch (_: Exception) {}
            }
        }
    }

    // ==================== PERSISTENCIA ATÓMICA ====================

    private fun persistirEstado(modo: String, fin: Long, inicioLibre: Long) {
        getSharedPreferences("ejoc_estado_tv", Context.MODE_PRIVATE).edit()
            .putString("modo", modo)
            .putLong("fin", fin)
            .putLong("inicio_libre", inicioLibre)
            .apply()

        try {
            val fFin = File("/sdcard/Download/sala_fin.txt")
            val fLibre = File("/sdcard/Download/sala_libre.txt")
            if (fin > 0L) fFin.writeText(fin.toString()) else if (fFin.exists()) fFin.delete()
            if (inicioLibre > 0L) fLibre.writeText(inicioLibre.toString()) else if (fLibre.exists()) fLibre.delete()
        } catch (_: Exception) {}
    }

    private fun restaurarEstadoPersistido() {
        val prefs = getSharedPreferences("ejoc_estado_tv", Context.MODE_PRIVATE)
        val modoGuardado = prefs.getString("modo", null)
        if (modoGuardado != null) {
            memModo = modoGuardado
            memFin = prefs.getLong("fin", 0L)
            memInicioLibre = prefs.getLong("inicio_libre", 0L)
            return
        }

        val libreArchivo = leerTimestampLocal("sala_libre.txt")
        val finArchivo = leerTimestampLocal("sala_fin.txt")
        val ahoraSeg = System.currentTimeMillis() / 1000L
        when {
            libreArchivo > 1700000000L && ahoraSeg >= libreArchivo -> {
                memModo = "LIBRE"
                memInicioLibre = libreArchivo
            }
            finArchivo > ahoraSeg -> {
                memModo = "TIMER"
                memFin = finArchivo
            }
            else -> {
                memModo = "NONE"
            }
        }
    }

    // ==================== LÓGICA VISUAL DE OVERLAY Y BLOQUEO ====================

    private fun arrancarBucleSiNecesario() {
        handler.removeCallbacks(bucleVigilancia)
        bucleActivo = true
        handler.post(bucleVigilancia)
    }

    private fun obtenerEstadoDisplayPrincipal(): Int {
        return try {
            val display = if (::displayManager.isInitialized) {
                displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            } else {
                (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
            }
            display?.state ?: Display.STATE_ON
        } catch (_: Exception) {
            Display.STATE_ON
        }
    }

    private fun tieneSesionActiva(): Boolean {
        val ahoraSeg = System.currentTimeMillis() / 1000L
        if ((memModo == "LIBRE" || memModo == "ESPERA") && memInicioLibre > 1700000000L && ahoraSeg >= memInicioLibre) return true
        if (memModo == "TIMER" && memFin > 1700000000L && (memFin - ahoraSeg) > 0) return true
        return false
    }

    private fun prepararEstadoEnReposo() {
        val ahoraMs = System.currentTimeMillis()
        if (ahoraMs < autorizadoHastaMillis) return
        if (tieneSesionActiva()) return
        activarBloqueoPantalla()
    }

    private fun evaluarBloqueoAlEncender() {
        val ahoraMs = System.currentTimeMillis()
        if (ahoraMs < autorizadoHastaMillis) return
        if (tieneSesionActiva()) return
        activarBloqueoPantalla()
    }

    private fun activarBloqueoPantalla() {
        intentarCrearVentanas()
        val bloqueoView = rootBloqueoView ?: return
        bloqueoPantallaActivo = true

        if (bloqueoView.visibility != View.VISIBLE) {
            bloqueoView.visibility = View.VISIBLE
        }
        tarjetaOverlayView?.visibility = View.GONE
        silenciarAudioTv(true)
    }

    private fun desactivarBloqueoPantalla() {
        if (!bloqueoPantallaActivo && !audioSilenciadoPorBloqueo) return
        bloqueoPantallaActivo = false
        silenciarAudioTv(false)
        rootBloqueoView?.visibility = View.GONE
    }

    private fun silenciarAudioTv(silenciar: Boolean) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (silenciar && !audioSilenciadoPorBloqueo) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                audioSilenciadoPorBloqueo = true
            } else if (!silenciar && audioSilenciadoPorBloqueo) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                audioSilenciadoPorBloqueo = false
            }
        } catch (_: Exception) {}
    }

    private fun intentarCrearVentanas() {
        if (rootBloqueoView != null && tarjetaOverlayView != null) return
        if (!Settings.canDrawOverlays(this)) return

        val tipoVentana = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val ctx = applicationContext
        if (!::windowManager.isInitialized) {
            windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        }
        val metrics = ctx.resources.displayMetrics
        val density = metrics.density
        fun dp(v: Int) = (v * density).toInt()

        if (rootBloqueoView == null) {
            try {
                val frame = FrameLayout(ctx).apply {
                    setBackgroundColor(Color.parseColor("#B3050811"))
                    visibility = View.GONE
                }

                val fondoCartel = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 26f * density
                    setColor(Color.parseColor("#F50F172A"))
                    setStroke((4f * density).toInt().coerceAtLeast(2), Color.parseColor("#EF4444"))
                }

                val cartelCentral = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = fondoCartel
                    setPadding(dp(36), dp(28), dp(36), dp(28))
                    layoutParams = FrameLayout.LayoutParams(
                        (metrics.widthPixels * 0.70f).toInt(),
                        (metrics.heightPixels * 0.70f).toInt(),
                        Gravity.CENTER
                    )
                }

                val fondoBadge = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 50f * density
                    setColor(Color.parseColor("#EF4444"))
                }

                val badgeMarca = TextView(ctx).apply {
                    text = "EJOC GAME'S"
                    textSize = 15f
                    letterSpacing = 0.08f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    background = fondoBadge
                    setPadding(dp(22), dp(7), dp(22), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(22)) }
                }

                val tituloAgotado = TextView(ctx).apply {
                    text = "SE AGOTÓ TU TIEMPO"
                    textSize = 38f
                    gravity = Gravity.CENTER
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(14)) }
                }

                val subtituloRenovar = TextView(ctx).apply {
                    text = "Llama al encargado para renovar"
                    textSize = 20f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#94A3B8"))
                }

                cartelCentral.addView(badgeMarca)
                cartelCentral.addView(tituloAgotado)
                cartelCentral.addView(subtituloRenovar)
                frame.addView(cartelCentral)

                val paramsFull = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    tipoVentana,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.CENTER }

                windowManager.addView(frame, paramsFull)
                rootBloqueoView = frame
            } catch (_: Exception) {
                rootBloqueoView = null
            }
        }

        if (tarjetaOverlayView == null) {
            try {
                val fondo = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14f * density
                    setColor(Color.parseColor("#F20F172A"))
                    setStroke((2f * density).toInt(), Color.parseColor("#38BDF8"))
                }

                tarjetaOverlayView = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = fondo
                    setPadding(dp(18), dp(12), dp(20), dp(12))
                    visibility = View.GONE
                }

                txtMensaje = TextView(ctx).apply {
                    text = ""
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#38BDF8"))
                }

                txtReloj = TextView(ctx).apply {
                    text = ""
                    textSize = 22f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                }

                tarjetaOverlayView?.addView(txtMensaje)
                tarjetaOverlayView?.addView(txtReloj)

                val paramsEsquina = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    tipoVentana,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = dp(32)
                    y = dp(32)
                }

                windowManager.addView(tarjetaOverlayView, paramsEsquina)
                estiloActual = "INICIAL"
                modoBannerGrande = false
            } catch (_: Exception) {
                tarjetaOverlayView = null
            }
        }
    }

    private fun iniciarNotificacionServicio() {
        val channelId = "ejoc_overlay_tv"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "EjocOverlay TV",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("EjocOverlay Activo")
            .setContentText("Servidor local de sala activo")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .build()
        startForeground(301, notif)
    }

    private fun actualizarEstiloCaja(claveEstilo: String, bordeHex: String, colorTextoTitulo: String, colorReloj: String) {
        if (estiloActual == claveEstilo) return
        estiloActual = claveEstilo

        val density = resources.displayMetrics.density
        val grosorBorde = if (claveEstilo == "RUIDO") (4f * density).toInt() else (2f * density).toInt()
        val fondoHex = if (claveEstilo == "RUIDO") "#F70F172A" else "#F20F172A"
        val radio = if (claveEstilo == "RUIDO") 18f * density else 14f * density

        val fondo = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radio
            setColor(Color.parseColor(fondoHex))
            setStroke(grosorBorde, Color.parseColor(bordeHex))
        }
        tarjetaOverlayView?.background = fondo
        txtMensaje?.setTextColor(Color.parseColor(colorTextoTitulo))
        txtReloj?.setTextColor(Color.parseColor(colorReloj))
    }

    private fun aplicarLayoutTarjeta(centradoGrande: Boolean) {
        if (modoBannerGrande == centradoGrande) return
        val tarjeta = tarjetaOverlayView ?: return
        modoBannerGrande = centradoGrande

        val metrics = resources.displayMetrics
        val density = metrics.density
        fun dp(v: Int) = (v * density).toInt()

        val tipoVentana = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = if (centradoGrande) {
            tarjeta.gravity = Gravity.CENTER
            tarjeta.setPadding(dp(32), dp(26), dp(32), dp(26))
            txtMensaje?.apply {
                gravity = Gravity.CENTER
                textSize = 32f
            }
            txtReloj?.apply {
                gravity = Gravity.CENTER
                textSize = 21f
                setPadding(0, dp(8), 0, 0)
            }
            WindowManager.LayoutParams(
                (metrics.widthPixels * 0.86f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                tipoVentana,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                x = 0
                y = 0
            }
        } else {
            tarjeta.gravity = Gravity.START
            tarjeta.setPadding(dp(18), dp(12), dp(20), dp(12))
            txtMensaje?.apply {
                gravity = Gravity.START
                textSize = 14f
            }
            txtReloj?.apply {
                gravity = Gravity.START
                textSize = 22f
                setPadding(0, 0, 0, 0)
            }
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                tipoVentana,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(32)
                y = dp(32)
            }
        }

        try {
            windowManager.updateViewLayout(tarjeta, params)
        } catch (_: Exception) {}
    }

    private fun leerTimestampLocal(nombreArchivo: String): Long {
        val rutas = listOf("/data/local/tmp/$nombreArchivo", "/sdcard/Download/$nombreArchivo")
        for (ruta in rutas) {
            try {
                val f = File(ruta)
                if (f.exists() && f.canRead()) {
                    val v = f.readText().trim().toLongOrNull() ?: 0L
                    if (v > 1700000000L) return v
                }
            } catch (_: Exception) {}
        }
        return 0L
    }

    private fun procesarTickActivo(): EstadoTick {
        intentarCrearVentanas()
        val tarjeta = tarjetaOverlayView ?: return EstadoTick.REPOSO_DETENER
        val ahoraMs = System.currentTimeMillis()
        val ahoraSeg = ahoraMs / 1000L

        if (ahoraMs < ruidoHastaMillis) {
            aplicarLayoutTarjeta(centradoGrande = true)
            txtMensaje?.text = "🔇 MODEREMOS EL RUIDO"
            txtReloj?.text = "Por favor baja el volumen de la voz o se te quitará el servicio"
            actualizarEstiloCaja("RUIDO", "#EF4444", "#FDE047", "#FCA5A5")
            if (tarjeta.visibility != View.VISIBLE) tarjeta.visibility = View.VISIBLE
            return EstadoTick.VISIBLE_1S
        } else if (modoBannerGrande) {
            aplicarLayoutTarjeta(centradoGrande = false)
        }

        val inicioLibre = if (memModo == "LIBRE" || memModo == "ESPERA") memInicioLibre else 0L
        if (inicioLibre > 1700000000L && ahoraSeg >= inicioLibre) {
            if (bloqueoPantallaActivo) desactivarBloqueoPantalla()
            ultimoFinRegistrado = 0L

            val esEspera = (memModo == "ESPERA")
            if (!esEspera && inicioLibre != ultimoLibreRegistrado) {
                ultimoLibreRegistrado = inicioLibre
                ocultarEnMillis = ahoraMs + DURACION_LIBRE_MS
            }

            val debeMostrar = esEspera || (ahoraMs < ocultarEnMillis)
            if (!debeMostrar) {
                if (tarjeta.visibility != View.GONE) tarjeta.visibility = View.GONE
                return EstadoTick.SESION_OCULTA_3S
            }

            val transcurrido = (ahoraSeg - inicioLibre).toInt()
            val h = transcurrido / 3600
            val m = (transcurrido % 3600) / 60
            val s = transcurrido % 60

            txtReloj?.text = String.format("%02d:%02d:%02d", h, m, s)
            txtReloj?.textSize = 26f

            if (esEspera) {
                txtMensaje?.text = "🛡️ Tiempo finalizado (En espera):"
                actualizarEstiloCaja("ESPERA", "#F59E0B", "#FCD34D", "#FFFFFF")
            } else {
                txtMensaje?.text = "⏱️ Tiempo libre activo:"
                actualizarEstiloCaja("LIBRE", "#38BDF8", "#7DD3FC", "#FFFFFF")
            }

            if (tarjeta.visibility != View.VISIBLE) tarjeta.visibility = View.VISIBLE
            return EstadoTick.VISIBLE_1S
        } else {
            ultimoLibreRegistrado = 0L
        }

        val fin = if (memModo == "TIMER") memFin else 0L
        val restante = (fin - ahoraSeg).toInt()
        if (fin > 1700000000L && restante > 0) {
            if (bloqueoPantallaActivo) desactivarBloqueoPantalla()
            if (fin != ultimoFinRegistrado) {
                ultimoFinRegistrado = fin
                ocultarEnMillis = ahoraMs + DURACION_TIMER_MS
            }

            val esAlerta = restante <= 120
            val debeMostrar = esAlerta || (ahoraMs < ocultarEnMillis)
            if (!debeMostrar) {
                if (tarjeta.visibility != View.GONE) tarjeta.visibility = View.GONE
                return EstadoTick.SESION_OCULTA_3S
            }

            val h = restante / 3600
            val m = (restante % 3600) / 60
            val s = restante % 60

            txtMensaje?.text = "⏳ El TV se apagará en:"
            txtReloj?.text = String.format("%02d:%02d:%02d", h, m, s)
            txtReloj?.textSize = 26f

            if (esAlerta) {
                actualizarEstiloCaja("TIMER_ALERTA", "#EF4444", "#FCA5A5", "#FACC15")
            } else {
                actualizarEstiloCaja("TIMER_NORMAL", "#22C55E", "#86EFAC", "#FFFFFF")
            }

            if (tarjeta.visibility != View.VISIBLE) tarjeta.visibility = View.VISIBLE
            return EstadoTick.VISIBLE_1S
        } else if (memModo == "TIMER" && fin > 0L && restante <= 0) {
            // Al llegar a 0: apagar el TV físicamente de inmediato y dejar el bloqueo/silencio armado por si lo encienden manualmente
            memModo = "NONE"
            memFin = 0L
            ultimoFinRegistrado = 0L
            persistirEstado("NONE", 0L, 0L)
            if (tarjeta.visibility != View.GONE) tarjeta.visibility = View.GONE
            apagarTvFisicamente()
            return EstadoTick.REPOSO_DETENER
        } else {
            ultimoFinRegistrado = 0L
        }

        if (tarjeta.visibility != View.GONE) tarjeta.visibility = View.GONE
        if (bloqueoPantallaActivo && rootBloqueoView?.visibility != View.VISIBLE) {
            rootBloqueoView?.visibility = View.VISIBLE
        }
        return EstadoTick.REPOSO_DETENER
    }

    override fun onDestroy() {
        servidorHttp?.detener()
        liberarBloqueosRedYHardware()
        hardwareExecutor.shutdownNow()
        try {
            if (::displayManager.isInitialized) {
                displayManager.unregisterDisplayListener(displayListener)
            }
        } catch (_: Exception) {}
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        silenciarAudioTv(false)
        handler.removeCallbacks(bucleVigilancia)
        bucleActivo = false
        rootBloqueoView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        tarjetaOverlayView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
