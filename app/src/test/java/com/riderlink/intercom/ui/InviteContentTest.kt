package com.riderlink.intercom.ui

import com.riderlink.intercom.protocol.QrPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteContentTest {
    private val qr = QrPayload("AndroidShare_1234", "secretpass", "10.54.108.144", 49152, 4321)

    @Test
    fun androidShowsTheRiderLinkQr_withAHintForTheNetwork() {
        val hotspot = InviteContent.view(InviteTab.ANDROID, qr, shared = false, androidRiders = 2, hasIphone = false)
        assertEquals(qr.encode(), hotspot.qr)
        assertTrue(hotspot.caption.contains("joins this phone's Wi-Fi"))
        val shared = InviteContent.view(InviteTab.ANDROID, qr, shared = true, androidRiders = 2, hasIphone = false)
        assertTrue(shared.caption.contains("same Wi-Fi as you"))
    }

    @Test
    fun iphoneOnAHotspotIsTwoSteps_wifiThenSafari() {
        val step1 = InviteContent.view(InviteTab.IPHONE, qr, shared = false, androidRiders = 1, hasIphone = false)
        assertEquals(qr.toStandardWifiQr(), step1.qr)
        assertTrue(step1.hasSecondStep)
        val step2 = InviteContent.view(InviteTab.IPHONE, qr, shared = false, androidRiders = 1, hasIphone = false, iphoneStep2 = true)
        assertEquals(qr.toIosWebUrl(), step2.qr)
    }

    @Test
    fun iphoneOnSharedWifiGoesStraightToSafari() {
        val v = InviteContent.view(InviteTab.IPHONE, qr, shared = true, androidRiders = 1, hasIphone = false)
        assertEquals(qr.toIosWebUrl(), v.qr)
        assertFalse(v.hasSecondStep)
    }

    @Test
    fun aSecondIphoneIsTold_oneAtATime() {
        val v = InviteContent.view(InviteTab.IPHONE, qr, shared = false, androidRiders = 1, hasIphone = true)
        assertNull(v.qr)
        assertTrue(v.caption.contains("one at a time"))
    }

    @Test
    fun theCodeTabShowsTheCodeAndAddress_andTheHotspotNameOnlyOnAHotspot() {
        val hotspot = InviteContent.view(InviteTab.CODE, qr, shared = false, androidRiders = 1, hasIphone = false)
        assertEquals("4321", hotspot.code)
        assertTrue(hotspot.caption.contains("10.54.108.144:49152"))
        assertTrue(hotspot.caption.contains("AndroidShare_1234"))
        val shared = InviteContent.view(InviteTab.CODE, qr, shared = true, androidRiders = 1, hasIphone = false)
        assertFalse(shared.caption.contains("AndroidShare_1234"))
    }

    @Test
    fun nineAndroidPhones_leaveRoomOnlyForAnIphone_andWithOneTheGroupIsFull() {
        val android = InviteContent.view(InviteTab.ANDROID, qr, shared = false, androidRiders = 9, hasIphone = false)
        assertNull(android.qr)
        assertTrue(android.caption.contains("No room for another Android phone"))
        assertFalse(InviteContent.isFull(9, hasIphone = false))
        assertTrue(InviteContent.isFull(9, hasIphone = true))
        assertFalse(InviteContent.isFull(3, hasIphone = true))
    }
}
