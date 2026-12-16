package com.example.soulknightai.perception

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

/**
 * Estimates the camera scroll between two consecutive gray frames. Soul Knight's camera follows the
 * player, so the whole world shifts; objects can only be judged "moving" after removing that shift.
 *
 * Mirrors class Ego in tools/perception_reference.py (validated there on synthetic scenes only).
 */
class EgoMotion(private val w: Int, private val h: Int) : AutoCloseable {

    class Result(
        val dx: Int,
        val dy: Int,
        val response: Double,
        val residual: Double,
        val valid: Boolean
    )

    private val pcW = 256
    private val pcH = 192
    private val cx0 = (w * 0.28f).toInt()
    private val cx1 = (w * 0.72f).toInt()
    private val cy0 = (h * 0.14f).toInt()
    private val cy1 = (h * 0.94f).toInt()

    private val window = Mat()
    private val small8a = Mat()
    private val small8b = Mat()
    private val smallPrev = Mat()
    private val smallCur = Mat()
    private val tmp = Mat()
    private val resp = DoubleArray(1)

    init {
        Imgproc.createHanningWindow(window, Size(pcW.toDouble(), pcH.toDouble()), CvType.CV_32F)
    }

    private fun small(src: Mat, small8: Mat, dst32: Mat) {
        val roi = src.submat(cy0, cy1, cx0, cx1)
        Imgproc.resize(roi, small8, Size(pcW.toDouble(), pcH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        roi.release()
        small8.convertTo(dst32, CvType.CV_32F)
    }

    /** Mean |cur(x) - prev(x - s)| over the part of the central crop where both frames overlap. */
    private fun residual(cur: Mat, prev: Mat, sx: Int, sy: Int): Double {
        val xs = max(cx0, max(0, sx))
        val xe = min(cx1, min(w, w + sx))
        val ys = max(cy0, max(0, sy))
        val ye = min(cy1, min(h, h + sy))
        if (xe - xs < 8 || ye - ys < 8) return 1e9
        val a = cur.submat(ys, ye, xs, xe)
        val b = prev.submat(ys - sy, ye - sy, xs - sx, xe - sx)
        Core.absdiff(a, b, tmp)
        val m = Core.mean(tmp).`val`[0]
        a.release()
        b.release()
        return m
    }

    /**
     * Content of [cur] equals content of [prev] moved by (dx, dy). [lastDx]/[lastDy] is the previous frame's
     * shift (camera motion is smooth, so it is a strong prior). [ratio] is the largest accepted
     * aligned-residual relative to the residual of an unrelated alignment of the same texture.
     */
    fun estimate(prev: Mat, cur: Mat, lastDx: Int, lastDy: Int, ratio: Double): Result {
        small(prev, small8a, smallPrev)
        small(cur, small8b, smallCur)
        val shift = Imgproc.phaseCorrelate(smallPrev, smallCur, window, resp)
        val rx = Math.round(shift.x * (cx1 - cx0) / pcW).toInt()
        val ry = Math.round(shift.y * (cy1 - cy0) / pcH).toInt()

        var bx = 0
        var by = 0
        var best = residual(cur, prev, 0, 0)
        val cands = intArrayOf(lastDx, lastDy, rx, ry, -rx, -ry)   // sign-agnostic phase-correlation candidates
        var i = 0
        while (i < cands.size) {
            val r = residual(cur, prev, cands[i], cands[i + 1])
            if (r < best) {
                best = r
                bx = cands[i]
                by = cands[i + 1]
            }
            i += 2
        }
        val dxs = intArrayOf(1, -1, 0, 0)
        val dys = intArrayOf(0, 0, 1, -1)
        for (iter in 0 until 8) {                                    // local refinement
            var nbx = bx
            var nby = by
            var improved = false
            for (k in 0 until 4) {
                val r = residual(cur, prev, bx + dxs[k], by + dys[k])
                if (r < best - 1e-6) {
                    best = r
                    nbx = bx + dxs[k]
                    nby = by + dys[k]
                    improved = true
                }
            }
            if (!improved) break
            bx = nbx
            by = nby
        }
        // Cost of an UNRELATED alignment of this very texture (two odd offsets, take the larger so a repeating
        // floor pattern cannot make both look aligned). A room cut / fade makes the aligned residual ~ this value.
        val unrel = max(residual(prev, prev, 37, 23), residual(prev, prev, -41, 17))
        val valid = best <= max(1.5, ratio * unrel)
        return Result(bx, by, resp[0], best, valid)
    }

    override fun close() {
        window.release()
        small8a.release()
        small8b.release()
        smallPrev.release()
        smallCur.release()
        tmp.release()
    }
}
