package com.z63.sync

import com.z63.sync.ptp.LiveView
import com.z63.sync.ptp.Ptp
import com.z63.sync.sync.refusalHint
import org.junit.Assert.assertEquals
import org.junit.Test

class RefusalHintTest {
    private val denied = LiveView.Refused(Ptp.RC_ACCESS_DENIED, "相机拒绝拍摄（AccessDenied）")

    @Test fun videoModeIsNamed() {
        assertEquals("相机拒绝拍摄：画面是 16:9，相机可能在视频档，请拨到拍照档", refusalHint(denied, 3984, 2240))
    }

    @Test fun otherCasesKeepTheMessage() {
        assertEquals(denied.message, refusalHint(denied, 6048, 4032))
        assertEquals(denied.message, refusalHint(denied, 0, 0))
        val busy = LiveView.Refused(Ptp.RC_DEVICE_BUSY, "相机拒绝拍摄（DeviceBusy）")
        assertEquals(busy.message, refusalHint(busy, 3984, 2240))
    }
}
