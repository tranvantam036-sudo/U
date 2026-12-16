package com.example.soulknightai.core

import android.graphics.Bitmap

/** Shared state between the capture service (writer) and the UI / overlay (readers). */
object Bus {
    @Volatile var running = false
    @Volatile var status = "Idle"
    @Volatile var obs: Observation? = null
    @Volatile var preview: Bitmap? = null

    /** On-screen rectangle (x, y, w, h as screen fractions) covered by our own overlay window; masked out of analysis. */
    @Volatile var overlayRect: FloatArray? = null

    /** Set by the UI; the perception thread saves the next raw frame + observation JSON and clears it. */
    @Volatile var saveRequested = false

    val metrics = Metrics()
}
