package app.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Hört auf den Beacon des PCs (UDP 49200), meldet sich dort automatisch an (HELLO, 1x/s)
 * und spielt den ankommenden PCM-Stream (48 kHz, 16 Bit, Stereo, 5-ms-Pakete) mit AudioTrack LOW_LATENCY ab.
 * Lag-Schutz: läuft die Warteschlange über, werden alte Pakete verworfen statt zu verzögern.
 */
class StreamService : Service() {
    companion object {
        @Volatile var status: String = "Gestoppt"
        const val BEACON_PORT = 49200
        const val CONTROL_PORT = 49201
        const val MAX_QUEUE = 8   // 40 ms
        const val KEEP_QUEUE = 2  // 10 ms
    }

    @Volatile private var running = false
    private val queue = ArrayBlockingQueue<ByteArray>(128)
    @Volatile private var beaconHost: String? = null
    @Volatile private var beaconName: String = ""
    @Volatile private var beaconTime = 0L
    @Volatile private var lastAck = 0L
    private var beaconSock: DatagramSocket? = null
    private var audioSock: DatagramSocket? = null
    private var mcLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("al", "AudioLink", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "al")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("AudioLink aktiv")
            .setContentText("Wartet auf deinen PC")
            .setOngoing(true).build()
        startForeground(1, n)
        if (!running) {
            running = true
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            mcLock = wm.createMulticastLock("audiolink").apply { setReferenceCounted(false); acquire() }
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "audiolink").apply { setReferenceCounted(false); acquire() }
            Thread(::beaconLoop, "al-beacon").start()
            Thread(::netLoop, "al-net").start()
            Thread(::playLoop, "al-play").start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        status = "Gestoppt"
        try { beaconSock?.close() } catch (_: Exception) {}
        try { audioSock?.close() } catch (_: Exception) {}
        mcLock?.release(); wifiLock?.release()
        super.onDestroy()
    }

    private fun beaconLoop() {
        while (running) {
            try {
                val s = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(BEACON_PORT)); soTimeout = 1000 }
                beaconSock = s
                val buf = ByteArray(256)
                while (running) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                    val txt = String(p.data, 0, p.length)
                    if (txt.startsWith("ALNK|B|")) {
                        beaconName = txt.removePrefix("ALNK|B|")
                        beaconHost = p.address.hostAddress
                        beaconTime = System.currentTimeMillis()
                    }
                }
                s.close()
            } catch (_: Exception) { Thread.sleep(1000) }
        }
    }

    private fun allowed(): Boolean {
        val screenOnly = Prefs.of(this).getBoolean("screenOnly", false)
        return !screenOnly || getSystemService(PowerManager::class.java).isInteractive
    }

    private fun target(): String? {
        val manual = Prefs.of(this).getString("ip", "")?.trim().orEmpty()
        if (manual.isNotEmpty()) return manual
        return if (System.currentTimeMillis() - beaconTime < 6000) beaconHost else null
    }

    private fun netLoop() {
        val hello = byteArrayOf('A'.code.toByte(), 'L'.code.toByte(), 'N'.code.toByte(), 'K'.code.toByte(), 1)
        var lastSeq = -1
        var lastHello = 0L
        while (running) {
            try {
                val s = DatagramSocket().apply { soTimeout = 200; receiveBufferSize = 1 shl 18 }
                audioSock = s
                val buf = ByteArray(2048)
                while (running) {
                    val now = System.currentTimeMillis()
                    val ok = allowed()
                    val t = target()
                    if (ok && t != null && now - lastHello >= 1000) {
                        lastHello = now
                        try { s.send(DatagramPacket(hello, hello.size, InetAddress.getByName(t), CONTROL_PORT)) } catch (_: Exception) {}
                    }
                    status = when {
                        !ok -> "Pausiert (Display aus)"
                        t == null -> "Suche PC im WLAN…"
                        now - lastAck < 3000 -> "Verbunden mit " + (if (beaconName.isNotEmpty()) beaconName else t)
                        else -> "Verbinde mit $t…"
                    }
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                    val d = p.data
                    if (p.length < 5 || d[0] != 'A'.code.toByte() || d[1] != 'L'.code.toByte() || d[2] != 'N'.code.toByte() || d[3] != 'K'.code.toByte()) continue
                    lastAck = System.currentTimeMillis()
                    if (d[4].toInt() == 2 && p.length > 9) {
                        val seq = (d[5].toInt() and 0xFF) or ((d[6].toInt() and 0xFF) shl 8) or
                            ((d[7].toInt() and 0xFF) shl 16) or ((d[8].toInt() and 0xFF) shl 24)
                        if (lastSeq != -1 && seq - lastSeq <= 0 && seq - lastSeq > -1000) continue // alt/doppelt
                        lastSeq = seq
                        if (queue.size >= MAX_QUEUE) while (queue.size > KEEP_QUEUE) queue.poll() // Lag-Alarm: aufholen
                        queue.offer(d.copyOfRange(9, p.length))
                    }
                }
                s.close()
            } catch (_: Exception) { Thread.sleep(500) }
        }
    }

    private fun playLoop() {
        val rate = 48000
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, 3840))
            .build()
        var playing = false
        var lastData = System.currentTimeMillis()
        try {
            while (running) {
                val b = queue.poll(200, TimeUnit.MILLISECONDS)
                if (b == null) {
                    if (playing && System.currentTimeMillis() - lastData > 3000) { track.pause(); track.flush(); playing = false }
                    continue
                }
                lastData = System.currentTimeMillis()
                if (!playing) { track.play(); playing = true }
                track.write(b, 0, b.size)
            }
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }
}
