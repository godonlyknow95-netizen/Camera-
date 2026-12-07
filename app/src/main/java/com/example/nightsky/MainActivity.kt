package com.example.nightsky

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.text.InputType
import android.util.Size
import android.view.*
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private lateinit var tv: TextureView
    private lateinit var status: TextView
    private lateinit var etFrames: EditText
    private lateinit var etExp: EditText
    private lateinit var etIso: EditText
    private lateinit var btn: Button

    private var tex: SurfaceTexture? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var pSurface: Surface? = null
    private lateinit var chars: CameraCharacteristics
    private var jpgSize = Size(4000, 3000)
    private var prevSize = Size(1280, 960)

    private val thread = HandlerThread("cam").apply { start() }
    private val bg = Handler(thread.looper)
    private val ui = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    private var total = 0
    private var done = 0
    private var expNs = 0L
    private var iso = 0
    private var tag = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tv = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        root.addView(tv, LinearLayout.LayoutParams(-1, 0, 1f))
        status = TextView(this).apply { text = "Đang mở camera..."; setPadding(24, 16, 24, 8) }
        root.addView(status)
        val row = LinearLayout(this)
        etFrames = field("Số khung", "30")
        etExp = field("Giây/khung", "10")
        etIso = field("ISO", "1600")
        row.addView(etFrames, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(etExp, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(etIso, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)
        btn = Button(this).apply {
            text = "BẮT ĐẦU CHỤP"
            setOnClickListener { if (running) running = false else startBurst() }
        }
        root.addView(btn)
        setContentView(root)
        requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private fun field(hint: String, def: String) = EditText(this).apply {
        this.hint = hint; setText(def)
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }

    private fun say(s: String) = ui.post { status.text = s }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) = tryOpen()
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { tex = t; tryOpen() }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}

    @Suppress("MissingPermission")
    private fun tryOpen() {
        if (camera != null || tex == null ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val cm = getSystemService(CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        chars = cm.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        jpgSize = map.getOutputSizes(ImageFormat.JPEG)
            .filter { it.width.toLong() * it.height <= 13_000_000L }
            .maxByOrNull { it.width.toLong() * it.height } ?: jpgSize
        val pv = map.getOutputSizes(SurfaceTexture::class.java)
        prevSize = pv.filter { it.width <= 1600 && it.width * jpgSize.height == it.height * jpgSize.width }
            .maxByOrNull { it.width * it.height } ?: pv.last()
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(c: CameraDevice) { camera = c; startSession() }
            override fun onDisconnected(c: CameraDevice) { c.close(); camera = null }
            override fun onError(c: CameraDevice, e: Int) { c.close(); camera = null; say("Lỗi camera: $e") }
        }, bg)
    }

    @Suppress("DEPRECATION")
    private fun startSession() {
        val t = tex ?: return
        t.setDefaultBufferSize(prevSize.width, prevSize.height)
        pSurface = Surface(t)
        reader = ImageReader.newInstance(jpgSize.width, jpgSize.height, ImageFormat.JPEG, 2).also {
            it.setOnImageAvailableListener({ r -> onImage(r) }, bg)
        }
        camera!!.createCaptureSession(listOf(pSurface!!, reader!!.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    startPreview()
                    say("Sẵn sàng. Ảnh ${jpgSize.width}x${jpgSize.height}. Gắn chân máy, hướng lên trời.")
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = say("Không tạo được session")
            }, bg)
    }

    private fun startPreview() {
        val b = camera!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(pSurface!!)
        session!!.setRepeatingRequest(b.build(), null, bg)
    }

    private fun startBurst() {
        val s = session ?: return
        total = etFrames.text.toString().toIntOrNull() ?: 30
        val sec = etExp.text.toString().toDoubleOrNull() ?: 10.0
        val isoIn = etIso.text.toString().toIntOrNull() ?: 1600
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        val ir = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        val maxFd = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: er.upper
        expNs = (sec * 1e9).toLong().coerceIn(er.lower, minOf(er.upper, maxFd))
        iso = isoIn.coerceIn(ir.lower, ir.upper)
        tag = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        done = 0
        running = true
        btn.text = "DỪNG"
        say("Máy cho phơi sáng thực tế: ${expNs / 1e9}s, ISO $iso. Đang chụp...")
        bg.post {
            s.stopRepeating()
            captureOne()
        }
    }

    private fun captureOne() {
        try {
            val b = camera!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(reader!!.surface)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, expNs)
            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            session!!.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                    say("Chụp lỗi ở khung ${done + 1}")
                    finish()
                }
            }, bg)
        } catch (e: Exception) {
            say("Lỗi: ${e.message}")
            finish()
        }
    }

    private fun onImage(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        try {
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            save(bytes, done + 1)
        } catch (e: Exception) {
            say("Lỗi lưu ảnh: ${e.message}")
        } finally {
            img.close()
        }
        done++
        say("Đã chụp $done/$total")
        if (running && done < total) captureOne() else finish()
    }

    private fun save(bytes: ByteArray, n: Int) {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "NS_${tag}_%03d.jpg".format(n))
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/NightSky")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
        contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
    }

    private fun finish2() {}

    private fun finish() {
        running = false
        try { startPreview() } catch (_: Exception) {}
        ui.post {
            btn.text = "BẮT ĐẦU CHỤP"
            status.text = "Xong $done/$total khung. Ảnh ở Thư viện, album NightSky."
        }
    }

    override fun onDestroy() {
        running = false
        session?.close(); camera?.close(); reader?.close()
        thread.quitSafely()
        super.onDestroy()
    }
}
