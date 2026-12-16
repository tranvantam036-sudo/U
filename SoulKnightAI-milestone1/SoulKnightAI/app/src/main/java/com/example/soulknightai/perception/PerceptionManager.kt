package com.example.soulknightai.perception

import android.graphics.Bitmap
import android.media.Image
import com.example.soulknightai.core.AiState
import com.example.soulknightai.core.AppPrefs
import com.example.soulknightai.core.Bus
import com.example.soulknightai.core.Detection
import com.example.soulknightai.core.Observation
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File

/**
 * Perception Manager: one frame in, one Observation out. Owns every OpenCV Mat; use from ONE thread only.
 * Pipeline: copy -> gray/RGB/HSV -> camera-motion estimate -> blob detection -> world-space tracking ->
 * heuristic classification -> HP bar. Milestone 1 reads the screen only; nothing here sends input.
 */
class PerceptionManager(private val width: Int, private val height: Int) : AutoCloseable {
    private val rgba = Mat(height, width, CvType.CV_8UC4)
    private val rgb = Mat()
    private val hsv = Mat()
    private var gray = Mat()
    private var prevGray = Mat()
    private var havePrev = false
    private val previewRgb = Mat()
    private val previewRgba = Mat()

    private val ego = EgoMotion(width, height)
    private val detector = BlobDetector()
    private val tracker = BlobTracker()
    private val hpReader = HpBarReader()

    private var scratch = ByteArray(0)
    private var rowScratch = ByteArray(0)
    private var camX = 0f
    private var camY = 0f
    private var lastDx = 0
    private var lastDy = 0
    private var prevTs = 0L

    private var ignoreKey = ""
    private var lastOverlay: FloatArray? = null
    private var ignoreRects: List<Rect> = emptyList()
    private var hpKey = ""
    private var hpRect = Rect(0, 0, 0, 0)

    private fun toRect(f: FloatArray): Rect {
        val x = (f[0] * width).toInt().coerceIn(0, width - 1)
        val y = (f[1] * height).toInt().coerceIn(0, height - 1)
        val w = (f[2] * width).toInt().coerceIn(1, width - x)
        val h = (f[3] * height).toInt().coerceIn(1, height - y)
        return Rect(x, y, w, h)
    }

    private fun currentIgnore(): List<Rect> {
        val spec = AppPrefs.ignoreRois
        val ov = Bus.overlayRect
        if (spec != ignoreKey || ov !== lastOverlay) {
            ignoreKey = spec
            lastOverlay = ov
            val fr = ArrayList<FloatArray>(AppPrefs.parseRects(spec))
            if (ov != null) fr.add(ov)
            ignoreRects = fr.map { toRect(it) }
        }
        return ignoreRects
    }

    /** Copies the RGBA_8888 image into [rgba], honouring row padding. */
    private fun copyImage(img: Image) {
        val plane = img.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val rowBytes = width * plane.pixelStride
        if (rowStride == rowBytes) {
            if (scratch.size != rowBytes * height) scratch = ByteArray(rowBytes * height)
            buf.position(0)
            buf.get(scratch, 0, rowBytes * height)
            rgba.put(0, 0, scratch)
        } else {
            if (rowScratch.size != rowBytes) rowScratch = ByteArray(rowBytes)
            for (y in 0 until height) {
                buf.position(y * rowStride)
                buf.get(rowScratch, 0, rowBytes)
                rgba.put(y, 0, rowScratch)
            }
        }
    }

    fun process(img: Image, frameIndex: Long): Observation {
        val t0 = System.nanoTime()
        copyImage(img)
        val ts = img.timestamp
        val dt = if (prevTs == 0L) 1f / 30f else ((ts - prevTs) / 1e9f).coerceIn(0.005f, 0.25f)
        prevTs = ts

        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

        var dx = 0
        var dy = 0
        var resp = 0.0
        var resid = 0.0
        var valid = false
        if (havePrev) {
            val r = ego.estimate(prevGray, gray, lastDx, lastDy, AppPrefs.value("egoRatio").toDouble())
            dx = r.dx
            dy = r.dy
            resp = r.response
            resid = r.residual
            valid = r.valid
            if (valid) {
                camX -= dx
                camY -= dy
                lastDx = dx
                lastDy = dy
            } else {
                tracker.reset()          // scene cut / fade: world coordinates are no longer comparable
                lastDx = 0
                lastDy = 0
            }
        } else {
            tracker.reset()
        }
        val swap = prevGray
        prevGray = gray
        gray = swap
        havePrev = true

        val blobs = detector.detect(
            rgb, hsv, currentIgnore(),
            AppPrefs.int("satMin"), AppPrefs.int("valMin"),
            AppPrefs.int("minArea"), AppPrefs.int("maxArea"), 4f
        )
        val tp = TrackParams(width, height, AppPrefs.value("moveThr"))
        val tracks = tracker.update(blobs, camX, camY, dt, tp)

        val minConf = AppPrefs.value("conf")
        val dets = ArrayList<Detection>()
        var unknown = 0
        for (t in tracks) {
            if (t.miss != 0) continue
            val c = classify(t, tp)
            if (c == null) {
                if (!t.screenFixed) unknown++
                continue
            }
            if (c.confidence < minConf) continue
            dets.add(
                Detection(
                    t.id, c.type, t.x, t.y, t.w, t.h, c.confidence,
                    t.wvx, t.wvy, t.svx, t.svy, t.age
                )
            )
        }

        val hpSpec = AppPrefs.hpRoi
        if (hpSpec != hpKey) {
            hpKey = hpSpec
            val l = AppPrefs.parseRects(hpSpec)
            hpRect = if (l.isNotEmpty()) toRect(l[0]) else Rect(0, 0, 0, 0)
        }
        val hp = hpReader.read(hsv, hpRect)

        val ms = (System.nanoTime() - t0) / 1e6f
        return Observation(
            frameIndex, width, height, dx, dy, resp.toFloat(), resid.toFloat(), valid,
            dets, unknown, hp, ms, AiState.OBSERVING
        )
    }

    /** Draws the latest frame, downscaled, into [bmp] (opaque). Annotations are added by the UI layer. */
    fun renderPreview(bmp: Bitmap) {
        Imgproc.resize(rgb, previewRgb, Size(bmp.width.toDouble(), bmp.height.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.cvtColor(previewRgb, previewRgba, Imgproc.COLOR_RGB2RGBA)
        Utils.matToBitmap(previewRgba, bmp)
    }

    /** Saves the latest raw frame (PNG) + its observation (JSON) for calibration / building a labelled dataset. */
    fun saveFrame(dir: File, obs: Observation) {
        dir.mkdirs()
        val stamp = System.currentTimeMillis()
        val bgr = Mat()
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
        Imgcodecs.imwrite(File(dir, "f_$stamp.png").absolutePath, bgr)
        bgr.release()
        File(dir, "f_$stamp.json").writeText(obs.toJson())
    }

    override fun close() {
        rgba.release()
        rgb.release()
        hsv.release()
        gray.release()
        prevGray.release()
        previewRgb.release()
        previewRgba.release()
        ego.close()
        detector.close()
        hpReader.close()
    }
}
