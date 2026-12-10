package app.audiolink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Prefs.of(c).getBoolean("auto", true)) {
            try { c.startForegroundService(Intent(c, StreamService::class.java)) } catch (_: Exception) {}
        }
    }
}
