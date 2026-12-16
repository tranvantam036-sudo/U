package com.example.soulknightai.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import com.example.soulknightai.MainActivity
import com.example.soulknightai.core.AppPrefs
import com.example.soulknightai.core.Bus
import com.example.soulknightai.core.LogBuffer
import com.example.soulknightai.core.Observation
import com.example.soulknightai.core.ObjectType
import com.example.soulknightai.perception.PerceptionManager
import com.example.soulknightai.ui.Annotator
import org.opencv.android.OpenCVLoader
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Owns the MediaProjection session. Screen -> VirtualDisplay -> ImageReader -> PerceptionManager (own thread).
 * Android 14+ rules honoured: foreground service of type mediaProjection is started BEFORE the projection is
 * obtained, and a MediaProjection.Callback is registered BEFORE the virtual display is created.
 */
class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_W = "w"
        const val EXTRA_H = "h"
        const val EXTRA_DPI = "dpi"
        private const val CHANNEL_ID = "capture"
        private const val NOTIF_ID = 1
        private const val PREVIEW_W = 480
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var overlay: OverlayWindow? = null

    @Volatile
    private var pipeline: PerceptionManager? = null

    @Volatile
    private var bitmaps: Array<Bitmap> = emptyArray()

    private var bmpIdx = 0
    private var frameIndex = 0L
    private var lastPreviewNs = 0L
    private var errorCount = 0
    private var lastEgoValid = true
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && !Bus.running) startCapture(intent)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen observation", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Soul Knight AI")
            .setContentText("Observing the screen (Milestone 1: no input is sent)")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun fail(msg: String) {
        LogBuffer.add("ERROR: $msg")
        Bus.status = "Error: $msg"
        stopCapture()
    }

    private fun even(v: Int): Int = max(2, (v / 2) * 2)

    @Suppress("DEPRECATION")
    private fun startCapture(intent: Intent) {
        stopping = false
        AppPrefs.init(this)
        startInForeground()

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            fail("no screen-capture permission data")
            return
        }
        if (!OpenCVLoader.initLocal()) {
            fail("OpenCV native libraries failed to load")
            return
        }

        val screenW = intent.getIntExtra(EXTRA_W, 0)
        val screenH = intent.getIntExtra(EXTRA_H, 0)
        val dpi = intent.getIntExtra(EXTRA_DPI, 320)
        if (screenW <= 0 || screenH <= 0) {
            fail("invalid screen size")
            return
        }
        val scale = min(1f, AppPrefs.int("capLong").toFloat() / max(screenW, screenH))
        val cw = even((screenW * scale).roundToInt())
        val ch = even((screenH * scale).roundToInt())

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            fail("getMediaProjection failed: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                LogBuffer.add("projection stopped (revoked by user or system)")
                Bus.status = "Capture stopped by the system"
                stopCapture()
            }
        }, Handler(Looper.getMainLooper()))

        val t = HandlerThread("perception")
        t.start()
        thread = t
        val h = Handler(t.looper)
        handler = h

        val pw = min(PREVIEW_W, cw)
        val ph = (pw.toFloat() * ch / cw).roundToInt()
        bitmaps = Array(3) { Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888) }
        bmpIdx = 0
        frameIndex = 0L
        lastPreviewNs = 0L
        errorCount = 0
        lastEgoValid = true
        Bus.metrics.reset()
        pipeline = PerceptionManager(cw, ch)

        if (android.provider.Settings.canDrawOverlays(this)) {
            val ov = OverlayWindow(this)
            Bus.overlayRect = ov.show(screenW, screenH, cw.toFloat() / ch)
            overlay = ov
        } else {
            Bus.overlayRect = null
            LogBuffer.add("overlay permission not granted: live preview only inside this app")
        }

        val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ rd -> onImage(rd) }, h)
        display = proj.createVirtualDisplay(
            "sk-capture", cw, ch, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h
        )

        Bus.running = true
        Bus.status = "Running: capturing ${cw}x${ch} (screen ${screenW}x${screenH})"
        LogBuffer.add("capture started ${cw}x${ch} from screen ${screenW}x${screenH}, dpi $dpi")
    }

    private fun onImage(r: ImageReader) {
        val image = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            val pm = pipeline ?: return
            val obs = pm.process(image, frameIndex++)
            Bus.obs = obs
            Bus.metrics.onFrame(obs.processingMs)

            if (obs.egoValid != lastEgoValid) {
                lastEgoValid = obs.egoValid
                LogBuffer.add(
                    if (obs.egoValid) "camera tracking recovered"
                    else "camera tracking lost (scene cut / fade); trackers reset"
                )
            }

            val now = System.nanoTime()
            if (now - lastPreviewNs >= 100_000_000L) {          // ~10 preview frames per second
                lastPreviewNs = now
                val bmps = bitmaps
                if (bmps.isNotEmpty()) {
                    val bmp = bmps[bmpIdx]
                    bmpIdx = (bmpIdx + 1) % bmps.size
                    pm.renderPreview(bmp)
                    Annotator.draw(bmp, obs)
                    Bus.preview = bmp
                    overlay?.update(bmp, overlayText(obs))
                }
            }

            if (Bus.saveRequested) {
                Bus.saveRequested = false
                val dir = File(getExternalFilesDir(null) ?: filesDir, "frames")
                pm.saveFrame(dir, obs)
                LogBuffer.add("saved frame + json to ${dir.absolutePath}")
            }
        } catch (e: Throwable) {
            errorCount++
            if (errorCount <= 5) LogBuffer.add("frame error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun overlayText(o: Observation): String {
        val proj = o.detections.count { it.type == ObjectType.PROJECTILE_CANDIDATE }
        val stat = o.detections.count { it.type == ObjectType.COLLECTIBLE_CANDIDATE }
        return String.format(
            Locale.US, "FPS %.0f  %.1f ms\nprojectile-like %d  static %d",
            Bus.metrics.fps, o.processingMs, proj, stat
        )
    }

    private fun stopCapture() {
        if (stopping) return
        stopping = true
        Bus.running = false
        reader?.setOnImageAvailableListener(null, null)
        try {
            display?.release()
        } catch (e: Exception) {
            // ignore
        }
        display = null
        try {
            projection?.stop()
        } catch (e: Exception) {
            // ignore
        }
        projection = null
        val pm = pipeline
        pipeline = null
        val t = thread
        handler?.post { pm?.close() }
        t?.quitSafely()
        try {
            t?.join(1500)
        } catch (e: InterruptedException) {
            // ignore
        }
        try {
            reader?.close()
        } catch (e: Exception) {
            // ignore
        }
        reader = null
        thread = null
        handler = null
        overlay?.hide()
        overlay = null
        Bus.overlayRect = null
        if (!Bus.status.startsWith("Error") && !Bus.status.startsWith("Capture stopped")) Bus.status = "Stopped"
        LogBuffer.add("capture stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
