// @author kongweiguang
package com.nndesk.mobile.ui.console

import com.nndesk.mobile.bridge.DeviceReachability
import com.nndesk.mobile.bridge.FakeConsoleBridge
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-09 本机设备改名回归测试：
 * 1. 成功时用服务端返回的规范名称更新状态、草稿与「更多」本机只读条目；
 * 2. 失败时保留用户草稿并返回可读内联错误，绝不覆盖原名称。
 */
class LocalDeviceNameFormStateTest {

    @Test
    fun `rename success updates displayed canonical name and local more item`() = runBlocking {
        val bridge = FakeConsoleBridge()
        val initial = bridge.state.value.localDeviceName
        val form = LocalDeviceNameFormState(
            draft = "  我的新手机  ",
            authoritativeName = initial,
        ).startSubmit()
        assertTrue(form.submitting)
        assertFalse(form.canSubmit)

        val result = bridge.renameLocalDevice("  我的新手机  ")
        assertTrue(result.isSuccess)
        val canonical = result.getOrThrow()
        assertEquals("我的新手机", canonical)
        assertEquals("我的新手机", bridge.state.value.localDeviceName)
        val localInfo = bridge.state.value.moreDevices.single { it.isLocal }
        assertEquals("我的新手机", localInfo.name)

        val completed = form.completeSuccess(canonical)
        assertEquals("我的新手机", completed.draft)
        assertEquals("我的新手机", completed.authoritativeName)
        assertFalse(completed.submitting)
        assertNull(completed.errorMessage)
    }

    @Test
    fun `rename failure preserves draft and surfaces readable error`() = runBlocking {
        val bridge = FakeConsoleBridge()
        val originalName = bridge.state.value.localDeviceName
        bridge.forcedMutationError = "服务端拒绝：名称包含敏感词"
        val draft = "  待提交的新名称  "
        val form = LocalDeviceNameFormState(
            draft = draft,
            authoritativeName = originalName,
        ).startSubmit()

        val result = bridge.renameLocalDevice(draft)
        assertTrue(result.isFailure)
        val message = readableError(result.exceptionOrNull()!!)
        assertEquals("服务端拒绝：名称包含敏感词", message)
        assertEquals(originalName, bridge.state.value.localDeviceName)
        assertEquals(originalName, bridge.state.value.moreDevices.single { it.isLocal }.name)

        val failed = form.completeFailure(message)
        assertEquals(draft, failed.draft)
        assertEquals("服务端拒绝：名称包含敏感词", failed.errorMessage)
        assertFalse(failed.submitting)
    }

    @Test
    fun `blank local name is rejected without mutating state`() = runBlocking {
        val bridge = FakeConsoleBridge()
        val before = bridge.state.value
        val result = bridge.renameLocalDevice("   ")
        assertTrue(result.isFailure)
        assertEquals(before, bridge.state.value)
    }

    /** 64 个 Unicode 码点可提交，65 个必须保留草稿并显示内联错误，桥接层同步拒绝。 */
    @Test
    fun `local name form enforces 64 unicode code points with inline error`() = runBlocking {
        val exact = LocalDeviceNameFormState(draft = "机".repeat(64))
        assertTrue(exact.canSubmit)
        assertEquals(64, exact.characterCount)
        assertNull(exact.validationError)

        val tooLong = LocalDeviceNameFormState(draft = "机".repeat(65))
        assertFalse(tooLong.canSubmit)
        assertEquals("设备名称不能超过 64 个字符", tooLong.displayError)
        val rejected = tooLong.startSubmit()
        assertFalse(rejected.submitting)
        assertEquals("设备名称不能超过 64 个字符", rejected.errorMessage)
        assertEquals(65, rejected.characterCount)

        val bridge = FakeConsoleBridge()
        val before = bridge.state.value
        val result = bridge.renameLocalDevice("机".repeat(65))
        assertTrue(result.isFailure)
        assertEquals(before, bridge.state.value)
    }

    @Test
    fun `authoritative name sync never overwrites user draft`() {
        val editing = LocalDeviceNameFormState(
            draft = "手动输入中的名称",
            authoritativeName = "旧权威名称",
        )
        val refreshed = editing.withAuthoritativeName("新的权威名称")
        assertEquals("手动输入中的名称", refreshed.draft)
        assertEquals("新的权威名称", refreshed.authoritativeName)

        val untouched = LocalDeviceNameFormState(
            draft = "旧权威名称",
            authoritativeName = "旧权威名称",
        )
        assertEquals("新的权威名称", untouched.withAuthoritativeName("新的权威名称").draft)

        val initializing = LocalDeviceNameFormState(draft = "", authoritativeName = "")
        assertEquals("首次读取名称", initializing.withAuthoritativeName("首次读取名称").draft)
    }

    @Test
    fun `wol configuration uses validated port and device defaults`() = runBlocking {
        val bridge = FakeConsoleBridge()
        val target = bridge.state.value.devices.first { it.deviceId == "dev-mac-2" }
        val result = bridge.configureDeviceWol(
            deviceId = target.deviceId,
            macAddress = "AA:BB:CC:DD:EE:FF",
            broadcastAddr = "255.255.255.255",
            port = parseWolPortDraft("4789") ?: error("port should parse"),
        )
        assertEquals(com.nndesk.mobile.bridge.DeviceMutationResultUi.Success, result)
        val updated = bridge.state.value.devices.single { it.deviceId == target.deviceId }
        assertEquals(4789, updated.wolPort)
        assertEquals(DeviceReachability.ONLINE, updated.reachability)
    }
}
