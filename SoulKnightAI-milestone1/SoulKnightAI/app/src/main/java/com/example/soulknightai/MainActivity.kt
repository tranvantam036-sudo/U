package com.example.soulknightai

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.example.soulknightai.capture.ScreenCaptureService
import com.example.soulknightai.core.AiState
import com.example.soulknightai.core.AppPrefs
import com.example.soulknightai.core.Bus
import com.example.soulknightai.core.LogBuffer
import com.example.soulknightai.core.ObjectType
import java.util.Locale

/** Control + monitoring screen. Landscape-locked so the capture size matches the game's orientation. */
class MainActivity : Activity() {

    private companion object {
        const val REQ_CAPTURE = 1001
        const val REQ_NOTIF = 1002
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var previewView: ImageView
    private lateinit var statusTv: TextView
    private lateinit var metricsTv: TextView
    private lateinit var detsTv: TextView
    private lateinit var logTv: TextView
    private lateinit var ignoreEt: EditText
    private lateinit var hpEt: EditText
    private var lastLogVersion = -1

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppPrefs.init(this)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    // ------------------------------------------------------------------ UI construction

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(s: String, sizeSp: Float = 13f, color: Int = Color.WHITE): TextView {
        val tv = TextView(this)
        tv.text = s
        tv.textSize = sizeSp
        tv.setTextColor(color)
        return tv
    }

    private fun button(s: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = s
        b.setOnClickListener { onClick() }
        return b
    }

    private fun row(vararg views: View): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (v in views) r.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return r
    }

    private fun buildUi(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.HORIZONTAL
        root.setBackgroundColor(Color.rgb(18, 18, 22))
        root.setPadding(dp(8), dp(8), dp(8), dp(8))

        previewView = ImageView(this)
        previewView.scaleType = ImageView.ScaleType.FIT_CENTER
        previewView.setBackgroundColor(Color.BLACK)
        root.addView(previewView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(8), 0, 0, dp(16))
        val scroll = ScrollView(this)
        scroll.addView(col)
        root.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        col.addView(label("Soul Knight AI - Milestone 1 (observe only)", 15f))
        col.addView(row(button("Start AI") { onStartClicked() }, button("Stop AI") { onStopClicked() }))
        col.addView(row(button("Save frame") { onSaveFrame() }, button("Overlay permission") { openOverlaySettings() }))

        statusTv = label("", 13f, Color.rgb(140, 220, 140))
        metricsTv = label("", 12f, Color.LTGRAY)
        metricsTv.typeface = Typeface.MONOSPACE
        detsTv = label("", 12f, Color.rgb(255, 210, 120))
        detsTv.typeface = Typeface.MONOSPACE
        col.addView(statusTv)
        col.addView(metricsTv)
        col.addView(detsTv)

        col.addView(label("Settings (apply immediately)", 14f))
        for (d in AppPrefs.defs) col.addView(seekRow(d))

        col.addView(label("Ignore regions x,y,w,h as frame fractions, ';'-separated (HUD, buttons)", 12f, Color.LTGRAY))
        ignoreEt = EditText(this)
        ignoreEt.setText(AppPrefs.ignoreRois)
        ignoreEt.setTextColor(Color.WHITE)
        ignoreEt.textSize = 11f
        col.addView(ignoreEt)
        col.addView(label("HP bar region x,y,w,h (must span the bar's full width)", 12f, Color.LTGRAY))
        hpEt = EditText(this)
        hpEt.setText(AppPrefs.hpRoi)
        hpEt.setTextColor(Color.WHITE)
        hpEt.textSize = 11f
        col.addView(hpEt)
        col.addView(button("Apply regions") {
            AppPrefs.ignoreRois = ignoreEt.text.toString().trim()
            AppPrefs.hpRoi = hpEt.text.toString().trim()
            toast("Regions applied")
        })

        col.addView(label("Activity log (newest first)", 14f))
        logTv = label("", 11f, Color.LTGRAY)
        logTv.typeface = Typeface.MONOSPACE
        col.addView(logTv)
        return root
    }

    private fun seekRow(def: AppPrefs.Def): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val tv = label("", 12f, Color.LTGRAY)
        val bar = SeekBar(this)
        bar.max = def.max - def.min
        bar.progress = AppPrefs.int(def.key) - def.min

