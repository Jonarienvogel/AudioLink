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
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface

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
        const val CHUNK = JitterPlayer.CHUNK
    }

    @Volatile private var running = false
    private val player = JitterPlayer()
    @Volatile private var beaconHost: String? = null
    @Volatile private var beaconName: String = ""
    @Volatile private var beaconTime = 0L
    @Volatile private var lastAck = 0L
    private var beaconSock: DatagramSocket? = null
    private var audioSock: DatagramSocket? = null
    private var mcLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var perfLock: WifiManager.WifiLock? = null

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
            // WLAN-Stromsparmodus aus: sonst sammelt der Router Pakete und liefert sie nur alle ~100 ms im Schwall
            @Suppress("DEPRECATION")
            perfLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "audiolink-hp").apply { setReferenceCounted(false); acquire() }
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
        mcLock?.release(); wifiLock?.release(); perfLock?.release()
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
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        var lastHello = 0L
        var lastSweep = 0L
        while (running) {
            try {
                val s = DatagramSocket().apply { soTimeout = 200; receiveBufferSize = 1 shl 18 }
                audioSock = s
                val buf = ByteArray(2048)
                while (running) {
                    val now = System.currentTimeMillis()
                    val ok = allowed()
                    player.mode = Prefs.of(this).getInt("latencyMode", 1)
                    val t = target()
                    if (ok && t != null && now - lastHello >= 1000) {
                        lastHello = now
                        try { s.send(DatagramPacket(hello, hello.size, InetAddress.getByName(t), CONTROL_PORT)) } catch (_: Exception) {}
                    }
                    if (ok && Prefs.of(this).getString("ip", "").isNullOrBlank() && now - lastAck > 3000 && now - lastSweep >= 3000) {
                        lastSweep = now
                        sweep(s, hello) // aktive Suche im WLAN-Subnetz (falls Broadcasts gefiltert werden)
                    }
                    status = when {
                        !ok -> "Pausiert (Display aus)"
                        t == null -> "Suche PC im WLAN…"
                        now - lastAck < 3000 -> "Verbunden mit " + (if (beaconName.isNotEmpty()) beaconName else t) + " · " + player.bufferMs() + " ms Puffer"
                        else -> "Verbinde mit $t…"
                    }
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                    val d = p.data
                    if (p.length < 5 || d[0] != 'A'.code.toByte() || d[1] != 'L'.code.toByte() || d[2] != 'N'.code.toByte() || d[3] != 'K'.code.toByte()) continue
                    lastAck = System.currentTimeMillis()
                    if (Prefs.of(this).getString("ip", "").isNullOrBlank()) { beaconHost = p.address.hostAddress; beaconTime = lastAck }
                    if (d[4].toInt() == 3 && p.length > 5) beaconName = String(d, 5, p.length - 5)
                    val type = d[4].toInt()
                    if ((type == 4 || type == 5) && p.length > 11) {
                        val seq = (d[5].toInt() and 0xFF) or ((d[6].toInt() and 0xFF) shl 8) or
                            ((d[7].toInt() and 0xFF) shl 16) or ((d[8].toInt() and 0xFF) shl 24)
                        val len = (d[9].toInt() and 0xFF) or ((d[10].toInt() and 0xFF) shl 8)
                        if (11 + len <= p.length) {
                            player.push(seq, d.copyOfRange(11, 11 + len), type == 5, System.nanoTime() / 1e6)
                            if (11 + len < p.length) player.pushRedundant(seq - 1, d.copyOfRange(11 + len, p.length))
                        }
                    }
                }
                s.close()
            } catch (_: Exception) { Thread.sleep(500) }
        }
    }

    private fun sweep(s: DatagramSocket, hello: ByteArray) {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address as? Inet4Address ?: continue
                    if (!a.isSiteLocalAddress) continue
                    val prefix = maxOf(ia.networkPrefixLength.toInt(), 22)
                    val b = a.address
                    val ip = ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
                    val mask = (-1 shl (32 - prefix))
                    val net = ip and mask
                    val count = (1 shl (32 - prefix)) - 1
                    for (i in 0..count) {
                        val t = net or i
                        if (t == ip) continue
                        val addr = InetAddress.getByAddress(byteArrayOf((t ushr 24).toByte(), (t ushr 16).toByte(), (t ushr 8).toByte(), t.toByte()))
                        try { s.send(DatagramPacket(hello, hello.size, addr, CONTROL_PORT)) } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun playLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = JitterPlayer.RATE
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, CHUNK * 4 * 16))   // Kapazität 80 ms, genutzt wird viel weniger
            .build()
        // Hardware-Puffer klein starten (3 × 5 ms) und nur vergrößern, wenn die Soundkarte wirklich leerläuft
        val chunkFrames = CHUNK
        var hwFrames = maxOf(chunkFrames * 3, min / 4)
        track.setBufferSizeInFrames(hwFrames)
        var lastUnderruns = 0
        val out = ShortArray(CHUNK * 2)
        var trackOn = false
        var idle = 0
        try {
            while (running) {
                val audible = player.render(out)
                if (audible) {
                    idle = 0
                    if (!trackOn) { track.play(); trackOn = true; lastUnderruns = track.underrunCount }
                } else if (++idle > 600 && trackOn) {   // 3 s nichts → Soundkarte schlafen legen
                    track.pause(); track.flush(); trackOn = false
                }
                // write() blockiert, bis Platz ist → Takt kommt von der Soundkarte des Handys
                if (trackOn) {
                    track.write(out, 0, out.size)
                    val u = track.underrunCount
                    if (u > lastUnderruns) {
                        lastUnderruns = u
                        if (hwFrames < chunkFrames * 12) { hwFrames += chunkFrames; track.setBufferSizeInFrames(hwFrames) }
                    }
                } else Thread.sleep(5)
            }
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }
}
