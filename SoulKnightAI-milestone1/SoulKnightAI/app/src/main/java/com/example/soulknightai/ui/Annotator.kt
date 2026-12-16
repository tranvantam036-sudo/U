package com.example.soulknightai.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.example.soulknightai.core.ObjectType
import com.example.soulknightai.core.Observation
import java.util.Locale

/** Draws detections, predicted projectile paths and a status line onto the preview bitmap. */
object Annotator {
    private const val HORIZON_S = 0.45f

    private val box = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        isAntiAlias = true
    }
    private val path = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        isAntiAlias = true
        color = Color.CYAN
    }
    private val dot = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
        color = Color.CYAN
    }
    private val label = Paint().apply {
        isAntiAlias = true
        textSize = 11f
        color = Color.WHITE
        setShadowLayer(2f, 0f, 0f, Color.BLACK)
    }
    private val cross = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = Color.argb(160, 120, 255, 120)
    }

    fun draw(bmp: Bitmap, obs: Observation) {
        val c = Canvas(bmp)
        val s = bmp.width.toFloat() / obs.width

        // Assumed player position (view centre). A prior, NOT a detection.
        val cx = bmp.width / 2f
        val cy = bmp.height / 2f
        c.drawLine(cx - 6f, cy, cx + 6f, cy, cross)
        c.drawLine(cx, cy - 6f, cx, cy + 6f, cross)

        for (d in obs.detections) {
            val proj = d.type == ObjectType.PROJECTILE_CANDIDATE
            box.color = if (proj) Color.RED else Color.YELLOW
            val hw = maxOf(d.w, 8f) / 2f + 2f
            val hh = maxOf(d.h, 8f) / 2f + 2f
            c.drawRect((d.x - hw) * s, (d.y - hh) * s, (d.x + hw) * s, (d.y + hh) * s, box)
            if (proj) {
                // Predicted path: constant screen-space velocity over the next HORIZON_S seconds.
                val ex = d.x + d.screenVx * HORIZON_S
                val ey = d.y + d.screenVy * HORIZON_S
                c.drawLine(d.x * s, d.y * s, ex * s, ey * s, path)
                for (k in 1..3) {
                    val tt = HORIZON_S * k / 3f
                    c.drawCircle((d.x + d.screenVx * tt) * s, (d.y + d.screenVy * tt) * s, 2f, dot)
                }
            }
        }

        val cam = if (obs.egoValid) "cam ${obs.egoDx},${obs.egoDy}" else "cam INVALID"
        val ms = String.format(Locale.US, "%.1f", obs.processingMs)
        c.drawText("${obs.state}  $cam  ${ms}ms", 4f, 12f, label)
    }
}
