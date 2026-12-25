package com.kob.waveklinereader

/**
 * Multi-model support (v1.31).
 *
 * - Table 0x00 = ECU ID block. The app searches it for an ID string that is
 *   known from the tune-file collection (K58M101, K03S10A, ...) and shows it.
 * - Live-data tables are tried in this order: 0x17, then 0x11, then 0x10.
 *   Only 0x17 has a verified payload map; 0x11 / 0x10 are logged as hex.
 * - Table 0xD1 (O2 of the older ECU group) is logged as hex only.
 *
 * The model name is NOT guessed: a bike's model is only shown after the
 * user typed it in (tap the ECU box on the dashboard).
 */
object EcuProfile {
    /** Live-data tables, in the order they are tried. */
    val LIVE_TABLES = intArrayOf(0x17, 0x11, 0x10)

    const val TABLE_ECU_ID = 0x00
    const val TABLE_O2_OLD = 0xD1

    /** ID string inside the ECU, and the part codes that share it. */
    data class Family(val id: String, val codes: String)

    // From the tune-file collection (one row per .bin that has an ID string).
    val FAMILIES = listOf(
        Family("K58M101", "K3F-T01 / K3F-T41 / K58-TC2"),
        Family("K1MA101", "K1M-T01 / K2J-T01"),
        Family("K03S10A", "K03-H01 / K16-B61 / K20-T01 / KZV-A61"),
        Family("K03S203", "K26-B02 / K73-T32"),
        Family("K03S301", "K58-T81"),
        Family("K73K101", "K73-M62 / K73-T61"),
        Family("K76L102", "K76-T62"),
        Family("K26P102", "K0F-T61"),
        Family("K1TA101", "K1T-T01"),
        Family("H51L104A", "K3F-T61"),
        Family("KWWM404", "K16-901 / K16-H01 / K26-901 / KZL-C03"),
        Family("KWWM30D", "K03-T61 / KYZ-T03"),
        Family("KWWM30B", "KWW-643")
    )

    /**
     * @param hex     the whole table 0x00 payload as hex
     * @param idText  ID string found in the payload (known family, or the
     *                first readable run of letters/digits), null if none
     * @param prefix  first 3 payload bytes as hex (the "01 00 32" style group)
     * @param family  known family for idText, null if unknown
     */
    data class Info(
        val hex: String,
        val idText: String?,
        val prefix: String,
        val family: Family?
    ) {
        /** Key used to remember the model name the user typed. */
        val key: String get() = family?.id ?: idText ?: hex
    }

    fun parse(payload: ByteArray): Info {
        val hex = payload.joinToString(" ") { "%02X".format(it) }
        val ascii = String(CharArray(payload.size) { i ->
            val b = payload[i].toInt() and 0xFF
            if (b in 0x20..0x7E) b.toChar() else '|'
        })
        val family = FAMILIES.firstOrNull { ascii.contains(it.id) }
        val idText = family?.id
            ?: Regex("[A-Z0-9][A-Z0-9 \\-]{5,}").find(ascii)?.value?.trim()
        val prefix = payload.take(3).joinToString(" ") { "%02X".format(it) }
        return Info(hex, idText, prefix, family)
    }
}
