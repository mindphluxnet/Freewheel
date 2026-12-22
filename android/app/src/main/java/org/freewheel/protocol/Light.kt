package org.freewheel.protocol

/**
 * Bike lights of the newer generation (VS1200S, VS1800S, TL50, …): service 106
 * ("BLE light") on the FIRST channel, same 20-byte frames as the bike computer.
 * The payload is a blt_message_format with service/operation/sub-service in
 * fields 1–3 and the data in one further field. See docs/PROTOCOL.md.
 */
object Light {
    const val SERVICE = 106

    const val OP_SET = 1
    const val OP_GET = 2

    // sub-services (header byte 2, payload field 3)
    const val SUB_MODES = 1
    const val SUB_MODE = 2
    const val SUB_SMART_CONFIG = 4
    const val SUB_LEFT_TIME = 5
    const val SUB_BATTERY = 6

    /** Names of the lights that speak the older service-105 protocol (not supported). */
    private val OLD_GENERATION = setOf("TL30", "VS1200", "VS800")

    /** Advertised names of iGPSPORT lights: front VS…, rear TL…/SR…; "_U" = update mode. */
    private val NAME = Regex("^(VS|TL|SR)\\d.*", RegexOption.IGNORE_CASE)

    fun isLight(name: String) = NAME.matches(name)
    fun isSupported(name: String) = isLight(name) && name !in OLD_GENERATION && !isInUpdateMode(name)

    /** The light's boot loader (Goodix DFU) advertises the model name plus "_U". */
    fun isInUpdateMode(name: String) = name.endsWith("_U")

    fun getRequest(sub: Int): ByteArray = request(OP_GET, sub) {}

    fun setModeRequest(mode: Int): ByteArray = request(OP_SET, SUB_MODE) { message(13) { int(1, mode) } }

    fun setSmartConfigRequest(c: SmartConfig): ByteArray = request(OP_SET, SUB_SMART_CONFIG) {
        message(10) {
            int(1, c.config)
            int(2, c.status)
            c.userData?.let { d -> message(3) { int(1, d) } }
        }
    }

    private fun request(op: Int, sub: Int, body: PbWriter.() -> Unit): ByteArray =
        Frame.build(SERVICE, sub, op, pb { int(1, SERVICE); int(2, op); int(3, sub); body() })

    /** Answer to a GET; the light sends sub 0xFF for sub-service 0, which is not used here. */
    fun isAnswer(h: FrameHeader, sub: Int) =
        h.kind == Frame.KIND_DATA && h.service == SERVICE && h.op == OP_GET && h.sub == sub

    fun isSetResult(h: FrameHeader, sub: Int) =
        h.kind == Frame.KIND_RESULT && h.service == SERVICE && h.op == OP_SET && h.sub == sub

    /** Pushed when the mode changes (also by the button on the light); the new mode is in byte 7. */
    fun isModePush(h: FrameHeader) =
        h.kind == Frame.KIND_REQUEST && h.service == SERVICE && h.sub == SUB_MODE

    fun parseModes(payload: ByteArray): List<LightMode> = PbMessage.decode(payload).messages(6).map {
        LightMode(mode = it.int(1), custom = it.int(2) == 1, enabled = it.int(3) != 0)
    }

    fun parseMode(payload: ByteArray): Int = PbMessage.decode(payload).message(13).int(1)

    fun parseSmartConfigs(payload: ByteArray): List<SmartConfig> = PbMessage.decode(payload).messages(9).map {
        SmartConfig(
            config = it.int(1),
            status = it.int(2),
            userData = if (it.has(3)) it.message(3).long(1) else null,
        )
    }

    /** Remaining light time as the light reports it (unit not confirmed; 0 while charging?). */
    fun parseLeftTime(payload: ByteArray): Long = PbMessage.decode(payload).message(14).long(1)

    fun parseBattery(payload: ByteArray): Int = PbMessage.decode(payload).message(15).int(13)
}

/** One light mode as reported by the light (BLE_LIGHT_MODE numbers, see [LightModes]). */
data class LightMode(val mode: Int, val custom: Boolean, val enabled: Boolean)

/**
 * One "smart" function and its state: [status] 0 off, 1 on, 2 follows the bike
 * computer; [userData] e.g. a waiting time in seconds.
 */
data class SmartConfig(val config: Int, val status: Int, val userData: Long?) {
    val isOn: Boolean get() = status != STATUS_OFF

    companion object {
        const val STATUS_OFF = 0
        const val STATUS_ON = 1
        const val STATUS_FOLLOW = 2

        // BLE_LIGHT_CONFIG_SUP
        const val BRAKE_LIGHT = 2
        const val AUTO_LIGHT = 3
        const val AUTO_SLEEP = 4
        const val SYNC_OFF = 5
        const val TEAM_RIDE = 6
        const val LUMEN_VARY = 9
        const val AUTO_LOW = 13
        const val AUTO_LOWBAT = 15
        const val KNOCK_TRANS = 17
    }
}

object LightModes {
    const val OFF = 0
    const val HIGH = 1
    const val MID = 2
    const val LOW = 3
    const val HIGH_BLINK = 4
    const val LOW_BLINK = 5
    const val GRADIENT = 6
    const val HBEAM_HIGH = 7
    const val HBEAM_MID = 8
    const val HBEAM_LOW = 9
    const val LBEAM_HIGH = 10
    const val LBEAM_MID = 11
    const val LBEAM_LOW = 12
    const val ROTATION = 13
    const val LEFT_TURN = 14
    const val RIGHT_TURN = 15
    const val SUPERHIGH = 16
    const val SOS = 17
    const val COMET = 18
    const val WATERFALL = 19
    const val PINWHEEL = 20
    const val SPECIAL_FIRST = 32
    const val CUSTOM_FIRST = 64
}
