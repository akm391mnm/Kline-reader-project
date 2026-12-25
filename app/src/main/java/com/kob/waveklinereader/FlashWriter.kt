package com.kob.waveklinereader

/**
 * ECU flash (erase + write) over K-Line, ported command for command from
 * TunerPro-HondaECU (GPL-3.0): src/honda_ecu.cpp and src/kline_worker.cpp.
 * No Android types here so it can be run against a simulated ECU.
 */
class FlashWriter(
    private val io: Io,
    private val cancelled: () -> Boolean,
    private val status: (String) -> Unit,
    private val log: (String) -> Unit,
    private val progress: (done: Int, total: Int) -> Unit,
) {
    interface Io {
        fun write(bytes: ByteArray)
        fun rx(): ByteArray
        fun clearRx()
        fun wake()
        fun sleep(ms: Long)
        fun now(): Long
    }

    enum class State { OFF, OK, SECURE, FLASH, RECOVER_OLD, RECOVER_NEW }

    /** `erased` = the ECU may no longer hold a complete program. */
    class Failed(message: String, val erased: Boolean) : Exception(message)

    private var erased = false

    private fun frame(type: Int, data: IntArray): ByteArray {
        val body = ByteArray(data.size + 2)
        body[0] = type.toByte()
        body[1] = (data.size + 3).toByte()
        for (i in data.indices) body[i + 2] = data[i].toByte()
        return body + sum2(body).toByte()
    }

    private fun sum2(b: ByteArray): Int = (0x100 - (b.sumOf { it.toInt() and 0xFF } and 0xFF)) and 0xFF

    private fun sum1(b: ByteArray): Int = (0xFF - ((b.sumOf { it.toInt() and 0xFF } - 1) shr 8)) and 0xFF

    /** Returns the reply's data bytes (without type, length, checksum) or null. */
    private fun command(type: Int, vararg data: Int, retries: Int = 3, timeout: Long = 1000): ByteArray? {
        val msg = frame(type, data)
        repeat(retries + 1) {
            io.clearRx()
            io.write(msg)
            val end = io.now() + timeout
            while (io.now() < end) {
                val all = io.rx()
                // The adapter echoes what was sent; the reply follows it.
                if (all.size >= msg.size + 2) {
                    val len = all[msg.size + 1].toInt() and 0xFF
                    if (len >= 3 && all.size >= msg.size + len) {
                        val r = all.copyOfRange(msg.size, msg.size + len)
                        val good = sum2(r.copyOf(len - 1)).toByte() == r[len - 1] &&
                            (r[0].toInt() and 0xFF) == (type and 0x0F)
                        if (good) return r.copyOfRange(2, len - 1)
                        break
                    }
                }
                io.sleep(2)
            }
        }
        return null
    }

    private fun secureAnswers(): Boolean {
        val msg = byteArrayOf(0x82.toByte(), 0x82.toByte(), 0x10, 0x06, 0x00)
        io.clearRx()
        io.write(msg + sum2(msg).toByte())
        io.sleep(200)
        val b = io.rx()
        return (0..b.size - 3).any {
            (b[it].toInt() and 0xFF) == 0x92 && (b[it + 1].toInt() and 0xFF) == 0x92 && b[it + 2].toInt() == 0x10
        }
    }

    /** Table 0x00 data from the last state check, if the ECU gave it. */
    private var idTable: ByteArray? = null

    private fun detect(): State {
        io.wake()
        io.wake()
        command(0xFE, 0x72, retries = 0, timeout = 200)
        val t0 = command(0x72, 0x71, 0x00, retries = 0, timeout = 200)
        if (t0 != null) {
            if (t0.size >= 7 && t0[5].toInt() == 0 && t0[6].toInt() == 0) {
                if (command(0x7D, 0x01, 0x01, 0x03, retries = 0) != null) return State.RECOVER_OLD
                if (command(0x7B, 0x00, 0x01, 0x04, retries = 0) != null) return State.RECOVER_NEW
                return State.OFF
            }
            idTable = t0
            return State.OK
        }
        if (command(0x7E, 0x01, 0x01, 0x00, retries = 0) != null) return State.FLASH
        if (secureAnswers()) return State.SECURE
        return State.OFF
    }

    private fun writeStatus(): Int? = command(0x7E, 0x01, 0x01, 0x00)?.getOrNull(1)?.let { it.toInt() and 0xFF }

    private fun initWrite(state: State) {
        detect()
        if (state == State.RECOVER_NEW) {
            command(0x7B, 0x00, 0x02, 0x76, 0x03, 0x17)
            command(0x7B, 0x00, 0x03, 0x75, 0x05, 0x13)
            command(0x72, 0x00, 0xF1)
            io.sleep(1000)
            command(0x27, 0x00, 0x01, 0x00)
        } else {
            command(0x7D, 0x01, 0x02, 0x50, 0x47, 0x4D)
            command(0x7D, 0x01, 0x03, 0x2D, 0x46, 0x49)
        }
        detect()
        io.sleep(100)
    }

    private fun erase() {
        detect()
        writeStatus()
        for (s in 11 downTo 1) {
            if (cancelled()) throw Failed("ยกเลิกแล้ว ยังไม่ได้ลบ", erased)
            status("จะลบกล่องใน $s วินาที (ยกเลิกได้ตอนนี้)")
            io.sleep(1000)
        }
        if (cancelled()) throw Failed("ยกเลิกแล้ว ยังไม่ได้ลบ", erased)

        status("กำลังลบ — ห้ามปิดกุญแจ ห้ามถอดสาย")
        command(0x7E, 0x01, 0x02)
        command(0x7E, 0x01, 0x03, 0x00, 0x00)
        writeStatus()
        command(0x7E, 0x01, 0x0B, 0x00, 0x00, 0x00, 0xFF, 0xFF, 0xFF)
        writeStatus()
        command(0x7E, 0x01, 0x0E, 0x01, 0x90)
        io.sleep(40)
        // From here on assume the old program is gone, whatever the reply says.
        erased = true
        if (command(0x7E, 0x01, 0x04, 0xFF)?.getOrNull(1)?.toInt() != 0) throw Failed("สั่งลบไม่สำเร็จ", erased)
        io.sleep(2000)
        val end = io.now() + 60_000
        while (true) {
            io.sleep(100)
            val r = command(0x7E, 0x01, 0x05)?.getOrNull(1)?.let { it.toInt() and 0xFF }
                ?: throw Failed("กล่องไม่ตอบระหว่างลบ", erased)
            if (r == 0x00) break
            if (r == 0xFA) throw Failed("ลบบล็อกไม่ผ่าน", erased)
            if (io.now() > end) throw Failed("ลบนานผิดปกติ", erased)
        }
        writeStatus()
        detect()
    }

    private fun writeBlocks(rom: ByteArray, offset: Int) {
        detect()
        status("กำลังแฟลช — ห้ามปิดกุญแจ ห้ามถอดสาย")
        val base = offset / 16
        var size = 128
        var i = 0
        while (i < rom.size / size) {
            val step = size / 16
            val count = rom.size / size
            val start = base + step * i
            val next = if (i + 1 == count) 0 else base + step * (i + 1)
            val x = byteArrayOf((start shr 8).toByte(), start.toByte()) +
                rom.copyOfRange(i * size, (i + 1) * size) +
                byteArrayOf((next shr 8).toByte(), next.toByte())
            val data = IntArray(x.size + 4)
            data[0] = 0x01
            data[1] = 0x06
            for (n in x.indices) data[n + 2] = x[n].toInt() and 0xFF
            data[x.size + 2] = sum1(x)
            data[x.size + 3] = sum2(x)
            val r = command(0x7E, *data)
            if (r == null) {
                if (i == 0 && size == 128) {
                    log("กล่องไม่รับบล็อก 128 ไบต์ ลอง 64")
                    size = 64
                    continue
                }
                throw Failed("เขียนไม่ผ่านที่ ${i * size} bytes", erased)
            }
            // 7 byte reply: the ECU reports which address it expects next.
            if (r.size == 4) {
                val got = ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
                if (got != base + step * (i + 1)) throw Failed("กล่องตอบตำแหน่งผิดที่ ${i * size} bytes", erased)
            }
            i += 1
            if (i % 2 == 0 && size == 64) {
                command(0x7E, 0x01, 0x07)
                io.sleep(200)
            }
            progress(i * size, rom.size)
        }
    }

    private fun finish() {
        status("กำลังตรวจสอบ — ห้ามปิดกุญแจ")
        for (step in intArrayOf(0x08, 0x09, 0x0A)) {
            command(0x7E, 0x01, step)
            io.sleep(500)
            writeStatus()
        }
        command(0x7E, 0x01, 0x0C)
        io.sleep(500)
        if (writeStatus() != 0x0F || command(0x7E, 0x01, 0x0D)?.getOrNull(1)?.toInt() != 0x0F) {
            throw Failed("กล่องไม่ยืนยันว่าเขียนสำเร็จ", erased)
        }
        detect()
    }

    /**
     * @param check gets table 0x00 (null in a recovery state) and returns a
     *              reason to stop, or null to go on. Runs before anything changes.
     */
    fun flash(rom: ByteArray, offset: Int, check: (ByteArray?) -> String?) {
        erased = false
        idTable = null
        status("กำลังเช็กสถานะกล่อง...")
        var state = detect()
        if (state == State.OFF) state = detect()
        log("สถานะกล่อง: $state")
        when (state) {
            State.OFF -> throw Failed("กล่องไม่ตอบ — เปิดกุญแจ (ไม่ต้องสตาร์ท) แล้วลองใหม่", false)
            State.SECURE -> throw Failed("กล่องยังอยู่ในโหมดดูด — ปิดกุญแจ รอสักครู่ เปิดใหม่ แล้วกดแฟลชอีกครั้ง", false)
            else -> {}
        }
        // Any state other than OK means an earlier write did not finish.
        erased = state != State.OK
        check(idTable)?.let { throw Failed(it, erased) }
        if (cancelled()) throw Failed("ยกเลิกแล้ว ยังไม่ได้ลบ", erased)
        if (state != State.FLASH) initWrite(state)
        erase()
        writeBlocks(rom, offset)
        finish()
    }
}
