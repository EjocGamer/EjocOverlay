package com.salajuegos.ejocoverlay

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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.File

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager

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

    // Estados en memoria: "TIMER", "LIBRE", "ESPERA", "NONE"
    private var memModo: String = "NONE"
    private var memFin: Long = 0L
    private var memInicioLibre: Long = 0L

    // Caché de lectura de archivos para evitar I/O innecesario
    private var ultimaLecturaDiscoMs: Long = 0L
    private var cacheLibreDisco: Long = 0L
    private var cacheFinDisco: Long = 0L

    // Caché de estilo visual
    private var estiloActual: String = "INICIAL"

    // Control de bloqueo basado en eventos de hardware
    private var bloqueoPantallaActivo: Boolean = false
    private var autorizadoHastaMillis: Long = 0L
    private var audioSilenciadoPorBloqueo: Boolean = false
    private var ultimoEstadoDisplay: Int = Display.STATE_UNKNOWN

    private val DURACION_TIMER_MS = 5000L
    private val DURACION_LIBRE_MS = 10000L
    private val DURACION_RUIDO_MS = 10000L
    private val INTERVALO_VISIBLE_MS = 1000L
    private val INTERVALO_SEGUNDO_PLANO_MS = 5000L
    private val INTERVALO_DISCO_MS = 5000L

    // Listener de hardware de pantalla: dispara al instante cuando el panel del TV enciende o apaga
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
                // Pre-armar bloqueo en reposo si no hay sesión, para que al encender sea 0 ms
                prepararEstadoEnReposo()
            }
        }
    }

    // Respaldo para placas antiguas que solo emiten Broadcast de pantalla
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
                EstadoTick.SESION_OCULTA_5S -> {
                    bucleActivo = true
                    handler.postDelayed(this, INTERVALO_SEGUNDO_PLANO_MS)
                }
                EstadoTick.REPOSO_DETENER -> {
                    // Sin sesión ni alertas activas: detener el bucle por completo (0% CPU)
                    bucleActivo = false
                }
            }
        }
    }

    private enum class EstadoTick {
        VISIBLE_1S,
        SESION_OCULTA_5S,
        REPOSO_DETENER
    }

    override fun onCreate() {
        super.onCreate()
        iniciarNotificacionServicio()
        intentarCrearVentanas()

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager.registerDisplayListener(displayListener, handler)

        val filtro = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filtro)

        // Sincronizar archivos una sola vez al arrancar el servicio
        cacheLibreDisco = leerTimestampLocal("sala_libre.txt")
        cacheFinDisco = leerTimestampLocal("sala_fin.txt")
        ultimaLecturaDiscoMs = System.currentTimeMillis()

        ultimoEstadoDisplay = obtenerEstadoDisplayPrincipal()
        if (ultimoEstadoDisplay == Display.STATE_ON) {
            evaluarBloqueoAlEncender()
        }
        arrancarBucleSiNecesario()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intentarCrearVentanas()

        val accion = intent?.getStringExtra("accion")
        val valorTs = intent?.getLongExtra("ts", 0L) ?: 0L
        if (accion != null) {
            ultimaLecturaDiscoMs = 0L
            when (accion) {
                "TIMER" -> {
                    autorizadoHastaMillis = System.currentTimeMillis() + 10000L
                    desactivarBloqueoPantalla()
                    memModo = "TIMER"
                    memFin = valorTs
                    memInicioLibre = 0L
                    ultimoLibreRegistrado = 0L
                }
                "LIBRE" -> {
                    autorizadoHastaMillis = System.currentTimeMillis() + 10000L
                    desactivarBloqueoPantalla()
                    memModo = "LIBRE"
                    memInicioLibre = valorTs
                    memFin = 0L
                    ultimoFinRegistrado = 0L
                    ultimoLibreRegistrado = valorTs
                    ocultarEnMillis = System.currentTimeMillis() + DURACION_LIBRE_MS
                }
                "ESPERA" -> {
                    autorizadoHastaMillis = System.currentTimeMillis() + 10000L
                    desactivarBloqueoPantalla()
                    memModo = "ESPERA"
                    memInicioLibre = valorTs
                    memFin = 0L
                    ultimoFinRegistrado = 0L
                }
                "RUIDO" -> {
                    ruidoHastaMillis = System.currentTimeMillis() + DURACION_RUIDO_MS
                }
                "PERMITIR" -> {
                    autorizadoHastaMillis = System.currentTimeMillis() + 25000L
                    desactivarBloqueoPantalla()
                }
                "CLEAR" -> {
                    ruidoHastaMillis = 0L
                    memModo = "NONE"
                    memFin = 0L
                    memInicioLibre = 0L
                    ultimoFinRegistrado = 0L
                    ultimoLibreRegistrado = 0L
                    cacheLibreDisco = 0L
                    cacheFinDisco = 0L
                    desactivarBloqueoPantalla()
                }
            }
        }

        arrancarBucleSiNecesario()
        return START_STICKY
    }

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

    private fun tieneSesionActivaEnMemoriaODisco(): Boolean {
        val ahoraSeg = System.currentTimeMillis() / 1000L

        val inicioLibre = when {
            memModo == "LIBRE" || memModo == "ESPERA" -> memInicioLibre
            cacheLibreDisco > 0L -> cacheLibreDisco
            else -> leerTimestampLocal("sala_libre.txt").also { cacheLibreDisco = it }
        }
        if (inicioLibre > 1700000000L && ahoraSeg >= inicioLibre) return true

        val fin = when {
            memModo == "TIMER" -> memFin
            cacheFinDisco > 0L -> cacheFinDisco
            else -> leerTimestampLocal("sala_fin.txt").also { cacheFinDisco = it }
        }
        if (fin > 1700000000L && (fin - ahoraSeg) > 0) return true

        return false
    }

    private fun prepararEstadoEnReposo() {
        val ahoraMs = System.currentTimeMillis()
        if (ahoraMs < autorizadoHastaMillis) return
        if (tieneSesionActivaEnMemoriaODisco()) return
        // Deja el cartel ya visible en la capa overlay mientras el panel físico está apagado:
        // en el instante en que el usuario pulse Power en el control, ya está dibujado (0 ms de demora)
        activarBloqueoPantalla()
    }

    private fun evaluarBloqueoAlEncender() {
        val ahoraMs = System.currentTimeMillis()
        if (ahoraMs < autorizadoHastaMillis) return
        if (tieneSesionActivaEnMemoriaODisco()) return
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
        } catch (_: Exception) {
        }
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

        // 1. Cartel nativo de tiempo agotado / pantalla bloqueada (70% de la pantalla)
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
                    ).apply {
                        setMargins(0, 0, 0, dp(22))
                    }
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
                    ).apply {
                        setMargins(0, 0, 0, dp(14))
                    }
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
                ).apply {
                    gravity = Gravity.CENTER
                }

                windowManager.addView(frame, paramsFull)
                rootBloqueoView = frame
            } catch (_: Exception) {
                rootBloqueoView = null
            }
        }

        // 2. Tarjeta flotante de avisos y tiempos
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
            .setContentText("Mostrando avisos de tiempo en pantalla")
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
        } catch (_: Exception) {
        }
    }

    private fun leerTimestampLocal(nombreArchivo: String): Long {
        val rutas = listOf(
            "/data/local/tmp/$nombreArchivo",
            "/sdcard/Download/$nombreArchivo"
        )
        for (ruta in rutas) {
            try {
                val f = File(ruta)
                if (f.exists() && f.canRead()) {
                    val v = f.readText().trim().toLongOrNull() ?: 0L
                    if (v > 1700000000L) return v
                }
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    private fun procesarTickActivo(): EstadoTick {
        intentarCrearVentanas()
        val tarjeta = tarjetaOverlayView ?: return EstadoTick.REPOSO_DETENER
        val ahoraMs = System.currentTimeMillis()
        val ahoraSeg = ahoraMs / 1000L

        // 0. Prioridad visual temporal: Alerta de ruido (10 segundos centrado en pantalla)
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

        if (ahoraMs - ultimaLecturaDiscoMs >= INTERVALO_DISCO_MS) {
            cacheLibreDisco = leerTimestampLocal("sala_libre.txt")
            cacheFinDisco = leerTimestampLocal("sala_fin.txt")
            ultimaLecturaDiscoMs = ahoraMs
        }

        // 1. Verificar Tiempo Libre (10 segundos) o Ventana de Espera (Fijo)
        val inicioLibre = if (cacheLibreDisco > 0L) {
            cacheLibreDisco
        } else if (memModo == "LIBRE" || memModo == "ESPERA") {
            memInicioLibre
        } else {
            0L
        }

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
                return EstadoTick.SESION_OCULTA_5S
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

        // 2. Verificar Temporizador normal (5s al agregar + permanente en alerta 2 min)
        val fin = if (cacheFinDisco > 0L) {
            cacheFinDisco
        } else if (memModo == "TIMER") {
            memFin
        } else {
            0L
        }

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
                return EstadoTick.SESION_OCULTA_5S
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
        } else {
            ultimoFinRegistrado = 0L
        }

        // 3. Sin sesión activa ni alertas: ocultar tarjeta flotante y detener el bucle (0% CPU)
        if (tarjeta.visibility != View.GONE) tarjeta.visibility = View.GONE
        if (bloqueoPantallaActivo && rootBloqueoView?.visibility != View.VISIBLE) {
            rootBloqueoView?.visibility = View.VISIBLE
        }
        return EstadoTick.REPOSO_DETENER
    }

    override fun onDestroy() {
        try {
            if (::displayManager.isInitialized) {
                displayManager.unregisterDisplayListener(displayListener)
            }
        } catch (_: Exception) {}
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        silenciarAudioTv(false)
        handler.removeCallbacks(bucleVigilancia)
        bucleActivo = false
        rootBloqueoView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        tarjetaOverlayView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
