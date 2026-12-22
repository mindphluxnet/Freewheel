package org.freewheel.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Byte vectors from a VS1200S (poc/light.py, 2026-12-22). */
class LightTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test
    fun getCurrentModeRequest() {
        assertEquals("016a02ff02ffff00065c01ffffffffffffffff72086a10021802", Light.getRequest(Light.SUB_MODE).hex())
    }

    @Test
    fun getModesRequest() {
        assertEquals("016a01ff02ffff0006be01ffffffffffffffff65086a10021801", Light.getRequest(Light.SUB_MODES).hex())
    }

    @Test
    fun setModeRequest() {
        assertEquals("016a02ff01ffff000a8301ffffffffffffffff23086a100118026a020802", Light.setModeRequest(2).hex())
    }

    @Test
    fun setResultAndModePush() {
        val result = FrameHeader.parse(hex("026a02ff01ffff00ffffffffffffffffffffffd3"))!!
        assertTrue(Light.isSetResult(result, Light.SUB_MODE))
        assertEquals(0, result.result)
        val push = FrameHeader.parse(hex("036a02ff01ffff02ffffffffffffffffffffffda"))!!
        assertTrue(Light.isModePush(push))
        assertEquals(2, push.result)
        // the light also pushes on service 107; that is not a mode change of this protocol
        assertFalse(Light.isModePush(FrameHeader.parse(hex("036b03ff01ffff03ffffffffffffffffffffffff"))!!))
    }

    @Test
    fun parseModes() {
        val payload = pb {
            int(1, 106); int(2, 2); int(3, 1)
            message(6) { int(1, 2); int(3, 1); message(4) {} }
            message(6) { int(1, 1); int(3, 1) }
            message(6) { int(1, 64); int(2, 1); int(3, 1) }
            message(6) { int(1, 5) }
        }
        assertEquals(
            listOf(LightMode(2, false, true), LightMode(1, false, true), LightMode(64, true, true), LightMode(5, false, false)),
            Light.parseModes(payload),
        )
    }

    @Test
    fun parseModeAndBattery() {
        assertEquals(1, Light.parseMode(pb { int(1, 106); int(2, 2); int(3, 2); message(13) { int(1, 1) } }))
        assertEquals(0, Light.parseMode(pb { int(1, 106); int(2, 2); int(3, 2); message(13) {} }))
        assertEquals(87, Light.parseBattery(pb { int(1, 106); int(2, 2); int(3, 6); message(15) { int(13, 87) } }))
    }

    @Test
    fun smartConfigRoundTrip() {
        val payload = pb {
            int(1, 106); int(2, 2); int(3, 4)
            message(9) { int(1, 5) }
            message(9) { int(1, 3); int(2, 1) }
            message(9) { int(1, 4); int(2, 1); message(3) { int(1, 120) } }
        }
        val cfgs = Light.parseSmartConfigs(payload)
        assertEquals(
            listOf(SmartConfig(5, 0, null), SmartConfig(3, 1, null), SmartConfig(4, 1, 120)),
            cfgs,
        )
        val req = Light.setSmartConfigRequest(SmartConfig(SmartConfig.AUTO_SLEEP, SmartConfig.STATUS_ON, 300))
        val h = FrameHeader.parse(req)!!
        assertEquals(106, h.service); assertEquals(4, h.sub); assertEquals(1, h.op)
        val set = PbMessage.decode(req, Frame.HEADER_SIZE).message(10)
        assertEquals(4, set.int(1)); assertEquals(1, set.int(2)); assertEquals(300L, set.message(3).long(1))
    }

    @Test
    fun names() {
        assertTrue(Light.isSupported("VS1200S"))
        assertTrue(Light.isSupported("TL50"))
        assertFalse(Light.isSupported("TL50_U"))
        assertTrue(Light.isInUpdateMode("TL50_U"))
        assertFalse(Light.isSupported("TL30"))
        assertTrue(Light.isLight("TL30"))
        assertFalse(Light.isLight("BSC300T"))
        assertFalse(Light.isLight("VANRYSEL-HT-1c50"))
    }
}
