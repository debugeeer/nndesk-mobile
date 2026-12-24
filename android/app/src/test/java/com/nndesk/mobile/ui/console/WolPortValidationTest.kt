// @author kongweiguang
package com.nndesk.mobile.ui.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-04 与删除确认文案回归测试。 */
class WolPortValidationTest {

    @Test
    fun `wol port validation rejects 0 65536 and non numeric inputs`() {
        val invalid = listOf("0", "65536", "-1", "abc", "9.5", "1e3", "99999999999999999999")
        for (raw in invalid) {
            assertNull("Expected invalid WoL port draft: $raw", parseWolPortDraft(raw))
        }
    }

    @Test
    fun `wol port validation accepts full valid range`() {
        assertEquals(1, parseWolPortDraft("1"))
        assertEquals(9, parseWolPortDraft("9"))
        assertEquals(4789, parseWolPortDraft(" 4789 "))
        assertEquals(65535, parseWolPortDraft("65535"))
        assertEquals(WOL_DEFAULT_PORT, parseWolPortDraft(""))
        assertEquals(WOL_DEFAULT_PORT, parseWolPortDraft("   "))
        assertEquals(WOL_PORT_RANGE_ERROR, "端口需为 1–65535 之间的整数")
    }

    @Test
    fun `wol port draft defaults to 9 when missing or invalid`() {
        assertEquals("9", defaultWolPortDraft(null))
        assertEquals("9", defaultWolPortDraft(0))
        assertEquals("9", defaultWolPortDraft(65536))
        assertEquals("9", defaultWolPortDraft(-1))
        assertEquals("9", defaultWolPortDraft(WOL_DEFAULT_PORT))
        assertEquals("4789", defaultWolPortDraft(4789))
        assertEquals("65535", defaultWolPortDraft(65535))
    }

    @Test
    fun `delete confirmation explains durable host unbinding without auto resync promise`() {
        assertEquals(
            "删除后将从当前账号的所有设备列表移除，如需恢复请在目标电脑上重新绑定。",
            DELETE_DEVICE_TOMBSTONE_MESSAGE,
        )
        assertTrue(DELETE_DEVICE_TOMBSTONE_MESSAGE.contains("当前账号的所有设备列表"))
        assertTrue(DELETE_DEVICE_TOMBSTONE_MESSAGE.contains("重新绑定"))
        assertFalse(DELETE_DEVICE_TOMBSTONE_MESSAGE.contains("自动"))
        assertFalse(DELETE_DEVICE_TOMBSTONE_MESSAGE.contains("同步"))
        assertTrue(DELETE_LOCAL_DEVICE_MESSAGE.contains("仅从本机保存的设备列表移除"))
        assertTrue(DELETE_LOCAL_DEVICE_MESSAGE.contains("不会解绑服务端账号或目标电脑"))
        assertFalse(DELETE_LOCAL_DEVICE_MESSAGE.contains("当前账号的所有设备列表"))
    }
}
