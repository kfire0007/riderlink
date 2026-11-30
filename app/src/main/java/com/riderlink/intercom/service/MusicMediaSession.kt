package com.riderlink.intercom.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.riderlink.intercom.AppLog
import com.riderlink.intercom.R
import com.riderlink.intercom.music.HostMusicPlayer
import com.riderlink.intercom.music.MusicProgress
import com.riderlink.intercom.music.MusicState
import com.riderlink.intercom.ride.RideRole
import com.riderlink.intercom.ride.RideState
import com.riderlink.intercom.ui.RideActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Lock-screen and notification controls for the Host's group music: a media-style "Group music"
 * notification (title, "Song 3 of 14", previous / play-pause / next) backed by a [MediaSession], shown
 * only while this phone hosts a live ride and the queue isn't empty. The controls call [HostMusicPlayer].
 *
 * **It never takes the headset's buttons from [HardwareButtonController].** Android sends media keys to
 * one session of the app that played audio last; among an app's sessions it picks the first whose
 * PlaybackState matches whether the app is playing audio, else the highest in its stack, and a session
 * only rises in that stack when it enters an active state such as PLAYING. During a ride the voice call
 * is always playing, so the button session (always PLAYING, and above this one) is the match. This
 * session therefore never reports an active state: it stays PAUSED, with play/pause as a custom action
 * whose icon follows the player. If a media key ever reaches it anyway, it is dropped, never used as
 * music control. It also requests no audio focus, plays nothing and leaves audio routing alone.
 */
