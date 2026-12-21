package com.ron.rawcam

import android.app.Dialog
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.util.Size
import android.widget.*

private const val HELP = """cameras            list cameras
info [id]          lens and sensor
sizes [id]         photo and video sizes, max fps
fps [id]           fps ranges, slow motion
manual [id]        ISO, shutter, focus, zoom
sensors            all phone sensors
set 4k 30          also 1080p, 720p, or 2560x1440
rec 10             record 10 s with that setting
iso 400 | auto     shutter 1/50 | auto    ev 1
focus 2.0 | auto   zoom 2    lens <id>    torch on
wb auto|daylight|cloudy|tungsten|fluorescent|shade
wbgains 2 1 1.8    aelock on    awblock on
nr|sharp|hotpixel|shading off|fast|hq
curve log|709|gamma 2.2    effect mono|negative|none
ois on|off         flicker off|50|60|auto
burst 5   timer 3   interval 2 10   stop
status   auto   save name   load name
keys     key <name> <i|l|f|b|z> <value>"""

fun showConsole(app: MainActivity) {
    val dialog = Dialog(app, android.R.style.Theme_Material_NoActionBar)
    val input = EditText(app).apply { hint = "type help"; setSingleLine() }
    val output = TextView(app).apply {
        typeface = Typeface.MONOSPACE
        textSize = 12f
        setTextIsSelectable(true)
        text = HELP
    }
    val run = Button(app).apply {
        text = "RUN"
        setOnClickListener {
            val line = input.text.toString().trim().lowercase()
            val reply = runCatching { execute(app, line) }.getOrElse { "error: ${it.message}" }
            output.text = "> $line\n$reply\n\n${output.text}"
            input.text.clear()
            if (reply == "recording") dialog.dismiss()
        }
    }
    dialog.setContentView(LinearLayout(app).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(24, 80, 24, 24)
        addView(input)
        addView(run)
        addView(ScrollView(app).apply { addView(output) })
    })
    dialog.show()
}

private fun execute(app: MainActivity, line: String): String {
    val words = line.split(Regex("\\s+"))
    val arg = words.getOrNull(1)
    val manager = app.getSystemService(CameraManager::class.java)
    fun chars() = manager.getCameraCharacteristics(arg ?: app.currentCamera())
    return when (words[0]) {
        "help" -> HELP
        "cameras" -> manager.cameraIdList.joinToString("\n") {
            val c = manager.getCameraCharacteristics(it)
            val side = listOf("front", "back", "external")[c.get(C.LENS_FACING)!!]
            val raw = 3 in c.get(C.REQUEST_AVAILABLE_CAPABILITIES)!!
            "$it: $side, RAW=$raw, lenses inside=${c.physicalCameraIds}"
        }
        "info" -> chars().let { c ->
            val level = listOf("LIMITED", "FULL", "LEGACY", "LEVEL_3", "EXTERNAL")
            "level: ${level.getOrNull(c.get(C.INFO_SUPPORTED_HARDWARE_LEVEL)!!)}\n" +
            "pixels: ${c.get(C.SENSOR_INFO_PIXEL_ARRAY_SIZE)}\n" +
            "sensor mm: ${c.get(C.SENSOR_INFO_PHYSICAL_SIZE)}\n" +
            "focal mm: ${c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()}\n" +
            "aperture: ${c.get(C.LENS_INFO_AVAILABLE_APERTURES)?.joinToString()}"
        }
        "sizes" -> {
            val map = chars().get(C.SCALER_STREAM_CONFIGURATION_MAP)!!
            fun row(s: Size, ns: Long) = "  $s" + if (ns > 0) "  ${(1e9 / ns).toInt()} fps" else ""
            "RAW:\n" + map.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty().joinToString("\n") {
                row(it, map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it))
            } + "\nVIDEO:\n" + map.getOutputSizes(MediaRecorder::class.java).joinToString("\n") {
                row(it, map.getOutputMinFrameDuration(MediaRecorder::class.java, it))
            }
        }
        "fps" -> chars().let { c ->
            val map = c.get(C.SCALER_STREAM_CONFIGURATION_MAP)!!
            "normal: ${c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)!!.joinToString()}\n" +
            "slow motion (info only, rec can't use these):\n" +
            map.highSpeedVideoSizes.joinToString("\n") {
                "  $it ${map.getHighSpeedVideoFpsRangesFor(it).joinToString()}"
            }
        }
        "manual" -> chars().let { c ->
            "ISO: ${c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)}\n" +
            "shutter ns: ${c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)}\n" +
            "closest focus (diopters): ${c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE)}\n" +
            "max digital zoom: ${c.get(C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}"
        }
        "sensors" -> (app.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
            .getSensorList(Sensor.TYPE_ALL).joinToString("\n") { "${it.name} (${it.stringType})" }
        "set" -> {
            val size = when (arg) {
                "4k" -> Size(3840, 2160)
                "1080p" -> Size(1920, 1080)
                "720p" -> Size(1280, 720)
                else -> Size.parseSize(arg ?: return "usage: set 4k 30")
            }
            app.setVideo(size, words.getOrNull(2)?.toInt() ?: 30)
        }
        "rec" -> app.record((arg?.toInt() ?: 5).coerceIn(1, 300))
        else -> app.command(words)
    }
}
