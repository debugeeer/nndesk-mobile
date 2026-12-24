// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.bridge.RustCoreMappers.toCoreSettings
import com.nndesk.mobile.bridge.RustCoreMappers.toUiAccount
import com.nndesk.mobile.core.MobileAccountSnapshot
import com.nndesk.mobile.core.MobileThemeMode
import com.nndesk.mobile.theme.NnDeskThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P0-09 本机设备名与账号快照回归测试：
 * 1. 保存主题/偏好时必须沿用内核/状态中的权威设备名，不能被厂商与型号覆盖；
 * 2. 401 过期提示在后续未登录快照合并时保持可见，登录成功后才清除。
 */
class DeviceNameSettingsTest {

    @Test
    fun `saving unrelated preferences preserves authoritative device name`() {
        // 内核已有用户改名结果时，即使旧状态或厂商型号不同也必须优先内核权威名称。
        assertEquals(
            "Studio Phone",
            resolveSettingsDeviceName(
                coreDeviceName = "  Studio Phone  ",
                stateDeviceName = "Google Pixel 9 Pro",
            ),
        )
        // 内核暂空时回退状态中的已加载名称。
        assertEquals(
            "Saved Local Name",
            resolveSettingsDeviceName(
                coreDeviceName = "   ",
                stateDeviceName = " Saved Local Name ",
            ),
        )
        // 两端都空时才回退内核默认名称。
        assertEquals("nnDesk Android", resolveSettingsDeviceName("", "   "))

        val preferences = MobilePreferencesUi(
            themeMode = NnDeskThemeMode.DARK,
            reduceMotion = true,
            defaultLandscape = false,
        )
        val settings = preferences.toCoreSettings(
            resolveSettingsDeviceName("Studio Phone", "制造商 型号"),
        )
        assertEquals("Studio Phone", settings.deviceName)
        assertEquals(MobileThemeMode.DARK, settings.themeMode)
        assertEquals(false, settings.defaultLandscape)
    }

    @Test
    fun `expired notice survives unsigned snapshot refresh and clears when signed in again`() {
        val expiredState = AccountStateUi(
            loggedIn = false,
            serverUrl = "https://account.example.com",
            errorMessage = SESSION_EXPIRED_NOTICE,
        )
        val signedOutSnapshot = MobileAccountSnapshot(
            false, "", "", "", 0, null, null, null,
        )
        val mergedSignedOut = signedOutSnapshot.toUiAccount(expiredState)
        assertFalse(mergedSignedOut.loggedIn)
        assertEquals(SESSION_EXPIRED_NOTICE, mergedSignedOut.errorMessage)
        assertEquals("https://account.example.com", mergedSignedOut.serverUrl)

        val signedInSnapshot = MobileAccountSnapshot(
            true, "kong", "https://account.example.com", "已同步 1 台电脑", 1, 1_733_500_000L, null, null,
        )
        val mergedSignedIn = signedInSnapshot.toUiAccount(mergedSignedOut)
        assertEquals(true, mergedSignedIn.loggedIn)
        assertNull(mergedSignedIn.errorMessage)
    }
}
