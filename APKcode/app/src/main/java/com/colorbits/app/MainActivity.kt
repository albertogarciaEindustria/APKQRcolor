package com.colorbits.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.colorbits.core.Assembler
import com.colorbits.core.Container
import com.colorbits.core.DecodeOutcome
import com.colorbits.core.Decoder
import com.colorbits.core.RgbImage
import com.colorbits.core.WrongPasswordException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var password: EditText
    private lateinit var btnCamera: Button
    private lateinit var btnRetry: Button
    private lateinit var cameraBox: FrameLayout
    private lateinit var camControls: LinearLayout
    private lateinit var previewView: PreviewView
    private lateinit var camInfo: TextView
    private lateinit var zoom: SeekBar
    private lateinit var exposure: SeekBar
    private lateinit var hiRes: CheckBox
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var detail: TextView

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val workExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val camDecoder = Decoder()
    private val assembler = Assembler()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var pixelBuf = IntArray(0)
    private var rowBuf = ByteArray(0)
    @Volatile private var scanning = false
    @Volatile private var finishing = false
    private var frames = 0
    private var fpsStart = 0L

    private val camPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else setStatus("Se necesita permiso de cámara")
    }
    private val pickImages = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) processUris(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        password = findViewById(R.id.password)
        btnCamera = findViewById(R.id.btnCamera)
        btnRetry = findViewById(R.id.btnRetry)
        cameraBox = findViewById(R.id.cameraBox)
        camControls = findViewById(R.id.camControls)
        previewView = findViewById(R.id.preview)
        camInfo = findViewById(R.id.camInfo)
        zoom = findViewById(R.id.zoom)
        exposure = findViewById(R.id.exposure)
        hiRes = findViewById(R.id.hiRes)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        detail = findViewById(R.id.detail)
        progress.max = 1; progress.progress = 0

        btnCamera.setOnClickListener {
            if (scanning) stopCamera()
            else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
            else camPermission.launch(Manifest.permission.CAMERA)
        }
        findViewById<Button>(R.id.btnImages).setOnClickListener { pickImages.launch("image/*") }
        findViewById<Button>(R.id.btnReset).setOnClickListener {
            synchronized(assembler) { assembler.reset() }
            finishing = false
            btnRetry.visibility = View.GONE
            progress.max = 1; progress.progress = 0
            setStatus("Reiniciado. Listo para un archivo nuevo."); detail.text = ""
        }
        btnRetry.setOnClickListener { btnRetry.visibility = View.GONE; decryptAndSave() }
        hiRes.setOnCheckedChangeListener { _, _ -> if (scanning) bindCamera() }
        zoom.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(s: SeekBar?, p: Int, user: Boolean) { camera?.cameraControl?.setLinearZoom(p / 100f) }
        })
        exposure.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(s: SeekBar?, p: Int, user: Boolean) {
                val cam = camera ?: return
                val range = cam.cameraInfo.exposureState.exposureCompensationRange
                if (user) cam.cameraControl.setExposureCompensationIndex(range.lower + p)
            }
        })
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(i: Intent?) {
        i ?: return
        val uris = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            Intent.ACTION_VIEW -> i.data?.let { uris.add(it) }
        }
        if (uris.isNotEmpty()) processUris(uris)
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown(); workExecutor.shutdown()
    }

    // ------------------------------------------------------------------ cámara
    private fun startCamera() {
        scanning = true
        btnCamera.text = "Detener"
        cameraBox.visibility = View.VISIBLE
        camControls.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setStatus("Apunta a la pantalla del PC: que se vean las 4 esquinas, ocupando casi todo el visor.")
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            if (scanning) bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        scanning = false
        provider?.unbindAll()
        camera = null
        btnCamera.text = "Escanear"
        cameraBox.visibility = View.GONE
        camControls.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @SuppressLint("ClickableViewAccessibility")
    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCamera() {
        val p = provider ?: return
        p.unbindAll()
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val target = if (hiRes.isChecked) Size(3840, 2160) else Size(1920, 1080)
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(target, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
        val builder = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        // Ajustes para leer pantallas: enfoque continuo, antiparpadeo, poco procesado agresivo
        Camera2Interop.Extender(builder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
            .setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            .setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        val analysis = builder.build()
        analysis.setAnalyzer(analysisExecutor) { analyze(it) }
        try {
            val cam = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            camera = cam
            val es = cam.cameraInfo.exposureState
            if (es.isExposureCompensationSupported) {
                val range = es.exposureCompensationRange
                exposure.max = range.upper - range.lower
                val step = es.exposureCompensationStep.toFloat()
                val def = if (step > 0) (-0.5f / step).roundToInt().coerceIn(range.lower, range.upper) else 0
                cam.cameraControl.setExposureCompensationIndex(def)
                exposure.progress = def - range.lower
            }
            cam.cameraControl.setLinearZoom(zoom.progress / 100f)
            previewView.setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_UP) {
                    val pt = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                    cam.cameraControl.startFocusAndMetering(
                        FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                            .setAutoCancelDuration(4, TimeUnit.SECONDS).build())
                }
                true
            }
            frames = 0; fpsStart = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            setStatus("No se pudo abrir la cámara: ${e.message}")
        }
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (finishing || !scanning) return
            val w = image.width; val h = image.height
            val plane = image.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride; val ps = plane.pixelStride
            if (pixelBuf.size < w * h) pixelBuf = IntArray(w * h)
            if (rowBuf.size < rs) rowBuf = ByteArray(rs)
            val row = rowBuf
            for (y in 0 until h) {
                buf.position(y * rs)
                buf.get(row, 0, min(rs, buf.remaining()))
                var o = 0
                val off = y * w
                for (x in 0 until w) {
                    pixelBuf[off + x] = ((row[o].toInt() and 255) shl 16) or ((row[o + 1].toInt() and 255) shl 8) or (row[o + 2].toInt() and 255)
                    o += ps
                }
            }
            val t0 = SystemClock.elapsedRealtime()
            val out = camDecoder.decode(RgbImage(w, h, pixelBuf)) { id, idx -> synchronized(assembler) { assembler.has(id, idx) } }
            val ms = SystemClock.elapsedRealtime() - t0
            frames++
            val fps = frames * 1000.0 / maxOf(1L, SystemClock.elapsedRealtime() - fpsStart)
            runOnUiThread { camInfo.text = "${w}×${h} · %.1f fps · %d ms".format(fps, ms) }
            onOutcome(out)
        } catch (e: Exception) {
            runOnUiThread { detail.text = "Error: ${e.message}" }
        } finally {
            image.close()
        }
    }

    // ------------------------------------------------------------------ imágenes
    private fun processUris(uris: List<Uri>) {
        setStatus("Leyendo ${uris.size} imagen(es)…")
        workExecutor.execute {
            val dec = Decoder()
            var ok = 0
            for ((n, uri) in uris.withIndex()) {
                try {
                    val bmp = loadBitmap(uri)
                    if (bmp == null) { runOnUiThread { detail.text = "No se pudo abrir la imagen ${n + 1}" }; continue }
                    val px = IntArray(bmp.width * bmp.height)
                    bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    val img = RgbImage(bmp.width, bmp.height, px)
                    bmp.recycle()
                    val out = dec.decode(img)
                    if (out.frame != null) ok++
                    onOutcome(out, "Imagen ${n + 1}/${uris.size}: ")
                } catch (e: OutOfMemoryError) {
                    runOnUiThread { detail.text = "Imagen ${n + 1} demasiado grande" }
                } catch (e: Exception) {
                    runOnUiThread { detail.text = "Imagen ${n + 1}: ${e.message}" }
                }
            }
            val done = synchronized(assembler) { assembler.complete }
            if (!done) runOnUiThread { setStatus("Imágenes leídas: $ok de ${uris.size}. " + progressText()) }
        }
    }

    private fun loadBitmap(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth.toLong() * bounds.outHeight / (sample * sample) > 40_000_000L) sample *= 2
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    // ------------------------------------------------------------------ ensamblado
    private fun onOutcome(out: DecodeOutcome, prefix: String = "") {
        val f = out.frame
        var isNew = false
        var complete = false
        if (f?.chunk != null) synchronized(assembler) {
            isNew = assembler.add(f)
            complete = assembler.complete
        }
        if (isNew) vibrate()
        runOnUiThread {
            synchronized(assembler) {
                progress.max = maxOf(1, assembler.count)
                progress.progress = assembler.received
            }
            if (!finishing) {
                setStatus(progressText())
                detail.text = prefix + out.message
            }
        }
        if (complete && !finishing) {
            finishing = true
            runOnUiThread { if (scanning) stopCamera(); decryptAndSave() }
        }
    }

    private fun progressText(): String = synchronized(assembler) {
        if (assembler.count == 0) return "Buscando código…"
        val miss = assembler.missing()
        val head = "Partes recibidas: ${assembler.received} de ${assembler.count}"
        if (miss.isEmpty()) head
        else head + " · faltan: " + miss.take(12).joinToString(", ") { (it + 1).toString() } + if (miss.size > 12) " …" else ""
    }

    private fun decryptAndSave() {
        val pw = password.text.toString()
        if (pw.isEmpty()) {
            setStatus("Archivo completo. Escribe la contraseña y pulsa «Reintentar descifrado».")
            btnRetry.visibility = View.VISIBLE
            return
        }
        setStatus("Todas las partes recibidas. Descifrando…")
        workExecutor.execute {
            try {
                val data = synchronized(assembler) { assembler.assemble() }
                val file = Container.open(data, pw)
                val saved = saveToDownloads(file.name, file.data)
                runOnUiThread {
                    setStatus("✔ Guardado en Descargas: $saved (${file.data.size} bytes, SHA-256 verificado)")
                    detail.text = "Pulsa «Reiniciar» para recibir otro archivo."
                }
            } catch (e: WrongPasswordException) {
                runOnUiThread {
                    setStatus("Contraseña incorrecta. Corrígela y pulsa «Reintentar descifrado».")
                    btnRetry.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setStatus("Error al reconstruir: ${e.message}")
                    btnRetry.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun saveToDownloads(rawName: String, data: ByteArray): String {
        val name = rawName.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").ifBlank { "archivo" }
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("No se pudo crear el archivo en Descargas")
        resolver.openOutputStream(uri)?.use { it.write(data) } ?: throw IllegalStateException("No se pudo escribir")
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return name
    }

    // ------------------------------------------------------------------ utilidades
    private fun setStatus(s: String) { status.text = s }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        val v = getSystemService(Vibrator::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private open class SimpleSeek : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, p: Int, user: Boolean) {}
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    }
}
