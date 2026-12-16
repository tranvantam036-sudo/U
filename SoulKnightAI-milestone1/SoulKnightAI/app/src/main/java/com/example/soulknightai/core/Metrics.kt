package com.example.soulknightai.core

import android.os.Debug
import android.os.Process
import android.os.SystemClock

/** FPS, processing latency, CPU and memory of this app process. Written by the perception thread. */
class Metrics {
    private val lat = FloatArray(120)
    private var count = 0
    private var lastFrameNs = 0L
    private var lastSampleMs = 0L
    private var lastCpuMs = 0L

    @Volatile
    var fps = 0f
        private set

    @Volatile
    var avgLatMs = 0f
        private set

    @Volatile
    var p95LatMs = 0f
        private set

    @Volatile
    var cpuPct = 0f
        private set

    @Volatile
    var memMb = 0f
        private set

    @Volatile
    var nativeMb = 0f
        private set

    fun reset() {
        count = 0
        lastFrameNs = 0L
        lastSampleMs = 0L
        fps = 0f
        avgLatMs = 0f
        p95LatMs = 0f
    }

    fun onFrame(latencyMs: Float) {
        val nowNs = System.nanoTime()
        if (lastFrameNs != 0L) {
            val inst = 1e9f / (nowNs - lastFrameNs).coerceAtLeast(1L)
            fps = if (fps == 0f) inst else fps * 0.9f + inst * 0.1f
        }
        lastFrameNs = nowNs
        lat[count % lat.size] = latencyMs
        count++
        if (count % 15 == 0) computeLatency()
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastSampleMs >= 1000) sampleResources(nowMs)
    }

    private fun computeLatency() {
        val n = minOf(count, lat.size)
        val a = lat.copyOf(n)
        a.sort()
        avgLatMs = a.average().toFloat()
        p95LatMs = a[((n - 1) * 0.95f).toInt()]
    }

    private fun sampleResources(nowMs: Long) {
        val cpuMs = Process.getElapsedCpuTime()
        if (lastSampleMs != 0L) {
            val wall = (nowMs - lastSampleMs).coerceAtLeast(1L)
            cpuPct = 100f * (cpuMs - lastCpuMs) / wall
        }
        lastSampleMs = nowMs
        lastCpuMs = cpuMs
        memMb = Debug.getPss() / 1024f
        nativeMb = Debug.getNativeHeapAllocatedSize() / 1048576f
    }
}