        fun show(v: Int) {
            val shown = if (def.scale == 1f) v.toString() else String.format(Locale.US, "%.2f", v * def.scale)
            tv.text = def.label + ": " + shown
        }
        show(AppPrefs.int(def.key))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = def.min + progress
                if (fromUser) AppPrefs.setInt(def.key, v)
                show(v)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        col.addView(tv)
        col.addView(bar)
        return col
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ actions

    private fun onStartClicked() {
        if (Bus.running) {
            toast("Already running")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            LogBuffer.add("tip: grant 'Overlay permission' for a live preview on top of the game")
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        launchCaptureConsent()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) launchCaptureConsent()   // the service also works if the notification is hidden
    }

    @Suppress("DEPRECATION")
    private fun launchCaptureConsent() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            LogBuffer.add("screen-capture permission was denied")
            Bus.status = "Capture permission denied"
            return
        }
        val dm = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(dm)
        val i = Intent(this, ScreenCaptureService::class.java)
            .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(ScreenCaptureService.EXTRA_DATA, data)
            .putExtra(ScreenCaptureService.EXTRA_W, dm.widthPixels)
            .putExtra(ScreenCaptureService.EXTRA_H, dm.heightPixels)
            .putExtra(ScreenCaptureService.EXTRA_DPI, dm.densityDpi)
        startForegroundService(i)
        Bus.status = "Starting..."
    }

    private fun onStopClicked() {
        stopService(Intent(this, ScreenCaptureService::class.java))
    }

    private fun onSaveFrame() {
        if (!Bus.running) {
            toast("Start the AI first")
            return
        }
        Bus.saveRequested = true
        toast("Saving next frame")
    }

    private fun openOverlaySettings() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    // ------------------------------------------------------------------ periodic refresh

    private fun refresh() {
        val m = Bus.metrics
        val o = Bus.obs
        val state = if (Bus.running) (o?.state ?: AiState.OBSERVING) else AiState.PAUSED
        statusTv.text = (if (Bus.running) "RUNNING" else "STOPPED") + " | state: " + state + "\n" + Bus.status

        metricsTv.text = String.format(
            Locale.US,
            "FPS %.1f | proc avg %.1f ms, p95 %.1f ms\nCPU %.0f%% of one core | PSS %.0f MB | native %.0f MB",
            m.fps, m.avgLatMs, m.p95LatMs, m.cpuPct, m.memMb, m.nativeMb
        )

        if (o == null) {
            detsTv.text = "no frames yet"
        } else {
            val sb = StringBuilder()
            val proj = o.detections.count { it.type == ObjectType.PROJECTILE_CANDIDATE }
            val stat = o.detections.count { it.type == ObjectType.COLLECTIBLE_CANDIDATE }
            sb.append("projectile-like: ").append(proj)
            sb.append("  static colourful: ").append(stat)
            sb.append("  unclassified: ").append(o.unknownTracks).append('\n')
            sb.append("camera: ")
            if (o.egoValid) sb.append("shift ").append(o.egoDx).append(',').append(o.egoDy) else sb.append("INVALID")
            sb.append("   HP bar: ")
            if (o.hpFraction < 0f) sb.append("n/a") else sb.append(String.format(Locale.US, "%.0f%%", o.hpFraction * 100f))
            sb.append('\n')
            for (d in o.detections.sortedByDescending { it.confidence }.take(8)) {
                sb.append(if (d.type == ObjectType.PROJECTILE_CANDIDATE) "PROJ " else "STAT ")
                sb.append(String.format(Locale.US, "#%d conf %.2f at (%.0f,%.0f) v=(%.0f,%.0f)px/s\n",
                    d.id, d.confidence, d.x, d.y, d.worldVx, d.worldVy))
            }
            detsTv.text = sb.toString()
        }

        val bmp = Bus.preview
        if (bmp != null) previewView.setImageBitmap(bmp)

        val v = LogBuffer.version
        if (v != lastLogVersion) {
            lastLogVersion = v
            logTv.text = LogBuffer.snapshot().lines().takeLast(40).reversed().joinToString("\n")
        }
    }
}
