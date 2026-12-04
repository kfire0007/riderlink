package com.riderlink.intercom.ui

import android.graphics.Bitmap
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.riderlink.intercom.R
import com.riderlink.intercom.databinding.SheetInviteBinding
import com.riderlink.intercom.ride.LinkKind
import com.riderlink.intercom.ride.NetworkKind
import com.riderlink.intercom.ride.RideState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Host's **Invite** sheet in a Group ride (spec 8.4, ticket 03): the same invite as the pairing
 * screen, over the ride screen. Tabs Android / iPhone / Code, always opening on Android. When the
 * ride is full it says how to make room instead. [update] keeps it current and reports when a new
 * rider linked, so the ride screen can close it. Main thread only.
 */
class InviteSheet(private val activity: AppCompatActivity) {
    private val binding = SheetInviteBinding.inflate(activity.layoutInflater)
    private val dialog = BottomSheetDialog(activity).apply {
        setContentView(binding.root)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
    }
    private var tab = InviteTab.ANDROID
    private var iphoneStep2 = false
    private var ride: RideState? = null
    private var linkedWhenOpened = 0
    private val qrCache = HashMap<String, Bitmap>(4)
    private var qrJob: Job? = null
    private var currentQrContent: String? = null

    val isShowing: Boolean get() = dialog.isShowing

    init {
        binding.toggleInviteTab.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            tab = when (id) {
                R.id.btnInviteIphone -> InviteTab.IPHONE
                R.id.btnInviteCode -> InviteTab.CODE
                else -> InviteTab.ANDROID
            }
            iphoneStep2 = false
            render()
        }
        binding.btnInviteStep.setOnClickListener { iphoneStep2 = !iphoneStep2; render() }
        binding.btnInviteClose.setOnClickListener { dialog.dismiss() }
    }

    /** Opens on the Android tab with [state]'s invitation. */
    fun show(state: RideState) {
        tab = InviteTab.ANDROID
        iphoneStep2 = false
        binding.toggleInviteTab.check(R.id.btnInviteAndroid)
        ride = state
        linkedWhenOpened = linkedCount(state)
        render()
        dialog.show()
    }

    /** A new [state]: redraws, and returns true if a new rider linked since the sheet opened. */
    fun update(state: RideState): Boolean {
        val before = ride
        ride = state
        if (!dialog.isShowing) return false
        if (before?.invitation != state.invitation || before?.links != state.links) render()
        val now = linkedCount(state)
        if (now < linkedWhenOpened) linkedWhenOpened = now // someone left: count joins from here
        return now > linkedWhenOpened
    }

    fun dismiss() = dialog.dismiss()

    private fun linkedCount(s: RideState) = s.links.count { it.status == com.riderlink.intercom.ride.LinkStatus.LINKED }

    private fun render() {
        val s = ride ?: return
        val qr = s.invitation?.toQrPayload()
        val android = s.links.count { it.kind == LinkKind.ANDROID }
        val iphone = s.links.any { it.kind == LinkKind.SAFARI }
        if (qr == null || InviteContent.isFull(android, iphone)) {
            binding.toggleInviteTab.visibility = View.GONE
            binding.frameInviteQr.visibility = View.GONE
            binding.txtInviteCode.visibility = View.GONE
            binding.btnInviteStep.visibility = View.GONE
            binding.txtInviteCaption.text = if (qr == null) activity.getString(R.string.invite_unavailable) else InviteContent.FULL_MESSAGE
            return
        }
        binding.toggleInviteTab.visibility = View.VISIBLE
        val v = InviteContent.view(tab, qr, s.networkKind == NetworkKind.SHARED_WIFI, android, iphone, iphoneStep2)
        binding.txtInviteCaption.text = v.caption
        binding.txtInviteCode.visibility = if (v.code != null) View.VISIBLE else View.GONE
        binding.txtInviteCode.text = v.code
        binding.btnInviteStep.visibility = if (v.hasSecondStep) View.VISIBLE else View.GONE
        binding.btnInviteStep.setText(if (iphoneStep2) R.string.invite_back_to_step1 else R.string.invite_step2)
        val content = v.qr
        binding.frameInviteQr.visibility = if (content != null) View.VISIBLE else View.GONE
        if (content != null) {
            drawQr(content)
        } else {
            currentQrContent = null
            qrJob?.cancel()
        }
    }

    private fun drawQr(content: String) {
        currentQrContent = content
        qrJob?.cancel()
        qrCache[content]?.let { binding.imgInviteQr.setImageBitmap(it); return }
        binding.imgInviteQr.setImageDrawable(null)
        qrJob = activity.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { QrBitmapGenerator.generate(content) }
            qrCache[content] = bmp
            if (currentQrContent == content && binding.frameInviteQr.visibility == View.VISIBLE) {
                binding.imgInviteQr.setImageBitmap(bmp)
            }
        }
    }
}
