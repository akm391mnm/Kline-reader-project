package com.kob.waveklinereader

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.Executors

/**
 * Talks to an FTDI FT232R adapter over USB-OTG and attempts a Honda K-Line
 * (10,400 baud) wake-up + read sequence against a motorcycle ECU.
 *
 * The wake-up bytes and data-table offsets are based on community
 * reverse-engineering of Honda K-Line ECUs in general. They are a starting
 * point, not a guarantee — the hex log at the bottom of the screen is there
 * so the exact response layout for this specific ECU/year can be confirmed
 * and the offsets in parseAndDisplay() adjusted if needed.
 */
class MainActivity : AppCompatActivity(), SerialInputOutputManager.Listener {

    private lateinit var usbManager: UsbManager
    private var port: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private val executor = Executors.newSingleThreadExecutor()
    // Separate executor for the retry-read work. `executor` above is
    // permanently occupied running the SerialInputOutputManager's read loop
    // (submitted once and never returns), so anything else submitted to it
    // would queue forever and never actually run.
    private val retryExecutor = Executors.newSingleThreadExecutor()
    // Real-time mode's own executor. readEcu()'s wake+init handshake does
    // several Thread.sleep() calls (up to ~490ms total) — running those on
    // the UI thread (as realtimeRunnable originally did via mainHandler)
    // freezes the whole app for that long every time a cycle has to
    // re-wake, which happens on every dropped response. On a noisy K-Line
    // connection that can mean the UI is blocked almost continuously,
    // which is what made the screen unscrollable and the stop button
    // unresponsive. Running readEcu() here instead keeps the UI thread
    // free at all times; only the actual TextView updates get posted back
    // to mainHandler.
    private val realtimeExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var tvAdapterStatus: TextView
    private lateinit var tvEcuStatus: TextView
    // v1.31: ECU code / model box, filled from table 0x00 after connecting
    private lateinit var tvEcuModel: TextView
    private var ecuInfo: EcuProfile.Info? = null
    @Volatile private var idRead = false
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private var logViewer: LogViewer? = null
    private lateinit var tvRpm: TextView
    private lateinit var tvTps: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnRead: Button
    private lateinit var btnCopyLog: Button
    private lateinit var btnClearLog: Button
    private lateinit var btnScanTables: Button
    private lateinit var btnDisconnect: Button
    private lateinit var etRealtimeInterval: EditText
    private lateinit var btnRealtime: Button
    @Volatile private var isRealtimeRunning = false

    // Tracks whether the ECU is believed to still be in an awake/inited
    // K-Line session. When true, readEcu() can skip the wake pulse +
    // init handshake and just send the table request — this is what
    // makes real-time polling fast. Reset to false whenever we know (or
    // suspect) the session is gone: on connect/disconnect, when real-time
    // mode starts fresh, and whenever a read gets no response at all
    // (empty rxBuffer), since that usually means the ECU dropped out.
    @Volatile private var kLineAwake = false

    // Recurring loop for real-time mode: runs one readEcu() cycle, then
    // reschedules itself after the configured interval. Chained via
    // mainHandler.postDelayed (same thread readEcu() already runs on)
    // rather than a background executor loop, since readEcu() itself does
    // its wake/init/request writes synchronously with short Thread.sleep
    // calls — matches the existing single-shot "ลองอ่าน ECU" behavior,
    // just repeated. isRealtimeRunning is checked on each tick so stopping
    // takes effect on the next scheduled run even if removeCallbacks
    // somehow missed the pending one.
    private val realtimeRunnable = object : Runnable {
        override fun run() {
            if (!isRealtimeRunning) return
            val gen = realtimeGen
            realtimeExecutor.execute { realtimeLoop(gen) }
        }
    }

    // v1.32: one blocking loop on realtimeExecutor instead of a chain of
    // 100 ms / 25 ms main-thread polls. Each request waits on rxBuffer and
    // wakes the moment the full frame has arrived, so a cycle costs only the
    // real K-Line time (~50-100 ms for tables 0x17 + 0x20) instead of
    // 100 ms poll granularity + ~150 ms interval on top.
    @Volatile private var realtimeGen = 0
    // Table 0x20 (O2/AFR) is read every Nth cycle so table 0x17 (RPM, TPS...)
    // refreshes about twice as often. Set to 1 to read both every cycle.
    private val o2Every = 2

