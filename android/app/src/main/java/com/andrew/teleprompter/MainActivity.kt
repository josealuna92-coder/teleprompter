package com.andrew.teleprompter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Marco que siempre mide 9:16 y se centra en la pantalla: lo que se ve es lo que se graba. */
class AspectFrame(ctx: Context) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var cw = w
        var ch = w * 16 / 9
        if (ch > h) {
            ch = h
            cw = h * 9 / 16
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY)
        )
    }
}

class MainActivity : AppCompatActivity() {

    // ---------- Ajustes guardados ----------
    private val prefs by lazy { getSharedPreferences("tp", Context.MODE_PRIVATE) }
    private var script = ""
    private var speed = 45        // dp por segundo
    private var fontSp = 34
    private var bandPct = 30      // alto de la franja de texto (% de pantalla)
    private var readPct = 2       // línea de lectura dentro de la franja (%)
    private var lightMode = "auto"
    private var mirror = false
    private var countdownOn = true

    // ---------- Vistas ----------
    private lateinit var root: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var fillView: View
    private lateinit var band: FrameLayout
    private lateinit var scroller: ScrollView
    private lateinit var txt: TextView
    private lateinit var guideL: TextView
    private lateinit var guideR: TextView
    private lateinit var countView: TextView
    private lateinit var playBtn: Button
    private lateinit var recBtn: Button
    private lateinit var speedLabel: TextView
    private lateinit var luxBtn: Button
    private lateinit var micBtn: Button
    private lateinit var levelTrack: FrameLayout
    private lateinit var levelBar: View
    private lateinit var shareBtn: Button

    // ---------- Cámara y grabación ----------
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var lastUri: Uri? = null
    private var recStart = 0L

    // ---------- Estado ----------
    private var inStage = false
    private var pos = 0f
    private var playing = false
    private var lastFrame = 0L
    private var bandH = 0
    private var lum = 128.0
    private var fillOn = false
    private var lastExpo = 0L
    private var lastBright = -2f

