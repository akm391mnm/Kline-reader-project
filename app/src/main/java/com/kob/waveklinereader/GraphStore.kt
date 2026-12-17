package com.kob.waveklinereader

import android.os.SystemClock
import java.io.File
import java.util.ArrayDeque

// One reading of every graphed value. v[i] is NaN when that value is unknown.
class GraphSample(val t: Long, val v: FloatArray)

// A saved run (one CSV file). The start time and length are in the file name,
// so listing runs never has to open the files.
class RunInfo(val file: File, val startEpoch: Long, val durationMs: Long, val number: Int)

object GraphSeries {
    const val COUNT = 7
    val NAMES = arrayOf("RPM", "TPS", "ECT", "INJ", "BATT", "AFR", "IGN")
    // Each line is scaled by its own range so all of them fit on one chart.
    val MIN = floatArrayOf(0f, 0f, 0f, 0f, 10f, 10f, -10f)
    val MAX = floatArrayOf(10000f, 100f, 120f, 10f, 15f, 18f, 45f)
    val DECIMALS = intArrayOf(0, 0, 0, 2, 1, 2, 1)

    fun fmt(i: Int, v: Float): String =
        if (v.isNaN()) "--"
        else if (DECIMALS[i] == 0) Math.round(v).toString()
        else String.format("%." + DECIMALS[i] + "f", v)
}

class GraphStore(private val dir: File) {
    companion object {
        const val LIVE_KEEP_MS = 130_000L
        private const val MAX_REC = 120_000
        private val NAME_RE = Regex("""run_(\d+)_(\d+)\.csv""")
    }

    // Rolling buffer of the last ~2 minutes, always filled while reading.
    val live = ArrayDeque<GraphSample>()
    val runs = ArrayList<RunInfo>()

    var recording = false
        private set
    var recStartAt = 0L
        private set
    var lastSampleAt = 0L
        private set

    private val rec = ArrayList<GraphSample>()

    init { reload() }

    fun reload() {
        runs.clear()
        dir.mkdirs()
        val found = ArrayList<Triple<File, Long, Long>>()
        dir.listFiles()?.forEach { f ->
            val m = NAME_RE.matchEntire(f.name) ?: return@forEach
            val a = m.groupValues[1].toLongOrNull() ?: return@forEach
            val b = m.groupValues[2].toLongOrNull() ?: return@forEach
            found.add(Triple(f, a, b))
        }
        found.sortBy { it.second }
        found.forEachIndexed { i, t -> runs.add(RunInfo(t.first, t.second, t.third, i + 1)) }
    }

    fun add(v: FloatArray) {
        val now = SystemClock.elapsedRealtime()
        lastSampleAt = now
        live.addLast(GraphSample(now, v))
        while (live.size > 1 && now - live.peekFirst()!!.t > LIVE_KEEP_MS) live.removeFirst()
        if (recording && rec.size < MAX_REC) rec.add(GraphSample(now - recStartAt, v))
    }

    fun recElapsedMs(): Long =
        if (recording) SystemClock.elapsedRealtime() - recStartAt else 0L

    fun startRecording() {
        rec.clear()
        recStartAt = SystemClock.elapsedRealtime()
        recording = true
    }

    // Saves the run to a CSV file. Returns null (and saves nothing) when
    // there were too few samples to be a real run.
    fun stopRecording(): RunInfo? {
        if (!recording) return null
        recording = false
        if (rec.size < 3) { rec.clear(); return null }
        val dur = rec.last().t
        val startEpoch = System.currentTimeMillis() - dur
        dir.mkdirs()
        val f = File(dir, "run_" + startEpoch + "_" + dur + ".csv")
        try {
            f.bufferedWriter().use { w ->
                w.write("t_ms,rpm,tps,ect,inj,batt,afr,ign\n")
                for (s in rec) {
                    val sb = StringBuilder().append(s.t)
                    for (x in s.v) {
                        sb.append(',')
                        if (!x.isNaN()) sb.append(x)
                    }
                    sb.append('\n')
                    w.write(sb.toString())
                }
            }
        } catch (e: Exception) {
            rec.clear()
            return null
        }
        rec.clear()
        reload()
        return runs.firstOrNull { it.file == f }
    }

    fun load(run: RunInfo): List<GraphSample> {
        val out = ArrayList<GraphSample>()
        try {
            run.file.bufferedReader().useLines { lines ->
                for (line in lines.drop(1)) {
                    if (line.isBlank()) continue
                    val p = line.split(',')
                    val t = p[0].toLongOrNull() ?: continue
                    val v = FloatArray(GraphSeries.COUNT) { i ->
                        p.getOrNull(i + 1)?.toFloatOrNull() ?: Float.NaN
                    }
                    out.add(GraphSample(t, v))
                }
            }
        } catch (e: Exception) { /* unreadable file -> empty run */ }
        return out
    }

    fun delete(run: RunInfo) {
        try { run.file.delete() } catch (e: Exception) { /* ignore */ }
        reload()
    }
}
