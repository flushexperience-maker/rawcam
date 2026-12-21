package com.ron.rawcam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as R
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import kotlin.math.ln
import kotlin.math.pow

private val MODES = listOf("off", "fast", "hq")
private val WB = mapOf("auto" to 1, "tungsten" to 2, "fluorescent" to 3,
    "daylight" to 5, "cloudy" to 6, "shade" to 8)

private fun nanos(v: String): Long {
    val p = v.split("/")
    val sec = if (p.size == 2) p[0].toDouble() / p[1].toDouble() else v.toDouble()
    return (sec * 1e9).toLong()
}

private fun index(list: List<String>, v: String) =
    list.indexOf(v).also { require(it >= 0) { "use one of $list" } }

fun MainActivity.applySettings(req: R.Builder) {
    val iso = settings["iso"]
    val shutter = settings["shutter"]
    if (iso != null || shutter != null) {
        require(1 in chars.get(C.REQUEST_AVAILABLE_CAPABILITIES)!!) { "no manual sensor control" }
        val i = iso?.toInt() ?: last?.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY) ?: 200
        val t = shutter?.let { nanos(it) }
            ?: last?.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME) ?: 20_000_000L
        req.set(R.CONTROL_AE_MODE, 0)
        req.set(R.SENSOR_SENSITIVITY, chars.get(C.SENSOR_INFO_SENSITIVITY_RANGE)!!.clamp(i))
        val exposure = chars.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.clamp(t)
        req.set(R.SENSOR_EXPOSURE_TIME, exposure)
        req.set(R.SENSOR_FRAME_DURATION, maxOf(exposure, 33_333_333L))
    }
    for ((k, v) in settings) when (k) {
        "ev" -> req.set(R.CONTROL_AE_EXPOSURE_COMPENSATION,
            (v.toFloat() / chars.get(C.CONTROL_AE_COMPENSATION_STEP)!!.toFloat()).toInt())
        "focus" -> { req.set(R.CONTROL_AF_MODE, 0); req.set(R.LENS_FOCUS_DISTANCE, v.toFloat()) }
        "zoom" -> {
            require(Build.VERSION.SDK_INT >= 30) { "zoom needs Android 11" }
            req.set(R.CONTROL_ZOOM_RATIO, v.toFloat())
        }
        "torch" -> if (v == "on") req.set(R.FLASH_MODE, 2)
        "wb" -> req.set(R.CONTROL_AWB_MODE, requireNotNull(WB[v]) { "use one of ${WB.keys}" })
        "wbgains" -> {
            val (r, g, b) = v.split(" ").map { it.toFloat() }
            req.set(R.CONTROL_AWB_MODE, 0)
            req.set(R.COLOR_CORRECTION_MODE, 0)
            last?.get(android.hardware.camera2.CaptureResult.COLOR_CORRECTION_TRANSFORM)
                ?.let { req.set(R.COLOR_CORRECTION_TRANSFORM, it) }
            req.set(R.COLOR_CORRECTION_GAINS, RggbChannelVector(r, g, g, b))
        }
        "aelock" -> req.set(R.CONTROL_AE_LOCK, v == "on")
        "awblock" -> req.set(R.CONTROL_AWB_LOCK, v == "on")
        "nr" -> req.set(R.NOISE_REDUCTION_MODE, index(MODES, v))
        "sharp" -> req.set(R.EDGE_MODE, index(MODES, v))
        "hotpixel" -> req.set(R.HOT_PIXEL_MODE, index(MODES, v))
        "shading" -> req.set(R.SHADING_MODE, index(MODES, v))
        "effect" -> req.set(R.CONTROL_EFFECT_MODE, index(listOf("none", "mono", "negative"), v))
        "ois" -> req.set(R.LENS_OPTICAL_STABILIZATION_MODE, index(listOf("off", "on"), v))
        "flicker" -> req.set(R.CONTROL_AE_ANTIBANDING_MODE, index(listOf("off", "50", "60", "auto"), v))
        "curve" -> {
            val w = v.split(" ")
            val n = minOf(chars.get(C.TONEMAP_MAX_CURVE_POINTS) ?: 0, 64)
            require(n >= 2) { "no custom curves on this camera" }
            val pts = FloatArray(n * 2)
            for (i in 0 until n) {
                val x = i / (n - 1f)
                pts[i * 2] = x
                pts[i * 2 + 1] = when (w[0]) {
                    "log" -> ln(1f + 15f * x) / ln(16f)
                    "709" -> if (x < 0.018f) 4.5f * x else 1.099f * x.pow(0.45f) - 0.099f
                    "gamma" -> x.pow(1f / w[1].toFloat())
                    else -> error("use log, 709 or gamma 2.2")
                }.coerceIn(0f, 1f)
            }
            req.set(R.TONEMAP_CURVE, TonemapCurve(pts, pts, pts))
            req.set(R.TONEMAP_MODE, 0)
        }
        else -> if (k.startsWith("key:")) {
            val (type, raw) = v.split(" ")
            val key = chars.availableCaptureRequestKeys.first { it.name.lowercase() == k.drop(4) }
            val value: Any = when (type) {
                "i" -> raw.toInt()
                "l" -> raw.toLong()
                "f" -> raw.toFloat()
                "b" -> raw.toByte()
                else -> raw.toBoolean()
            }
            @Suppress("UNCHECKED_CAST")
            req.set(key as R.Key<Any>, value)
        }
    }
}

