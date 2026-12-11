package app.audiolink

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.*
import kotlin.random.Random

/**
 * Simuliert ein realistisch schlechtes WLAN (Jitter, Stromspar-Hänger mit Paket-Schwall, 1 % Verlust,
 * abweichende Uhren PC/Handy, Pause am PC) und prüft per Sinus-Analyse jedes 10-ms-Fenster auf Glitches.
 * Vergleicht den neuen JitterPlayer mit dem alten Verfahren (Queue + Wegwerfen + PLC).
 */
class JitterPlayerTest {
    private val F = JitterPlayer.FRAME
    private val SECONDS = 60
    private val PAUSE = 3000..3199   // Pakete 30,0–32,0 s: PC spielt nichts

    class Net(val arrival: Double, val seq: Int, val data: ByteArray, val resume: Boolean, val prev: ByteArray? = null)

    private fun encodeSine(): List<ByteArray> {
        val enc = OpusEncoder(48000, 2, OpusApplication.OPUS_APPLICATION_AUDIO)
        enc.bitrate = 160000
        val pcm = ShortArray(F * 2); val buf = ByteArray(1400); var ph = 0.0
        return List(SECONDS * 100) {
            for (i in 0 until F) { val v = (0.5 * sin(ph) * 32767).toInt().toShort(); pcm[i * 2] = v; pcm[i * 2 + 1] = v; ph += 2 * PI * 1000 / 48000 }
            val n = enc.encode(pcm, 0, F, buf, 0, buf.size); buf.copyOf(n)
        }
    }

    /** Schlechtes WLAN: 2–20 ms Jitter, alle 1,5–4 s ein Hänger von 60–160 ms (Pakete kommen danach im Schwall), 1 % Verlust. */
    private fun network(pk: List<ByteArray>, seed: Int): List<Net> {
        val r = Random(seed)
        val stalls = ArrayList<Pair<Double, Double>>()
        var t = 1000.0
        while (t < SECONDS * 1000) { val len = 60 + r.nextDouble() * 100; stalls += t to t + len; t += 1500 + r.nextDouble() * 2500 }
        val list = ArrayList<Net>()
        var seq = 0
        for (i in pk.indices) {
            if (i in PAUSE) continue  // PC sendet in der Pause nichts, Sequenz läuft nicht weiter
            val send = i * 10.0
            if (r.nextDouble() < 0.01) { seq++; continue }
            var arr = send + 2 + r.nextDouble().pow(3) * 18
            for ((a, b) in stalls) if (arr in a..b) arr = b + r.nextDouble() * 2
            list += Net(arr, seq++, pk[i], i == PAUSE.last + 1, if (i > 0 && i != PAUSE.last + 1) pk[i - 1] else null)
        }
        return list.sortedBy { it.arrival }
    }

    /** Neues Verfahren. drift > 0: Handy-Soundkarte läuft schneller als die des PCs. */
    private fun runNew(net: List<Net>, drift: Double): Pair<FloatArray, JitterPlayer> {
        val p = JitterPlayer(); val out = ShortArray(F * 2); val res = FloatArray(SECONDS * 48000 + 48000)
        var ni = 0
        for (k in 0 until SECONDS * 100) {
            val now = k * 10.0 / (1 + drift)
            while (ni < net.size && net[ni].arrival <= now) { val n = net[ni++]; p.push(n.seq, n.data, n.resume); n.prev?.let { p.pushRedundant(n.seq - 1, it) } }
            p.render(out)
            for (i in 0 until F) res[k * F + i] = out[i * 2] / 32768f
        }
        return res to p
    }

