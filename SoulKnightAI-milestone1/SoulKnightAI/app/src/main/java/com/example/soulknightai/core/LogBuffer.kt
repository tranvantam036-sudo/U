package com.example.soulknightai.core

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory activity log shown in the app (also mirrored to logcat, tag SKAI). */
object LogBuffer {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    var version = 0
        private set

    @Synchronized
    fun add(msg: String) {
        Log.i("SKAI", msg)
        lines.addLast(fmt.format(Date()) + " " + msg)
        while (lines.size > 200) lines.removeFirst()
        version++
    }

    @Synchronized
    fun snapshot(): String = lines.joinToString("\n")
}
