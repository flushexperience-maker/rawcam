package com.ron.rawcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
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
    private val main = Handler(Looper.getMainLooper())
    private val manager by lazy { getSystemService(CameraManager::class.java) }

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private lateinit var chars: CameraCharacteristics
    private var opening = false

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
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (preview.isAvailable) openCamera()
    }

    override fun onPause() {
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
    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        if (opening || camera != null) return

        val id = manager.cameraIdList.firstOrNull {
            val c = manager.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)!!.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        } ?: return toast("No RAW-capable back camera on this phone")

        opening = true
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
        val size = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
            .maxByOrNull { it.width }
            ?: map.getOutputSizes(SurfaceTexture::class.java)[0]

        val texture = preview.surfaceTexture ?: return
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)
        val r = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 2)
        r.setOnImageAvailableListener({ image = it.acquireNextImage(); saveIfReady() }, main)
        reader = r

        c.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(surface), OutputConfiguration(r.surface)),
            Executor { main.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (camera !== c) return
                    session = s
                    val req = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    req.addTarget(surface)
                    s.setRepeatingRequest(req.build(), null, main)
                    shutter.isEnabled = true
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = toast("Session failed")
            }))
    }

    private fun capture() {
        val c = camera ?: return
        val s = session ?: return
        shutter.isEnabled = false
        val req = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        req.addTarget(reader!!.surface)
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
            }
        }.start()
    }

    private fun closeCamera() {
        opening = false
        shutter.isEnabled = false
        session?.close(); session = null
        camera?.close(); camera = null
        image?.close(); image = null
        result = null
        reader?.close(); reader = null
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
