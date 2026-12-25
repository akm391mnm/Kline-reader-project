package com.kob.waveklinereader

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ECU ROM page: dump (Security Access + Flash Read) and flash. Protocol
 * ported from TunerPro-HondaECU (GPL-3.0), itself based on eculib/HondaECU
 * (Ryan Hope). Erase/write commands live only in FlashWriter.
 */
class FlashReadPage(
    private val act: AppCompatActivity,
    private val root: LinearLayout,
    private val theme: KobTheme,
    private val isConnected: () -> Boolean,
    private val writeBytes: (ByteArray) -> Unit,
    private val rxSnapshot: () -> ByteArray,
    private val clearRx: () -> Unit,
    private val wakeBlocking: () -> Unit,
    private val onClose: () -> Unit,
    private val ecuInfo: () -> EcuProfile.Info?,
    private val pulseBreak: () -> Unit,
    private val setQuiet: (Boolean) -> Unit,
) {
    companion object {
        // Fixed 14-byte unlock password HondaECU/TunerPro-HondaECU ships for
        // every Keihin ECU of this family — not a vehicle-specific secret.
        private val PASSWORD = "HelloHowAreYou".toByteArray(Charsets.US_ASCII)
        private const val MAX_CHUNK = 12
        private const val MIN_ROM = 16 * 1024
        private const val MAX_ROM = 1024 * 1024
    }

    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * d).toInt()
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val cancelled = AtomicBoolean(false)
    private var running = false
    private var flashing = false

    // Lets the person flash a .bin edited in another program.
    private val picker = act.activityResultRegistry.register(
        "flash_pick", androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) importBin(uri) }

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var etOffset: EditText
    private lateinit var progress: ProgressBar
    private lateinit var tvProgress: TextView
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var btnPick: Button
    private lateinit var tvCount: TextView
    private lateinit var historyList: LinearLayout
    private val cards = ArrayList<LinearLayout>()

    init {
        build()
        refreshColors()
    }

    // ───────────────────────── UI ─────────────────────────

    private fun label(value: String, size: Float, kind: String? = null, bold: Boolean = false) =
        TextView(act).apply {
            text = value
            textSize = size
            if (kind != null) tag = kind
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun button(value: String, kind: String, onClick: () -> Unit) =
        Button(act, null, 0, R.style.KobBtn).apply {
            text = value
            tag = kind
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    private fun newCard() = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        tag = "card:20"
        setPadding(dp(14), dp(12), dp(14), dp(12))
        cards.add(this)
    }

    private fun below(top: Int) = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(top) }

    // Landscape layout: dump controls on the left, saved files on the right.
    private fun build() {
        root.removeAllViews()
        cards.clear()
        root.orientation = LinearLayout.VERTICAL

        val header = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(button("‹  กลับหน้าหลัก", "btn_tonal") { requestClose() })
        header.addView(LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
            addView(label("ดูด / แฟลช ECU", 20f, "text", true))
            addView(label("จะแฟลช: กด “แฟลช ECU” ที่ไฟล์ในประวัติ หรือเลือกไฟล์จากเครื่อง", 12f, "sub"))
        })
        root.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))

        val body = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(10) })

        // Left: dump controls
        val left = newCard()
        tvStatus = label("พร้อมดูด — ต่อสายแล้วกด “ดูดไฟล์ใหม่”", 14f, bold = true)
        left.addView(tvStatus)
        progress = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        left.addView(progress, below(8))
        tvProgress = label("0 bytes", 11f, "sub")
        left.addView(tvProgress)

        val offsetRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        offsetRow.addView(label("เริ่มที่ offset", 13f, "sub"))
        etOffset = EditText(act).apply {
            setText("0x0")
            textSize = 13f
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        offsetRow.addView(etOffset, LinearLayout.LayoutParams(dp(90), WRAP).apply { marginStart = dp(8) })
        left.addView(offsetRow, below(8))

        val buttons = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        btnStart = button("ดูดไฟล์ใหม่", "btn_primary") { confirmStart() }
        btnCancel = button("ยกเลิก", "btn_danger") { cancelled.set(true) }.apply { isEnabled = false }
        buttons.addView(btnStart, LinearLayout.LayoutParams(0, WRAP, 2f))
        buttons.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) })
        left.addView(buttons, below(10))
        btnPick = button("แฟลช ECU จากไฟล์ในเครื่อง", "btn_tonal") { picker.launch(arrayOf("*/*")) }
        left.addView(btnPick, below(8))

        tvLog = label("", 11f).apply {
            typeface = Typeface.MONOSPACE
            movementMethod = ScrollingMovementMethod()
        }
        left.addView(tvLog, LinearLayout.LayoutParams(MATCH, dp(90)).apply { topMargin = dp(8) })
        body.addView(ScrollView(act).apply { addView(left) }, LinearLayout.LayoutParams(0, MATCH, 1f))

        // Right: history
        val right = newCard()
        tvCount = label("ประวัติไฟล์ที่ดูด", 15f, "text", true)
        right.addView(tvCount)
        historyList = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        right.addView(ScrollView(act).apply { addView(historyList) },
            LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(8) })
        body.addView(right, LinearLayout.LayoutParams(0, MATCH, 1.2f).apply { marginStart = dp(10) })
    }

    fun refreshColors() {
        for (c in cards) {
            c.background = GradientDrawable().apply {
                setColor(theme[Slot.CARD]); cornerRadius = dp(14).toFloat()
            }
        }
        tvStatus.setTextColor(theme[Slot.ACCENT])
        etOffset.setTextColor(theme[Slot.TEXT])
        etOffset.background = GradientDrawable().apply {
            setColor(theme.fieldBg); cornerRadius = dp(8).toFloat()
        }
        tvLog.setTextColor(theme[Slot.SUB])
        progress.progressTintList = android.content.res.ColorStateList.valueOf(theme[Slot.ACCENT])
        fun walk(v: View) {
            when (v.tag) {
                "text" -> (v as? TextView)?.setTextColor(theme[Slot.TEXT])
                "sub" -> (v as? TextView)?.setTextColor(theme[Slot.SUB])
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        refreshHistory()
    }

    // ───────────────────────── History ─────────────────────────

    private fun dumpDir(): File =
        File(act.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "").apply { mkdirs() }

    /** `code.bin`, or `code_2.bin`, ... so an older dump is never overwritten. */
    private fun freeFile(code: String): File {
        var file = File(dumpDir(), "$code.bin")
        var n = 2
        while (file.exists()) file = File(dumpDir(), "${code}_${n++}.bin")
        return file
    }

    /** ID text stored in the ROM at 0x0001 (e.g. K58M101), or "" if not there. */
    private fun romId(file: File): String {
        val head = ByteArray(9)
        val n = file.inputStream().use { it.read(head) }
        if (n < 9) return ""
        val text = String(head, 1, 8, Charsets.US_ASCII).trim()
        return if (text.matches(Regex("[A-Za-z0-9_-]{4,8}"))) text.uppercase(Locale.US) else ""
    }

    private fun cleanCode(raw: String): String =
        raw.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9_-]+"), "-").trim('-')

    // Rows are colored here and carry no theme tags, because they are rebuilt often.
    private fun refreshHistory() {
        val files = (dumpDir().listFiles { f -> f.isFile && f.name.endsWith(".bin") } ?: emptyArray())
            .sortedByDescending { it.lastModified() }
        tvCount.text = "ประวัติไฟล์ที่ดูด (${files.size})"
        historyList.removeAllViews()
        if (files.isEmpty()) {
            historyList.addView(label("ยังไม่มีไฟล์", 13f).apply { setTextColor(theme[Slot.SUB]) })
            return
        }
        val date = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US)
        for (file in files) {
            val item = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(theme.fieldBg); cornerRadius = dp(10).toFloat()
                }
            }
            val head = file.inputStream().use { input ->
                val buf = ByteArray(32)
                val n = input.read(buf)
                String(buf, 0, n.coerceAtLeast(0), Charsets.US_ASCII)
            }
            val id = EcuProfile.FAMILIES.firstOrNull { head.contains(it.id) }?.id ?: "ไม่รู้จัก"
            val sum = if (checksumOk(file)) "checksum ผ่าน" else "checksum ไม่ผ่าน"
            item.addView(label(file.name, 15f, bold = true).apply { setTextColor(theme[Slot.TEXT]) })
            item.addView(label(
                "${date.format(Date(file.lastModified()))} · ${file.length()} bytes · $sum\nID ในไฟล์: $id", 11f
            ).apply { setTextColor(theme[Slot.SUB]) })
            val actions = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            for ((name, action) in listOf<Pair<String, () -> Unit>>(
                "แฟลช ECU" to { confirmFlash(file) },
                "แชร์" to { shareFile(file) },
                "ลบ" to { confirmDelete(file) },
            )) {
                actions.addView(Button(act, null, 0, R.style.KobBtnSmall).apply {
                    text = name
                    setTextColor(theme[Slot.TEXT])
                    background = GradientDrawable().apply {
                        setStroke(dp(1), theme[Slot.SUB]); cornerRadius = dp(10).toFloat()
                    }
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
            }
            item.addView(actions, below(6))
            historyList.addView(item, below(if (historyList.childCount == 0) 0 else 8))
        }
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(act)
            .setTitle("ลบ ${file.name} ?")
            .setMessage("ลบแล้วกู้คืนไม่ได้")
            .setPositiveButton("ลบ") { _, _ -> file.delete(); refreshHistory() }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    // ───────────────────────── Logging / status ─────────────────────────

    private fun log(line: String) {
        handler.post {
            tvLog.append(line + "\n")
            val layout = tvLog.layout
            if (layout != null) {
                val scrollAmount = layout.getLineTop(tvLog.lineCount) - tvLog.height
                if (scrollAmount > 0) tvLog.scrollTo(0, scrollAmount) else tvLog.scrollTo(0, 0)
            }
        }
    }

    private fun status(text: String) {
        handler.post { tvStatus.text = text }
    }

    private fun setProgressBytes(n: Int, totalGuess: Int = 65536) {
        handler.post {
            tvProgress.text = "$n bytes"
            progress.progress = (n * 100 / totalGuess).coerceIn(0, 100)
        }
    }

    private fun setRunning(on: Boolean) {
        running = on
        handler.post {
            btnStart.isEnabled = !on
            btnCancel.isEnabled = on
            etOffset.isEnabled = !on
            btnPick.isEnabled = !on
        }
    }

    // ───────────────────────── Protocol ─────────────────────────

    // Same convention as appendChecksum() elsewhere in the app: the byte
    // appended makes every byte in the frame sum to 0 mod 256.
    private fun frame(vararg bytes: Int): ByteArray {
        val body = bytes.map { it.toByte() }.toByteArray()
        val sum = body.sumOf { it.toInt() and 0xFF }
        val cks = ((0x100 - (sum % 0x100)) % 0x100).toByte()
        return body + cks
    }

    // Response frames from the 0x82-prefixed commands come back as
    // [0x92, 0x92, sub, LEN, ...data..., checksum]. We search the raw
    // buffer the same way extractTablePayload() does for 0x71 tables,
    // since preamble noise/echo can come first.
    private fun extractTriple(bytes: ByteArray, sub: Int): ByteArray? {
        for (i in 0..bytes.size - 4) {
            if ((bytes[i].toInt() and 0xFF) == 0x92 &&
                (bytes[i + 1].toInt() and 0xFF) == 0x92 &&
                (bytes[i + 2].toInt() and 0xFF) == sub
            ) {
                val len = bytes[i + 3].toInt() and 0xFF
                val end = i + len - 1
                if (len < 5 || end > bytes.size) continue
                return bytes.copyOfRange(i + 4, end)
            }
        }
        return null
    }

    private fun probeSecure(): Boolean {
        clearRx()
        writeBytes(frame(0x82, 0x82, 0x10, 0x06, 0x00))
        Thread.sleep(200)
        return extractTriple(rxSnapshot(), 0x10) != null
    }

    private fun sendPassword() {
        writeBytes(frame(0x27, 0x0B, 0xE0, *PASSWORD.copyOfRange(0, 7).map { it.toInt() and 0xFF }.toIntArray()))
        Thread.sleep(60)
        writeBytes(frame(0x27, 0x0B, 0xE0, *PASSWORD.copyOfRange(7, 14).map { it.toInt() and 0xFF }.toIntArray()))
        Thread.sleep(60)
    }

    /** One read of up to 12 bytes at `location`. Null if the ECU didn't answer. */
    private fun readFlashBytes(location: Int, size: Int): ByteArray? {
        clearRx()
        val loc0 = (location shr 16) and 0xFF
        val loc1 = location and 0xFF
        val loc2 = (location shr 8) and 0xFF
        writeBytes(frame(0x82, 0x82, 0x00, 9, loc0, loc1, loc2, size))
        val end = System.currentTimeMillis() + 300
        while (System.currentTimeMillis() < end) {
            val payload = extractTriple(rxSnapshot(), 0x00)
            if (payload != null && payload.size == size) return payload
            Thread.sleep(2)
        }
        return null
    }

    /** A lost reply must not end the dump, so ask up to three times. */
    private fun readWithRetry(location: Int, size: Int): ByteArray? {
        repeat(3) {
            if (cancelled.get()) return null
            readFlashBytes(location, size)?.let { return it }
        }
        return null
    }

    /** True if the ECU answers a table 0x00 request. */
    private fun ecuAnswers(): Boolean {
        clearRx()
        writeBytes(frame(0x72, 0x05, 0x71, 0x00))
        val end = System.currentTimeMillis() + 200
        while (System.currentTimeMillis() < end) {
            val b = rxSnapshot()
            for (i in 0..b.size - 4) {
                if (b[i].toInt() == 0x02 && b[i + 2].toInt() == 0x71 && b[i + 3].toInt() == 0x00) return true
            }
            Thread.sleep(10)
        }
        return false
    }

    // The ECU takes the password right after power-on, so follow the key:
    // wait until it goes silent (off), then until it answers again (on).
    private fun unlockWithKeyCycle(): Boolean {
        status("ปิดกุญแจตอนนี้")
        var deadline = System.currentTimeMillis() + 30_000
        var misses = 0
        while (misses < 3) {
            if (cancelled.get()) { status("ยกเลิกแล้ว"); return false }
            if (System.currentTimeMillis() > deadline) {
                status("ยังไม่เห็นว่าปิดกุญแจ — กดดูดใหม่อีกครั้ง")
                log("ECU ยังตอบอยู่ตลอด 30 วิ")
                return false
            }
            misses = if (ecuAnswers()) 0 else misses + 1
            Thread.sleep(100)
        }
        log("กุญแจปิดแล้ว")

        status("เปิดกุญแจได้แล้ว")
        deadline = System.currentTimeMillis() + 30_000
        while (true) {
            if (cancelled.get()) { status("ยกเลิกแล้ว"); return false }
            if (System.currentTimeMillis() > deadline) {
                status("ไม่เจอ ECU หลังเปิดกุญแจ — กดดูดใหม่อีกครั้ง")
                return false
            }
            wakeBlocking()
            if (ecuAnswers()) break
        }
        log("ECU ตอบแล้ว กำลังส่งรหัสปลดล็อก")
        sendPassword()
        if (probeSecure()) return true
        status("ปลดล็อกไม่สำเร็จ — ส่ง Log หน้าโหมดขั้นสูงมาให้ดู")
        log("ส่งรหัสแล้ว แต่ยังไม่เข้าสถานะ SECURE")
        return false
    }

    // ───────────────────────── Flow ─────────────────────────

    // Table 0x00 only identifies the ECU family (several box codes share one
    // ID), so the exact code is confirmed by the user from the box label.
    private fun confirmStart() {
        if (!isConnected()) {
            Toast.makeText(act, "ยังไม่ได้ต่อสาย / ยังไม่เคยอ่าน ECU สำเร็จ", Toast.LENGTH_LONG).show()
            return
        }
        val codes = ecuInfo()?.family?.codes?.split(" / ") ?: emptyList()
        val input = EditText(act).apply {
            hint = "รหัสกล่อง เช่น K3F-T01"
            if (codes.size == 1) setText(codes[0])
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            addView(input)
        }
        if (codes.size > 1) {
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in codes) {
                row.addView(Button(act).apply { text = c; isAllCaps = false; setOnClickListener { input.setText(c) } })
            }
            box.addView(android.widget.HorizontalScrollView(act).apply { addView(row) })
        }
        AlertDialog.Builder(act)
            .setTitle("รหัสกล่อง (ไม่ใส่ก็ได้)")
            .setMessage("ชื่อไฟล์จะอ่าน ID จากในไฟล์ให้เอง ถ้าใส่รหัสกล่องจะนำหน้า ID ระหว่างดูดอาจต้องปิดแล้วเปิดกุญแจหนึ่งครั้ง อ่านอย่างเดียว ไม่มีการเขียนหรือลบ")
            .setView(box)
            .setPositiveButton("เริ่มดูด") { _, _ ->
                val code = cleanCode(input.text.toString())
                start(code)
            }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    fun requestClose() {
        if (!running) onClose() else confirmCancelThenClose()
    }

    private fun confirmCancelThenClose() {
        if (flashing) {
            Toast.makeText(act, "กำลังแฟลชอยู่ ออกไม่ได้", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(act)
            .setTitle("กำลังดูดไฟล์อยู่")
            .setMessage("ออกจากหน้านี้ตอนนี้จะหยุดการดูดไฟล์ ต้องการออกเลยไหม")
            .setPositiveButton("ออก") { _, _ -> cancelled.set(true); onClose() }
            .setNegativeButton("อยู่ต่อ", null)
            .show()
    }

    private fun start(code: String) {
        val offsetText = etOffset.text.toString().trim().removePrefix("0x").removePrefix("0X")
        val offset = offsetText.toIntOrNull(16) ?: 0
        cancelled.set(false)
        setRunning(true)
        tvLog.text = ""
        setProgressBytes(0)
        executor.execute { runSequence(offset, code) }
    }

    private fun runSequence(offset: Int, code: String) {
        // Written as .part and renamed only when the read finished.
        val part = File(dumpDir(), "reading.part")
        try {
            status("กำลังปลุก ECU...")
            wakeBlocking()
            if (!probeSecure()) {
                if (!unlockWithKeyCycle()) return
                log("ปลดล็อกสำเร็จ (SECURE)")
            } else {
                log("อยู่ในสถานะ SECURE อยู่แล้ว")
            }

            status("กำลังหาจุดเริ่มของ ROM...")
            // Some ECUs stay silent at low addresses. A typed offset is used
            // as is; 0 means step up in 0x200 until the ECU answers.
            val starts = if (offset == 0) {
                (0..0x8000 step 0x200).toList()
            } else listOf(offset)
            // Don't skip past 0x0000 on a few lost replies: try it 4 rounds.
            val start = starts.firstOrNull { address ->
                val rounds = if (address == 0) 4 else 1
                val found = (1..rounds).any { !cancelled.get() && readWithRetry(address, MAX_CHUNK) != null }
                if (!cancelled.get()) log("ลอง 0x${address.toString(16)}: ${if (found) "ตอบ" else "ไม่ตอบ"}")
                found
            } ?: offset
            log("เริ่มอ่านที่ 0x${start.toString(16)}")

            status("กำลังดูดไฟล์...")
            // Hex logging stays on until here so a failed unlock can be traced.
            setQuiet(true)
            var location = start
            var lastLogAt = 0
            FileOutputStream(part).use { out ->
                while (!cancelled.get() && location - start < MAX_ROM) {
                    // Never let one request cross a 64 KB bank boundary.
                    var chunk = minOf(MAX_CHUNK, 0x10000 - (location and 0xFFFF))
                    var data = readWithRetry(location, chunk)
                    // Smaller sizes find the last bytes of the ROM. Each new
                    // address starts again from the full size.
                    while (data == null && chunk > 1 && !cancelled.get()) {
                        chunk -= 1
                        data = readFlashBytes(location, chunk)
                    }
                    if (data == null) break
                    out.write(data)
                    out.flush()
                    location += chunk
                    setProgressBytes(location - start)
                    if (location - start - lastLogAt >= 4096) {
                        lastLogAt = location - start
                        log("${location - start} bytes...")
                    }
                }
            }
            log("หยุดที่ address 0x${location.toString(16)}")
            val total = location - start
            if (cancelled.get()) {
                status("ยกเลิกแล้ว (ดูดได้ $total bytes ก่อนยกเลิก ไม่ได้เก็บไฟล์)")
                log("ยกเลิกกลางคัน — ไม่ได้เก็บไฟล์")
                return
            }
            if (total == 0) {
                status("อ่านข้อมูลไม่ได้เลย — ไม่ได้บันทึกไฟล์")
                return
            }
            // romId() returns "" when the file doesn't start with a ROM header.
            val id = romId(part)
            val part0 = if (start > 0) "from${start.toString(16)}" else ""
            val name = listOf(code, id, part0).filter { it.isNotEmpty() }.joinToString("_")
            val file = freeFile(name.ifEmpty {
                "ROM_" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
            })
            if (!part.renameTo(file)) {
                status("บันทึกไฟล์ไม่สำเร็จ")
                return
            }
            val ok = checksumOk(file)
            status(if (start > 0) "ไฟล์ไม่ครบ: ขาดช่วงก่อน 0x${start.toString(16)} — อย่าเอาไปเขียนกลับ"
                else if (ok) "เสร็จแล้ว: $total bytes, checksum ผ่าน" else "เสร็จแล้ว: $total bytes, checksum ไม่ผ่าน — อย่าเอาไปเขียนกลับ")
            log("บันทึกที่: ${file.absolutePath}")
        } catch (e: Exception) {
            status("เกิดข้อผิดพลาด: ${e.message}")
            log("exception: $e")
        } finally {
            setQuiet(false)
            part.delete()
            setRunning(false)
            handler.post { refreshHistory() }
        }
    }

    private fun checksumOk(file: File): Boolean {
        var sum = 0
        file.inputStream().use { input ->
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                for (i in 0 until n) sum += buf[i].toInt() and 0xFF
            }
        }
        return sum and 0xFF == 0
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(act, "${act.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        act.startActivity(Intent.createChooser(intent, "แชร์ไฟล์ ROM"))
    }

    // ───────────────────────── Flash ─────────────────────────

    private fun importBin(uri: android.net.Uri) {
        try {
            var name = "import"
            act.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
            val data = act.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (out.size() <= MAX_ROM) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (data == null || data.size > MAX_ROM) {
                Toast.makeText(act, "ไฟล์นี้ไม่ใช่ ROM (อ่านไม่ได้หรือใหญ่เกินไป)", Toast.LENGTH_LONG).show()
                return
            }
            val file = freeFile(cleanCode(name.removeSuffix(".bin").removeSuffix(".BIN")).ifEmpty { "import" })
            file.writeBytes(data)
            refreshHistory()
            confirmFlash(file)
        } catch (e: Exception) {
            Toast.makeText(act, "เปิดไฟล์ไม่ได้: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmFlash(file: File) {
        if (running) return
        if (!isConnected()) {
            Toast.makeText(act, "ยังไม่ได้ต่อสาย", Toast.LENGTH_LONG).show()
            return
        }
        val size = file.length()
        val problem = when {
            size < MIN_ROM || size > MAX_ROM || size % 128 != 0L -> "ขนาดไฟล์ $size bytes ไม่ใช่ขนาด ROM"
            !checksumOk(file) -> "checksum ของไฟล์ไม่ผ่าน ต้องแก้ checksum ก่อน"
            else -> null
        }
        if (problem != null) {
            AlertDialog.Builder(act).setTitle("แฟลชไม่ได้").setMessage(problem).setPositiveButton("ตกลง", null).show()
            return
        }
        val offset = etOffset.text.toString().trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: 0
        val checks = listOf(
            "มีไฟล์เดิมของกล่องนี้เก็บสำรองไว้แล้ว",
            "แบตรถเต็ม และแบตมือถือพอ",
            "สายแน่น เปิดกุญแจแล้ว ไม่สตาร์ทเครื่อง",
            "รู้ว่าถ้าขาดกลางทาง รถจะสตาร์ทไม่ติดจนกว่าจะแฟลชซ้ำสำเร็จ",
        )
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(act).apply {
                text = "${file.name}\n$size bytes · offset 0x${offset.toString(16)} · ID: ${romId(file).ifEmpty { "อ่านไม่ได้" }}"
            })
        }
        val ticks = checks.map { c -> android.widget.CheckBox(act).apply { text = c }.also { box.addView(it) } }
        val dialog = AlertDialog.Builder(act)
            .setTitle("แฟลช ECU")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("แฟลช ECU") { _, _ -> startFlash(file, offset) }
            .setNegativeButton("ยกเลิก", null)
            .show()
        val ok = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        ok.isEnabled = false
        for (t in ticks) t.setOnCheckedChangeListener { _, _ -> ok.isEnabled = ticks.all { it.isChecked } }
    }

    private fun startFlash(file: File, offset: Int) {
        cancelled.set(false)
        flashing = true
        setRunning(true)
        setQuiet(true)
        tvLog.text = ""
        progress.progress = 0
        act.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        executor.execute { runFlash(file, offset) }
    }

    private fun runFlash(file: File, offset: Int) {
        val io = object : FlashWriter.Io {
            override fun write(bytes: ByteArray) = writeBytes(bytes)
            override fun rx() = rxSnapshot()
            override fun clearRx() = this@FlashReadPage.clearRx()
            override fun wake() = pulseBreak()
            override fun sleep(ms: Long) = Thread.sleep(ms)
            override fun now() = System.currentTimeMillis()
        }
        val writer = FlashWriter(io, { cancelled.get() }, ::status, ::log) { done, total ->
            handler.post {
                tvProgress.text = "$done / $total bytes"
                progress.progress = (done * 100L / total).toInt()
            }
        }
        try {
            val rom = file.readBytes()
            val fileId = romId(file)
            writer.flash(rom, offset) { table ->
                val ecuId = table?.let { EcuProfile.parse(it).family?.id }
                log("ID ไฟล์: ${fileId.ifEmpty { "-" }} / ID กล่อง: ${ecuId ?: "-"}")
                if (ecuId != null && fileId.isNotEmpty() && ecuId != fileId) {
                    "ไฟล์นี้เป็นของ $fileId แต่กล่องเป็น $ecuId — ไม่แฟลชให้"
                } else null
            }
            status("แฟลชสำเร็จ ปิดกุญแจ รอสักครู่ แล้วเปิดใหม่")
            log("สำเร็จ")
        } catch (e: Exception) {
            val danger = e is FlashWriter.Failed && e.erased || e !is FlashWriter.Failed
            status(
                if (danger) "แฟลชไม่สำเร็จ: ${e.message} — อย่าเพิ่งใช้รถ กดแฟลชไฟล์เดิมซ้ำจนสำเร็จ"
                else "${e.message}"
            )
            log("ล้มเหลว: ${e.message}")
        } finally {
            flashing = false
            setQuiet(false)
            setRunning(false)
            handler.post {
                act.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // ───────────────────────── Lifecycle ─────────────────────────

    fun onShown() { refreshHistory() }
    fun onHidden() { /* keep running in background if a dump is in progress */ }
}