fun MainActivity.command(w: List<String>): String {
    val name = w[0]
    val args = w.drop(1)
    val store = getSharedPreferences("presets", Context.MODE_PRIVATE)
    fun change(edit: () -> Unit): String {
        val old = LinkedHashMap(settings)
        edit()
        return try { updatePreview(); "ok" } catch (e: Exception) {
            settings.clear(); settings.putAll(old); updatePreview()
            "rejected: ${e.message}"
        }
    }
    return when (name) {
        "iso", "shutter", "ev", "focus", "zoom", "torch", "wb", "wbgains", "aelock", "awblock",
        "nr", "sharp", "hotpixel", "shading", "effect", "ois", "flicker", "curve" -> change {
            if (args[0] == "auto" && name !in listOf("wb", "flicker")) settings.remove(name)
            else settings[name] = args.joinToString(" ")
            if (name == "wb") settings.remove("wbgains")
        }
        "key" -> change { settings["key:${args[0]}"] = "${args[1]} ${args[2]}" }
        "keys" -> chars.availableCaptureRequestKeys.joinToString("\n") { it.name }
        "auto" -> change { settings.clear() }
        "save" -> {
            store.edit().putString(args[0], settings.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()
            "saved"
        }
        "load" -> {
            val text = store.getString(args[0], null) ?: return "no preset called ${args[0]}"
            change {
                settings.clear()
                text.split(";").filter { "=" in it }.forEach {
                    settings[it.substringBefore("=")] = it.substringAfter("=")
                }
            }
        }
        "status" -> "set: $settings\nactual: " + (last?.let {
            val r = android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY
            val t = it.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)
            "iso ${it.get(r)}, shutter ${t?.div(1e9)} s, focus " +
                "${it.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE)}"
        } ?: "no frame yet")
        "lens" -> {
            val c = getSystemService(android.hardware.camera2.CameraManager::class.java)
                .getCameraCharacteristics(args[0])
            require(3 in c.get(C.REQUEST_AVAILABLE_CAPABILITIES)!!) { "that camera has no RAW" }
            preferred = args[0]
            settings.clear()
            closeCamera()
            main.postDelayed({ openCamera() }, 300)
            "switching"
        }
        "burst" -> { queue = args[0].toInt().coerceIn(1, 30) - 1; capture(); "shooting" }
        "timer" -> { main.postDelayed(shoot, args[0].toLong() * 1000); "timer started" }
        "interval" -> {
            repeat(args[1].toInt().coerceIn(1, 500)) {
                main.postDelayed(shoot, it * args[0].toLong() * 1000)
            }
            "interval started"
        }
        "stop" -> { main.removeCallbacks(shoot); queue = 0; "stopped" }
        else -> "unknown command, type help"
    }
}
