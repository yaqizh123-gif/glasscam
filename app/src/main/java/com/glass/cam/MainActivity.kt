package com.glass.cam

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.camera.core.*
import androidx.camera.core.Camera as CameraX
import androidx.camera.core.resolutionselector.*
import androidx.camera.extensions.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView

class MainActivity : ComponentActivity(), SensorEventListener {
    private lateinit var preview: PreviewView
    private lateinit var top: LinearLayout
    private lateinit var zooms: LinearLayout
    private lateinit var panel: GridLayout
    private lateinit var bottom: LinearLayout
    private lateinit var overlay: Overlay
    private lateinit var count: TextView
    private var provider: ProcessCameraProvider? = null
    private var ext: ExtensionsManager? = null
    private var camera: CameraX? = null
    private var photo: ImageCapture? = null
    private var video: VideoCapture<Recorder>? = null
    private var rec: Recording? = null
    private var front = false
    private var videoMode = false
    private var flash = ImageCapture.FLASH_MODE_OFF
    private var timer = 0
    private var wide = false
    private var mode = ExtensionMode.NONE
    private var quality: Quality = Quality.FHD
    private var busy = false
    private var rotation = Surface.ROTATION_0
    private val handler = Handler(Looper.getMainLooper())
    private val sensors by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val orientation by lazy { object : OrientationEventListener(this) {
        override fun onOrientationChanged(d: Int) {
            if (d < 0) return
            rotation = when (d) { in 45..134 -> Surface.ROTATION_270; in 135..224 -> Surface.ROTATION_180; in 225..314 -> Surface.ROTATION_90; else -> Surface.ROTATION_0 }
            photo?.targetRotation = rotation
        }
    } }
    private val ask = registerForActivityResult(RequestMultiplePermissions()) { start() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun granted(p: String) = checkSelfPermission(p) == PERMISSION_GRANTED
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun glass(r: Int, on: Boolean = false) = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        intArrayOf(0x66FFFFFF, 0x22FFFFFF, 0x44FFFFFF)).apply {
        cornerRadius = dp(r).toFloat()
        setStroke(dp(1), if (on) Color.YELLOW else 0x88FFFFFF.toInt())
    }