class MusicMediaSession(
    context: Context,
    private val ride: StateFlow<RideState>,
    private val music: HostMusicPlayer,
    private val scope: CoroutineScope
) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    private var started = false
    private var session: MediaSession? = null
    private var receiverRegistered = false

    /** What is shown now; null while there's nothing to show. */
    private var content: MusicSessionContent? = null

    /** The song's position, whole seconds, so the lock screen is refreshed about once a second. */
    private var progress = MusicProgress()

    fun start() {
        if (started) return
        started = true
        createChannel()
        // A process that died mid-ride may have left the notification behind; its buttons are dead.
        manager.cancel(NOTIFICATION_ID)
        scope.launch {
            // The Ride's state changes many times a second; redraw only when what we show changes.
            combine(ride, music.state) { r, m -> MusicSessionContent.of(r, m) }
                .distinctUntilChanged()
                .collect(::show)
        }
        scope.launch {
            music.progress
                .map { MusicProgress(it.positionMs / 1000 * 1000, it.durationMs) }
                .distinctUntilChanged()
                .collect { p ->
                    val durationChanged = p.durationMs != progress.durationMs
                    progress = p
                    val s = session ?: return@collect
                    val c = content ?: return@collect
                    if (durationChanged) s.setMetadata(metadata(c))
                    s.setPlaybackState(playbackState(c))
                }
        }
    }

    private fun show(c: MusicSessionContent?) {
        if (c == null) {
            hide()
            return
        }
        content = c
        val s = session ?: open()
        s.setMetadata(metadata(c))
        s.setPlaybackState(playbackState(c))
        try {
            manager.notify(NOTIFICATION_ID, build(c, s.sessionToken))
        } catch (e: Exception) {
            AppLog.w("Group music notification not shown: ${e.message}")
        }
    }

    private fun hide() {
        content = null
        manager.cancel(NOTIFICATION_ID)
        session?.let {
            session = null
            try {
                it.isActive = false
                it.release()
            } catch (_: Exception) {
            }
        }
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                context.unregisterReceiver(actionReceiver)
            } catch (_: Exception) {
            }
        }
    }

    private fun open(): MediaSession {
        val s = MediaSession(context, "RiderLinkGroupMusic")
        s.setCallback(callback, Handler(Looper.getMainLooper()))
        s.setSessionActivity(contentIntent())
        // Active only makes it visible to the lock screen; it doesn't decide who gets media keys.
        s.isActive = true
        session = s
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_TOGGLE)
                addAction(ACTION_NEXT)
                addAction(ACTION_PREVIOUS)
            }
            ContextCompat.registerReceiver(context, actionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        return s
    }

    // --- What the controls do ------------------------------------------------------------------

    private fun togglePlay() = music.togglePlay()

    private val callback = object : MediaSession.Callback() {
        /** Headset buttons belong to [HardwareButtonController] (PTT, mute, ride markers): never music here. */
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean = true

        override fun onPlay() {
            if (!music.state.value.playing) togglePlay()
        }

        override fun onPause() {
            if (music.state.value.playing) togglePlay()
        }

        override fun onSkipToNext() {
            music.next()
        }

        override fun onSkipToPrevious() {
            music.previous()
        }

        override fun onCustomAction(action: String, extras: Bundle?) {
            if (action == CUSTOM_PLAY_PAUSE) togglePlay()
        }
    }

    /** The notification's buttons (Android 10 to 12 draw these; 13 and later use the session's). */
    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (content == null) return
            when (intent.action) {
                ACTION_TOGGLE -> togglePlay()
                ACTION_NEXT -> music.next()
                ACTION_PREVIOUS -> music.previous()
            }
        }
    }

    // --- What the lock screen shows ------------------------------------------------------------

    private fun title(c: MusicSessionContent): String =
        c.title ?: context.getString(R.string.music_session_label)

    private fun positionText(c: MusicSessionContent): String =
        if (c.songNumber > 0) {
            context.getString(R.string.music_session_song_of, c.songNumber, c.songCount)
        } else {
            context.resources.getQuantityString(R.plurals.music_session_song_count, c.songCount, c.songCount)
        }

    private fun metadata(c: MusicSessionContent): MediaMetadata =
        MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title(c))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, positionText(c))
            .putString(MediaMetadata.METADATA_KEY_ALBUM, context.getString(R.string.music_session_label))
            .apply { if (progress.durationMs > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, progress.durationMs) }
            .build()

    /**
     * Always PAUSED with speed 0, even while the music plays (see the class note): an active state would
     * lift this session above the headset-button session. Play/pause is a custom action for that reason.
     */
    private fun playbackState(c: MusicSessionContent): PlaybackState {
        val playPause = if (c.playing) {
            PlaybackState.CustomAction.Builder(
                CUSTOM_PLAY_PAUSE, context.getString(R.string.music_session_action_pause), R.drawable.ic_music_pause
            )
        } else {
            PlaybackState.CustomAction.Builder(
                CUSTOM_PLAY_PAUSE, context.getString(R.string.music_session_action_play), R.drawable.ic_music_play
            )
        }
        return PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SKIP_TO_NEXT)
            .addCustomAction(playPause.build())
            .setState(PlaybackState.STATE_PAUSED, progress.positionMs, 0f)
            .build()
    }

    private fun build(c: MusicSessionContent, token: MediaSession.Token): Notification {
        val previous = action(R.drawable.ic_music_previous, R.string.music_session_action_previous, ACTION_PREVIOUS, 1)
        val playPause = if (c.playing) {
            action(R.drawable.ic_music_pause, R.string.music_session_action_pause, ACTION_TOGGLE, 2)
        } else {
            action(R.drawable.ic_music_play, R.string.music_session_action_play, ACTION_TOGGLE, 2)
        }
        val next = action(R.drawable.ic_music_next, R.string.music_session_action_next, ACTION_NEXT, 3)
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_music)
            .setContentTitle(title(c))
            .setContentText(positionText(c))
            .setSubText(context.getString(R.string.music_session_label))
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(previous)
            .addAction(playPause)
            .addAction(next)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(token)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun action(icon: Int, label: Int, intentAction: String, requestCode: Int): Notification.Action {
        val intent = Intent(intentAction).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_BASE + requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(label), pending).build()
    }

    /** Taps open the ride screen, as the ride's own notification does. */
    private fun contentIntent(): PendingIntent {
        val launch = Intent(context, RideActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP }
        return PendingIntent.getActivity(
            context,
            REQUEST_BASE,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.music_session_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.music_session_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "riderlink_group_music_channel"
        const val NOTIFICATION_ID = 1002 // the ride's own notification is 1001
        private const val REQUEST_BASE = 2100
        private const val CUSTOM_PLAY_PAUSE = "com.riderlink.intercom.music.PLAY_PAUSE"
        private const val ACTION_TOGGLE = "com.riderlink.intercom.action.MUSIC_TOGGLE"
        private const val ACTION_NEXT = "com.riderlink.intercom.action.MUSIC_NEXT"
        private const val ACTION_PREVIOUS = "com.riderlink.intercom.action.MUSIC_PREVIOUS"
    }
}

/** What the group-music notification shows; equal values mean there's nothing to redraw. */
internal data class MusicSessionContent(
    /** The current song's title; null when no song is current (a restored queue, or the end of it). */
    val title: String?,
    /** 1-based place of the current song in the queue; 0 when there's none. */
    val songNumber: Int,
    val songCount: Int,
    val playing: Boolean
) {
    companion object {
        /** Null unless this phone hosts a live ride and the queue isn't empty. */
        fun of(ride: RideState, music: MusicState): MusicSessionContent? =
            of(ride, music.queue.size, music.index, music.current?.title, music.playing)

        fun of(ride: RideState, queueSize: Int, index: Int, currentTitle: String?, playing: Boolean): MusicSessionContent? {
            if (ride.isIdle || ride.role != RideRole.HOST || queueSize <= 0) return null
            val hasCurrent = currentTitle != null && index in 0 until queueSize
            return MusicSessionContent(
                title = if (hasCurrent) currentTitle else null,
                songNumber = if (hasCurrent) index + 1 else 0,
                songCount = queueSize,
                playing = hasCurrent && playing
            )
        }
    }
}