    private val ui = Handler(Looper.getMainLooper())
    private val engine = AudioEngine()
    private var micChoice = 0
    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) startCamera()
            else toast("Sin permiso de cámara no se puede grabar")
            if (res[Manifest.permission.RECORD_AUDIO] == true) startAudio()
            else toast("Sin permiso de micrófono: grabará sin audio")
        }

    private val deviceCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { micChanged() }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) { micChanged() }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Int) = dp(v.toFloat()).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Deja que la app dibuje hasta el borde de arriba, junto a la cámara.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        load()
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        showSetup()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inStage) showSetup() else finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (inStage) {
            hideBars()
            startAudio()
        }
    }

    override fun onPause() {
        super.onPause()
        if (recording != null) stopRec()
        setPlaying(false)
        if (inStage) ui.postDelayed({ if (recording == null && !screenActive()) engine.stop() }, 7000)
    }

    private fun screenActive(): Boolean = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)

    // ---------- Guardar / cargar ----------
    private fun load() {
        script = prefs.getString("script", null)
            ?: "Si eres agente inmobiliario y estás empezando, esto te va a ahorrar meses.\n\nPega aquí tu guion completo. Toca el texto para pausar o seguir, y arrastra con el dedo para moverlo."
        speed = prefs.getInt("speed", 45)
        fontSp = prefs.getInt("font", 34)
        bandPct = prefs.getInt("band", 30)
        readPct = prefs.getInt("read", 2)
        lightMode = prefs.getString("light", "auto") ?: "auto"
        mirror = prefs.getBoolean("mirror", false)
        countdownOn = prefs.getBoolean("count", true)
    }

    private fun save() {
        prefs.edit()
            .putString("script", script).putInt("speed", speed).putInt("font", fontSp)
            .putInt("band", bandPct).putInt("read", readPct).putString("light", lightMode)
            .putBoolean("mirror", mirror).putBoolean("count", countdownOn)
            .apply()
    }

    // ---------- Estilos ----------
    private fun round(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r) }

    private fun panelBg() = GradientDrawable().apply {
        setColor(0xFF171A1F.toInt()); cornerRadius = dp(14f); setStroke(dpi(1), 0xFF2A2F37.toInt())
    }

    private fun label(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 15f
        setTypeface(typeface, Typeface.BOLD); setPadding(0, dpi(16), 0, dpi(4))
    }

    private fun styleSel(b: Button, on: Boolean) {
        b.background = round(if (on) Color.WHITE else 0xFF262B33.toInt(), 12f)
        b.setTextColor(if (on) Color.BLACK else Color.WHITE)
    }

    private fun pill(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 14f; setTextColor(Color.WHITE)
        background = round(0xD9282C34.toInt(), 12f)
        minWidth = dpi(46); minimumWidth = dpi(46); minHeight = dpi(46); minimumHeight = dpi(46)
        setPadding(dpi(10), 0, dpi(10), 0)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun slider(title: String, minV: Int, maxV: Int, value: Int, unit: String, onChange: (Int) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val lab = label(title + ": " + value + unit)
        val sb = SeekBar(this).apply {
            max = maxV - minV
            progress = value - minV
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + minV
                    lab.text = title + ": " + v + unit
                    onChange(v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        box.addView(lab)
        box.addView(sb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(40)))
        return box
    }

    private fun check(t: String, v: Boolean, onChange: (Boolean) -> Unit) = CheckBox(this).apply {
        text = t; isChecked = v; setTextColor(Color.WHITE); textSize = 15f
        setPadding(dpi(6), dpi(12), 0, dpi(12))
        setOnCheckedChangeListener { _, c -> onChange(c) }
    }

    // ---------- Micrófono ----------
    private fun externalMics(): List<AudioDeviceInfo> =
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }

    private fun micName(): String {
        val ext = externalMics()
        return if (ext.isNotEmpty()) ext.first().productName.toString() else ""
    }

    private fun micText(): String {
        val n = micName()
        return if (n.isNotEmpty()) "Micrófono externo detectado: " + n + ". Se usará al grabar."
        else "Micrófono: el del teléfono. Conecta el receptor del Boya por USB-C para usarlo."
    }

    private fun paintMic() {
        if (!inStage) return
        val n = engine.routedName
        micBtn.text = if (n.isEmpty()) "Mic: …" else "Mic: " + n
    }

    private fun setLevel(amp: Double) {
        if (!inStage) return
        levelBar.pivotX = 0f
        levelBar.scaleX = (amp * 2.5).coerceIn(0.0, 1.0).toFloat()
    }

    /** Micrófonos disponibles: primero los externos (Boya por USB-C), al final el del teléfono. */
    private fun micOptions(): List<AudioDeviceInfo?> {
        val builtin = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val list = mutableListOf<AudioDeviceInfo?>()
        list.addAll(externalMics())
        list.add(builtin)
        return list
    }

    private fun startAudio() {
        if (!inStage) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val opts = micOptions()
        micChoice = micChoice.coerceIn(0, opts.size - 1)
        if (!engine.start(opts[micChoice])) toast("No se pudo abrir el micrófono")
        ui.postDelayed({ if (inStage) { paintMic(); toast("Micrófono: " + engine.routedName) } }, 1300)
    }

    private fun micChanged() {
        if (!inStage || recording != null) return
        micChoice = 0
        startAudio()
    }

    private fun nextMic() {
        if (recording != null) { toast("No se puede cambiar el micrófono mientras grabas"); return }
        val opts = micOptions()
        if (opts.size < 2) { toast("Solo está el micrófono del teléfono. Conecta el receptor del Boya por USB-C."); return }
        micChoice = (micChoice + 1) % opts.size
        startAudio()
    }

    // ---------- Pantalla 1: guion y ajustes ----------
    private fun showSetup() {
        if (inStage) leaveStage()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(18), dpi(48), dpi(18), dpi(28))
        }
        col.addView(TextView(this).apply {
            text = "Teleprompter"; textSize = 28f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = "Pega tu guion, ajusta y toca Empezar. El texto se lee pegado a la cámara frontal y el video sale vertical 9:16."
            setTextColor(0xFF9AA3AE.toInt()); textSize = 14f; setPadding(0, dpi(4), 0, dpi(12))
        })
        val edit = EditText(this).apply {
            setText(script); setTextColor(Color.WHITE); textSize = 17f; gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 8; background = panelBg(); setPadding(dpi(14), dpi(14), dpi(14), dpi(14))
            hint = "Escribe o pega aquí tu guion…"; setHintTextColor(0xFF6B7380.toInt())
        }
        col.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(slider("Velocidad", 10, 200, speed, "") { speed = it })
        col.addView(slider("Tamaño de letra", 18, 64, fontSp, "") { fontSp = it })
        col.addView(slider("Alto de la franja de texto", 12, 60, bandPct, "% de la pantalla") { bandPct = it })
        col.addView(slider("Línea de lectura (0 = pegada a la cámara)", 0, 40, readPct, "%") { readPct = it })

        col.addView(label("Luz"))
        val lightRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val opts = listOf("auto" to "Automática", "on" to "Relleno fijo", "off" to "Apagada")
        val btns = mutableListOf<Button>()
        opts.forEach { (k, t) ->
            val b = pill(t) {}
            b.setOnClickListener {
                lightMode = k
                btns.forEachIndexed { i, bb -> styleSel(bb, opts[i].first == lightMode) }
            }
            btns.add(b)
            lightRow.addView(b, LinearLayout.LayoutParams(0, dpi(48), 1f).apply { marginEnd = dpi(6) })
        }
        btns.forEachIndexed { i, bb -> styleSel(bb, opts[i].first == lightMode) }
        col.addView(lightRow)
        col.addView(TextView(this).apply {
            text = "Automática: si estás oscuro, sube el brillo y enciende un marco blanco como aro de luz, y ajusta la exposición de la cámara."
            setTextColor(0xFF9AA3AE.toInt()); textSize = 13f; setPadding(0, dpi(6), 0, 0)
        })
        col.addView(check("Texto en espejo (solo para vidrio de teleprompter)", mirror) { mirror = it })
        col.addView(check("Cuenta regresiva de 3 segundos", countdownOn) { countdownOn = it })
        col.addView(TextView(this).apply {
            text = micText(); setTextColor(0xFF9AA3AE.toInt()); textSize = 14f; setPadding(0, dpi(10), 0, dpi(6))
        })
        val go = Button(this).apply {
            text = "Empezar"; textSize = 18f; setTextColor(Color.BLACK); isAllCaps = false
            background = round(Color.WHITE, 16f); stateListAnimator = null
            setOnClickListener {
                script = edit.text.toString()
                save()
                showStage()
            }
        }
        col.addView(go, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(56)).apply { topMargin = dpi(10) })
        val sv = ScrollView(this).apply { setBackgroundColor(0xFF0D0F12.toInt()); addView(col) }
        root.removeAllViews()
        root.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        WindowInsetsControllerCompat(window, root).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun hideBars() {
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ---------- Pantalla 2: cámara + texto ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun showStage() {
        inStage = true
        val stage = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        val frame = AspectFrame(this).apply {
            addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        stage.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        fillView = View(this).apply {
            background = GradientDrawable().apply { setColor(Color.TRANSPARENT); setStroke(dpi(34), Color.WHITE) }
            alpha = 0f
        }
        stage.addView(fillView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Franja de texto pegada arriba, junto a la cámara
        val screenH = if (root.height > 0) root.height else resources.displayMetrics.heightPixels
        bandH = screenH * bandPct / 100
        band = FrameLayout(this).apply { setBackgroundColor(Color.argb(115, 0, 0, 0)) }
        scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        txt = TextView(this).apply {
            text = script; setTextColor(Color.WHITE); gravity = Gravity.CENTER_HORIZONTAL
            setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(8f, 0f, 2f, Color.BLACK)
            setLineSpacing(0f, 1.12f)
        }
        scroller.addView(txt, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        band.addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        guideL = TextView(this).apply { text = "▶"; setTextColor(0xFFFF3B30.toInt()); textSize = 16f }
        guideR = TextView(this).apply { text = "◀"; setTextColor(0xFFFF3B30.toInt()); textSize = 16f }
        band.addView(guideL, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.TOP))
        band.addView(guideR, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.TOP))
        stage.addView(band, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bandH, Gravity.TOP))

        // Tocar = pausa/sigue; arrastrar = mover el texto
        var downY = 0f
        var lastY = 0f
        var moved = false
        scroller.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; lastY = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (moved || abs(e.rawY - downY) > dp(8f)) {
                        if (!moved) setPlaying(false)
                        moved = true
                        pos = (pos - (e.rawY - lastY)).coerceAtLeast(0f)
                        lastY = e.rawY
                        applyPos()
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) togglePlay()
            }
            true
        }

        countView = TextView(this).apply {
            textSize = 110f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(24f, 0f, 4f, Color.BLACK); gravity = Gravity.CENTER; visibility = View.GONE
        }
        stage.addView(countView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Controles abajo
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(6), dpi(10), dpi(6), dpi(20))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, 0xE6000000.toInt()))
        }
        fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun add(r: LinearLayout, v: View) {
            r.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(48)).apply { setMargins(dpi(3), dpi(3), dpi(3), dpi(3)) })
        }
        val r1 = row()
        val r2 = row()
        val r3 = row()
        speedLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER; minWidth = dpi(64) }
        add(r1, pill("−") { changeSpeed(-5) })
        r1.addView(speedLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(48)))
        add(r1, pill("+") { changeSpeed(5) })
        add(r1, pill("A−") { changeFont(-2) })
        add(r1, pill("A+") { changeFont(2) })
        add(r1, pill("▲") { moveRead(-1) })
        add(r1, pill("▼") { moveRead(1) })

        luxBtn = pill("Luz") { cycleLight() }
        micBtn = pill("Mic") { nextMic() }
        micBtn.maxWidth = dpi(200)
        micBtn.setSingleLine(true)
        add(r2, luxBtn)
        add(r2, micBtn)

        playBtn = pill("▶") { togglePlay() }
        playBtn.background = round(Color.WHITE, 12f)
        playBtn.setTextColor(Color.BLACK)
        playBtn.minWidth = dpi(72)
        recBtn = pill("● Grabar") { if (recording != null) stopRec() else startRec() }
        recBtn.background = round(0xFFFF3B30.toInt(), 12f)
        recBtn.minWidth = dpi(110)
        shareBtn = pill("Compartir") { shareLast() }
        shareBtn.visibility = View.GONE
        add(r3, pill("Guion") { showSetup() })
        add(r3, pill("⟲") { setPlaying(false); pos = 0f; applyPos(); toast("Al inicio") })
        add(r3, playBtn)
        add(r3, recBtn)
        add(r3, shareBtn)

        levelTrack = FrameLayout(this).apply { background = round(0x33FFFFFF, 2f) }
        levelBar = View(this).apply { background = round(0xFF34C759.toInt(), 2f) }
        levelTrack.addView(levelBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        levelBar.scaleX = 0f

        bar.addView(r1)
        bar.addView(r2)
        bar.addView(levelTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(4)).apply { setMargins(dpi(40), dpi(2), dpi(40), dpi(4)) })
        bar.addView(r3)
        stage.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        root.removeAllViews()
        root.addView(stage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        hideBars()

        pos = 0f
        lastFrame = 0L
        lastBright = -2f
        applyText()
        changeSpeed(0)
        paintMic()
        audio.registerAudioDeviceCallback(deviceCb, ui)
        Choreographer.getInstance().postFrameCallback(frameCb)
        ui.postDelayed(lightTick, 600)

        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (need.isEmpty()) { startCamera(); startAudio() } else permLauncher.launch(need.toTypedArray())
    }

    private fun leaveStage() {
        if (recording != null) stopRec()
        setPlaying(false)
        inStage = false
        Choreographer.getInstance().removeFrameCallback(frameCb)
        ui.removeCallbacksAndMessages(null)
        try { audio.unregisterAudioDeviceCallback(deviceCb) } catch (e: Exception) {}
        engine.stop()
        cameraProvider?.unbindAll()
        camera = null
        videoCapture = null
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    private fun applyText() {
        val readY = bandH * readPct / 100
        txt.textSize = fontSp.toFloat()
        txt.setPadding(dpi(18), readY, dpi(18), bandH)
        txt.scaleX = if (mirror) -1f else 1f
        val fontPx = dp(fontSp.toFloat()) * resources.configuration.fontScale
        val top = (readY + fontPx * 0.62f - dp(12f)).toInt().coerceAtLeast(0)
        (guideL.layoutParams as FrameLayout.LayoutParams).topMargin = top
        (guideR.layoutParams as FrameLayout.LayoutParams).topMargin = top
        guideL.requestLayout()
        guideR.requestLayout()
        applyPos()
    }

    private fun applyPos() { scroller.scrollTo(0, pos.toInt()) }

    private fun changeSpeed(d: Int) {
        speed = (speed + d).coerceIn(10, 200)
        speedLabel.text = speed.toString() + " vel"
        save()
    }

    private fun changeFont(d: Int) {
        fontSp = (fontSp + d).coerceIn(18, 64)
        save()
        applyText()
    }

    private fun moveRead(d: Int) {
        readPct = (readPct + d).coerceIn(0, 40)
        save()
        applyText()
        toast(if (readPct == 0) "Al máximo arriba" else "Línea de lectura: " + readPct + "%")
    }

    private fun setPlaying(p: Boolean) {
        playing = p
        if (inStage) playBtn.text = if (p) "❚❚" else "▶"
    }

    private fun togglePlay() {
        if (playing) setPlaying(false)
        else if (pos <= 0f) countdown { setPlaying(true) }
        else setPlaying(true)
    }

    private fun countdown(after: () -> Unit) {
        if (!countdownOn) { after(); return }
        var n = 3
        countView.text = "3"
        countView.visibility = View.VISIBLE
        val r = object : Runnable {
            override fun run() {
                n--
                if (n <= 0) {
                    countView.visibility = View.GONE
                    after()
                } else {
                    countView.text = n.toString()
                    ui.postDelayed(this, 1000)
                }
            }
        }
        ui.postDelayed(r, 1000)
    }

    private val frameCb = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!inStage) return
            if (lastFrame != 0L && playing) {
                val dt = (frameTimeNanos - lastFrame) / 1_000_000_000f
                pos += dp(speed.toFloat()) * dt
                val maxPos = (txt.height - scroller.height).coerceAtLeast(0).toFloat()
                if (pos >= maxPos) {
                    pos = maxPos
                    setPlaying(false)
                    toast("Fin del guion")
                }
                applyPos()
            }
            setLevel(engine.level)
            lastFrame = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ---------- Luz automática ----------
    private fun cycleLight() {
        lightMode = when (lightMode) { "auto" -> "on"; "on" -> "off"; else -> "auto" }
        save()
        adaptLight()
    }

    private fun setBrightness(v: Float) {
        if (v == lastBright) return
        lastBright = v
        window.attributes = window.attributes.apply { screenBrightness = v }
    }

    private val lightTick = object : Runnable {
        override fun run() {
            if (!inStage) return
            val bmp: Bitmap? = try { previewView.bitmap } catch (e: Exception) { null }
            if (bmp != null) {
                val s = Bitmap.createScaledBitmap(bmp, 24, 24, false)
                val px = IntArray(24 * 24)
                s.getPixels(px, 0, 24, 0, 0, 24, 24)
                var sum = 0.0
                for (c in px) sum += 0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)
                lum = lum * 0.7 + (sum / px.size) * 0.3
                if (s !== bmp) s.recycle()
                bmp.recycle()
            }
            adaptLight()
            paintMic()
            ui.postDelayed(this, 500)
        }
    }

    private fun adaptLight() {
        if (!inStage) return
        if (lightMode == "auto") {
            if (lum < 70) fillOn = true else if (lum > 115) fillOn = false
        } else {
            fillOn = lightMode == "on"
        }
        fillView.animate().alpha(if (fillOn) 1f else 0f).setDuration(400).start()
        setBrightness(if (fillOn) 1f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        val shade = if (lightMode == "auto" && lum > 165) 175 else 115
        band.setBackgroundColor(Color.argb(shade, 0, 0, 0))
        val cam = camera
        if (lightMode == "auto" && cam != null && System.currentTimeMillis() - lastExpo > 1200) {
            lastExpo = System.currentTimeMillis()
            val es = cam.cameraInfo.exposureState
            if (es.isExposureCompensationSupported) {
                val r = es.exposureCompensationRange
                val cur = es.exposureCompensationIndex
                val tgt = (if (lum < 90) cur + 1 else if (lum > 165) cur - 1 else cur).coerceIn(r.lower, r.upper)
                if (tgt != cur) cam.cameraControl.setExposureCompensationIndex(tgt)
            }
        }
        val lvl = if (lum < 70) "baja" else if (lum > 165) "alta" else "bien"
        val mode = when (lightMode) { "auto" -> "Luz auto"; "on" -> "Relleno"; else -> "Luz off" }
        luxBtn.text = mode + " · " + lvl
    }

    // ---------- Cámara ----------
    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            if (!inStage) return@addListener
            val provider = fut.get()
            cameraProvider = provider
            val rs = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()
            val preview = Preview.Builder().setResolutionSelector(rs).build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .build()
            val vc = VideoCapture.withOutput(recorder)
            videoCapture = vc
            try {
                provider.unbindAll()
                val cam = provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, vc)
                camera = cam
                cam.cameraControl.setLinearZoom(0f)
            } catch (e: Exception) {
                toast("No se pudo abrir la cámara: " + e.message)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------- Grabación ----------
    // El video sale de CameraX sin audio; el audio lo graba AudioEngine con el micrófono elegido
    // (el Boya si está conectado) y al final se juntan en un solo .mp4 en la Galería.
    private fun startRec() {
        val vc = videoCapture
        if (vc == null) { toast("La cámara aún no está lista"); return }
        val name = "toma-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val vFile = File(cacheDir, "take-video.mp4")
        val aFile = File(cacheDir, "take-audio.m4a")
        vFile.delete()
        aFile.delete()
        val out = FileOutputOptions.Builder(vFile).build()
        val pending = vc.output.prepareRecording(this, out)
        setPlaying(false)
        shareBtn.visibility = View.GONE
        countdown {
            if (!inStage) return@countdown
            recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
                when (ev) {
                    is VideoRecordEvent.Start -> {
                        recStart = System.currentTimeMillis()
                        engine.beginRecording(aFile)
                        if (inStage) recBtn.text = "■ 0:00"
                    }
                    is VideoRecordEvent.Status -> {
                        val s = (System.currentTimeMillis() - recStart) / 1000
                        if (inStage) recBtn.text = "■ " + (s / 60) + ":" + String.format(Locale.US, "%02d", s % 60)
                    }
                    is VideoRecordEvent.Finalize -> {
                        recording = null
                        if (inStage) recBtn.text = "Guardando…"
                        val videoOk = vFile.exists() && vFile.length() > 0
                        Thread {
                            val audioOk = engine.endRecording()
                            val uri = if (videoOk) Merge.toGallery(this, vFile, if (audioOk) aFile else null, name) else null
                            runOnUiThread {
                                if (inStage) recBtn.text = "● Grabar"
                                if (uri != null) {
                                    lastUri = uri
                                    if (inStage) shareBtn.visibility = View.VISIBLE
                                    toast(if (audioOk) "Video guardado en la Galería (Movies/Teleprompter)" else "Video guardado, pero sin audio")
                                } else {
                                    toast("No se pudo guardar el video (error " + ev.error + ")")
                                }
                            }
                        }.start()
                    }
                    else -> {}
                }
            }
            setPlaying(true)
        }
    }

    private fun stopRec() {
        recording?.stop()
        recording = null
        setPlaying(false)
    }

    private fun shareLast() {
        val u = lastUri ?: return
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, u)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Compartir video"))
    }
}
