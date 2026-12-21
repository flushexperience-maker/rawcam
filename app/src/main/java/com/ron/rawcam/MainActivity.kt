package com.ron.rawcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.params.TonemapCurve
import java.io.ByteArrayOutputStream
import kotlin.math.ln
import android.graphics.SurfaceTexture
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Range
import android.util.Size
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import java.util.concurrent.Executor

class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private lateinit var preview: TextureView
    private lateinit var shutter: Button
    val main = Handler(Looper.getMainLooper())
    private val manager by lazy { getSystemService(CameraManager::class.java) }

    var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    lateinit var chars: CameraCharacteristics
    private var opening = false
    private var camId = "0"
    private var video = Size(1440, 1080)
    private var fps = 30
    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var clip: Uri? = null
    private val stopTimer = Runnable { finishRecording(true) }
    private var request: CaptureRequest.Builder? = null
    val settings = linkedMapOf<String, String>()
    var last: TotalCaptureResult? = null
    var preferred: String? = null
    var queue = 0
    val shoot = Runnable { capture() }
    private var template = CameraDevice.TEMPLATE_PREVIEW
    private var targets = listOf<Surface>()
    private val streamer = Streamer(8080)

    // Grabs what the preview shows, turned to landscape, about 20 fps
    private val grab = object : Runnable {
        override fun run() {
            if (streamer.hasClient && session != null) preview.getBitmap(1280 * video.height / video.width, 1280)?.let {
                val turn = Matrix().apply { postRotate(-90f) }
                val wide = Bitmap.createBitmap(it, 0, 0, it.width, it.height, turn, true)
                val out = ByteArrayOutputStream()
                wide.compress(Bitmap.CompressFormat.JPEG, 85, out)
                streamer.frame = out.toByteArray()
            }
            main.postDelayed(this, 50)
        }
    }

    // A DNG needs both of these, and they can arrive in either order
    private var image: Image? = null
    private var result: TotalCaptureResult? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        preview = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        shutter = Button(this).apply {
            text = "RAW"
            isEnabled = false
            setOnClickListener { capture() }
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val width = resources.displayMetrics.widthPixels
        // 3:4 box so a 4:3 sensor preview isn't stretched in portrait
        root.addView(preview, FrameLayout.LayoutParams(width, width * 4 / 3, Gravity.CENTER))
        root.addView(shutter, FrameLayout.LayoutParams(240, 240,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 120 })
        val log = Button(this).apply {
            text = "LOG OFF"
            setOnClickListener {
                if (settings.remove("curve") == null) settings["curve"] = "log"
                text = if ("curve" in settings) "LOG ON" else "LOG OFF"
                updatePreview()
            }
        }
        root.addView(log, FrameLayout.LayoutParams(280, 140,
            Gravity.BOTTOM or Gravity.START).apply { bottomMargin = 170; leftMargin = 40 })
        val cmd = Button(this).apply {
            text = "CMD"
            setOnClickListener { showConsole(this@MainActivity) }
        }
        root.addView(cmd, FrameLayout.LayoutParams(220, 140,
            Gravity.BOTTOM or Gravity.END).apply { bottomMargin = 170; rightMargin = 40 })
        setContentView(root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        streamer.start()
    }

    override fun onResume() {
        super.onResume()
        if (preview.isAvailable) openCamera()
        main.post(grab)
    }

    override fun onDestroy() {
        streamer.stop()
        super.onDestroy()
    }

    override fun onPause() {
        main.removeCallbacks(grab)
        closeCamera()
        super.onPause()
    }

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = openCamera()
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) openCamera()
        else toast("Camera permission needed")
    }

    @SuppressLint("MissingPermission")
    fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        if (opening || camera != null) return

        val id = preferred ?: manager.cameraIdList.firstOrNull {
            val c = manager.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)!!.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        } ?: return toast("No RAW-capable back camera on this phone")

        opening = true
        camId = id
        chars = manager.getCameraCharacteristics(id)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(c: CameraDevice) {
                if (!opening) return c.close()   // paused while opening
                opening = false
                camera = c
                startPreview(c)
            }
            override fun onDisconnected(c: CameraDevice) { c.close(); closeCamera() }
            override fun onError(c: CameraDevice, e: Int) {
                c.close(); closeCamera(); toast("Camera error $e")
            }
        }, main)
    }

    private fun startPreview(c: CameraDevice) {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width.toLong() * it.height }
        val surface = previewSurface() ?: return
        reader?.close()
        val r = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 2)
        r.setOnImageAvailableListener({ image = it.acquireNextImage(); saveIfReady() }, main)
        reader = r
        openSession(c, listOf(surface, r.surface)) {
            template = CameraDevice.TEMPLATE_PREVIEW
            targets = listOf(surface)
            updatePreview()
            shutter.isEnabled = true
        }
    }

    // Preview buffer with the same shape as the chosen video size
    private fun previewSurface(): Surface? {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val all = map.getOutputSizes(SurfaceTexture::class.java)
        val size = all.filter { it.width <= 1920 && it.width * video.height == it.height * video.width }
            .maxByOrNull { it.width } ?: all[0]
        val texture = preview.surfaceTexture ?: return null
        texture.setDefaultBufferSize(size.width, size.height)
        return Surface(texture)
    }

    private fun openSession(c: CameraDevice, targets: List<Surface>, ready: () -> Unit) {
        c.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            targets.map { OutputConfiguration(it) },
            Executor { main.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (camera !== c) return
                    session = s
                    ready()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) =
                    toast("This setting isn't supported")
            }))
    }

    private fun fpsRange(f: Int): Range<Int>? =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)!!
            .filter { it.upper == f }.maxByOrNull { it.lower }

    // Console: set <size> <fps>
    fun setVideo(size: Size, f: Int): String {
        val c = camera ?: return "camera not ready"
        if (recorder != null) return "wait for the recording to finish"
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        if (size !in map.getOutputSizes(MediaRecorder::class.java))
            return "$size not supported, try: sizes"
        val ns = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        if (ns > 0 && 1e9 / ns < f - 0.5) return "$size tops out at ${(1e9 / ns).toInt()} fps"
        if (fpsRange(f) == null) return "$f fps not offered, try: fps"
        video = size
        fps = f
        shutter.isEnabled = false
        request = null
        session?.close(); session = null
        preview.layoutParams = preview.layoutParams.apply {
            height = preview.width * size.width / size.height
        }
        main.postDelayed({ if (camera === c) startPreview(c) }, 300)
        return "set to $size at $f fps"
    }

    // Console: rec <seconds>
    fun record(seconds: Int): String {
        val c = camera ?: return "camera not ready"
        if (session == null || recorder != null) return "camera busy"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,
                "VID_${video.width}x${video.height}_${fps}_${System.currentTimeMillis()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
        val fd = contentResolver.openFileDescriptor(uri, "w")!!
        val m = MediaRecorder()
        val surface = previewSurface() ?: return "no preview"
        try {
            m.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            m.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            m.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            m.setVideoSize(video.width, video.height)
            m.setVideoFrameRate(fps)
            m.setVideoEncodingBitRate(
                minOf(100_000_000L, video.width.toLong() * video.height * fps / 5).toInt())
            m.setOrientationHint(
                (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)!! + 270) % 360)
            m.setOutputFile(fd.fileDescriptor)
            m.prepare()
        } catch (e: Exception) {
            m.release(); fd.close(); contentResolver.delete(uri, null, null)
            return "recorder refused this setting: ${e.message}"
        }
        recorder = m
        file = fd
        clip = uri
        shutter.isEnabled = false
        request = null
        session?.close(); session = null
        val target = m.surface
        openSession(c, listOf(surface, target)) {
            template = CameraDevice.TEMPLATE_RECORD
            targets = listOf(surface, target)
            updatePreview()
            m.start()
            toast("Recording $seconds s")
            main.postDelayed(stopTimer, seconds * 1000L)
        }
        return "recording"
    }

    private fun finishRecording(restart: Boolean) {
        val m = recorder ?: return
        recorder = null
        main.removeCallbacks(stopTimer)
        request = null
        session?.close(); session = null
        val ok = runCatching { m.stop() }.isSuccess
        m.release()
        file?.close()
        if (!ok) clip?.let { contentResolver.delete(it, null, null) }
        toast(if (ok) "Saved to DCIM/RawCam" else "Recording failed")
        if (restart) camera?.let { startPreview(it) }
    }

    fun currentCamera() = camId

    fun build(c: CameraDevice, kind: Int, out: List<Surface>): CaptureRequest.Builder {
        val req = c.createCaptureRequest(kind)
        out.forEach { req.addTarget(it) }
        req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange(fps))
        applySettings(req)
        return req
    }

    fun updatePreview() {
        val c = camera ?: return
        val s = session ?: return
        s.setRepeatingRequest(build(c, template, targets).build(),
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult
                ) { last = r }
            }, main)
    }

    fun capture() {
        val c = camera ?: return
        val s = session ?: return
        if (!shutter.isEnabled) return
        shutter.isEnabled = false
        val req = build(c, CameraDevice.TEMPLATE_STILL_CAPTURE, listOf(reader!!.surface))
        s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult
            ) { result = r; saveIfReady() }
            override fun onCaptureFailed(
                s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure
            ) { shutter.isEnabled = true; toast("Capture failed") }
        }, main)
    }

    private fun saveIfReady() {
        val img = image ?: return
        val res = result ?: return
        image = null
        result = null
        val c = chars

        Thread {
            val saved = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "RAW_${System.currentTimeMillis()}.dng")
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam")
                }
                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                val rotation = when (c.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
                    90 -> ExifInterface.ORIENTATION_ROTATE_90
                    180 -> ExifInterface.ORIENTATION_ROTATE_180
                    270 -> ExifInterface.ORIENTATION_ROTATE_270
                    else -> ExifInterface.ORIENTATION_NORMAL
                }
                contentResolver.openOutputStream(uri)!!.use { out ->
                    DngCreator(c, res).use { dng ->
                        dng.setOrientation(rotation)
                        dng.writeImage(out, img)
                    }
                }
            }
            img.close()
            main.post {
                toast(if (saved.isSuccess) "Saved to DCIM/RawCam" else "Save failed")
                shutter.isEnabled = session != null
                if (queue > 0) { queue--; capture() }
            }
        }.start()
    }

    fun closeCamera() {
        finishRecording(false)
        main.removeCallbacks(shoot)
        queue = 0
        last = null
        opening = false
        shutter.isEnabled = false
        request = null
        session?.close(); session = null
        camera?.close(); camera = null
        image?.close(); image = null
        result = null
        reader?.close(); reader = null
    }

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
