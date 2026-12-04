package com.riderlink.intercom.ui

import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.riderlink.intercom.R
import com.riderlink.intercom.voice.RideRecording
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "Share last ride log": zips the newest finished ride off the main thread and opens the share sheet. */
object RideLogShare {
    private var sharing = false

    fun share(activity: AppCompatActivity, recording: RideRecording) {
        if (sharing) return
        sharing = true
        activity.lifecycleScope.launch {
            try {
                val intent = withContext(Dispatchers.IO) { runCatching { recording.shareIntent() }.getOrNull() }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (intent == null) {
                    Toast.makeText(activity, R.string.share_ride_log_none, Toast.LENGTH_SHORT).show()
                } else {
                    runCatching { activity.startActivity(intent) }
                }
            } finally {
                sharing = false
            }
        }
    }
}