    private fun realtimeLoop(gen: Int) {
        var cycle = 0
        var misses = 0
        var statusOk = false
        while (isRealtimeRunning && gen == realtimeGen) {
            val p = port ?: break
            try {
                if (!kLineAwake) {
                    wakeAndInitBlocking(p)
                    statusOk = false
                }
                rxBuffer.clear()
                writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, 0x17)))
                if (rxBuffer.awaitTable(0x17, 24, 500L)) {
                    misses = 0
                    parseAndDisplay(rxBuffer.toByteArray())
                    if (!statusOk) {
                        statusOk = true
                        mainHandler.post { tvEcuStatus.text = "ECU ตอบสนอง" }
                    }
                    if (got17 && cycle % o2Every == 0) {
                        rxBuffer.clear()
                        writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, 0x20)))
                        if (rxBuffer.awaitTable(0x20, 8, 200L)) {
                            parseTable20(rxBuffer.toByteArray())
                        } else {
                            mainHandler.post { tvAfSub.text = "AFR · ECU ไม่ตอบตาราง 0x20" }
                        }
                    }
                    // v1.34: ECU ID (tables 0x00 / 0xD1) once per connection, only
                    // after the first values and O2 are already on screen.
                    if (!idRead && cycle >= 1) readIdTablesBlocking()
                } else {
                    misses++
                    val noReply = rxBuffer.isEmpty()
                    if (statusOk || misses == 1) {
                        statusOk = false
                        mainHandler.post {
                            tvEcuStatus.text = if (noReply)
                                "ไม่มีการตอบกลับจาก ECU — เช็คขั้ว K-Line และสถานะกุญแจ"
                            else "ECU ตอบไม่ครบ — ลองใหม่"
                        }
                    }
                    // empty reply or 3 misses in a row: the session is probably gone
                    if (noReply || misses >= 3) {
                        kLineAwake = false
                        misses = 0
                    }
                }
            } catch (e: Exception) {
                noteIoError(e, "เกิดข้อผิดพลาดระหว่างอ่าน ECU")
                kLineAwake = false
            }
            cycle++
            val gap = etRealtimeInterval.text.toString().trim().toLongOrNull()
                ?.coerceIn(0, 10000) ?: 20L
            if (gap > 0) {
                try { Thread.sleep(gap) } catch (e: InterruptedException) { break }
            }
        }
    }

    // Wake pulse + the two init frames, blocking (call from a worker thread).
    // The fixed 150 ms waits became "wait until the ECU's answer has arrived,
    // at most 150 ms": the wake reply is 4 bytes (+4 echo), the init reply
    // 4 bytes (+5 echo). If fewer bytes ever arrive the wait simply runs the
    // full 150 ms like before. The 70 ms break / 120 ms release are protocol
    // timing and are left untouched.
    private fun wakeAndInitBlocking(p: UsbSerialPort) {
        mainHandler.post { tvEcuStatus.text = "กำลังปลุก ECU..." }
        try {
            p.setBreak(true)
            Thread.sleep(70)
            p.setBreak(false)
            Thread.sleep(120)
        } catch (e: Exception) {
            log("อุปกรณ์นี้อาจไม่รองรับ setBreak() โดยตรง: ${e.message} (ลองต่อไปตามปกติ)")
        }
        var base = rxBuffer.size
        writeBytes(byteArrayOf(0xFE.toByte(), 0x04, 0x72, 0x8C.toByte()))
        rxBuffer.awaitSize(base + 8, 150L)
        Thread.sleep(5)
        base = rxBuffer.size
        writeBytes(byteArrayOf(0x72, 0x05, 0x00, 0xF0.toByte(), 0x99.toByte()))
        rxBuffer.awaitSize(base + 9, 150L)
        Thread.sleep(5)
        kLineAwake = true
    }

    private val rxBuffer = RxBuf()

    data class Sample(val label: String, val bytes: ByteArray)
    private val samples = mutableListOf<Sample>()

    private lateinit var etLabel: EditText
    private lateinit var btnSaveSample: Button
    private lateinit var btnAnalyze: Button
    private lateinit var btnClearSamples: Button

    private lateinit var tvEct: TextView
    private lateinit var tvInj: TextView
    private lateinit var tvIgn: TextView
    private lateinit var tvAf: TextView
    private lateinit var pbRpm: android.widget.ProgressBar
    private lateinit var pbTps: android.widget.ProgressBar
    private lateinit var pbEct: android.widget.ProgressBar
    private lateinit var pbInj: android.widget.ProgressBar
    private lateinit var pbIgn: android.widget.ProgressBar
    private lateinit var pbAf: android.widget.ProgressBar
    private lateinit var dashboardRoot: View
    private lateinit var advancedRoot: View
    private lateinit var btnAdvanced: Button
    private lateinit var btnCloseAdvanced: Button

    private lateinit var etOffRpm: EditText
    private lateinit var etOffTps: EditText
    private lateinit var etOffEct: EditText
    private lateinit var etOffInj: EditText
    private lateinit var etOffIgn: EditText
    private lateinit var etOffAf: EditText
    private lateinit var etOffBatt: EditText
    private lateinit var tvBatt: TextView
    private lateinit var pbBatt: android.widget.ProgressBar
    private lateinit var tvAfSub: TextView
    private lateinit var btnApplyOffsets: Button

    private lateinit var tvUpdateStatus: TextView
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnDownloadUpdate: Button
    private var pendingUpdateUrl: String? = null
    private var pendingDownloadId: Long = -1L

    private lateinit var prefs: android.content.SharedPreferences

    // Color theme (customizable from the 🎨 button) — see KobTheme.kt
    private lateinit var kobTheme: KobTheme
    private lateinit var rootFrame: View
    private lateinit var graphRoot: android.widget.LinearLayout
    private lateinit var graphStore: GraphStore
    private lateinit var graphPage: GraphPage
    private lateinit var themeContainer: android.widget.LinearLayout
    private lateinit var iconContainer: android.widget.LinearLayout
    private var lastAfr: Double? = null
    // Defaults follow the payload map for table 0x17 (0-indexed): RPM b0-b1,
    // TPS volt b2 / TPS% b3, ECT b5, injection b11-b12, battery b10. Offsets already
    // saved on the phone win over these defaults.
    private var offRpm = 0
    private var offTps = 2
    private var offEct = 5
    private var offInj = 11
    // v1.36: ignition angle = byte x 0.5 - 64 (0x80 = 0 deg), table 0x17 b13
    private var offIgn = 13
    private var offBatt = 10
    // Offset of the O2 byte inside the table 0x20 payload (3 bytes:
    // O2 V, STFT, heater V). Own pref key ("offO2") so the old table-0x17
    // "offAf" value saved on the phone is not reused by mistake.
    private var offAf = 0
    @Volatile private var got17 = false
    private var last17: ByteArray? = null

    // True while the retry-read or table-scan thread owns the serial port, so
    // real-time mode cannot start on top of it (two threads writing to the
    // same port garbled the wake pulse and could trigger USB errors).
    @Volatile private var ioBusy = false
    // Consecutive USB write errors. After 3 in a row the cable is treated as
    // lost: real-time stops and the port is closed instead of retrying forever.
    private val ioErrorCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var connLostHandled = false

    // Trouble-code (DTC) dialog state
    private lateinit var btnDtc: Button
    private lateinit var dtcRoot: View
    private lateinit var btnCloseDtc: Button
    private lateinit var btnDtcRead: Button
    private lateinit var btnDtcClear: Button
    private lateinit var tvDtcResult: TextView

    // Flash-read (ROM dump) page state
    private lateinit var flashRoot: android.widget.LinearLayout
    private lateinit var btnFlashRead: Button
    private lateinit var flashPage: FlashReadPage
    private var uiScalePct = 100
    private lateinit var uiScaleContainer: android.widget.LinearLayout
    private lateinit var animContainer: android.widget.LinearLayout
    private lateinit var orderContainer: android.widget.LinearLayout
    private lateinit var swipeContainer: android.widget.LinearLayout
    // Swipe sensitivity level 0..4 (0 = most sensitive, 4 = least); 2 = the old fixed behaviour.
    private var swipeLevel = 2
    private var animEnabled = true
    private var animDurMs = 280L
    // Live Data / graph order as series indices: 0 RPM, 1 TPS, 2 ECT, 3 INJ, 4 BATT, 5 AFR, 6 IGN.
    // Default = the order the Live Data page had before this setting existed.
    private var liveOrder: MutableList<Int> = mutableListOf(0, 1, 2, 3, 6, 5, 4)
    private var dtcBusy = false
    // While a DTC read/clear runs (22+ request/response pairs) the hex log
    // would be flooded, so TX/RX logging is muted just like in real-time mode.
    @Volatile private var quietIo = false

    companion object {
        const val ACTION_USB_PERMISSION = "com.kob.waveklinereader.USB_PERMISSION"
        const val TPS_B3_PER_PERCENT = 2.0
        private const val FLASH_PAGE_CODE = "8888"
    }

    private val usbAttachDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (port == null) {
                        log("ตรวจพบสาย USB เสียบเข้ามา — ลองเชื่อมต่ออัตโนมัติ")
                        connect()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (port != null) {
                        log("สาย USB ถูกถอดออก — ตัดการเชื่อมต่ออัตโนมัติ")
                        disconnect()
                    }
                }
            }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                synchronized(this) {
                    usbPermissionRequested = false
                    @Suppress("DEPRECATION")
                    val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        device?.let { openDevice(it) }
                    } else {
                        log("ผู้ใช้ปฏิเสธสิทธิ์เข้าถึง USB")
                        tvAdapterStatus.text = "ถูกปฏิเสธสิทธิ์การเข้าถึง USB"
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        tvAdapterStatus = findViewById(R.id.tvAdapterStatus)
        tvEcuStatus = findViewById(R.id.tvEcuStatus)
        tvEcuModel = findViewById(R.id.tvEcuModel)
        tvEcuModel.setOnClickListener { askModelName() }
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)
        tvRpm = findViewById(R.id.tvRpm)
        tvTps = findViewById(R.id.tvTps)
        btnConnect = findViewById(R.id.btnConnect)
        btnRead = findViewById(R.id.btnRead)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnClearLog = findViewById(R.id.btnClearLog)
        btnScanTables = findViewById(R.id.btnScanTables)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        etRealtimeInterval = findViewById(R.id.etRealtimeInterval)
        btnRealtime = findViewById(R.id.btnRealtime)

        etLabel = findViewById(R.id.etLabel)
        btnSaveSample = findViewById(R.id.btnSaveSample)
        btnAnalyze = findViewById(R.id.btnAnalyze)
        btnClearSamples = findViewById(R.id.btnClearSamples)

        tvEct = findViewById(R.id.tvEct)
        tvInj = findViewById(R.id.tvInj)
        tvIgn = findViewById(R.id.tvIgn)
        tvAf = findViewById(R.id.tvAf)
        pbRpm = findViewById(R.id.pbRpm)
        pbTps = findViewById(R.id.pbTps)
        pbEct = findViewById(R.id.pbEct)
        pbInj = findViewById(R.id.pbInj)
        pbIgn = findViewById(R.id.pbIgn)
        pbAf = findViewById(R.id.pbAf)
        dashboardRoot = findViewById(R.id.dashboardRoot)
        advancedRoot = findViewById(R.id.advancedRoot)
        btnAdvanced = findViewById(R.id.btnAdvanced)
        btnCloseAdvanced = findViewById(R.id.btnCloseAdvanced)
        btnAdvanced.setOnClickListener { setAdvancedVisible(true) }
        btnDtc = findViewById(R.id.btnDtc)
        btnDtc.setOnClickListener { openDtcPage() }
        btnCloseAdvanced.setOnClickListener { setAdvancedVisible(false) }
        dtcRoot = findViewById(R.id.dtcRoot)
        btnCloseDtc = findViewById(R.id.btnCloseDtc)
        btnDtcRead = findViewById(R.id.btnDtcRead)
        btnDtcClear = findViewById(R.id.btnDtcClear)

        flashRoot = findViewById(R.id.flashRoot)
        btnFlashRead = findViewById(R.id.btnFlashRead)
        btnFlashRead.setOnClickListener { askFlashCode() }
        tvDtcResult = findViewById(R.id.tvDtcResult)
        btnCloseDtc.setOnClickListener { setDtcVisible(false) }
        btnDtcRead.setOnClickListener { if (dtcReady()) startDtcRead() }
        btnDtcClear.setOnClickListener { if (dtcReady()) confirmClearDtc() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (graphRoot.visibility == View.VISIBLE) {
                    setGraphVisible(false)
                } else if (advancedRoot.visibility == View.VISIBLE) {
                    setAdvancedVisible(false)
                } else if (dtcRoot.visibility == View.VISIBLE) {
                    setDtcVisible(false)
                } else if (flashRoot.visibility == View.VISIBLE) {
                    flashPage.requestClose()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        hideSystemBars()

        etOffRpm = findViewById(R.id.etOffRpm)
        etOffTps = findViewById(R.id.etOffTps)
        etOffEct = findViewById(R.id.etOffEct)
        etOffInj = findViewById(R.id.etOffInj)
        etOffIgn = findViewById(R.id.etOffIgn)
        etOffAf = findViewById(R.id.etOffAf)
        etOffBatt = findViewById(R.id.etOffBatt)
        tvBatt = findViewById(R.id.tvBatt)
        pbBatt = findViewById(R.id.pbBatt)
        tvAfSub = findViewById(R.id.tvAfSub)
        btnApplyOffsets = findViewById(R.id.btnApplyOffsets)

        prefs = getSharedPreferences("wave_kline_prefs", Context.MODE_PRIVATE)
        kobTheme = KobTheme(prefs)
        // Must come after kobTheme: the page reads theme colors while being built.
        flashPage = FlashReadPage(
            act = this,
            root = flashRoot,
            theme = kobTheme,
            isConnected = { !isRealtimeRunning && port != null },
            writeBytes = { bytes -> writeBytes(bytes) },
            rxSnapshot = { rxBuffer.toByteArray() },
            clearRx = { rxBuffer.clear() },
            wakeBlocking = { port?.let { wakeEcuBlocking(it) } },
            onClose = { closeFlashPage() },
            ecuInfo = { ecuInfo },
            pulseBreak = {
                port?.let { p ->
                    try {
                        p.setBreak(true)
                        Thread.sleep(70)
                        p.setBreak(false)
                        Thread.sleep(200)
                    } catch (e: Exception) { /* device may not support setBreak */ }
                }
            },
            setQuiet = { quietIo = it },
        )
        rootFrame = findViewById(R.id.rootFrame)
        themeContainer = findViewById(R.id.themeContainer)
        iconContainer = findViewById(R.id.iconContainer)
        uiScaleContainer = findViewById(R.id.uiScaleContainer)
        uiScalePct = prefs.getInt("ui_scale_pct", 100)
        animContainer = findViewById(R.id.animContainer)
        orderContainer = findViewById(R.id.orderContainer)
        swipeContainer = findViewById(R.id.swipeContainer)
        swipeLevel = prefs.getInt("swipe_level", 2).coerceIn(0, 4)
        animEnabled = prefs.getBoolean("anim_enabled", true)
        animDurMs = prefs.getLong("anim_dur_ms", 280L)
        liveOrder = loadLiveOrder()
        rootFrame.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or2, ob ->
            if (r - l != or2 - ol || b - t != ob - ot) applyUiScale()
        }
        graphRoot = findViewById(R.id.graphRoot)
        graphStore = GraphStore(java.io.File(filesDir, "runs"))
        graphPage = GraphPage(
            this, graphRoot, kobTheme, graphStore,
            onClose = { setGraphVisible(false) },
            onToggleReading = { toggleRealtime() },
            isReading = { isRealtimeRunning }
        )
        findViewById<Button>(R.id.btnGraph).setOnClickListener { setGraphVisible(true) }
        applyLiveOrder()
        applyTheme()
        buildThemeSection()
        // v1.30: offsets are counted inside the extracted table 0x17 payload
        // (RPM b0, TPS b2/b3, ECT b5, IAT b7, battery b10). Older builds saved
        // offsets counted with the frame header (RPM 8, TPS 6, ECT 10, IAT 11,
        // battery 14...) and those saved values overrode the new defaults, so
        // TPS read the 0xFF byte (always 100%) and ECT read the battery byte.
        // Clear the old saved values once so the new defaults apply.
        if (prefs.getInt("offsetMapVersion", 0) < 2) {
            prefs.edit()
                .remove("offRpm").remove("offTps").remove("offEct")
                .remove("offInj").remove("offBatt")
                .putInt("offsetMapVersion", 2)
                .apply()
        }
        offRpm = prefs.getInt("offRpm", offRpm)
        offTps = prefs.getInt("offTps", offTps)
        offEct = prefs.getInt("offEct", offEct)
        offInj = prefs.getInt("offInj", offInj)
        offIgn = prefs.getInt("offIgn", offIgn)
        offAf = prefs.getInt("offO2", offAf)
        offBatt = prefs.getInt("offBatt", offBatt)

        etOffRpm.setText(offRpm.toString())
        etOffTps.setText(offTps.toString())
        etOffEct.setText(offEct.toString())
        etOffInj.setText(offInj.toString())
        etOffIgn.setText(offIgn.toString())
        etOffAf.setText(offAf.toString())
        etOffBatt.setText(offBatt.toString())

        btnApplyOffsets.setOnClickListener { applyOffsets() }

        btnConnect.setOnClickListener { connect() }
        btnRead.setOnClickListener { readEcu() }
        btnCopyLog.setOnClickListener { copyLogToClipboard() }
        btnClearLog.setOnClickListener { clearLog() }
        // Tap the log (or the "ขยาย" button) to open it full-screen and scroll
        // through it comfortably. A long-press still selects text as before.
        findViewById<Button>(R.id.btnExpandLog).setOnClickListener { openLogViewer() }
        tvLog.setOnClickListener { openLogViewer() }
        btnScanTables.setOnClickListener { scanTables() }
        btnRealtime.setOnClickListener { toggleRealtime() }
        btnDisconnect.setOnClickListener { disconnect() }
        btnSaveSample.setOnClickListener { saveSample() }
        btnAnalyze.setOnClickListener { analyzeSamples() }
        btnClearSamples.setOnClickListener {
            samples.clear()
            log("ล้างตัวอย่างทั้งหมดแล้ว")
        }

        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnDownloadUpdate = findViewById(R.id.btnDownloadUpdate)
        btnCheckUpdate.setOnClickListener { checkForUpdate() }
        btnDownloadUpdate.setOnClickListener { pendingUpdateUrl?.let { downloadAndInstall(it) } }
        btnDownloadUpdate.isEnabled = false
        confirmUpdateAppliedIfVersionBumped()

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }

        // Auto-detect: react to the cable being physically plugged/unplugged
        // while the app is running, instead of requiring the user to press
        // "เชื่อมต่อสาย" manually every time.
        val usbStateFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbAttachDetachReceiver, usbStateFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbAttachDetachReceiver, usbStateFilter)
        }

        btnRead.isEnabled = false
        btnDisconnect.isEnabled = false
        btnRealtime.isEnabled = false

        // Auto-connect on launch in two cases: (1) the app was opened
        // because Android's USB_DEVICE_ATTACHED activity filter matched the
        // FTDI adapter being plugged in just now (device_filter.xml), or
        // (2) the app was opened normally but the adapter was already
        // plugged in beforehand. Either way, the user shouldn't have to
        // press "เชื่อมต่อสาย" manually if the cable is already there.
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager).isNotEmpty()
        ) {
            try {
                connect()
            } catch (e: Exception) {
                log("เชื่อมต่ออัตโนมัติตอนเปิดแอปไม่สำเร็จ: ${e.message}")
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Handles the case where the app is already open (foreground or
        // background) and the cable gets plugged in — Android redelivers
        // the USB_DEVICE_ATTACHED intent here instead of creating a new
        // activity instance, since MainActivity is launchMode="singleTop".
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && port == null) {
            connect()
        }
    }

    // ── "RGB วิ่ง": cycles the accent color (buttons, titles, markers) and/or
    // the gauge bars through the rainbow. Runs only while the app is visible.
    private var uiResumed = false
    private val rgbStartMs = android.os.SystemClock.uptimeMillis()
    private val rgbTick = object : Runnable {
        override fun run() {
            rgbStep()
            mainHandler.postDelayed(this, 40)
        }
    }

    private fun updateRgbTicker() {
        mainHandler.removeCallbacks(rgbTick)
        if (kobTheme.rgbMode != 0 && uiResumed) mainHandler.post(rgbTick)
    }

    private fun rgbStep() {
        val mode = kobTheme.rgbMode
        if (mode == 0) return
        val period = when (kobTheme.rgbSpeed) { 0 -> 14000L; 2 -> 3000L; else -> 7000L }
        val hue = ((android.os.SystemClock.uptimeMillis() - rgbStartMs) % period).toFloat() / period * 360f
        val light = androidx.core.graphics.ColorUtils.calculateLuminance(kobTheme[Slot.BG]) > 0.5
        val v = if (light) 0.82f else 1f
        fun col(h: Float): Int = android.graphics.Color.HSVToColor(floatArrayOf(h % 360f, 0.85f, v))
        if ((mode and 1) != 0) {
            val c = col(hue)
            for (t in KobStyler.animTargets) t(c)
        }
        if ((mode and 2) != 0) {
            val bars = arrayOf(pbRpm, pbTps, pbEct, pbInj, pbIgn, pbBatt)
            for (i in bars.indices) {
                bars[i].progressTintList =
                    android.content.res.ColorStateList.valueOf(col(hue + i * 60f))
            }
        }
        if ((mode and 4) != 0) {
            val cards = KobStyler.borderCards
            for (i in cards.indices) cards[i].setRunning(true, (hue + i * 25f) % 360f)
        }
    }

    override fun onResume() {
        super.onResume()
        uiResumed = true
        updateRgbTicker()
        if (::graphPage.isInitialized) graphPage.onResume()
    }

    override fun onPause() {
        uiResumed = false
        mainHandler.removeCallbacks(rgbTick)
        if (::graphPage.isInitialized) graphPage.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        logViewer?.dismiss()
        logViewer = null
        mainHandler.removeCallbacks(rgbTick)
        KobStyler.animTargets.clear()
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (e: Exception) { /* already unregistered */ }
        try { unregisterReceiver(usbAttachDetachReceiver) } catch (e: Exception) { /* already unregistered */ }
        isRealtimeRunning = false
        mainHandler.removeCallbacks(realtimeRunnable)
        ioManager?.stop()
        try { port?.close() } catch (e: Exception) { /* ignore */ }
        retryExecutor.shutdownNow()
        realtimeExecutor.shutdownNow()
    }

    private fun connect() {
        val availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (availableDrivers.isEmpty()) {
            log("ไม่พบอุปกรณ์ FTDI ที่เสียบอยู่ ตรวจสอบสาย USB-OTG")
            tvAdapterStatus.text = "ไม่พบอุปกรณ์ — เช็คสาย USB-OTG"
            return
        }
        val driver = availableDrivers[0]
        val device = driver.device

        if (!usbManager.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_MUTABLE else 0
            // v1.32: with targetSdk 34 a mutable PendingIntent must wrap an
            // explicit Intent. The old implicit Intent threw SecurityException
            // on Android 14+, which crashed the app at launch whenever the
            // cable was already plugged in and USB permission had not been
            // granted yet. setPackage() makes the Intent explicit; the
            // PendingIntent stays mutable because the system fills in the
            // device and permission result.
            // ask only once within a few seconds (launch auto-connect and the
            // USB_DEVICE_ATTACHED intent arrive together); a stale flag from
            // a dismissed dialog then never blocks a later attempt.
            val now = android.os.SystemClock.uptimeMillis()
            if (usbPermissionRequested && now - usbPermissionAskedAt < 4000L) return
            usbPermissionRequested = true
            usbPermissionAskedAt = now
            try {
                val permissionIntent = PendingIntent.getBroadcast(
                    this, 0,
                    Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags
                )
                usbManager.requestPermission(device, permissionIntent)
            } catch (e: Exception) {
                usbPermissionRequested = false
                log("ขอสิทธิ์ USB ไม่สำเร็จ: ${e.message}")
                tvAdapterStatus.text = "ขอสิทธิ์ USB ไม่สำเร็จ — ถอดแล้วเสียบสายใหม่"
            }
        } else {
            openDevice(device)
        }
    }

    // True while the system USB-permission dialog is open, so the launch
    // auto-connect and the USB_DEVICE_ATTACHED intent do not both ask.
    @Volatile private var usbPermissionRequested = false
    @Volatile private var usbPermissionAskedAt = 0L

    private fun openDevice(device: UsbDevice) {
        usbPermissionRequested = false
        if (port != null) return
        val driver = UsbSerialProber.getDefaultProber().probeDevice(device)
        if (driver == null) {
            log("ไม่รู้จักไดรเวอร์สำหรับอุปกรณ์นี้")
            return
        }
        val connection = usbManager.openDevice(device)
        if (connection == null) {
            log("เปิดการเชื่อมต่อ USB ไม่สำเร็จ")
            tvAdapterStatus.text = "เปิดอุปกรณ์ไม่สำเร็จ"
            return
        }
        val p = driver.ports[0]
        try {
            p.open(connection)
            p.setParameters(10400, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port = p
            ioErrorCount.set(0)
            connLostHandled = false
            tvAdapterStatus.text = "พบอะแดปเตอร์ FTDI — เชื่อมต่อสำเร็จ"
            log("เปิดพอร์ต serial ที่ baud 10400 สำเร็จ")

            ioManager = SerialInputOutputManager(p, this)
            executor.submit(ioManager)

            btnConnect.isEnabled = false
            btnRead.isEnabled = true
            btnDisconnect.isEnabled = true
            btnRealtime.isEnabled = true

            // Auto-detect ECU: as soon as the cable/adapter connects
            // successfully, automatically try reading the ECU (reusing the
            // same multi-attempt retry logic as the "เริ่มอ่านซ้ำ" button)
            // instead of requiring a separate manual "ลองอ่าน ECU" press.
            log("เชื่อมต่อสายสำเร็จ — กำลังลองอ่าน ECU อัตโนมัติ")
            idRead = false
            retryReadEcu()
        } catch (e: Exception) {
            log("เปิดพอร์ตไม่สำเร็จ: ${e.message}")
            tvAdapterStatus.text = "เปิดพอร์ตไม่สำเร็จ"
        }
    }

    private fun disconnect() {
        stopRealtime()
        ioManager?.stop()
        ioManager = null
        try { port?.close() } catch (e: Exception) { /* ignore */ }
        port = null
        kLineAwake = false
        tvAdapterStatus.text = "ยังไม่ได้เชื่อมต่อสาย"
        tvEcuStatus.text = "ยังไม่ได้ลองคุยกับ ECU"
        idRead = false
        ecuInfo = null
        tvEcuModel.text = "ยังไม่ได้อ่านรหัสกล่อง"
        btnConnect.isEnabled = true
        btnRead.isEnabled = false
        btnDisconnect.isEnabled = false
        btnRealtime.isEnabled = false
        log("ตัดการเชื่อมต่อแล้ว")
    }

    // Toggles the repeating real-time read loop on/off. While running,
    // disables the other read actions (single read / retry / scan) since
    // they'd otherwise race with realtimeRunnable over rxBuffer and the
    // serial port.
    private fun toggleRealtime() {
        if (isRealtimeRunning) {
            stopRealtime()
        } else {
            if (port == null) {
                log("ยังไม่ได้เชื่อมต่อสาย — เชื่อมต่อก่อนเริ่มโหมด real-time")
                return
            }
            if (ioBusy) {
                log("กำลังอ่านซ้ำ/สแกนอยู่ — รอให้เสร็จก่อนค่อยเริ่ม real-time")
                return
            }
            startRealtime(keepSession = false)
        }
    }

    // keepSession=true: the K-Line session was woken a moment ago (by the
    // auto-read after connecting), so the first cycle skips wake+init and
    // asks for table 0x17 straight away.
    private fun startRealtime(keepSession: Boolean) {
        if (isRealtimeRunning || port == null) return
        run {
            isRealtimeRunning = true
            realtimeGen++
            kLineAwake = keepSession
            // Real-time mode can run far longer than the phone's normal
            // screen-timeout, and the readings view is exactly what the
            // user is watching during that time — so keep the screen on
            // for the duration instead of letting it sleep mid-session.
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnRealtime.text = "หยุดอ่านค่า"
            btnRead.isEnabled = false
            btnScanTables.isEnabled = false
            log("══ เริ่มโหมด real-time ══")
            mainHandler.post(realtimeRunnable)
        }
    }

    private fun stopRealtime() {
        if (!isRealtimeRunning) return
        isRealtimeRunning = false
        realtimeGen++
        kLineAwake = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainHandler.removeCallbacks(realtimeRunnable)
        btnRealtime.text = "เริ่มอ่านค่า"
        btnRead.isEnabled = port != null
        btnScanTables.isEnabled = port != null
        log("══ หยุดโหมด real-time ══")
    }

    // Polls rxBuffer every 100ms for a complete table 0x17 response instead
    // of always waiting the full 1400ms — most reads finish well under
    // that, so real-time mode can move on to the next cycle much sooner.
    // 1400ms remains the ceiling (same as before) so a genuinely slow/no
    // reply still gets the same grace period it always did.
    private fun pollForResponse(elapsedMs: Long, onComplete: (() -> Unit)? = null) {
        if (hasCompleteTable17Response()) {
            mainHandler.post { tvEcuStatus.text = "ECU ตอบสนอง (${rxBuffer.size} bytes รวม)" }
            parseAndDisplay(rxBuffer.toByteArray())
            onComplete?.invoke()
            return
        }
        if (elapsedMs >= 1400L) {
            if (rxBuffer.isEmpty()) {
                mainHandler.post { tvEcuStatus.text = "ไม่มีการตอบกลับจาก ECU เลย — เช็คขั้ว K-Line และสถานะกุญแจ" }
                // No reply at all usually means the K-Line session dropped
                // (e.g. gap between cycles was too long, or a real
                // disconnect) — force the next cycle to re-wake instead of
                // sending a bare request into a dead line.
                kLineAwake = false
            } else {
                mainHandler.post { tvEcuStatus.text = "ECU ตอบสนอง (${rxBuffer.size} bytes รวม)" }
                parseAndDisplay(rxBuffer.toByteArray())
            }
            onComplete?.invoke()
            return
        }
        mainHandler.postDelayed({ pollForResponse(elapsedMs + 10L, onComplete) }, 10L)
    }

    // forceWake=true (default, and what every existing caller other than
    // real-time mode should keep using) always does the full wake pulse +
    // init handshake before requesting data — safest, but each cycle pays
    // ~300-350ms for the break signal + handshake round-trips.
    //
    // forceWake=false skips straight to the table 0x17 request, reusing
    // the session from a previous cycle. The K-Line/KWP-style session on
    // this ECU stays alive as long as requests keep coming without too
    // long a gap, so real-time mode only needs to actually wake+init once
    // and can then just poll — this is what lets the interval below drop
    // into the 100-150ms range instead of being floored by the handshake.
    private fun readEcu(forceWake: Boolean = true, onComplete: (() -> Unit)? = null) {
        val p = port ?: return
        rxBuffer.clear()
        try {
            if (forceWake || !kLineAwake) {
                wakeAndInitBlocking(p)
            } else {
                mainHandler.post { tvEcuStatus.text = "กำลังอ่าน..." }
            }

            // Request data table 0x17 — confirmed via full 0x00-0x20 scan to
            // be the real live-sensor block on this ECU (table 0x11,
            // documented for other Honda K-Line ECUs, returns only a short
            // ACK on this particular unit).
            writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, 0x17)))

            pollForResponse(0L) { requestO2Table(onComplete) }
        } catch (e: Exception) {
            noteIoError(e, "เกิดข้อผิดพลาดระหว่างอ่าน ECU")
            kLineAwake = false
            onComplete?.invoke()
        }
    }

    // Repeats the full wake/init/request handshake up to `count` times on a
    // background thread (so the UI doesn't freeze across multiple ~1.5s
    // attempts), stopping early if a response comes back long enough to be
    // real sensor data rather than just the 5-byte ACK echo. Every attempt
    // logs its own byte count so a partial success is still visible even if
    // none of them reach the "success" threshold.
    private fun copyLogToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = tvLog.text.toString()
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Wave K-Line log", text))
        log("คัดลอก log ทั้งหมดแล้ว (${text.length} ตัวอักษร) — วางได้เลย")
    }

    // Tries every table ID from 0x00 to 0x20 against the ECU, one at a time,
    // and logs how many bytes came back for each. A table the ECU doesn't
    // support typically returns just the short ACK echo (a handful of
    // bytes); a table with real sensor data comes back noticeably longer.
    // Runs on retryExecutor since `executor` is permanently busy with the
    // continuous USB read loop.
    private fun scanTables() {
        val p = port ?: return
        ioBusy = true
        btnScanTables.isEnabled = false
        btnRead.isEnabled = false
        btnRealtime.isEnabled = false
        tvEcuStatus.text = "กำลังสแกนหา table (0x00–0x20)..."
        log("══ เริ่มสแกน table 0x00–0x20 ══")

        retryExecutor.submit {
            val results = mutableListOf<Pair<Int, Int>>()
            for (tableId in 0x00..0x20) {
                if (connLostHandled) break
                rxBuffer.clear()
                try {
                    try {
                        p.setBreak(true)
                        Thread.sleep(70)
                        p.setBreak(false)
                        Thread.sleep(120)
                    } catch (e: Exception) { /* device may not support setBreak */ }

                    writeBytes(byteArrayOf(0xFE.toByte(), 0x04, 0x72, 0x8C.toByte()))
                    Thread.sleep(150)
                    writeBytes(byteArrayOf(0x72, 0x05, 0x00, 0xF0.toByte(), 0x99.toByte()))
                    Thread.sleep(150)
                    writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, tableId.toByte())))
                    Thread.sleep(800)

                    val size = rxBuffer.size
                    results.add(tableId to size)
                    mainHandler.post { log("table 0x%02X → %d bytes".format(tableId, size)) }
                } catch (e: Exception) {
                    noteIoError(e, "table 0x%02X error".format(tableId))
                }
            }

            ioBusy = false
            mainHandler.post {
                btnScanTables.isEnabled = port != null
                btnRead.isEnabled = port != null
                btnRealtime.isEnabled = port != null
                val sorted = results.sortedByDescending { it.second }
                val best = sorted.firstOrNull()
                if (best != null && best.second > 0) {
                    tvEcuStatus.text = "สแกนเสร็จ — table ที่ยาวสุด: 0x%02X (%d bytes)".format(best.first, best.second)
                    log("══ สรุปผล 5 อันดับที่ยาวที่สุด ══")
                    sorted.take(5).forEach { log("table 0x%02X: %d bytes".format(it.first, it.second)) }
                } else {
                    tvEcuStatus.text = "สแกนเสร็จ แต่ไม่พบ table ที่ตอบกลับเลย"
                }
            }
        }
    }

    private fun retryReadEcu() {
        val p = port ?: return
        val count = 5
        ioBusy = true
        btnRead.isEnabled = false
        btnRealtime.isEnabled = false
        tvEcuStatus.text = "กำลังลองอ่านซ้ำ (สูงสุด $count ครั้ง)..."

        retryExecutor.submit {
            var success = false
            var autoStartRealtime = false
            for (attempt in 1..count) {
                if (success || connLostHandled) break
                mainHandler.post { log("── รอบที่ $attempt/$count ──") }
                rxBuffer.clear()
                try {
                    try {
                        p.setBreak(true)
                        Thread.sleep(70)
                        p.setBreak(false)
                        Thread.sleep(120)
                    } catch (e: Exception) {
                        mainHandler.post { log("setBreak ไม่รองรับ: ${e.message}") }
                    }

                    var base = rxBuffer.size
                    writeBytes(byteArrayOf(0xFE.toByte(), 0x04, 0x72, 0x8C.toByte()))
                    rxBuffer.awaitSize(base + 8, 150L)
                    Thread.sleep(5)
                    base = rxBuffer.size
                    writeBytes(byteArrayOf(0x72, 0x05, 0x00, 0xF0.toByte(), 0x99.toByte()))
                    rxBuffer.awaitSize(base + 9, 150L)
                    Thread.sleep(5)
                    writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, 0x17)))
                    rxBuffer.awaitTable(0x17, 24, 500L)

                    val size = rxBuffer.size
                    mainHandler.post { log("รอบที่ $attempt ได้ข้อมูล $size bytes รวม") }

                    // Heuristic: the wake+init ACKs alone add up to well under
                    // 20 bytes, so anything at or above that likely includes
                    // the real table-11 payload rather than just the ACK echo.
                    // Baseline (ACK-only, no real data) is consistently 28
                    // bytes total across every table ID we scanned; table
                    // 0x17's real payload brings that up to ~47 bytes.
                    // v1.31: no real 0x17 data -> try 0x11, then 0x10. Only
                    // a payload of 4+ bytes counts (a short ACK does not).
                    // These tables have no verified payload map, so they
                    // are logged as hex and not turned into sensor values.
                    if (size < 35) {
                        for (t in EcuProfile.LIVE_TABLES.drop(1)) {
                            rxBuffer.clear()
                            writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, t.toByte())))
                            rxBuffer.awaitTable(t, 0, 600L)
                            val pl = extractTablePayload(rxBuffer.toByteArray(), t)
                            if (pl != null && pl.size >= 4) {
                                success = true
                                mainHandler.post {
                                    tvEcuStatus.text = "ECU ตอบตาราง 0x%02X (%d bytes) — ยังไม่มีสูตรแปลค่า ดู hex ใน log".format(t, pl.size)
                                    log("table 0x%02X: ".format(t) + pl.joinToString(" ") { "%02X".format(it) })
                                }
                                readIdTablesBlocking()
                                break
                            }
                        }
                    }
                    if (size >= 35) {
                        success = true
                        val snapshot = rxBuffer.toByteArray()
                        mainHandler.post {
                            tvEcuStatus.text = "ECU ตอบสนองแบบเต็ม (รอบที่ $attempt, $size bytes)"
                            parseAndDisplay(snapshot)
                        }
                        // v1.34: no extra 0x20 / ID reads here any more. Real-time
                        // mode starts right below in this same K-Line session;
                        // it asks for table 0x20 in its first cycle and reads the
                        // ECU ID once, after the first values are on screen.
                        autoStartRealtime = true
                    }
                } catch (e: Exception) {
                    noteIoError(e, "รอบที่ $attempt error")
                }
            }

            ioBusy = false
            mainHandler.post {
                btnRead.isEnabled = port != null
                btnRealtime.isEnabled = port != null
                if (autoStartRealtime && !isRealtimeRunning && port != null) {
                    startRealtime(keepSession = true)
                }
                if (!success && port != null) {
                    tvEcuStatus.text = "ลองครบ $count รอบแล้ว ยังไม่ได้ข้อมูลเต็ม — ดู log แต่ละรอบด้านล่าง"
                    if (rxBuffer.isNotEmpty()) parseAndDisplay(rxBuffer.toByteArray())
                }
            }
        }
    }

    // O2 (AF) raw byte -> voltage -> estimated AFR, per formula supplied
    // 2026-09-13. Narrowband O2 sensor: not linear, so voltage->AFR uses a
    // piecewise-linear lookup table rather than a single formula. Voltage
    // is clamped to 0.05-1.00V (the table's own range) before lookup.
    private val o2Table = listOf(
        0.05 to 17.5,
        0.10 to 16.5,
        0.20 to 15.7,
        0.30 to 15.2,
        0.40 to 14.9,
        0.45 to 14.7,
        0.50 to 14.6,
        0.60 to 14.4,
        0.70 to 14.2,
        0.80 to 13.8,
        0.90 to 13.3,
        1.00 to 12.8
    )

    private fun round(value: Double, digits: Int): Double {
        val factor = Math.pow(10.0, digits.toDouble())
        return Math.round(value * factor) / factor
    }

    private fun rawToO2Voltage(raw: Int): Double {
        val v = (raw and 0xFF) * 5.0 / 255.0
        return round(v, 3)
    }

    private fun voltageToAfr(voltageIn: Double): Double {
        val vMax = o2Table.last().first
        if (voltageIn > vMax) {
            // Voltage above the table's top edge (>1.00V): extrapolate
            // using the slope of the last segment (0.90V->13.3, 1.00V->
            // 12.8) rather than freezing at 12.8, but never report below
            // AFR 10 — that's the floor requested, not a value confirmed
            // by the actual sensor data, so it's a soft limit rather than
            // a real calibrated point. Works out to AFR 10 at ~1.56V.
            val (v0, a0) = o2Table[o2Table.size - 2]
            val (v1, a1) = o2Table[o2Table.size - 1]
            val slope = (a1 - a0) / (v1 - v0)
            val afrRaw = a1 + (voltageIn - v1) * slope
            return round(afrRaw.coerceAtLeast(10.0), 2)
        }
        val v = voltageIn.coerceIn(o2Table.first().first, vMax)
        for (i in 0 until o2Table.size - 1) {
            val (v0, a0) = o2Table[i]
            val (v1, a1) = o2Table[i + 1]
            if (v in v0..v1) {
                val afrRaw = a0 + (v - v0) * (a1 - a0) / (v1 - v0)
                return round(afrRaw, 2)
            }
        }
        return o2Table.last().second
    }

    // Main screen = full-screen dashboard; advanced/debug tools (log, offsets,
    // scan, samples, update) live in a separate panel opened by a button.
    private fun setAdvancedVisible(show: Boolean) {
        switchTo(if (show) advancedRoot else dashboardRoot)
        hideGraphPage()
    }

    private fun hideGraphPage() {
        if (::graphPage.isInitialized) graphPage.onHidden()
    }

    // ---- Page transition animation -------------------------------------
    // Pages are laid out on a map around the dashboard (centre):
    //   DTC (above) / dashboard / advanced (below), graph to the right.
    // A page slides in from the side it sits on (relative to the page being
    // left), and the old page slides out the opposite way. Only
    // translationX/Y and alpha are animated, so the UI-scale (scaleX/scaleY)
    // in applyUiScale() is untouched.
    private fun pagePos(v: View): Pair<Int, Int> = when {
        v === graphRoot -> Pair(1, 0)
        v === advancedRoot -> Pair(0, 1)
        v === dtcRoot -> Pair(0, -1)
        v === flashRoot -> Pair(0, -1)
        else -> Pair(0, 0)
    }

    private fun switchTo(target: View) {
        val order = listOf(graphRoot, dashboardRoot, advancedRoot, dtcRoot, flashRoot)
        for (v in order) {
            v.animate().cancel()
            v.translationX = 0f
            v.translationY = 0f
            v.alpha = 1f
            v.setLayerType(View.LAYER_TYPE_NONE, null)
        }
        val from = order.firstOrNull { it !== target && it.visibility == View.VISIBLE }
        for (v in order) if (v !== target && v !== from) v.visibility = View.GONE
        target.visibility = View.VISIBLE
        val w = rootFrame.width.toFloat()
        val h = rootFrame.height.toFloat()
        if (from == null || w <= 0f || h <= 0f) return
        if (!animEnabled) {
            from.visibility = View.GONE
            return
        }
        val dx = (pagePos(target).first - pagePos(from).first).toFloat()
        val dy = (pagePos(target).second - pagePos(from).second).toFloat()
        val dur = animDurMs
        val interp = android.view.animation.DecelerateInterpolator(1.6f)
        target.translationX = dx * w
        target.translationY = dy * h
        target.alpha = 0.6f
        target.animate().translationX(0f).translationY(0f).alpha(1f)
            .setDuration(dur).setInterpolator(interp).withLayer()
            .setListener(null).start()
        from.animate().translationX(-dx * w * 0.35f).translationY(-dy * h * 0.35f).alpha(0f)
            .setDuration(dur).setInterpolator(interp).withLayer()
            .withEndAction {
                if (from !== target) {
                    from.visibility = View.GONE
                    from.translationX = 0f
                    from.translationY = 0f
                    from.alpha = 1f
                }
            }.start()
    }

    // Graph page (sits to the right): swipe left on the dashboard (or the 📈 button) opens it.
    private fun setGraphVisible(show: Boolean) {
        switchTo(if (show) graphRoot else dashboardRoot)
        if (show) graphPage.onShown() else graphPage.onHidden()
    }

    // [min distance dp, min velocity px/s] per sensitivity level (0 = most sensitive).
    private val swipeMinDist = intArrayOf(55, 80, 110, 150, 200)
    private val swipeMinVel = intArrayOf(250, 350, 500, 700, 900)

    private val swipeDetector: android.view.GestureDetector by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: android.view.MotionEvent?, e2: android.view.MotionEvent,
                velocityX: Float, velocityY: Float
            ): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                val density = resources.displayMetrics.density
                val minD = swipeMinDist[swipeLevel] * density
                val minV = swipeMinVel[swipeLevel].toFloat()
                val horizontal = Math.abs(dx) >= minD && Math.abs(dx) >= Math.abs(dy) * 1.6f &&
                    Math.abs(velocityX) >= minV
                // The screen is landscape (short side vertical), so a vertical swipe needs less distance.
                val vertical = Math.abs(dy) >= minD * 0.75f && Math.abs(dy) >= Math.abs(dx) * 1.6f &&
                    Math.abs(velocityY) >= minV
                if (horizontal) {
                    if (dx < 0 && dashboardRoot.visibility == View.VISIBLE) {
                        setGraphVisible(true)
                    } else if (dx > 0 && graphRoot.visibility == View.VISIBLE) {
                        setGraphVisible(false)
                    }
                } else if (vertical) {
                    // Swipe down on Live Data opens the DTC page (it sits above).
                    // Ignore swipes that start at the very top edge: those pull down the system bar.
                    if (dy > 0 && dashboardRoot.visibility == View.VISIBLE && e1.y > 28f * density) {
                        openDtcPage()
                    }
                }
                return false
            }
        })
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        swipeDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    // DTC (read / clear ECU error codes) is its own full page.
    private fun setDtcVisible(show: Boolean) {
        switchTo(if (show) dtcRoot else dashboardRoot)
        hideGraphPage()
    }

    // UI scale: each page is laid out as if the screen were (100/scale)% as
    // large, then scaled to fill the real screen. Works on every page without
    // restarting the activity (so the USB connection stays up).
    private fun applyUiScale() {
        val w = rootFrame.width
        val h = rootFrame.height
        if (w == 0 || h == 0) return
        val sc = uiScalePct / 100f
        for (v in listOf(dashboardRoot, advancedRoot, dtcRoot, graphRoot, flashRoot)) {
            val lp = v.layoutParams
            val nw = (w / sc).toInt()
            val nh = (h / sc).toInt()
            if (lp.width != nw || lp.height != nh) {
                lp.width = nw
                lp.height = nh
                v.layoutParams = lp
            }
            v.pivotX = 0f
            v.pivotY = 0f
            v.scaleX = sc
            v.scaleY = sc
        }
    }

    private fun setUiScale(pct: Int) {
        uiScalePct = pct
        prefs.edit().putInt("ui_scale_pct", pct).apply()
        applyUiScale()
        buildUiScaleSection()
        updateRgbTicker()
    }

    private fun buildUiScaleSection() {
        uiScaleContainer.removeAllViews()
        val d = resources.displayMetrics.density
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        for (pct in intArrayOf(50, 60, 75, 90, 100, 110, 125)) {
            val selected = pct == uiScalePct
            val fill = if (selected) kobTheme[Slot.ACCENT] else kobTheme.fieldBg
            val label = if (selected) KobStyler.onColor(fill) else kobTheme[Slot.TEXT]
            val chip = TextView(this).apply {
                text = "$pct%"
                gravity = android.view.Gravity.CENTER
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(label)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(fill)
                    cornerRadius = 12f * d
                }
                setOnClickListener { setUiScale(pct) }
            }
            row.addView(
                chip,
                android.widget.LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f).apply {
                    if (pct != 50) marginStart = (6 * d).toInt()
                }
            )
        }
        uiScaleContainer.addView(row)
    }

    // ---- Animation settings (advanced panel) ---------------------------
    private fun setAnimEnabled(on: Boolean) {
        animEnabled = on
        prefs.edit().putBoolean("anim_enabled", on).apply()
        buildAnimSection()
    }

    private fun setAnimDuration(ms: Long) {
        animDurMs = ms
        prefs.edit().putLong("anim_dur_ms", ms).apply()
        buildAnimSection()
    }

    private fun settingChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit): TextView {
        val d = resources.displayMetrics.density
        val fill = if (selected) kobTheme[Slot.ACCENT] else kobTheme.fieldBg
        val txt = if (selected) KobStyler.onColor(fill) else kobTheme[Slot.TEXT]
        return TextView(this).apply {
            text = label
            gravity = android.view.Gravity.CENTER
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(txt)
            alpha = if (enabled) 1f else 0.35f
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                cornerRadius = 12f * d
            }
            if (enabled) setOnClickListener { onClick() }
        }
    }

    private fun buildAnimSection() {
        animContainer.removeAllViews()
        val d = resources.displayMetrics.density
        val LP = android.widget.LinearLayout.LayoutParams.MATCH_PARENT
        val onOff = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        onOff.addView(settingChip("เปิด", animEnabled) { setAnimEnabled(true) },
            android.widget.LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f))
        onOff.addView(settingChip("ปิด", !animEnabled) { setAnimEnabled(false) },
            android.widget.LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f).apply { marginStart = (6 * d).toInt() })
        animContainer.addView(onOff)

        val speeds = arrayOf("ช้ามาก" to 600L, "ช้า" to 420L, "ปกติ" to 280L, "เร็ว" to 180L, "เร็วมาก" to 100L)
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        for ((k, sp) in speeds.withIndex()) {
            row.addView(
                settingChip(sp.first, animDurMs == sp.second, animEnabled) { setAnimDuration(sp.second) },
                android.widget.LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f).apply {
                    if (k > 0) marginStart = (6 * d).toInt()
                }
            )
        }
        animContainer.addView(row, android.widget.LinearLayout.LayoutParams(LP, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (8 * d).toInt()
        })
    }

    // ---- Swipe sensitivity (advanced panel) ------------------------------
    private fun setSwipeLevel(level: Int) {
        swipeLevel = level
        prefs.edit().putInt("swipe_level", level).apply()
        buildSwipeSection()
    }

    private fun buildSwipeSection() {
        swipeContainer.removeAllViews()
        val d = resources.displayMetrics.density
        val labels = arrayOf("ไวมาก", "ไว", "ปกติ", "น้อย", "น้อยมาก")
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        for ((k, label) in labels.withIndex()) {
            row.addView(
                settingChip(label, k == swipeLevel) { setSwipeLevel(k) },
                android.widget.LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f).apply {
                    if (k > 0) marginStart = (6 * d).toInt()
                }
            )
        }
        swipeContainer.addView(row)
    }

    // ---- Live Data / graph order ----------------------------------------
    private val defaultLiveOrder = listOf(0, 1, 2, 3, 6, 5, 4)
    private val seriesLabels = arrayOf(
        "RPM · รอบเครื่อง", "TPS · คันเร่ง", "ECT · อุณหภูมิเครื่อง", "INJ · เวลาฉีด",
        "BATT · แบตเตอรี่", "AFR · อากาศ/น้ำมัน", "IGN · องศาจุดระเบิด"
    )

    private fun loadLiveOrder(): MutableList<Int> {
        val saved = prefs.getString("live_order", null)
            ?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
        return if (saved != null && saved.size == 7 && saved.toSet() == (0..6).toSet())
            saved.toMutableList() else defaultLiveOrder.toMutableList()
    }

    private fun moveLiveRow(pos: Int, delta: Int) {
        val to = pos + delta
        if (pos !in liveOrder.indices || to !in liveOrder.indices) return
        val v = liveOrder.removeAt(pos)
        liveOrder.add(to, v)
        prefs.edit().putString("live_order", liveOrder.joinToString(",")).apply()
        applyLiveOrder()
        buildOrderSection()
    }

    private fun resetLiveOrder() {
        liveOrder = defaultLiveOrder.toMutableList()
        prefs.edit().remove("live_order").apply()
        applyLiveOrder()
        buildOrderSection()
    }

    // Re-stacks the Live Data rows (and the dividers between them) and the
    // graph page's value chips in liveOrder.
    private fun applyLiveOrder() {
        val bars = arrayOf(pbRpm, pbTps, pbEct, pbInj, pbBatt, pbAf, pbIgn)
        val rows = bars.map { it.parent as View }
        val box = rows[0].parent as android.widget.LinearLayout
        val dividers = ArrayList<View>()
        for (i in 0 until box.childCount) {
            val c = box.getChildAt(i)
            if (c.tag == "divider") dividers.add(c)
        }
        if (box.childCount > 1) box.removeViews(1, box.childCount - 1)
        for ((k, idx) in liveOrder.withIndex()) {
            if (k > 0) dividers.getOrNull(k - 1)?.let { box.addView(it) }
            box.addView(rows[idx])
        }
        if (::graphPage.isInitialized) graphPage.applyOrder(liveOrder)
    }

    private fun buildOrderSection() {
        orderContainer.removeAllViews()
        val d = resources.displayMetrics.density
        for ((pos, idx) in liveOrder.withIndex()) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = "${pos + 1}.  ${seriesLabels[idx]}"
                textSize = 14f
                setTextColor(kobTheme[Slot.TEXT])
            }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(settingChip("▲", false, pos > 0) { moveLiveRow(pos, -1) },
                android.widget.LinearLayout.LayoutParams((52 * d).toInt(), (40 * d).toInt()))
            row.addView(settingChip("▼", false, pos < liveOrder.size - 1) { moveLiveRow(pos, 1) },
                android.widget.LinearLayout.LayoutParams((52 * d).toInt(), (40 * d).toInt()).apply { marginStart = (6 * d).toInt() })
            orderContainer.addView(row, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (pos > 0) topMargin = (6 * d).toInt() })
        }
        orderContainer.addView(settingChip("คืนลำดับเริ่มต้น", false) { resetLiveOrder() },
            android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (40 * d).toInt()).apply { topMargin = (10 * d).toInt() })
    }

    private fun hideSystemBars() {
        val c = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        c.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun afrToColor(afr: Double): Int {
        return when {
            afr >= 15.2 -> kobTheme[Slot.AFR_LEAN]  // ลีน
            afr <= 14.2 -> kobTheme[Slot.AFR_RICH]  // ริช
            else -> kobTheme[Slot.AFR_OK]           // ใกล้ stoich
        }
    }

    // Re-colors both screens from the current theme. Views are matched by their
    // android:tag (see KobStyler); gauge bars and the AFR number are set here.
    private fun applyTheme() {
        KobStyler.apply(rootFrame, kobTheme)
        KobStyler.styleBar(pbRpm, kobTheme[Slot.RPM], kobTheme)
        KobStyler.styleBar(pbTps, kobTheme[Slot.TPS], kobTheme)
        KobStyler.styleBar(pbEct, kobTheme[Slot.ECT], kobTheme)
        KobStyler.styleBar(pbInj, kobTheme[Slot.IAT], kobTheme)
        KobStyler.styleBar(pbIgn, 0xFFD9822B.toInt(), kobTheme)
        KobStyler.styleBar(pbBatt, kobTheme[Slot.BATT], kobTheme)
        val afr = lastAfr
        val afrColor = if (afr != null) afrToColor(afr) else kobTheme[Slot.AFR_OK]
        KobStyler.styleBar(pbAf, afrColor, kobTheme)
        if (afr != null) tvAf.setTextColor(afrColor)
        buildUiScaleSection()
        buildAnimSection()
        buildSwipeSection()
        buildOrderSection()
        AppIconPicker.build(this, iconContainer, kobTheme)
        if (::graphPage.isInitialized) graphPage.refreshColors()
        if (::flashPage.isInitialized) flashPage.refreshColors()
        updateRgbTicker()
    }

    // Color settings live inside the advanced panel, grouped by type.
    private fun buildThemeSection() {
        KobThemeEditor.build(this, themeContainer, kobTheme) { applyTheme() }
    }

    private fun appendChecksum(frame: ByteArray): ByteArray {
        val sum = frame.sumOf { it.toInt() and 0xFF }
        val cs = ((0x100 - (sum % 0x100)) % 0x100).toByte()
        return frame + cs
    }

    private fun writeBytes(bytes: ByteArray) {
        port?.write(bytes, 500)
        // Skip verbose per-byte hex logging while real-time mode is running —
        // at 80-150ms intervals this was the root cause of the UI freeze
        // (see log()'s comment). Kept in full for single-shot/retry/scan reads.
        if (!isRealtimeRunning && !quietIo) {
            log("TX: " + bytes.joinToString(" ") { String.format("%02X", it) })
        }
    }

    // Called on a background thread by SerialInputOutputManager
    override fun onNewData(data: ByteArray?) {
        data ?: return
        rxBuffer.append(data)
        if (!isRealtimeRunning && !quietIo) {
            mainHandler.post {
                log("RX: " + data.joinToString(" ") { String.format("%02X", it) })
            }
        }
    }

    override fun onRunError(e: Exception?) {
        mainHandler.post {
            log("Serial error: ${e?.message}")
            // After a normal disconnect port is already null, so only a
            // read-loop failure while still connected counts as a lost cable.
            if (port != null && !connLostHandled) {
                connLostHandled = true
                handleConnectionLost()
            }
        }
    }

    // Called from any thread when a serial write fails. Logs only the first
    // two errors; the third consecutive one is treated as a lost cable.
    private fun noteIoError(e: Exception, what: String) {
        val n = ioErrorCount.incrementAndGet()
        if (n <= 2) mainHandler.post { log("$what: ${e.message}") }
        if (n >= 3 && !connLostHandled) {
            connLostHandled = true
            mainHandler.post { handleConnectionLost() }
        }
    }

    private fun handleConnectionLost() {
        if (port == null) return
        log("สาย USB หลุดหรือเขียนข้อมูลไม่ได้ติดกันหลายครั้ง — ตัดการเชื่อมต่อให้แล้ว เสียบสายใหม่หรือกด \"เชื่อมต่อสาย\" อีกครั้ง")
        disconnect()
        tvAdapterStatus.text = "สายหลุด — เสียบใหม่หรือกดเชื่อมต่อสาย"
    }

    // Checks whether a full table 0x17 response has already arrived in
    // rxBuffer, so readEcu() can stop waiting as soon as data is ready
    // instead of always sitting out the full timeout. The confirmed
    // table 0x17 frame is marker(02 LEN 71 17) + 19 payload bytes +
    // 1 checksum byte = 24 bytes from the marker onward.
    private fun hasCompleteTable17Response(): Boolean = hasCompleteTableResponse(0x17, 24)

    // marker(4) + payload + checksum(1) counted from the marker onward:
    // table 0x17 = 24 bytes, table 0x20 = 8 bytes.
    private fun hasCompleteTableResponse(tableId: Int, totalLen: Int): Boolean =
        rxBuffer.hasTable(tableId, totalLen)

    // After table 0x17 is read, ask for table 0x20 in the same K-Line
    // session (72 05 71 20 F8). Runs the write on a background executor
    // (this is called back on the main thread) and then polls for the reply.
    private fun requestO2Table(onComplete: (() -> Unit)?) {
        if (!got17 || port == null) {
            onComplete?.invoke()
            return
        }
        val ex = if (isRealtimeRunning) realtimeExecutor else retryExecutor
        ex.execute {
            try {
                rxBuffer.clear()
                writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, 0x20)))
                mainHandler.post { pollForTable20(0L, onComplete) }
            } catch (e: Exception) {
                noteIoError(e, "ขอตาราง 0x20 ไม่สำเร็จ")
                mainHandler.post { onComplete?.invoke() }
            }
        }
    }

    private fun pollForTable20(elapsedMs: Long, onComplete: (() -> Unit)?) {
        if (hasCompleteTableResponse(0x20, 8)) {
            parseTable20(rxBuffer.toByteArray())
            onComplete?.invoke()
            return
        }
        if (elapsedMs >= 500L) {
            tvAfSub.text = "AFR · ECU ไม่ตอบตาราง 0x20"
            onComplete?.invoke()
            return
        }
        mainHandler.postDelayed({ pollForTable20(elapsedMs + 10L, onComplete) }, 10L)
    }

    // Table 0x20 payload (3 bytes): O2 V = b0/255*5, STFT = b1/255*2
    // (0x80 ~ 1.00), heater V = b2/255*5. AFR comes from the O2 voltage
    // through the existing narrowband lookup table.
    private fun parseTable20(bytes: ByteArray) {
        val payload = extractTablePayload(bytes, 0x20)
        if (payload == null || offAf !in payload.indices) {
            mainHandler.post { tvAfSub.text = "AFR · ไม่พบข้อมูลตาราง 0x20" }
            return
        }
        val o2Raw = payload[offAf].toInt() and 0xFF
        val o2V = rawToO2Voltage(o2Raw)
        val afr = voltageToAfr(o2V)
        val stft = payload.getOrNull(offAf + 1)?.let { (it.toInt() and 0xFF) / 255.0 * 2.0 }
        val heaterV = payload.getOrNull(offAf + 2)?.let { (it.toInt() and 0xFF) / 255.0 * 5.0 }
        mainHandler.post {
            lastAfr = afr
            tvAf.text = String.format("%.2f", afr)
            tvAf.setTextColor(afrToColor(afr))
            pbAf.progress = (((afr - 10.0) / 8.0) * 100).toInt().coerceIn(0, 100)
            pbAf.progressTintList = android.content.res.ColorStateList.valueOf(afrToColor(afr))
            tvAfSub.text = String.format("AFR · O2 %.2fV", o2V)
            if (!isRealtimeRunning) {
                log("table 0x20: " + payload.joinToString(" ") { "%02X".format(it) } +
                    String.format(" → O2=%.3fV AFR=%.2f", o2V, afr) +
                    (stft?.let { String.format(" STFT=%.2f", it) } ?: "") +
                    (heaterV?.let { String.format(" heater=%.2fV", it) } ?: ""))
            }
        }
    }

    // Searches the raw captured bytes for the response-frame marker
    // [0x02, LEN, 0x71, tableId] and returns just the data payload that
    // follows it (dropping the trailing checksum byte), ignoring whatever
    // noise/ACK bytes came before it in the buffer. This makes parsing
    // robust regardless of how much filler precedes the real response —
    // which varies from read to read and was the root cause of offsets
    // never lining up reliably when we parsed the raw buffer directly.
    private fun extractTablePayload(bytes: ByteArray, tableId: Int): ByteArray? {
        for (i in 0..bytes.size - 4) {
            if ((bytes[i].toInt() and 0xFF) == 0x02 &&
                (bytes[i + 2].toInt() and 0xFF) == 0x71 &&
                (bytes[i + 3].toInt() and 0xFF) == tableId
            ) {
                val dataStart = i + 4
                val dataEnd = bytes.size - 1 // last byte assumed checksum
                if (dataEnd <= dataStart) return null
                return bytes.copyOfRange(dataStart, dataEnd)
            }
        }
        return null
    }

    // Uses the configurable offsets set in the "ตั้งค่า offset" section so
    // values can be corrected live without rebuilding the app. Offsets are
    // relative to the extracted table 0x17 payload, not the raw buffer.
    private fun parseAndDisplay(bytes: ByteArray) {
        val payload = extractTablePayload(bytes, 0x17)
        if (payload == null) {
            got17 = false
            log("หา table 0x17 response ในข้อมูลที่ได้ไม่เจอ — อาจเป็นแค่ ACK ดู log ประกอบ")
            return
        }
        got17 = true
        last17 = payload
        ioErrorCount.set(0)
        if (!isRealtimeRunning) {
            log("พบ payload table 0x17: ${payload.size} bytes — ${payload.joinToString(" ") { "%02X".format(it) }}")
        }
        displayTable17(payload)
    }

    private fun displayTable17(payload: ByteArray) {
        fun byteAt(offset: Int): Int? =
            if (offset in payload.indices) payload[offset].toInt() and 0xFF else null

        val rpmHi = byteAt(offRpm)
        val rpmLo = byteAt(offRpm + 1)
        val rpm = if (rpmHi != null && rpmLo != null) (rpmHi shl 8) or rpmLo else null

        // TPS%: the second byte (offTps + 1) x 0.5. offTps itself is the TPS
        // voltage byte (x5/255). At full twist this bike reads b3 = 0x96 (150)
        // in every sample, which gives 75% -- the same value the Smart Gauge
        // reference shows at that point. (HondaECU's source divides by 1.6
        // instead, which would show ~94%; that formula comes from other ECUs
        // and does not match the reference gauge.)
        val tps = byteAt(offTps + 1)?.let { (it / TPS_B3_PER_PERCENT).coerceIn(0.0, 100.0) }

        // v1.32: ECT = byte - 40 (confirmed: K03 H01 byte 0x42 -> 26 C matches the
        // Smart Gauge 26; app showed the raw byte 83 when the gauge showed 45).
        val ect = byteAt(offEct)?.let { it - 40 }
        // v1.32: injection time (ms) = (b11*256 + b12) / 200. The IAT byte (b7) is
        // always 0xFF on this ECU (no value), so that row now shows injection time.
        // Formula from thunder-gauge / oJudgeStore SmartGauge; engine-off bytes 00 00
        // = 0.00 ms agree with the Smart Gauge. Not yet checked with the engine running.
        val injHi = byteAt(offInj)
        val injLo = byteAt(offInj + 1)
        val inj = if (injHi != null && injLo != null) ((injHi shl 8) or injLo) / 200.0 else null
        // v1.36: ignition angle (deg) = byte x 0.5 - 64 (0x80 = 0 deg; positive =
        // advance). Formula from HondaECU / the K-Line reference repos; 0xFF means
        // "no value". Not yet compared with UltimateTool while riding.
        val ign = byteAt(offIgn)?.takeIf { it != 0xFF }?.let { it * 0.5 - 64.0 }
        // v1.22: battery = byte x 0.1 V (confirmed from a real K25 901 frame:
        // 0x7C = 12.4 V)
        val batt = byteAt(offBatt)?.let { it * 0.1 }

        mainHandler.post {
            tvRpm.text = if (rpm != null && rpm in 1..19999) rpm.toString() else "--"
            pbRpm.progress = if (rpm != null && rpm in 1..19999) (rpm * 100 / 10000).coerceIn(0, 100) else 0
            tvTps.text = tps?.let { String.format("%.2f", it) } ?: "--"
            pbTps.progress = tps?.toInt() ?: 0
            tvEct.text = ect?.let { String.format("%.2f", it.toDouble()) } ?: "--"
            pbEct.progress = ect?.let { (it * 100 / 120).coerceIn(0, 100) } ?: 0
            tvInj.text = inj?.let { String.format("%.2f", it) } ?: "--"
            pbInj.progress = inj?.let { (it * 100 / 10.0).toInt().coerceIn(0, 100) } ?: 0
            tvIgn.text = ign?.let { String.format("%.1f", it) } ?: "--"
            pbIgn.progress = ign?.let { (((it + 10.0) / 55.0) * 100).toInt().coerceIn(0, 100) } ?: 0
            tvBatt.text = batt?.let { String.format("%.1f", it) } ?: "--"
            pbBatt.progress = batt?.let { (((it - 10.0) / 5.0) * 100).toInt().coerceIn(0, 100) } ?: 0
            // feed the graph page (live buffer, and the run being recorded)
            graphStore.add(floatArrayOf(
                if (rpm != null && rpm in 0..19999) rpm.toFloat() else Float.NaN,
                tps?.toFloat() ?: Float.NaN,
                ect?.toFloat() ?: Float.NaN,
                inj?.toFloat() ?: Float.NaN,
                batt?.toFloat() ?: Float.NaN,
                lastAfr?.toFloat() ?: Float.NaN,
                ign?.toFloat() ?: Float.NaN
            ))
        }
    }

    // ───────────────────── ECU code / model (v1.31) ─────────────────────
    // Runs on the retry thread, in the same K-Line session, once per
    // connection: table 0x00 (ECU ID block) -> shown on the dashboard, and
    // table 0xD1 (O2 of the older ECU group) -> hex in the log only.
    private fun readIdTablesBlocking() {
        if (idRead) return
        idRead = true
        try {
            rxBuffer.clear()
            writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, EcuProfile.TABLE_ECU_ID.toByte())))
            rxBuffer.awaitTable(EcuProfile.TABLE_ECU_ID, 0, 500L)
            val id = extractTablePayload(rxBuffer.toByteArray(), EcuProfile.TABLE_ECU_ID)
            if (id != null) {
                val info = EcuProfile.parse(id)
                mainHandler.post {
                    ecuInfo = info
                    log("ECU ID (table 0x00): ${info.hex}")
                    showEcuInfo()
                }
            } else {
                mainHandler.post {
                    tvEcuModel.text = "อ่านรหัสกล่องไม่ได้ (table 0x00 ไม่ตอบ)"
                    log("ECU ID: table 0x00 ไม่มี payload")
                }
            }

            rxBuffer.clear()
            writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x71, EcuProfile.TABLE_O2_OLD.toByte())))
            rxBuffer.awaitTable(EcuProfile.TABLE_O2_OLD, 0, 500L)
            val d1 = extractTablePayload(rxBuffer.toByteArray(), EcuProfile.TABLE_O2_OLD)
            mainHandler.post {
                log(
                    if (d1 != null) "table 0xD1: " + d1.joinToString(" ") { "%02X".format(it) }
                    else "table 0xD1: ไม่มี payload"
                )
            }
        } catch (e: Exception) {
            idRead = false
            noteIoError(e, "อ่าน ID กล่องไม่สำเร็จ")
        }
    }

    private fun showEcuInfo() {
        val info = ecuInfo ?: return
        val code = info.idText ?: "ไม่พบข้อความ ID (กลุ่ม ${info.prefix})"
        val family = info.family?.let { " · ตระกูลเดียวกับ ${it.codes}" } ?: ""
        val model = prefs.getString("model_" + info.key, null)
        tvEcuModel.text = "กล่อง: $code$family\nรุ่นรถ: " +
            (model ?: "ยังไม่ระบุ — แตะเพื่อตั้งชื่อรุ่น")
    }

    // Tap the ECU box to type the bike model for this ECU ID. It is saved on
    // the phone and shown whenever the same ID is read again.
    private fun askModelName() {
        val info = ecuInfo ?: return
        val input = EditText(this)
        input.setText(prefs.getString("model_" + info.key, "") ?: "")
        android.app.AlertDialog.Builder(this)
            .setTitle("ชื่อรุ่นรถ ของกล่อง ${info.idText ?: info.hex}")
            .setView(input)
            .setPositiveButton("บันทึก") { _, _ ->
                val name = input.text.toString().trim()
                val ed = prefs.edit()
                if (name.isEmpty()) ed.remove("model_" + info.key) else ed.putString("model_" + info.key, name)
                ed.apply()
                showEcuInfo()
            }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    // ───────────────────────── Trouble codes (DTC) ─────────────────────────
    // Read: for table 0x74 (current codes) and 0x73 (stored/past codes),
    // request indexes 1..11 with `72 05 <table> <index> CS`. Each reply is
    // `02 0C <table> <index> <b0> <c1a> <c1b> <c2a> <c2b> <c3a> <c3b> CS`;
    // a code is two bytes (a, b) shown as "%02d-%02d", skipped when a == 0.
    // Clear: `72 05 60 03 CS`. Both come from HondaECU's K-Line worker.
    private data class DtcResult(val current: Set<String>, val past: Set<String>)

    private fun setDtcText(text: String) {
        mainHandler.post { tvDtcResult.text = text }
    }

    private fun setDtcButtons(enabled: Boolean) {
        mainHandler.post {
            btnDtcRead.isEnabled = enabled
            btnDtcClear.isEnabled = enabled
        }
    }

    // Checks the cable / real-time state before touching the ECU.
    private fun dtcReady(): Boolean {
        if (isRealtimeRunning) {
            tvDtcResult.text = "กำลังอ่านค่า real-time อยู่ — กลับหน้าหลักแล้วกด “หยุดอ่านค่า” ก่อน แล้วค่อยอ่านรหัส error"
            Toast.makeText(this, "หยุดอ่านค่า real-time ก่อน", Toast.LENGTH_LONG).show()
            return false
        }
        if (port == null) {
            tvDtcResult.text = "ยังไม่ได้เชื่อมต่อสาย — กลับหน้าหลักแล้วกด “เชื่อมต่อสาย” ก่อน"
            Toast.makeText(this, "ยังไม่ได้เชื่อมต่อสาย", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun openDtcPage() {
        setDtcVisible(true)
        if (dtcBusy) return
        if (dtcReady()) startDtcRead()
    }

    // Accident guard only: keeps other users out of the ECU ROM page for now.
    // Asked every time the page is opened.
    private fun askFlashCode() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "รหัสเข้าใช้งาน"
            gravity = android.view.Gravity.CENTER
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("หน้านี้ถูกล็อก")
            .setMessage("ใส่รหัสเพื่อเข้าหน้า ECU")
            .setView(input)
            .setPositiveButton("ตกลง") { _, _ ->
                if (input.text.toString() == FLASH_PAGE_CODE) {
                    openFlashPage()
                } else {
                    Toast.makeText(this, "รหัสไม่ถูกต้อง", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("ยกเลิก", null)
            .show()
        // Open the page as soon as the full code is typed, without pressing OK.
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (s.toString() == FLASH_PAGE_CODE && dialog.isShowing) {
                    dialog.dismiss()
                    openFlashPage()
                }
            }
        })
    }

    private fun openFlashPage() {
        if (isRealtimeRunning) {
            Toast.makeText(this, "หยุดอ่านค่า real-time ก่อน", Toast.LENGTH_LONG).show()
            return
        }
        if (port == null) {
            Toast.makeText(this, "ยังไม่ได้เชื่อมต่อสาย", Toast.LENGTH_SHORT).show()
            return
        }
        flashPage.refreshColors()
        switchTo(flashRoot)
        flashPage.onShown()
    }

    private fun closeFlashPage() {
        flashPage.onHidden()
        switchTo(dashboardRoot)
    }

    private fun wakeEcuBlocking(p: UsbSerialPort) {
        try {
            p.setBreak(true)
            Thread.sleep(70)
            p.setBreak(false)
            Thread.sleep(120)
        } catch (e: Exception) { /* device may not support setBreak */ }
        writeBytes(byteArrayOf(0xFE.toByte(), 0x04, 0x72, 0x8C.toByte()))
        Thread.sleep(150)
        writeBytes(byteArrayOf(0x72, 0x05, 0x00, 0xF0.toByte(), 0x99.toByte()))
        Thread.sleep(150)
        kLineAwake = false
    }

    private fun findDtcFrame(b: ByteArray, table: Int, idx: Int): ByteArray? {
        for (i in 0..b.size - 12) {
            if ((b[i].toInt() and 0xFF) == 0x02 &&
                (b[i + 1].toInt() and 0xFF) == 0x0C &&
                (b[i + 2].toInt() and 0xFF) == table &&
                (b[i + 3].toInt() and 0xFF) == idx
            ) {
                val f = b.copyOfRange(i, i + 12)
                if ((f.sumOf { it.toInt() and 0xFF } and 0xFF) == 0) return f
            }
        }
        return null
    }

    private fun requestDtcFrame(table: Int, idx: Int): ByteArray? {
        repeat(2) {
            rxBuffer.clear()
            writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, table.toByte(), idx.toByte())))
            var waited = 0
            while (waited < 600) {
                findDtcFrame(rxBuffer.toByteArray(), table, idx)?.let { return it }
                Thread.sleep(15)
                waited += 15
            }
        }
        return null
    }

    private fun readAllDtcsBlocking(): DtcResult {
        val current = sortedSetOf<String>()
        val past = sortedSetOf<String>()
        for ((table, target) in listOf(0x74 to current, 0x73 to past)) {
            for (idx in 1..11) {
                val f = requestDtcFrame(table, idx)
                    ?: throw IllegalStateException("ECU ไม่ตอบ (table 0x%02X ลำดับ %d) — เช็คสายและสวิตช์กุญแจ".format(table, idx))
                for (j in intArrayOf(5, 7, 9)) {
                    val a = f[j].toInt() and 0xFF
                    val c = f[j + 1].toInt() and 0xFF
                    if (a != 0) target.add(String.format("%02d-%02d", a, c))
                }
            }
        }
        return DtcResult(current, past)
    }

    private fun formatDtcResult(r: DtcResult): String {
        val all = (r.current + r.past).toSortedSet()
        if (all.isEmpty()) return "ไม่พบรหัส error (ทั้งปัจจุบันและอดีต)"
        val sb = StringBuilder("พบรหัส error ${all.size} รายการ\n")
        for (code in all) {
            val state = when {
                code in r.current && code in r.past -> "ปัจจุบัน + อดีต"
                code in r.current -> "ปัจจุบัน"
                else -> "อดีต"
            }
            val info = DtcInfo.lookup(code)
            sb.append("\n● ").append(code).append("  (").append(state).append(")\n")
            if (info != null) {
                sb.append("  รหัส OBD2: ").append(info.obd ?: "- (ไม่มีรหัสเทียบ)").append("\n")
                sb.append("  ").append(info.title).append("\n")
                sb.append("  สาเหตุที่พบบ่อย: ").append(info.causes).append("\n")
            } else {
                sb.append("  ไม่รู้จักรหัสนี้ในตารางอ้างอิง — จดเลขไว้เทียบกับคู่มือรุ่นนี้\n")
            }
        }
        sb.append("\nปัจจุบัน = ยังเกิดอยู่ตอนนี้ · อดีต = เคยเกิดแล้ว ECU จำไว้")
        return sb.toString()
    }

    private fun startDtcRead() {
        val p = port ?: return
        if (dtcBusy) return
        dtcBusy = true
        setDtcButtons(false)
        setDtcText("กำลังอ่านรหัส error จาก ECU (ประมาณ 5–10 วินาที)...")
        retryExecutor.execute {
            quietIo = true
            var text: String
            try {
                wakeEcuBlocking(p)
                val r = readAllDtcsBlocking()
                text = formatDtcResult(r)
                mainHandler.post { log("DTC อ่านแล้ว: ปัจจุบัน=${r.current} อดีต=${r.past}") }
            } catch (e: Exception) {
                text = "อ่านรหัสไม่สำเร็จ: ${e.message}"
            } finally {
                quietIo = false
            }
            mainHandler.post { dtcBusy = false }
            setDtcText(text)
            setDtcButtons(true)
        }
    }

    private fun confirmClearDtc() {
        if (dtcBusy) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("ลบรหัส error?")
            .setMessage("จะลบรหัส error ทั้งปัจจุบันและอดีตออกจาก ECU ถ้าปัญหายังอยู่ รหัสจะกลับมาอีก")
            .setPositiveButton("ลบ") { _, _ -> startDtcClear() }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    private fun startDtcClear() {
        val p = port ?: return
        if (dtcBusy) return
        dtcBusy = true
        setDtcButtons(false)
        setDtcText("กำลังลบรหัส error...")
        retryExecutor.execute {
            quietIo = true
            var text: String
            try {
                wakeEcuBlocking(p)
                rxBuffer.clear()
                writeBytes(appendChecksum(byteArrayOf(0x72, 0x05, 0x60, 0x03)))
                Thread.sleep(600)
                val reply = rxBuffer.toByteArray().joinToString(" ") { "%02X".format(it) }
                mainHandler.post { log("DTC ลบ: ECU ตอบ $reply") }
                // The reply format is not verified on this ECU, so confirm by reading back.
                text = try {
                    val r = readAllDtcsBlocking()
                    if (r.current.isEmpty() && r.past.isEmpty()) {
                        "ลบรหัส error เรียบร้อย (อ่านกลับแล้วไม่เหลือรหัส)"
                    } else {
                        "ส่งคำสั่งลบแล้ว แต่ยังเหลือรหัส — รหัสที่ยังเกิดอยู่จะกลับมา ต้องแก้สาเหตุก่อน\n\n" + formatDtcResult(r)
                    }
                } catch (e: Exception) {
                    "ส่งคำสั่งลบแล้ว แต่อ่านกลับเพื่อยืนยันไม่ได้: ${e.message}\nลองกด “อ่านรหัสจาก ECU” อีกครั้ง"
                }
            } catch (e: Exception) {
                text = "ลบรหัสไม่สำเร็จ: ${e.message}"
            } finally {
                quietIo = false
            }
            mainHandler.post { dtcBusy = false }
            setDtcText(text)
            setDtcButtons(true)
        }
    }

    // Reads offsets from the input fields, saves them so they persist
    // across app restarts, and re-parses the last ECU response with the
    // new values immediately.
    private fun applyOffsets() {
        fun readInt(et: EditText, fallback: Int): Int =
            et.text.toString().trim().toIntOrNull() ?: fallback

        offRpm = readInt(etOffRpm, offRpm)
        offTps = readInt(etOffTps, offTps)
        offEct = readInt(etOffEct, offEct)
        offInj = readInt(etOffInj, offInj)
        offIgn = readInt(etOffIgn, offIgn)
        offAf = readInt(etOffAf, offAf)
        offBatt = readInt(etOffBatt, offBatt)

        prefs.edit()
            .putInt("offRpm", offRpm)
            .putInt("offTps", offTps)
            .putInt("offEct", offEct)
            .putInt("offInj", offInj)
            .putInt("offIgn", offIgn)
            .putInt("offO2", offAf)
            .putInt("offBatt", offBatt)
            .apply()

        log("บันทึก offset ใหม่แล้ว: RPM=$offRpm TPS=$offTps ECT=$offEct INJ=$offInj IGN=$offIgn Batt=$offBatt O2(0x20)=$offAf")

        last17?.let { displayTable17(it) }
    }

    // Stores the most recent successful ECU read under a label the user
    // provides (e.g. "ปล่อยคันเร่ง", "บิดสุด", "เดินเบา") so it can later
    // be compared against other labeled samples to auto-detect which byte
    // offset corresponds to which sensor value. Saves the extracted table
    // 0x17 payload (not the raw buffer) so noise-length variation between
    // reads can't create false differences during analysis.
    private fun saveSample() {
        // Use the last good table 0x17 payload kept by parseAndDisplay(), not
        // rxBuffer: right after a 0x17 read the app requests table 0x20, which
        // clears rxBuffer and refills it with the 0x20 frame, so searching
        // rxBuffer for 0x17 failed even though the read had worked.
        val payload = last17
        if (payload == null) {
            log("ยังไม่มีข้อมูล table 0x17 ที่อ่านสำเร็จ — กด \"ลองอ่าน ECU\" หรือเริ่มอ่านค่าก่อน")
            return
        }
        val label = etLabel.text.toString().trim().ifEmpty { "ตัวอย่าง ${samples.size + 1}" }
        samples.add(Sample(label, payload))
        log("บันทึกตัวอย่าง \"$label\" แล้ว (${payload.size} bytes) — มีทั้งหมด ${samples.size} ตัวอย่าง")
        etLabel.text?.clear()
    }

    // Compares every pair of saved samples byte-by-byte and reports which
    // offsets differ. A byte position that consistently changes between
    // states like "ปล่อยคันเร่ง" and "บิดสุด" is a strong candidate for
    // being that sensor's offset in the response frame.
    private fun analyzeSamples() {
        if (samples.size < 2) {
            log("ต้องมีอย่างน้อย 2 ตัวอย่างถึงจะเปรียบเทียบได้ (มีอยู่ ${samples.size})")
            return
        }
        log("── เริ่มวิเคราะห์ ${samples.size} ตัวอย่าง ──")

        val minLen = samples.minOf { it.bytes.size }
        if (minLen == 0) {
            log("ตัวอย่างบางชุดว่างเปล่า วิเคราะห์ไม่ได้")
            return
        }

        for (i in samples.indices) {
            for (j in i + 1 until samples.size) {
                val a = samples[i]
                val b = samples[j]
                val len = minOf(a.bytes.size, b.bytes.size)
                val diffs = mutableListOf<String>()
                for (k in 0 until len) {
                    val va = a.bytes[k].toInt() and 0xFF
                    val vb = b.bytes[k].toInt() and 0xFF
                    if (va != vb) {
                        diffs.add("byte[$k]: %02X → %02X".format(va, vb))
                    }
                }
                log("\"${a.label}\" vs \"${b.label}\":")
                if (diffs.isEmpty()) {
                    log("  ไม่มี byte ไหนต่างกันเลย — สองสถานะนี้ให้ผลเหมือนกันทุกตัว (อาจไม่ใช่ข้อมูลจริง หรือค่าที่วัดไม่เปลี่ยนจริง)")
                } else {
                    diffs.forEach { log("  $it") }
                }
            }
        }

        // Highlight offsets that differ in EVERY pairwise comparison —
        // these are the best candidates to actually be a live sensor value.
        val candidateOffsets = (0 until minLen).filter { k ->
            samples.all { s -> k < s.bytes.size } &&
            samples.map { it.bytes[k] }.toSet().size > 1
        }
        if (candidateOffsets.isNotEmpty()) {
            log("── ตัวเก็ง: byte offset ที่เปลี่ยนค่าในทุกตัวอย่าง → ${candidateOffsets.joinToString(", ")} ──")
            log("ลองนำ offset เหล่านี้ไปปรับใน parseAndDisplay() เพื่อทดสอบ")
        } else {
            log("── ไม่มี offset ไหนเปลี่ยนค่าในทุกตัวอย่างเลย ลองเก็บตัวอย่างเพิ่ม หรือเช็คว่า wake-up sequence ทำงานถูกต้องไหม ──")
        }
    }

    // Calls the GitHub Releases API for this repo, compares the tag against
    // the currently installed version, and enables the download button if
    // a newer build is available on the "latest" release.
    // Called once per app launch. Confirms a pending update actually
    // installed by checking whether the running versionCode has increased
    // since last launch — only then is it safe to mark the pending
    // release's timestamp as "seen" (see the comment in downloadAndInstall
    // for why this can't be done at install-launch time). If the user
    // cancelled the install, versionCode stays the same and the pending
    // update remains flagged, so checkForUpdate() will correctly keep
    // offering it again instead of claiming the app is already current.
    private fun confirmUpdateAppliedIfVersionBumped() {
        val lastKnownVersionCode = prefs.getInt("lastKnownVersionCode", -1)
        val currentVersionCode = BuildConfig.VERSION_CODE
        if (lastKnownVersionCode != -1 && currentVersionCode > lastKnownVersionCode) {
            val pending = prefs.getString("pendingReleaseTime", "")
            if (!pending.isNullOrEmpty()) {
                prefs.edit().putString("lastSeenReleaseTime", pending).apply()
            }
        }
        prefs.edit().putInt("lastKnownVersionCode", currentVersionCode).apply()
    }

    private fun checkForUpdate() {
        tvUpdateStatus.text = "กำลังตรวจสอบ..."
        btnDownloadUpdate.isEnabled = false
        pendingUpdateUrl = null

        executor.submit {
            try {
                val url = java.net.URL("https://api.github.com/repos/akm391mnm/Kline-reader-project/releases/tags/latest")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.setRequestProperty("User-Agent", "WaveKlineReader")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 8000
                conn.readTimeout = 8000

                val code = conn.responseCode
                if (code != 200) {
                    mainHandler.post { tvUpdateStatus.text = "ตรวจสอบไม่สำเร็จ (HTTP $code)" }
                    return@submit
                }

                val body = conn.inputStream.bufferedReader().readText()
                val json = org.json.JSONObject(body)
                val assets = json.optJSONArray("assets")
                var apkUrl: String? = null
                var apkUpdatedAt: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        if (asset.optString("name").endsWith(".apk")) {
                            apkUrl = asset.optString("browser_download_url")
                            // Unlike the release's published_at (which is set once
                            // and never changes), the asset's updated_at DOES change
                            // every time a new APK is uploaded to the same release —
                            // this is what actually tells us a new build exists.
                            apkUpdatedAt = asset.optString("updated_at")
                            break
                        }
                    }
                }

                mainHandler.post {
                    if (apkUrl == null) {
                        tvUpdateStatus.text = "ไม่พบไฟล์ APK ใน release ล่าสุด"
                        return@post
                    }
                    val lastSeen = prefs.getString("lastSeenReleaseTime", "")
                    if (!apkUpdatedAt.isNullOrEmpty() && apkUpdatedAt == lastSeen) {
                        tvUpdateStatus.text = "ใช้เวอร์ชันล่าสุดอยู่แล้ว (v${BuildConfig.VERSION_NAME})"
                    } else {
                        tvUpdateStatus.text = "มีอัปเดตใหม่พร้อมติดตั้ง"
                        pendingUpdateUrl = apkUrl
                        prefs.edit().putString("pendingReleaseTime", apkUpdatedAt ?: "").apply()
                        btnDownloadUpdate.isEnabled = true
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { tvUpdateStatus.text = "ตรวจสอบไม่สำเร็จ: ${e.message}" }
            }
        }
    }

    // Downloads the APK via Android's DownloadManager (handles retries and
    // shows a system notification), then opens the system installer once
    // the download finishes.
    private fun downloadAndInstall(apkUrl: String) {
        tvUpdateStatus.text = "กำลังดาวน์โหลด..."
        btnDownloadUpdate.isEnabled = false

        // Delete any leftover APK from a previous update attempt first —
        // otherwise a failed/blocked download can leave the OLD file sitting
        // there, and the completion check below would mistake its mere
        // existence for a successful fresh download.
        val targetFile = java.io.File(
            getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS),
            "update.apk"
        )
        if (targetFile.exists()) targetFile.delete()

        val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
        val request = android.app.DownloadManager.Request(android.net.Uri.parse(apkUrl))
            .setTitle("Wave K-Line Reader — อัปเดต")
            .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, android.os.Environment.DIRECTORY_DOWNLOADS, "update.apk")

        pendingDownloadId = downloadManager.enqueue(request)

        val onComplete = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id != pendingDownloadId) return
                try { unregisterReceiver(this) } catch (e: Exception) { /* ignore */ }

                // Verify the download actually succeeded rather than just
                // checking file existence — a failed download can still
                // leave a partial or stale file behind.
                val query = android.app.DownloadManager.Query().setFilterById(id)
                val cursor = downloadManager.query(query)
                var statusOk = false
                if (cursor != null && cursor.moveToFirst()) {
                    val statusIdx = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                    val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else -1
                    statusOk = status == android.app.DownloadManager.STATUS_SUCCESSFUL
                    if (!statusOk) {
                        val reasonIdx = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_REASON)
                        val reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else -1
                        log("ดาวน์โหลดไม่สำเร็จ: status=$status reason=$reason")
                    }
                    cursor.close()
                }
                if (!statusOk) {
                    tvUpdateStatus.text = "ดาวน์โหลดไม่สำเร็จ ลองกดใหม่อีกครั้ง"
                    btnDownloadUpdate.isEnabled = true
                    return
                }

                val file = java.io.File(
                    getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS),
                    "update.apk"
                )
                if (!file.exists()) {
                    tvUpdateStatus.text = "ดาวน์โหลดไม่สำเร็จ"
                    return
                }

                val apkUri = androidx.core.content.FileProvider.getUriForFile(
                    this@MainActivity, "$packageName.fileprovider", file
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                tvUpdateStatus.text = "ดาวน์โหลดเสร็จแล้ว เปิดหน้าติดตั้ง..."
                // NOTE: lastSeenReleaseTime is deliberately NOT set here.
                // Launching the installer intent doesn't mean the install
                // actually succeeded — if the user backs out of the system
                // install screen, the app keeps running its OLD version, but
                // this code path still runs. Marking the release "seen" here
                // caused a bug where a cancelled install made the app claim
                // "already on the latest version" while still on the old
                // one. Instead, confirmUpdateAppliedIfVersionBumped() (called
                // from onCreate) marks it seen only once we can confirm from
                // BuildConfig.VERSION_CODE that the install actually took
                // effect on a subsequent launch.
                startActivity(installIntent)
            }
        }
        val filter = IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(onComplete, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(onComplete, filter)
        }
    }

    // Hard cap on the on-screen log text length. Without this, tvLog (a
    // wrap_content TextView inside a fixed-height ScrollView) grows
    // unbounded during long real-time sessions, and each append()'s forced
    // re-layout of the *entire* log text gets progressively slower until
    // the UI thread stalls — this was the actual root cause of the
    // real-time-mode screen freeze, not the TX/RX logging volume alone.
    private val maxLogChars = 6000

    private fun clearLog() {
        tvLog.text = ""
        logViewer?.setText("")
        log("ล้าง log แล้ว")
    }

    private fun openLogViewer() {
        if (logViewer?.isShowing == true) return
        logViewer = LogViewer(
            ctx = this,
            theme = kobTheme,
            initialText = tvLog.text,
            onCopy = { copyLogToClipboard() },
            onClear = { clearLog() },
            onClosed = { logViewer = null }
        ).also { it.show() }
    }

    private fun log(msg: String) {
        mainHandler.post {
            // Only auto-scroll if the user was already at (or very near)
            // the bottom before this line was added. Otherwise appending
            // would yank them back down while they're reading earlier
            // lines — check BEFORE appending, since appending changes the
            // scroll range.
            val wasNearBottom = !scrollLog.canScrollVertically(1)
            tvLog.append("\n$msg")
            var trimmed = false
            if (tvLog.length() > maxLogChars) {
                tvLog.text = tvLog.text.subSequence(tvLog.length() - maxLogChars, tvLog.length())
                trimmed = true
            }
            logViewer?.append(msg, trimmed, tvLog.text)
            if (wasNearBottom) {
                scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }
}

/**
 * Thread-safe receive buffer (v1.32). The old MutableList<Byte> was written by
 * the USB thread while the UI and worker threads read it, and every poll copied
 * and boxed it. This one stores plain bytes under a lock and lets a reader
 * block until a complete frame (or enough bytes) has arrived, so a request
 * returns the moment the ECU has finished answering.
 */
private class RxBuf {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val cond = lock.newCondition()
    private var buf = ByteArray(512)
    private var n = 0

    val size: Int get() { lock.lock(); try { return n } finally { lock.unlock() } }
    fun isEmpty() = size == 0
    fun isNotEmpty() = size != 0

    fun clear() { lock.lock(); try { n = 0 } finally { lock.unlock() } }

    fun append(d: ByteArray) {
        lock.lock()
        try {
            if (n + d.size > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + d.size))
            System.arraycopy(d, 0, buf, n, d.size)
            n += d.size
            cond.signalAll()
        } finally { lock.unlock() }
    }

    fun toByteArray(): ByteArray { lock.lock(); try { return buf.copyOf(n) } finally { lock.unlock() } }

    // Frame marker [02, LEN, 71, tableId]; totalLen = bytes from the marker on
    // (0 = use the frame's own LEN byte). Call with the lock held.
    private fun hasTableLocked(tableId: Int, totalLen: Int): Boolean {
        for (i in 0..n - 4) {
            if ((buf[i].toInt() and 0xFF) == 0x02 &&
                (buf[i + 2].toInt() and 0xFF) == 0x71 &&
                (buf[i + 3].toInt() and 0xFF) == tableId
            ) {
                val need = if (totalLen > 0) totalLen else (buf[i + 1].toInt() and 0xFF).coerceAtLeast(5)
                return n - i >= need
            }
        }
        return false
    }

    fun hasTable(tableId: Int, totalLen: Int): Boolean {
        lock.lock(); try { return hasTableLocked(tableId, totalLen) } finally { lock.unlock() }
    }

    /** Waits until the frame for tableId is complete. Returns false on timeout. */
    fun awaitTable(tableId: Int, totalLen: Int, timeoutMs: Long): Boolean {
        var left = timeoutMs * 1_000_000L
        lock.lock()
        try {
            while (!hasTableLocked(tableId, totalLen)) {
                if (left <= 0L) return false
                left = cond.awaitNanos(left)
            }
            return true
        } finally { lock.unlock() }
    }

    /** Waits until at least minSize bytes are in the buffer. Returns false on timeout. */
    fun awaitSize(minSize: Int, timeoutMs: Long): Boolean {
        var left = timeoutMs * 1_000_000L
        lock.lock()
        try {
            while (n < minSize) {
                if (left <= 0L) return false
                left = cond.awaitNanos(left)
            }
            return true
        } finally { lock.unlock() }
    }
}
