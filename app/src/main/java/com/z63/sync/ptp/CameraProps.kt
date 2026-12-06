package com.z63.sync.ptp

/**
 * A device property as GetDevicePropDesc (0x1014) describes it. Signed types are sign-extended;
 * [values] is the enumeration (or the expanded range), empty when the camera gives no list.
 */
data class PropDesc(
    val code: Int,
    val type: Int,
    val writable: Boolean,
    val current: Long,
    val values: List<Long>,
    /** 0 = none, 1 = range, 2 = enumeration. */
    val form: Int,
) {
    companion object {
        fun size(type: Int) = when (type) { 1, 2 -> 1; 3, 4 -> 2; 5, 6 -> 4; 7, 8 -> 8; else -> 0 }

        /** Null for string and array properties. */
        fun parse(d: ByteArray): PropDesc? {
            val r = PtpReader(d)
            val code = r.u16()
            val type = r.u16()
            if (size(type) == 0) return null
            val writable = r.u8() == 1
            read(r, type) // factory default
            val current = read(r, type)
            val form = if (r.remaining > 0) r.u8() else 0
            val values = when (form) {
                1 -> {
                    val min = read(r, type)
                    val max = read(r, type)
                    val step = read(r, type)
                    if (step <= 0 || max < min || (max - min) / step > 400) emptyList()
                    else generateSequence(min) { it + step }.takeWhile { it <= max }.toList()
                }
                2 -> List(r.u16()) { read(r, type) }
                else -> emptyList()
            }
            return PropDesc(code, type, writable, current, values, form)
        }

        private fun read(r: PtpReader, type: Int): Long = when (type) {
            1 -> r.u8().toByte().toLong()
            2 -> r.u8().toLong()
            3 -> r.u16().toShort().toLong()
            4 -> r.u16().toLong()
            5 -> r.u32().toLong()
            6 -> r.u32L()
            else -> r.u64()
        }

        /** Little-endian value of [type] for SetDevicePropValue. */
        fun encode(type: Int, v: Long): ByteArray = PtpWriter().apply {
            when (size(type)) {
                1 -> u8(v.toInt())
                2 -> u16(v.toInt())
                4 -> u32(v.toInt())
                else -> u64(v)
            }
        }.toByteArray()
    }
}

/**
 * Shooting settings the remote tab offers. [codes] are tried in order; the first the camera
 * describes is used (Nikon's 0xD100 shutter speed before the standard 0x500D).
 */
enum class Control(val label: String, val codes: List<Int>) {
    SHUTTER("快门", listOf(0xD100, 0x500D)),
    APERTURE("光圈", listOf(0x5007)),
    ISO("ISO", listOf(0x500F)),
    AUTO_ISO("自动 ISO", listOf(0xD054, 0xD16A)),
    EV("亮度", listOf(0x5010)),
    WB("白平衡", listOf(0x5005)),
    FOCUS("对焦模式", listOf(0x500A));

    /** Short text for a value of property [code]. */
    fun format(code: Int, v: Long): String = when (this) {
        SHUTTER -> (if (code == 0xD100) LiveView.shutterNikon(v) else LiveView.shutterStd(v)) ?: "—"
        APERTURE -> if (v > 0) "F" + fnum(v) else "—"
        ISO -> when {
            v in 1..0xFFFE || v > 0xFFFF -> v.toString()
            else -> "—"
        }
        AUTO_ISO -> if (v != 0L) "开" else "关"
        EV -> {
            // Whole stops without a decimal ("+1"), thirds and halves with one ("+1.3").
            val tenths = Math.round(v / 100.0)
            when {
                tenths == 0L -> "±0"
                tenths % 10 == 0L -> (if (tenths > 0) "+" else "-") + Math.abs(tenths / 10)
                else -> (if (tenths > 0) "+" else "-") + "%d.%d".format(Math.abs(tenths) / 10, Math.abs(tenths) % 10)
            }
        }
        WB -> WB_NAMES[v.toInt()] ?: "0x%X".format(v)
        FOCUS -> FOCUS_NAMES[v.toInt()] ?: "0x%X".format(v)
    }

    /** A whole stop: drawn as a long tick with its number on the dial, and felt as a firmer tick. */
    fun major(code: Int, v: Long): Boolean = when (this) {
        EV -> (Math.abs(v) % 1000).let { it <= 20 || it >= 980 }
        APERTURE -> v in FULL_APERTURES
        ISO -> v in FULL_ISO
        SHUTTER -> format(code, v) in FULL_SHUTTER
        else -> true
    }

