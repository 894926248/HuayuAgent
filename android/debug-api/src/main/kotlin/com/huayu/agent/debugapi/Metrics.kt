package com.huayu.agent.debugapi

import android.app.Activity
import android.app.Application
import android.net.TrafficStats
import android.os.*
import android.view.FrameMetrics
import android.view.Window
import org.json.JSONObject
import kotlin.math.ceil

/** One listener per resumed window, sampled against that display's actual refresh period. */
internal class FrameProbe : Application.ActivityLifecycleCallbacks {
    private val handler by lazy { Handler(HandlerThread("HuayuFrameProbe").apply { start() }.looper) }
    private val stages = mapOf(
        "input" to FrameMetrics.INPUT_HANDLING_DURATION,
        "animation" to FrameMetrics.ANIMATION_DURATION,
        "layoutMeasure" to FrameMetrics.LAYOUT_MEASURE_DURATION,
        "draw" to FrameMetrics.DRAW_DURATION,
        "sync" to FrameMetrics.SYNC_DURATION,
        "gpuCommand" to FrameMetrics.COMMAND_ISSUE_DURATION,
    )
    private val totals = LongArray(stages.size)
    private val histograms = stages.map { sortedMapOf<Long, Long>() }
    private var frames = 0L
    private var missed = 0L
    private var elapsedNs = 0.0
    private var lostSamples = 0L
    private val listener = Window.OnFrameMetricsAvailableListener { window, metrics, lost ->
        @Suppress("DEPRECATION")
        val display = window.windowManager.defaultDisplay
        val period = 1e9 / display.refreshRate
        val slots = ceil(metrics.getMetric(FrameMetrics.TOTAL_DURATION) / period).toLong().coerceAtLeast(1)
        synchronized(this) {
            frames++
            missed += slots - 1
            elapsedNs += period * slots
            lostSamples += lost
            stages.values.forEachIndexed { index, metric ->
                val ns = metrics.getMetric(metric)
                totals[index] += ns
                histograms[index].merge(ns / 1_000_000, 1L, Long::plus)
            }
        }
    }

    @Synchronized
    fun snapshot(reset: Boolean): JSONObject {
        if (reset) {
            frames = 0
            missed = 0
            elapsedNs = 0.0
            lostSamples = 0
            totals.fill(0)
            histograms.forEach { it.clear() }
        }
        val times = JSONObject()
        stages.keys.forEachIndexed { i, name ->
            var count = 0L
            val p90 = histograms[i].entries.firstOrNull { count += it.value; count >= frames * .9 }
            times.put(name, JSONObject().put("totalMs", totals[i] / 1e6).put("p90Ms", p90?.key ?: JSONObject.NULL))
        }
        return JSONObject().put("frames", frames).put("lostSamples", lostSamples).put("stages", times)
            .put("estimatedFps", if (frames == 0L) JSONObject.NULL else frames * 1e9 / elapsedNs)
            .put("dropRate", if (frames == 0L) JSONObject.NULL else missed.toDouble() / (frames + missed))
            .put("dominantBottleneck", if (frames == 0L) JSONObject.NULL else stages.keys.elementAt(totals.indices.maxBy { totals[it] }))
    }

    override fun onActivityResumed(a: Activity) = a.window.addOnFrameMetricsAvailableListener(listener, handler)
    override fun onActivityPaused(a: Activity) = a.window.removeOnFrameMetricsAvailableListener(listener)
    override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(a: Activity) = Unit
    override fun onActivityStopped(a: Activity) = Unit
    override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(a: Activity) = Unit
}

internal class SystemProbe {
    private var baseline: Map<String, Double>? = null

    @Synchronized
    fun snapshot(app: Application, locks: Int, reset: Boolean): JSONObject {
        val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        val values = buildMap {
            put("pssMb", memory.totalPss / 1024.0)
            put("javaMb", memory.getMemoryStat("summary.java-heap").toDouble() / 1024)
            put("nativeMb", memory.getMemoryStat("summary.native-heap").toDouble() / 1024)
            put("graphicsMb", memory.getMemoryStat("summary.graphics").toDouble() / 1024)
            if (rx >= 0 && tx >= 0) put("trafficMb", (rx + tx) / 1048576.0)
            if (Build.VERSION.SDK_INT >= 29) put("thermalStatus", app.getSystemService(PowerManager::class.java).currentThermalStatus.toDouble())
            put("activeWakeLocks", locks.toDouble())
        }
        if (reset || baseline == null) baseline = values
        val delta = JSONObject()
        val result = JSONObject(values)
        for (key in values.keys + setOf("trafficMb", "thermalStatus")) {
            val start = baseline!!.get(key)
            val current = values[key]
            if (current == null) result.put(key, JSONObject.NULL)
            delta.put(key, if (current == null || start == null) JSONObject.NULL else current - start)
        }
        return result.put("delta", delta)
    }
}
