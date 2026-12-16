package com.example.soulknightai.core

import android.content.Context
import android.content.SharedPreferences

/** All tunables. Read on every frame, so changes from the settings sliders apply immediately. */
object AppPrefs {

    class Def(
        val key: String,
        val label: String,
        val min: Int,
        val max: Int,
        val def: Int,
        val scale: Float
    )

    val defs: List<Def> = listOf(
        Def("capLong", "Capture long side, px (next Start)", 480, 1280, 960, 1f),
        Def("conf", "Min detection confidence", 0, 100, 35, 0.01f),
        Def("satMin", "Blob min saturation (0-255)", 40, 255, 110, 1f),
        Def("valMin", "Blob min brightness (0-255)", 40, 255, 120, 1f),
        Def("minArea", "Blob min area, px2", 4, 200, 12, 1f),
        Def("maxArea", "Blob max area, px2", 100, 3000, 900, 1f),
        Def("moveThr", "Moving threshold, frame widths/s", 1, 50, 6, 0.01f),
        Def("egoRatio", "Camera-motion max residual (fraction of unrelated)", 10, 90, 50, 0.01f)
    )

    // Regions as fractions of the frame: x,y,w,h separated by commas; several regions separated by ';'.
    // These defaults are GUESSES for a landscape HUD and must be calibrated on the real game (see README).
    const val DEFAULT_IGNORE = "0,0,0.30,0.24;0,0.5,0.28,0.5;0.72,0,0.28,0.26;0.72,0.45,0.28,0.55"
    const val DEFAULT_HP = "0.02,0.03,0.20,0.05"

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs == null) {
            prefs = ctx.applicationContext.getSharedPreferences("skai", Context.MODE_PRIVATE)
        }
    }

    private fun p(): SharedPreferences = prefs ?: error("AppPrefs.init() has not been called")

    private fun def(key: String): Def = defs.first { it.key == key }

    fun int(key: String): Int = p().getInt(key, def(key).def)

    fun value(key: String): Float = int(key) * def(key).scale

    fun setInt(key: String, v: Int) {
        p().edit().putInt(key, v).apply()
    }

    var ignoreRois: String
        get() = p().getString("ignoreRois", DEFAULT_IGNORE) ?: DEFAULT_IGNORE
        set(v) {
            p().edit().putString("ignoreRois", v).apply()
        }

    var hpRoi: String
        get() = p().getString("hpRoi", DEFAULT_HP) ?: DEFAULT_HP
        set(v) {
            p().edit().putString("hpRoi", v).apply()
        }

    fun parseRects(s: String): List<FloatArray> =
        s.split(';').mapNotNull { part ->
            val n = part.split(',').mapNotNull { it.trim().toFloatOrNull() }
            if (n.size == 4) floatArrayOf(n[0], n[1], n[2], n[3]) else null
        }
}
