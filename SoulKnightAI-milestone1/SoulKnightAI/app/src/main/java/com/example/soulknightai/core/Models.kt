package com.example.soulknightai.core

import java.util.Locale

/** Milestone-1 classes come from motion in world space, not from a learned model (see README). */
enum class ObjectType { PROJECTILE_CANDIDATE, COLLECTIBLE_CANDIDATE }

/** Full hierarchy from the project spec. Milestone 1 only ever reports OBSERVING or PAUSED. */
enum class AiState {
    OBSERVING, EXPLORING, COLLECTING, COMBAT, EVADING, NAVIGATING, RECOVERING, ROOM_TRANSITION, PAUSED
}

data class Detection(
    val id: Int,
    val type: ObjectType,
    val x: Float,            // centre, capture-frame pixels
    val y: Float,
    val w: Float,
    val h: Float,
    val confidence: Float,   // heuristic score in [0,1], NOT a calibrated probability
    val worldVx: Float,      // px/s in world space (camera motion removed)
    val worldVy: Float,
    val screenVx: Float,     // px/s as seen on screen
    val screenVy: Float,
    val age: Int
)

data class Observation(
    val frameIndex: Long,
    val width: Int,
    val height: Int,
    val egoDx: Int,          // camera-scroll estimate: world content moved by (dx, dy) since last frame
    val egoDy: Int,
    val egoResponse: Float,
    val egoResidual: Float,
    val egoValid: Boolean,
    val detections: List<Detection>,
    val unknownTracks: Int,
    val hpFraction: Float,   // -1 when the HP region is not configured
    val processingMs: Float,
    val state: AiState
) {
    fun toJson(): String {
        fun f(v: Float) = String.format(Locale.US, "%.2f", v)
        val sb = StringBuilder()
        sb.append("{\"frame\":").append(frameIndex)
        sb.append(",\"size\":[").append(width).append(',').append(height).append(']')
        sb.append(",\"cameraShift\":[").append(egoDx).append(',').append(egoDy).append(']')
        sb.append(",\"cameraValid\":").append(egoValid)
        sb.append(",\"hp\":").append(f(hpFraction))
        sb.append(",\"processingMs\":").append(f(processingMs))
        sb.append(",\"detections\":[")
        detections.forEachIndexed { i, d ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":").append(d.id)
            sb.append(",\"type\":\"").append(d.type.name).append('"')
            sb.append(",\"x\":").append(f(d.x)).append(",\"y\":").append(f(d.y))
            sb.append(",\"w\":").append(f(d.w)).append(",\"h\":").append(f(d.h))
            sb.append(",\"conf\":").append(f(d.confidence))
            sb.append(",\"worldV\":[").append(f(d.worldVx)).append(',').append(f(d.worldVy)).append(']')
            sb.append(",\"age\":").append(d.age).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }
}