    private fun button(t: String, on: Boolean = false, w: Int = 64, h: Int = 48, click: () -> Unit) = TextView(this).apply {
        text = t; gravity = Gravity.CENTER; textSize = 12f
        setTextColor(if (on) Color.YELLOW else Color.WHITE)
        background = glass(h / 2, on)
        layoutParams = LinearLayout.LayoutParams(dp(w), dp(h)).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        setOnClickListener { if (!busy) click() }
    }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        overlay = Overlay()
        top = row(); zooms = row()
        bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel = GridLayout(this).apply { columnCount = 3; setPadding(dp(12), dp(12), dp(12), dp(12)); background = glass(32); visibility = View.GONE }
        count = TextView(this).apply { textSize = 96f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }
        root.addView(preview, -1, -1); root.addView(overlay, -1, -1); root.addView(count, -1, -1)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        val low = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        low.addView(panel, -2, -2); low.addView(zooms); low.addView(bottom)
        root.addView(low, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val z = camera?.cameraInfo?.zoomState?.value ?: return true
                camera?.cameraControl?.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
                return true
            }
        })
        preview.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (e.action == MotionEvent.ACTION_UP && !pinch.isInProgress && e.eventTime - e.downTime < 200) {
                panel.visibility = View.GONE
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(preview.meteringPointFactory.createPoint(e.x, e.y)).build())
            }
            true
        }
        val need = mutableListOf(CAMERA, RECORD_AUDIO)
        if (Build.VERSION.SDK_INT < 29) need.add(WRITE_EXTERNAL_STORAGE)
        ask.launch(need.toTypedArray())
    }

    private fun start() {
        if (!granted(CAMERA)) { toast("Izin kamera diperlukan"); return }
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val p = f.get(); provider = p
            val e = ExtensionsManager.getInstanceAsync(this, p)
            e.addListener({ ext = runCatching { e.get() }.getOrNull(); bind() }, mainExecutor2())
        }, mainExecutor2())
    }

    private fun mainExecutor2() = java.util.concurrent.Executor { handler.post(it) }

    private fun selector() = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    private fun supports(m: Int) = ext?.isExtensionAvailable(selector(), m) == true

    private fun bind() {
        val p = provider ?: return
        if (!p.hasCamera(selector())) front = !front
        if (mode != ExtensionMode.NONE && !supports(mode)) mode = ExtensionMode.NONE
        val ratio = if (wide) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val res = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO)).build()
        val view = Preview.Builder().setResolutionSelector(res).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        photo = null; video = null
        try {
            p.unbindAll()
            camera = if (videoMode) {
                val r = Recorder.Builder().setAspectRatio(ratio)
                    .setQualitySelector(QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(quality))).build()
                video = VideoCapture.withOutput(r)
                p.bindToLifecycle(this, selector(), view, video!!)
            } else {
                photo = ImageCapture.Builder().setResolutionSelector(res).setFlashMode(flash).setTargetRotation(rotation).build()
                val s = if (mode == ExtensionMode.NONE) selector() else ext!!.getExtensionEnabledCameraSelector(selector(), mode)
                p.bindToLifecycle(this, s, view, photo!!)
            }
        } catch (e: Exception) { camera = null; toast("Kamera gagal: ${e.message}") }
        draw()
    }

    private fun draw() {
        val c = camera ?: return
        val info = c.cameraInfo
        top.removeAllViews(); zooms.removeAllViews(); panel.removeAllViews(); bottom.removeAllViews()
        fun tile(t: String, on: Boolean = false, click: () -> Unit) = panel.addView(button(t, on, 88, 64, click).apply {
            layoutParams = GridLayout.LayoutParams().apply { width = dp(88); height = dp(64); setMargins(dp(4), dp(4), dp(4), dp(4)) }
        })
        if (info.hasFlashUnit()) {
            val name = arrayOf("AUTO", "ON", "OFF")[flash]
            tile("⚡ FLASH\n$name", flash != ImageCapture.FLASH_MODE_OFF) {
                flash = (flash + 1) % 3; photo?.flashMode = flash; draw()
            }
        }
        if (!videoMode) {
            for ((m, n) in listOf(ExtensionMode.BOKEH to "DEPTH", ExtensionMode.NIGHT to "NIGHT"))
                if (supports(m)) tile(n, mode == m) { mode = if (mode == m) ExtensionMode.NONE else m; bind() }
            tile("TIMER\n${timer}s", timer > 0) { timer = when (timer) { 0 -> 3; 3 -> 10; else -> 0 }; draw() }
        }
        val ex = info.exposureState
        if (ex.isExposureCompensationSupported) {
            val step = ex.exposureCompensationStep.toFloat()
            val i = ex.exposureCompensationIndex
            tile("EXPOSURE\n%+.1f".format(i * step), i != 0) {
                val r = ex.exposureCompensationRange
                val next = i + Math.round(0.5f / step).coerceAtLeast(1)
                c.cameraControl.setExposureCompensationIndex(if (next > r.upper) r.lower else next)
                    .addListener({ draw() }, mainExecutor2())
            }
        }
        tile("ASPECT\n${if (wide) "16:9" else "4:3"}") { wide = !wide; bind() }
        tile("GRID", overlay.grid) { overlay.grid = !overlay.grid; overlay.invalidate(); draw() }
        if (sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null)
            tile("LEVEL", overlay.level) { overlay.level = !overlay.level; overlay.invalidate(); draw() }
        if (videoMode) {
            val list = Recorder.getVideoCapabilities(info).getSupportedQualities(DynamicRange.SDR)
            val names = mapOf(Quality.UHD to "4K", Quality.FHD to "1080p", Quality.HD to "720p", Quality.SD to "480p")
            val cur = if (quality in list) quality else list.firstOrNull()
            if (cur != null) top.addView(button(names[cur] ?: "HD") { quality = list[(list.indexOf(cur) + 1) % list.size]; bind() })
        }
        val z = info.zoomState.value
        if (z != null) for (v in floatArrayOf(0.5f, 1f, 2f, 5f))
            if (v >= z.minZoomRatio && v <= z.maxZoomRatio)
                zooms.addView(button("${v}×".replace(".0", ""), false, 44, 44) { c.cameraControl.setZoomRatio(v) })
        val modes = row()
        for ((v, n) in listOf(true to "VIDEO", false to "FOTO"))
            modes.addView(button(n, videoMode == v, 88, 40) { if (videoMode != v) { videoMode = v; bind() } })
        val actions = row()
        actions.addView(button("⋯", false, 56, 56) { panel.visibility = if (panel.visibility == View.GONE) View.VISIBLE else View.GONE })
        actions.addView(View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (videoMode) Color.RED else Color.WHITE); setStroke(dp(4), Color.GRAY) }
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply { marginStart = dp(40); marginEnd = dp(40) }
            setOnClickListener { shutter() }
        })
        actions.addView(button("⟲", false, 56, 56) { front = !front; bind() })
        bottom.addView(actions); bottom.addView(modes)
    }

    private fun values(type: String, dir: String) = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "GC_${System.currentTimeMillis()}")
        put(MediaStore.MediaColumns.MIME_TYPE, type)
        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/GlassCam")
    }

    private fun shutter() {
        rec?.let { it.stop(); rec = null; return }
        if (busy) return
        panel.visibility = View.GONE
        if (videoMode) record() else { busy = true; tick(timer) }
    }

    private fun tick(n: Int) {
        if (n > 0) { count.text = "$n"; handler.postDelayed({ tick(n - 1) }, 1000); return }
        count.text = ""
        val cap = photo ?: run { busy = false; return }
        val out = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values("image/jpeg", "DCIM")).build()
        cap.takePicture(out, mainExecutor2(), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { busy = false; toast("Foto tersimpan") }
            override fun onError(e: ImageCaptureException) { busy = false; toast("Gagal: ${e.message}") }
        })
    }

    @SuppressLint("MissingPermission")
    private fun record() {
        val v = video ?: return
        v.targetRotation = rotation
        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values("video/mp4", "DCIM")).build()
        var pending = v.output.prepareRecording(this, out)
        if (granted(RECORD_AUDIO)) pending = pending.withAudioEnabled()
        busy = true
        if (flash == ImageCapture.FLASH_MODE_ON) camera?.cameraControl?.enableTorch(true)
        rec = pending.start(mainExecutor2()) { e ->
            if (e is VideoRecordEvent.Status) count.apply { textSize = 24f; gravity = Gravity.CENTER_HORIZONTAL; text = "\n\n● ${e.recordingStats.recordedDurationNanos / 1_000_000_000}s" }
            if (e is VideoRecordEvent.Finalize) {
                busy = false; rec = null; count.text = ""; count.textSize = 96f; count.gravity = Gravity.CENTER
                camera?.cameraControl?.enableTorch(false)
                toast(if (e.hasError()) "Rekaman error ${e.error}" else "Video tersimpan")
            }
        }
    }

    override fun onResume() {
        super.onResume(); orientation.enable()
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onPause() {
        super.onPause(); orientation.disable(); sensors.unregisterListener(this)
        handler.removeCallbacksAndMessages(null); count.text = ""
        rec?.stop(); rec = null; busy = false
    }

    override fun onSensorChanged(e: SensorEvent) {
        overlay.angle = Math.toDegrees(Math.atan2(e.values[0].toDouble(), e.values[1].toDouble())).toFloat()
        if (overlay.level) overlay.invalidate()
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    inner class Overlay : View(this@MainActivity) {
        var grid = false
        var level = false
        var angle = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            paint.color = 0x88FFFFFF.toInt(); paint.strokeWidth = 2f
            if (grid) {
                val ph = minOf(h, w * if (wide) 16f / 9 else 4f / 3); val t = (h - ph) / 2
                for (i in 1..2) { c.drawLine(w * i / 3, t, w * i / 3, t + ph, paint); c.drawLine(0f, t + ph * i / 3, w, t + ph * i / 3, paint) }
            }
            if (level) {
                val off = angle - Math.round(angle / 90) * 90
                paint.color = if (Math.abs(off) < 1) Color.YELLOW else Color.WHITE; paint.strokeWidth = 4f
                c.save(); c.rotate(off, w / 2, h / 2); c.drawLine(w * .3f, h / 2, w * .7f, h / 2, paint); c.restore()
            }
        }
    }
}