    /** Altes Verfahren (v0.2): Queue, bei >5 Paketen auf 2 kürzen, Lücken ≤3 per PLC füllen, 20 ms AudioTrack-Puffer. */
    private fun runOld(net: List<Net>, drift: Double): FloatArray {
        val dec = OpusDecoder(48000, 2); val q = ArrayDeque<Net>(); val tb = ArrayDeque<Float>()
        val pcm = ShortArray(F * 12); val res = FloatArray(SECONDS * 48000 + 48000)
        var ni = 0; var expected = -1
        for (k in 0 until SECONDS * 100) {
            val now = k * 10.0 / (1 + drift)
            while (ni < net.size && net[ni].arrival <= now) {
                if (q.size >= 5) while (q.size > 2) q.removeFirst()
                q.addLast(net[ni++])
            }
            while (q.isNotEmpty() && tb.size < 2 * F) {
                val pk = q.removeFirst()
                if (expected != -1) { val gap = pk.seq - expected; if (gap in 1..3) repeat(gap) { val n = dec.decode(null, 0, 0, pcm, 0, F, false); for (i in 0 until n) tb.addLast(pcm[i * 2] / 32768f) } }
                val n = dec.decode(pk.data, 0, pk.data.size, pcm, 0, F, false); for (i in 0 until n) tb.addLast(pcm[i * 2] / 32768f)
                expected = pk.seq + 1
            }
            for (i in 0 until F) res[k * F + i] = tb.removeFirstOrNull() ?: 0f
        }
        return res
    }

    /** Anzahl gestörter 10-ms-Fenster (Rest nach Sinus-Fit > -30 dB, oder Stille wo Ton sein soll). */
    private fun glitches(x: FloatArray): Int {
        var bad = 0
        for (w in 50 until SECONDS * 100 - 30) {
            if (w in 2950..3350) continue   // um die PC-Pause herum ist Stille korrekt
            val off = w * F
            var e = 0.0; for (i in 0 until F) e += x[off + i] * x[off + i]
            if (e < 1e-6) { bad++; continue }
            var best = Double.MAX_VALUE
            var f = 994.0
            while (f <= 1006.0) {
                val om = 2 * PI * f / 48000
                var ss = 0.0; var cc = 0.0; var sc = 0.0; var xs = 0.0; var xc = 0.0
                for (i in 0 until F) { val s = sin(om * i); val c = cos(om * i); val v = x[off + i].toDouble(); ss += s * s; cc += c * c; sc += s * c; xs += v * s; xc += v * c }
                val det = ss * cc - sc * sc; val a = (xs * cc - xc * sc) / det; val b = (xc * ss - xs * sc) / det
                best = min(best, e - (a * xs + b * xc)); f += 0.5
            }
            if (10 * log10(max(best, 1e-12) / e) > -30) bad++
        }
        return bad
    }

    @Test
    fun badWifi() {
        val pk = encodeSine()
        var newTotal = 0; var oldTotal = 0
        for ((seed, drift) in listOf(1 to 0.0005, 2 to -0.0005, 3 to 0.0, 4 to 0.001)) {
            val net = network(pk, seed)
            val (x, p) = runNew(net, drift)
            val gNew = glitches(x); val gOld = glitches(runOld(net, drift))
            newTotal += gNew; oldTotal += gOld
            println("Szenario $seed (Uhr-Abweichung ${drift * 100} %): NEU $gNew gestörte Fenster, ALT $gOld | " +
                "Puffer ${p.targetMs.toInt()} ms, Unterläufe ${p.underruns}, PLC ${p.plcFrames}, Überlauf-Drops ${p.overflowDrops}")
        }
        println("Gesamt: NEU $newTotal vs ALT $oldTotal gestörte 10-ms-Fenster (von ${4 * (SECONDS * 100 - 480)})")
        assertTrue("zu viele Glitches: $newTotal", newTotal * 20 < oldTotal)
    }

    @Test
    fun cleanNetworkIsPerfect() {
        val pk = encodeSine()
        val net = pk.mapIndexedNotNull { i, d -> if (i in PAUSE) null else Net(i * 10.0 + 3, if (i < PAUSE.first) i else i - PAUSE.count(), d, i == PAUSE.last + 1) }
        val (x, p) = runNew(net, 0.0003)
        val g = glitches(x)
        println("Sauberes Netz: $g gestörte Fenster, Puffer ${p.targetMs.toInt()} ms, Unterläufe ${p.underruns}")
        assertEquals(0, g); assertEquals(0, p.underruns)
    }
}
