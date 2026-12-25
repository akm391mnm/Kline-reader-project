package com.kob.waveklinereader

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The graph page (swipe left from the dashboard). The chart, the value
// chips (tap to show/hide a line), and the record / runs buttons.
class GraphPage(
    private val act: AppCompatActivity,
    private val root: LinearLayout,
    private val theme: KobTheme,
    private val store: GraphStore,
    private val onClose: () -> Unit,
    private val onToggleReading: () -> Unit,
    private val isReading: () -> Boolean
) {
    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * d).toInt()
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val N = GraphSeries.COUNT

    private val handler = Handler(Looper.getMainLooper())
    private val graph = WaveGraphView(act)
    private val tvStatus = TextView(act)
    private val tvInfo = TextView(act)
    private val tvWindow = TextView(act)
    private val chipBox = arrayOfNulls<LinearLayout>(N)
    private val chipDot = arrayOfNulls<View>(N)
    private val chipName = arrayOfNulls<TextView>(N)
    private val chipVal = arrayOfNulls<TextView>(N)
    private var chipsRow: LinearLayout? = null
    private lateinit var btnRecord: Button
    private lateinit var btnRuns: Button
    private lateinit var btnLive: Button
    private lateinit var btnDelete: Button
    private lateinit var btnReading: Button
    private lateinit var btnBack: Button

    private val windows = longArrayOf(10_000L, 30_000L, 60_000L)
    private var windowIdx = 1
    private var viewing: RunInfo? = null
    private var runMax = FloatArray(N) { Float.NaN }
    private var runMin = FloatArray(N) { Float.NaN }
    private var shown = false
    private val seriesColors = IntArray(N)

    private val tickRunnable = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, 250)
        }
    }

    init {
        graph.windowMs = windows[windowIdx]
        graph.hint = "ไม่มีข้อมูลเข้า — กด “เริ่มอ่านค่า”"
        graph.showLive(store.live)
        graph.setAnimating(false)
        build()
    }

    // ───────────────────────── Build ─────────────────────────

    private fun makeButton(text: String, kind: String, heightDp: Int, topDp: Int, onClick: () -> Unit): Button {
        val b = Button(act, null, 0, R.style.KobBtn)
        b.text = text
        b.tag = kind
        b.isAllCaps = false
        b.textSize = 14f
        b.minHeight = 0
        b.minimumHeight = 0
        b.stateListAnimator = null
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(MATCH, dp(heightDp)).apply { topMargin = dp(topDp) }
        return b
    }

    private fun build() {
        root.removeAllViews()

        // Left: chart card
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            tag = "card:20"
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val header = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(act).apply {
            text = "กราฟค่าสด"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            tag = "text"
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        tvWindow.apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                windowIdx = (windowIdx + 1) % windows.size
                graph.windowMs = windows[windowIdx]
                graph.invalidate()
                updateUi()
            }
        }
        header.addView(tvWindow, LinearLayout.LayoutParams(WRAP, WRAP))
        tvStatus.apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        }
        header.addView(tvStatus, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(10) })
        card.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))

        tvInfo.apply {
            tag = "sub"
            textSize = 11f
            maxLines = 1
        }
        card.addView(tvInfo, LinearLayout.LayoutParams(MATCH, WRAP))

        card.addView(graph, LinearLayout.LayoutParams(MATCH, 0, 1f).apply {
            topMargin = dp(4)
            bottomMargin = dp(6)
        })

        // Value chips: tap = show / hide that line
        val chips = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        chipsRow = chips
        for (i in 0 until N) {
            val box = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(5), dp(4), dp(5))
            }
            val top = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val dot = View(act)
            top.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(5) })
            val name = TextView(act).apply {
                text = GraphSeries.NAMES[i]
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
            }
            top.addView(name, LinearLayout.LayoutParams(WRAP, WRAP))
            box.addView(top, LinearLayout.LayoutParams(WRAP, WRAP))
            val value = TextView(act).apply {
                text = "--"
                textSize = 16f
                maxLines = 1
                setTypeface(typeface, Typeface.BOLD)
            }
            box.addView(value, LinearLayout.LayoutParams(WRAP, WRAP))
            box.setOnClickListener {
                graph.visibleSeries[i] = !graph.visibleSeries[i]
                styleChip(i)
                graph.invalidate()
            }
            chipBox[i] = box
            chipDot[i] = dot
            chipName[i] = name
            chipVal[i] = value
            chips.addView(box, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (i > 0) marginStart = dp(6)
            })
        }
        card.addView(chips, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(card, LinearLayout.LayoutParams(0, MATCH, 1f))

        // Right: buttons
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        btnRecord = makeButton("● เริ่มบันทึก", "btn_primary", 50, 0) { onRecordClicked() }
        btnRuns = makeButton("📂 รันที่บันทึก", "btn_tonal", 38, 8) { showRunList() }
        btnLive = makeButton("กลับไปดูสด", "btn_outline", 36, 8) { backToLive() }
        btnDelete = makeButton("ลบรันนี้", "btn_danger", 36, 8) { confirmDelete() }
        btnReading = makeButton("เริ่มอ่านค่า", "btn_dark", 36, 8) {
            val was = isReading()
            onToggleReading()
            if (was && store.recording) stopAndSave()
            updateUi()
        }
        btnBack = makeButton("‹ กลับหน้าหลัก", "btn_outline", 36, 8) { onClose() }
        btnLive.visibility = View.GONE
        btnDelete.visibility = View.GONE
        for (b in listOf(btnRecord, btnRuns, btnLive, btnDelete, btnReading, btnBack)) col.addView(b)
        val scroll = ScrollView(act).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(col)
        }
        root.addView(scroll, LinearLayout.LayoutParams(dp(190), MATCH).apply { marginStart = dp(12) })
    }

    // Puts the value chips in the same order as the Live Data page.
    // `order` holds series indices (0 RPM, 1 TPS, 2 ECT, 3 INJ, 4 BATT, 5 AFR, 6 IGN).
    fun applyOrder(order: List<Int>) {
        val row = chipsRow ?: return
        row.removeAllViews()
        var k = 0
        for (i in order) {
            val box = chipBox.getOrNull(i) ?: continue
            row.addView(box, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (k > 0) marginStart = dp(6)
            })
            k++
        }
    }

    // ───────────────────────── Colors ─────────────────────────

    private fun styleChip(i: Int) {
        val on = graph.visibleSeries[i]
        chipBox[i]?.background = GradientDrawable().apply {
            setColor(theme.fieldBg)
            cornerRadius = dp(10).toFloat()
            if (on) setStroke(dp(2), seriesColors[i])
        }
        chipBox[i]?.alpha = if (on) 1f else 0.45f
        chipDot[i]?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(seriesColors[i])
        }
        chipName[i]?.setTextColor(theme[Slot.SUB])
        chipVal[i]?.setTextColor(theme[Slot.TEXT])
    }

    fun refreshColors() {
        seriesColors[0] = theme[Slot.RPM]
        seriesColors[1] = theme[Slot.TPS]
        seriesColors[2] = theme[Slot.ECT]
        seriesColors[3] = theme[Slot.IAT]
        seriesColors[4] = 0xFF14A8A0.toInt()   // BATT: its own color so it never matches ECT
        seriesColors[5] = 0xFF8E5BD0.toInt()   // AFR
        seriesColors[6] = 0xFFD9822B.toInt()   // IGN
        for (i in 0 until N) {
            graph.colors[i] = seriesColors[i]
            styleChip(i)
        }
        graph.gridColor = androidx.core.graphics.ColorUtils.setAlphaComponent(theme[Slot.TEXT], 38)
        graph.textColor = theme[Slot.SUB]
        tvWindow.setTextColor(theme[Slot.TEXT])
        tvWindow.background = GradientDrawable().apply {
            setColor(theme.fieldBg)
            cornerRadius = dp(10).toFloat()
        }
        graph.invalidate()
        updateUi()
    }

    // ───────────────────────── State / UI ─────────────────────────

    private fun fmtSec(ms: Long): String = String.format("%.1f", ms / 1000.0)

    private fun fmtClock(ms: Long): String {
        val s = (ms / 1000).toInt()
        return String.format("%02d:%02d", s / 60, s % 60)
    }

    private fun updateUi() {
        val now = SystemClock.elapsedRealtime()
        val run = viewing
        val last = store.live.peekLast()
        val fresh = last != null && now - last.t < 2500L

        // status (top right of the chart card)
        if (run != null) {
            tvStatus.text = "รัน #" + run.number
            tvStatus.setTextColor(theme[Slot.ACCENT])
        } else if (store.recording) {
            val blink = (now / 500L) % 2L == 0L
            tvStatus.text = (if (blink) "● " else "○ ") + "REC " + fmtClock(store.recElapsedMs())
            tvStatus.setTextColor(theme.danger)
        } else if (fresh) {
            tvStatus.text = "● LIVE"
            tvStatus.setTextColor(theme[Slot.AFR_OK])
        } else {
            tvStatus.text = "ไม่มีข้อมูลเข้า"
            tvStatus.setTextColor(theme[Slot.SUB])
        }

        // info line
        tvInfo.text = if (run != null) {
            SimpleDateFormat("d MMM HH:mm", Locale("th", "TH")).format(Date(run.startEpoch)) +
                " · " + fmtSec(run.durationMs) + " วิ · ช่องด้านล่าง = ค่าสูงสุดของรัน (AFR = ต่ำสุด–สูงสุด)"
        } else if (store.recording) {
            "กำลังบันทึกรัน — กด ■ หยุดบันทึก เพื่อจบและดูผล"
        } else {
            "ไหลตามเวลาจริง · ปัดไปทางขวาเพื่อกลับหน้าหลัก"
        }

        // value chips
        for (i in 0 until N) {
            val tv = chipVal[i] ?: continue
            tv.text = if (run != null) {
                if (i == 5) {
                    if (runMin[i].isNaN()) "--"
                    else GraphSeries.fmt(i, runMin[i]) + "–" + GraphSeries.fmt(i, runMax[i])
                } else GraphSeries.fmt(i, runMax[i])
            } else {
                if (fresh) GraphSeries.fmt(i, last!!.v[i]) else "--"
            }
            tv.textSize = if (run != null && i == 5) 12f else 16f
        }

        btnRecord.text = if (store.recording) "■ หยุดบันทึก" else "● เริ่มบันทึก"
        btnRuns.text = "📂 รันที่บันทึก (" + store.runs.size + ")"
        btnReading.text = if (isReading()) "หยุดอ่านค่า" else "เริ่มอ่านค่า"
        btnLive.visibility = if (run != null) View.VISIBLE else View.GONE
        btnDelete.visibility = if (run != null) View.VISIBLE else View.GONE
        tvWindow.visibility = if (run == null) View.VISIBLE else View.GONE
        tvWindow.text = "หน้าต่าง " + (windows[windowIdx] / 1000) + " วิ"
    }

    private fun onTick() {
        // A run that stopped receiving data (reading stopped, cable pulled)
        // is closed and saved automatically.
        if (store.recording) {
            val now = SystemClock.elapsedRealtime()
            val ref = maxOf(store.lastSampleAt, store.recStartAt)
            if (now - ref > 4000L) {
                stopAndSave()
                Toast.makeText(act, "ไม่มีข้อมูลเข้า — หยุดบันทึกอัตโนมัติ", Toast.LENGTH_SHORT).show()
            }
        }
        if (shown) updateUi()
    }

    // ───────────────────────── Actions ─────────────────────────

    private fun onRecordClicked() {
        if (store.recording) {
            stopAndSave()
            return
        }
        if (!isReading()) onToggleReading()   // start reading if it isn't yet
        if (!isReading()) {
            Toast.makeText(act, "ต้องเชื่อมต่อสายก่อนถึงจะบันทึกได้", Toast.LENGTH_LONG).show()
            updateUi()
            return
        }
        if (viewing != null) backToLive()
        store.startRecording()
        updateUi()
    }

    private fun stopAndSave() {
        val info = store.stopRecording()
        if (info == null) {
            Toast.makeText(act, "ข้อมูลน้อยเกินไป ไม่ได้บันทึกรัน", Toast.LENGTH_SHORT).show()
            updateUi()
            return
        }
        Toast.makeText(act, "บันทึกรัน #" + info.number + " แล้ว (" + fmtSec(info.durationMs) + " วิ)", Toast.LENGTH_SHORT).show()
        if (shown) showRun(info) else updateUi()
    }

    private fun showRunList() {
        if (store.runs.isEmpty()) {
            Toast.makeText(act, "ยังไม่มีรันที่บันทึก — กด ● เริ่มบันทึก แล้ววิ่งเก็บค่า", Toast.LENGTH_LONG).show()
            return
        }
        val list = store.runs.reversed()
        val fmt = SimpleDateFormat("d MMM HH:mm", Locale("th", "TH"))
        val items = list.map {
            "รัน #" + it.number + " · " + fmt.format(Date(it.startEpoch)) + " · " + fmtSec(it.durationMs) + " วิ"
        }.toTypedArray()
        AlertDialog.Builder(act)
            .setTitle("เลือกรันที่จะดู")
            .setItems(items) { _, which -> showRun(list[which]) }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun showRun(run: RunInfo) {
        val data = store.load(run)
        if (data.isEmpty()) {
            Toast.makeText(act, "อ่านไฟล์รันนี้ไม่ได้", Toast.LENGTH_SHORT).show()
            return
        }
        runMax = FloatArray(N) { Float.NaN }
        runMin = FloatArray(N) { Float.NaN }
        for (s in data) {
            for (i in 0 until N) {
                val v = s.v[i]
                if (v.isNaN()) continue
                if (runMax[i].isNaN() || v > runMax[i]) runMax[i] = v
                if (runMin[i].isNaN() || v < runMin[i]) runMin[i] = v
            }
        }
        viewing = run
        graph.showRun(data)
        updateUi()
    }

    private fun backToLive() {
        viewing = null
        graph.windowMs = windows[windowIdx]
        graph.showLive(store.live)
        graph.setAnimating(shown)
        updateUi()
    }

    private fun confirmDelete() {
        val run = viewing ?: return
        AlertDialog.Builder(act)
            .setTitle("ลบรัน #" + run.number + "?")
            .setMessage("ไฟล์บันทึกรันนี้จะถูกลบถาวร")
            .setPositiveButton("ลบ") { _, _ ->
                store.delete(run)
                backToLive()
            }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    // ───────────────────────── Lifecycle ─────────────────────────

    fun onShown() {
        shown = true
        graph.setAnimating(viewing == null)
        updateUi()
    }

    fun onHidden() {
        shown = false
        graph.setAnimating(false)
    }

    fun onResume() {
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    fun onPause() {
        handler.removeCallbacks(tickRunnable)
    }
}
