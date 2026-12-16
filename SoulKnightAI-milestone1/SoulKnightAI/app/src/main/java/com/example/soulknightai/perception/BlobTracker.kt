package com.example.soulknightai.perception

import com.example.soulknightai.core.ObjectType
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

class Blob(val x: Float, val y: Float, val w: Float, val h: Float, val hue: Float, val sat: Float)

class Track(val id: Int, b: Blob, camX: Float, camY: Float) {
    var x = b.x                    // last seen / predicted position on screen
    var y = b.y
    var wx = b.x + camX            // position in world space (screen + accumulated camera offset)
    var wy = b.y + camY
    var w = b.w
    var h = b.h
    var hue = b.hue
    var sat = b.sat
    var wvx = 0f                   // px/s, camera motion removed
    var wvy = 0f
    var svx = 0f                   // px/s as seen on screen
    var svy = 0f
    var age = 1
    var miss = 0
    var hasVel = false
    var fixedVotes = 0
    var screenFixed = false        // stays put on screen while the world scrolls -> HUD / player
}

class TrackParams(
    val frameW: Int,
    val frameH: Int,
    val moveThrFrac: Float,        // frame widths per second
    val baseGate: Float = 14f,
    val hueGate: Float = 18f,
    val velAlpha: Float = 0.5f,
    val maxMiss: Int = 3,
    val minStaticAge: Int = 4,
    val maxTracks: Int = 64
)

class Classification(val type: ObjectType, val confidence: Float)

fun hueDiff(a: Float, b: Float): Float {
    val d = abs(a - b)
    return min(d, 180f - d)
}

// "Player is near the view centre" prior (x, y, w, h as fractions). Static blobs here are assumed to be the
// player, not a collectible. Projectiles are still reported inside this zone.
private const val ZONE_X = 0.45f
private const val ZONE_Y = 0.36f
private const val ZONE_W = 0.10f
private const val ZONE_H = 0.28f

private fun inPlayerZone(x: Float, y: Float, p: TrackParams): Boolean =
    x >= ZONE_X * p.frameW && x <= (ZONE_X + ZONE_W) * p.frameW &&
        y >= ZONE_Y * p.frameH && y <= (ZONE_Y + ZONE_H) * p.frameH

/** Heuristic class + score in [0,1] (NOT a calibrated probability). Returns null for unclassified / HUD tracks. */
fun classify(t: Track, p: TrackParams): Classification? {
    if (t.screenFixed || !t.hasVel || t.age < 2) return null
    val movePx = p.moveThrFrac * p.frameW
    val ws = hypot(t.wvx, t.wvy)
    val ageF = min(1f, t.age / 8f)
    val type: ObjectType
    val margin: Float
    if ((t.age >= 2 && ws >= 2f * movePx) || (t.age >= 3 && ws >= movePx)) {
        type = ObjectType.PROJECTILE_CANDIDATE
        margin = min(1f, ws / (2f * movePx))
    } else if (t.age >= p.minStaticAge && ws < movePx && !inPlayerZone(t.x, t.y, p)) {
        type = ObjectType.COLLECTIBLE_CANDIDATE
        margin = 1f - min(1f, ws / movePx)
    } else {
        return null
    }
    val conf = 0.20f + 0.30f * ageF + 0.25f * t.sat + 0.25f * margin
    return Classification(type, min(1f, conf))
}

/** Associates blobs across frames in WORLD coordinates. Mirrors class Tracker in the reference. */
class BlobTracker {
    private class Cand(val d: Float, val ti: Int, val bi: Int)

    private val tracks = ArrayList<Track>()
    private val fixedMem = ArrayList<FloatArray>()
    private var nextId = 1

    fun reset() {
        tracks.clear()
    }

    private fun nearFixed(x: Float, y: Float): Boolean {
        for (f in fixedMem) if (hypot(x - f[0], y - f[1]) <= 6f) return true
        return false
    }

    private fun remember(x: Float, y: Float) {
        if (nearFixed(x, y)) return
        fixedMem.add(floatArrayOf(x, y))
        if (fixedMem.size > 16) fixedMem.removeAt(0)
    }

    fun update(blobs: List<Blob>, camX: Float, camY: Float, dt: Float, p: TrackParams): List<Track> {
        val movePx = p.moveThrFrac * p.frameW
        val cands = ArrayList<Cand>()
        for (ti in tracks.indices) {
            val t = tracks[ti]
            val px = t.wx + t.wvx * dt
            val py = t.wy + t.wvy * dt
            val gate = p.baseGate + 1.5f * hypot(t.wvx, t.wvy) * dt
            for (bi in blobs.indices) {
                val b = blobs[bi]
                if (hueDiff(b.hue, t.hue) > p.hueGate) continue
                val d = hypot(b.x + camX - px, b.y + camY - py)
                if (d <= gate) cands.add(Cand(d, ti, bi))
            }
        }
        cands.sortBy { it.d }
        val usedT = BooleanArray(tracks.size)
        val usedB = BooleanArray(blobs.size)
        for (c in cands) {
            if (usedT[c.ti] || usedB[c.bi]) continue
            usedT[c.ti] = true
            usedB[c.bi] = true
            val t = tracks[c.ti]
            val b = blobs[c.bi]
            val nwx = b.x + camX
            val nwy = b.y + camY
            val ivx = (nwx - t.wx) / dt
            val ivy = (nwy - t.wy) / dt
            val isx = (b.x - t.x) / dt
            val isy = (b.y - t.y) / dt
            if (t.hasVel) {
                val a = p.velAlpha
                t.wvx += a * (ivx - t.wvx)
                t.wvy += a * (ivy - t.wvy)
                t.svx += a * (isx - t.svx)
                t.svy += a * (isy - t.svy)
            } else {
                t.wvx = ivx
                t.wvy = ivy
                t.svx = isx
                t.svy = isy
                t.hasVel = true
            }
            t.x = b.x
            t.y = b.y
            t.wx = nwx
            t.wy = nwy
            t.w = b.w
            t.h = b.h
            t.hue = b.hue
            t.sat = 0.7f * t.sat + 0.3f * b.sat
            t.age++
            t.miss = 0
            // Something that stays put on screen while the world scrolls belongs to the HUD / player.
            if (hypot(t.wvx, t.wvy) >= movePx && hypot(t.svx, t.svy) < 0.35f * movePx) {
                t.fixedVotes++
            } else {
                t.fixedVotes = maxOf(0, t.fixedVotes - 1)
            }
            if (t.fixedVotes >= 3 && !t.screenFixed) {
                t.screenFixed = true
                remember(t.x, t.y)
            }
        }
        val keep = ArrayList<Track>()
        for (ti in tracks.indices) {
            val t = tracks[ti]
            if (!usedT[ti]) {
                t.miss++
                t.wx += t.wvx * dt
                t.wy += t.wvy * dt
                t.x = t.wx - camX
                t.y = t.wy - camY
            }
            if (t.miss <= p.maxMiss) keep.add(t)
        }
        tracks.clear()
        tracks.addAll(keep)
        for (bi in blobs.indices) {
            if (usedB[bi] || tracks.size >= p.maxTracks) continue
            val t = Track(nextId++, blobs[bi], camX, camY)
            if (nearFixed(t.x, t.y)) t.screenFixed = true
            tracks.add(t)
        }
        return tracks
    }
}