    /** One plain line shown under the value list. */
    val hint: String
        get() = when (this) {
            EV -> "＋ 更亮，－ 更暗（曝光补偿）。长按可恢复 ±0"
            ISO -> "数值越大画面越亮，但噪点越多。选“自动”让相机决定"
            APERTURE -> "F 后面的数字越小，背景越虚、进光越多"
            SHUTTER -> "越快越能定格动作；越慢越亮，但手抖容易糊"
            WB -> "画面偏黄或偏蓝时换一个试试，平时用“自动”。长按可恢复自动"
            AUTO_ISO, FOCUS -> ""
        }

    /**
     * What a long press returns to: the value nearest ±0 for brightness, auto for white balance.
     * Null when there is nothing to return to (ISO goes back to auto ISO instead).
     */
    fun resetValue(values: List<Long>): Long? = when (this) {
        EV -> values.minByOrNull { Math.abs(it) } ?: 0L
        WB -> listOf(2L, 0x8016L).firstOrNull { it in values }
        else -> null
    }

    /** Why this cannot be changed in exposure program [mode], for a locked tile. */
    fun lockedReason(mode: Int?): String? =
        if (allowedIn(mode) || mode == null) null
        else "相机在 ${modeName(mode)} 档，${label}由相机自动决定"

    /**
     * False when exposure program [mode] (0x500E) is known to fix this: shutter speed in P, A and
     * the auto and scene modes, aperture in P, S and those. Other modes (U1 to U3, unknown) are
     * left to the camera.
     */
    fun allowedIn(mode: Int?): Boolean = when {
        mode == null -> true
        this == SHUTTER -> mode != MODE_P && mode != MODE_A && mode !in SCENES
        this == APERTURE -> mode != MODE_P && mode != MODE_S && mode !in SCENES
        else -> true
    }

    /**
     * Values worth offering in the picker. Bulb and time need a second release the remote does
     * not send, so they are left out (still shown when the camera is already set to one).
     */
    fun offered(code: Int, values: List<Long>): List<Long> =
        if (this == SHUTTER) values.filter { it != 0xFFFFFFFFL && !(code == 0xD100 && it == 0xFFFFFFFDL) } else values

    companion object {
        const val DPC_MODE = 0x500E
        const val MODE_M = 1
        const val MODE_P = 2
        const val MODE_A = 3
        const val MODE_S = 4
        /** Nikon AUTO and scene modes. */
        private val SCENES = 0x8010..0x8018

        fun modeName(mode: Int): String = MODES[mode] ?: "0x%X".format(mode)

        private val MODES = mapOf(
            1 to "M", 2 to "P", 3 to "A", 4 to "S", 0x8010 to "AUTO", 0x8018 to "AUTO",
            0x8050 to "U1", 0x8051 to "U2", 0x8052 to "U3",
        )

        private val WB_NAMES = mapOf(
            1 to "手动", 2 to "自动", 4 to "晴天", 5 to "荧光灯", 6 to "白炽灯", 7 to "闪光灯",
            0x8010 to "阴天", 0x8011 to "背阴", 0x8012 to "色温", 0x8013 to "手动预设", 0x8014 to "关",
            0x8015 to "闪光灯", 0x8016 to "自然光自动",
        )

        private val FOCUS_NAMES = mapOf(
            1 to "MF", 2 to "AF", 0x8010 to "AF-S", 0x8011 to "AF-C", 0x8012 to "AF-A", 0x8013 to "AF-F",
        )

        private val FULL_APERTURES = setOf(100L, 140L, 200L, 280L, 400L, 560L, 800L, 1100L, 1600L, 2200L, 3200L, 4500L, 6400L)
        private val FULL_ISO = (0..13).map { 50L shl it }.toSet()
        private val FULL_SHUTTER = setOf(
            "1/32000", "1/16000", "1/8000", "1/4000", "1/2000", "1/1000", "1/500", "1/250", "1/125", "1/60",
            "1/30", "1/15", "1/8", "1/4", "1/2", "1\"", "2\"", "4\"", "8\"", "15\"", "30\"", "60\"", "120\"",
            "240\"", "480\"", "900\"",
        )

        /** f-number in hundredths: 280 → 2.8, 1100 → 11, 95 → 0.95. */
        private fun fnum(v: Long): String = when {
            v % 100 == 0L -> (v / 100).toString()
            v % 10 == 0L -> "%d.%d".format(v / 100, v % 100 / 10)
            else -> "%d.%02d".format(v / 100, v % 100)
        }
    }
}
