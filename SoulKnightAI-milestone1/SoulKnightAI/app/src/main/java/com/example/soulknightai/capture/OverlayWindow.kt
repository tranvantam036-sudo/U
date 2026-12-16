package com.example.soulknightai.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.example.soulknightai.core.LogBuffer

/**
 * Small non-touchable preview window drawn over the game so detections can be watched live.
 * Needs the "Display over other apps" permission; without it the app still works (in-app preview only).
 */
class OverlayWindow(private val ctx: Context) {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var image: ImageView? = null
    private var text: TextView? = null

    /** Returns the window's rectangle as screen fractions (x, y, w, h) so it can be masked out of analysis. */
    fun show(screenW: Int, screenH: Int, captureAspect: Float): FloatArray? {
        if (!android.provider.Settings.canDrawOverlays(ctx)) return null
        val density = ctx.resources.displayMetrics.density
        val wPx = screenW / 4
        val imgH = (wPx / captureAspect).toInt()
        val txtH = (46 * density).toInt()
        val lp = WindowManager.LayoutParams(
            wPx, imgH + txtH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (screenW - wPx) / 2
        lp.y = 0

        val r = LinearLayout(ctx)
        r.orientation = LinearLayout.VERTICAL
        r.setBackgroundColor(0xCC000000.toInt())
        val iv = ImageView(ctx)
        iv.scaleType = ImageView.ScaleType.FIT_XY
        val tv = TextView(ctx)
        tv.setTextColor(Color.WHITE)
        tv.textSize = 10f
        tv.setPadding(4, 2, 4, 2)
        r.addView(iv, LinearLayout.LayoutParams(wPx, imgH))
        r.addView(tv, LinearLayout.LayoutParams(wPx, txtH))
        return try {
            wm.addView(r, lp)
            root = r
            image = iv
            text = tv
            val m = 0.01f   // small safety margin
            floatArrayOf(
                (lp.x.toFloat() / screenW - m).coerceAtLeast(0f),
                0f,
                wPx.toFloat() / screenW + 2 * m,
                (imgH + txtH).toFloat() / screenH + m
            )
        } catch (e: Exception) {
            LogBuffer.add("overlay could not be shown: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    fun update(bmp: Bitmap, msg: String) {
        val iv = image ?: return
        val tv = text ?: return
        iv.post {
            iv.setImageBitmap(bmp)
            tv.text = msg
        }
    }

    fun hide() {
        val r = root ?: return
        try {
            wm.removeView(r)
        } catch (e: Exception) {
            // already removed
        }
        root = null
        image = null
        text = null
    }
}
