package com.riderlink.intercom.ui

import com.riderlink.intercom.protocol.QrPayload
import com.riderlink.intercom.protocol.SessionToken

/** The Invite sheet's tabs (spec 8.4, ticket 03), in order; it always opens on [ANDROID]. */
enum class InviteTab { ANDROID, IPHONE, CODE }

/**
 * What one tab of the Invite sheet shows, worked out from the ride (pure, so it's tested on the
 * desktop): the QR to draw (null for none), the line under it, and whether an iPhone "step 2" exists.
 */
data class InviteView(
    val qr: String?,
    val caption: String,
    /** iPhone on a Hotspot: the sheet offers step 2 (the Safari link) after step 1 (the Wi-Fi). */
    val hasSecondStep: Boolean = false,
    /** The code tab's big 4-digit code. */
    val code: String? = null
)

object InviteContent {
    const val MAX_ANDROID = 9

    /**
     * [androidRiders] and [hasIphone] count who is in the ride now; [shared] is Shared Wi-Fi rather
     * than this phone's Hotspot; [iphoneStep2] picks the second iPhone step.
     */
    fun view(
        tab: InviteTab,
        qr: QrPayload,
        shared: Boolean,
        androidRiders: Int,
        hasIphone: Boolean,
        iphoneStep2: Boolean = false
    ): InviteView {
        val androidFull = androidRiders >= MAX_ANDROID
        return when (tab) {
            InviteTab.ANDROID -> when {
                androidFull -> InviteView(null, "No room for another Android phone: there are already $MAX_ANDROID. " +
                    "Tap a rider in the list to remove them and make room.")
                shared -> InviteView(qr.encode(), "In RiderLink tap Join and scan this. They must be on the same Wi-Fi as you.")
                else -> InviteView(qr.encode(), "In RiderLink tap Join and scan this. It joins this phone's Wi-Fi by itself.")
            }
            InviteTab.IPHONE -> when {
                hasIphone -> InviteView(null, "An iPhone is already in the ride (one at a time).")
                shared -> InviteView(qr.toIosWebUrl(), "On the same Wi-Fi as you: scan with the iPhone Camera, open it in Safari, tap Join voice.")
                !iphoneStep2 -> InviteView(qr.toStandardWifiQr(), "Step 1: scan with the iPhone Camera and tap Join Network. Then step 2.", hasSecondStep = true)
                else -> InviteView(qr.toIosWebUrl(), "Step 2: scan again to open Safari, then tap Join voice.", hasSecondStep = true)
            }
            InviteTab.CODE -> InviteView(
                null,
                "In RiderLink tap Join, then type the code. Host ${qr.hostIp}:${qr.udpPort}" +
                    if (shared) "" else "\nWi-Fi: ${qr.ssid}",
                code = SessionToken.format(qr.sessionToken)
            )
        }
    }

    /** The whole ride is full: 9 Android phones and an iPhone. The sheet then shows only [FULL_MESSAGE]. */
    fun isFull(androidRiders: Int, hasIphone: Boolean): Boolean = androidRiders >= MAX_ANDROID && hasIphone

    const val FULL_MESSAGE = "The group is full. Tap a rider in the list to remove them and make room."
}
