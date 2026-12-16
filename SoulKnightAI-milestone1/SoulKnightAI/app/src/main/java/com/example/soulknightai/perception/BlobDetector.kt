package com.example.soulknightai.perception

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

/** Finds small, saturated, bright regions (bullets, coins, orbs ...). Mirrors detect_blobs() in the reference. */
class BlobDetector : AutoCloseable {
    private val mask = Mat()
    private val hier = Mat()
    private val kernel: Mat = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))

    fun detect(
        rgb: Mat, hsv: Mat, ignore: List<Rect>,
        satMin: Int, valMin: Int, minArea: Int, maxArea: Int, maxAspect: Float
    ): List<Blob> {
        Core.inRange(
            hsv,
            Scalar(0.0, satMin.toDouble(), valMin.toDouble()),
            Scalar(179.0, 255.0, 255.0),
            mask
        )
        for (r in ignore) {
            Imgproc.rectangle(
                mask,
                Point(r.x.toDouble(), r.y.toDouble()),
                Point((r.x + r.width - 1).toDouble(), (r.y + r.height - 1).toDouble()),
                Scalar(0.0),
                -1
            )
        }
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, hier, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        val out = ArrayList<Blob>()
        for (c in contours) {
            val r = Imgproc.boundingRect(c)
            c.release()
            val area = r.width * r.height
            if (area < minArea || area > maxArea) continue
            val aspect = max(r.width.toFloat() / r.height, r.height.toFloat() / r.width)
            if (aspect > maxAspect) continue
            val rgbRoi = rgb.submat(r)
            val maskRoi = mask.submat(r)
            val m = Core.mean(rgbRoi, maskRoi)
            rgbRoi.release()
            maskRoi.release()
            val cr = m.`val`[0]
            val cg = m.`val`[1]
            val cb = m.`val`[2]
            out.add(
                Blob(
                    r.x + r.width / 2f, r.y + r.height / 2f,
                    r.width.toFloat(), r.height.toFloat(),
                    hueOf(cr, cg, cb), satOf(cr, cg, cb)
                )
            )
        }
        out.sortByDescending { it.w * it.h }
        while (out.size > 64) out.removeAt(out.size - 1)
        return out
    }

    override fun close() {
        mask.release()
        hier.release()
        kernel.release()
    }
}

/** Hue on OpenCV's 0..180 scale from a mean RGB colour (circular-safe, unlike averaging hue values). */
fun hueOf(r: Double, g: Double, b: Double): Float {
    val mx = max(r, max(g, b))
    val mn = min(r, min(g, b))
    val d = mx - mn
    if (d < 1e-6 || mx < 1e-6) return 0f
    var h = when {
        mx == r -> (g - b) / d
        mx == g -> (b - r) / d + 2.0
        else -> (r - g) / d + 4.0
    }
    if (h < 0.0) h += 6.0
    if (h >= 6.0) h -= 6.0
    return (h * 30.0).toFloat()
}

fun satOf(r: Double, g: Double, b: Double): Float {
    val mx = max(r, max(g, b))
    val mn = min(r, min(g, b))
    return if (mx < 1e-6) 0f else ((mx - mn) / mx).toFloat()
}

/** Reads how much of a red HP-bar region is filled. The region must be calibrated to the bar's full width. */
class HpBarReader : AutoCloseable {
    private val m1 = Mat()
    private val m2 = Mat()
    private val cols = Mat()

    fun read(hsv: Mat, roi: Rect): Float {
        if (roi.width < 4 || roi.height < 2) return -1f
        val sub = hsv.submat(roi)
        Core.inRange(sub, Scalar(0.0, 140.0, 100.0), Scalar(10.0, 255.0, 255.0), m1)
        Core.inRange(sub, Scalar(170.0, 140.0, 100.0), Scalar(179.0, 255.0, 255.0), m2)
        sub.release()
        Core.bitwise_or(m1, m2, m1)
        Core.reduce(m1, cols, 0, Core.REDUCE_SUM, CvType.CV_32S)
        val arr = IntArray(roi.width)
        cols.get(0, 0, arr)
        val thr = (255 * roi.height * 0.4).toInt()
        var n = 0
        for (v in arr) if (v >= thr) n++
        return n.toFloat() / roi.width
    }

    override fun close() {
        m1.release()
        m2.release()
        cols.release()
    }
}
