package app.audiolink

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.*
import kotlin.random.Random

/**
 * Ende-zu-Ende-Simulation PC → WLAN → Handy, alte Version (v0.3) gegen neue:
 *  - Glitches: 1-kHz-Sinus, jedes 10-ms-Fenster per Sinus-Fit geprüft (Rest > -30 dB = gestört).
 *  - Latenz: leiser Grundton + alle 1 s ein lauter Piep; gemessen wird, wann der Piep am Handy erklingt.
 *    (Ohne Hardware-Ausgabepuffer: alt 30 ms, neu 15 ms – kommt jeweils noch dazu.)
 */
class JitterPlayerTest {
    private val SECONDS = 60
    private val N = SECONDS * 100
    private val PAUSE = 3000..3199   // 30–32 s: PC spielt nichts

    class Net(val arrival: Double, val seq: Int, val data: ByteArray, val resume: Boolean, val prev: ByteArray?)
    class Wifi(val name: String, val jitter: Double, val stallMin: Double, val stallMax: Double, val stallEvery: Double, val loss: Double)
    class Pc(val pollMs: Double, val lookMs: Double, val app: OpusApplication)

    private val OLD_PC = Pc(50.0, 6.5, OpusApplication.OPUS_APPLICATION_AUDIO)
    private val NEW_PC = Pc(10.0, 2.5, OpusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY)
    private val wifis = listOf(
        Wifi("Gutes WLAN", 6.0, 0.0, 0.0, 0.0, 0.001),
        Wifi("Normales WLAN", 15.0, 30.0, 80.0, 5000.0, 0.005),
        Wifi("Schlechtes WLAN", 18.0, 60.0, 160.0, 2750.0, 0.01))

    private fun encode(app: OpusApplication, sample: (Int) -> Double): List<ByteArray> {
        val enc = OpusEncoder(48000, 2, app); enc.bitrate = 160000
        val pcm = ShortArray(960); val buf = ByteArray(1400)
        return List(N) { p ->
            for (i in 0 until 480) { val v = (sample(p * 480 + i) * 32767).toInt().toShort(); pcm[i * 2] = v; pcm[i * 2 + 1] = v }
            buf.copyOf(enc.encode(pcm, 0, 480, buf, 0, buf.size))
        }
    }
    private fun sine(n: Int) = 0.5 * sin(2 * PI * 1000 * n / 48000)
    private fun marker(n: Int): Double { val t = n % 48000; return 0.05 * sin(2 * PI * 1000 * n / 48000) + (if (t < 960) 0.6 * sin(2 * PI * 3000 * n / 48000) else 0.0) }

    private fun network(pk: List<ByteArray>, pc: Pc, w: Wifi, seed: Int): List<Net> {
        val r = Random(seed)
        val stalls = ArrayList<Pair<Double, Double>>()
        if (w.stallEvery > 0) { var t = 1000.0; while (t < SECONDS * 1000) { val len = w.stallMin + r.nextDouble() * (w.stallMax - w.stallMin); stalls += t to t + len; t += w.stallEvery * (0.5 + r.nextDouble()) } }
        val list = ArrayList<Net>(); var seq = 0
        for (i in pk.indices) {
            if (i in PAUSE) continue
            val ready = (i + 1) * 10.0 + pc.lookMs
            val send = ceil(ready / pc.pollMs) * pc.pollMs + r.nextDouble() * 0.5
            if (r.nextDouble() < w.loss) { seq++; continue }
            var arr = send + 2 + r.nextDouble().pow(3) * w.jitter
            for ((a, b) in stalls) if (arr in a..b) arr = b + r.nextDouble() * 2
            val resume = i == PAUSE.last + 1
            list += Net(arr, seq++, pk[i], resume, if (i > 0 && !resume) pk[i - 1] else null)
        }
        return list.sortedBy { it.arrival }
    }

    /** Ausgabe des Handys (linker Kanal), Index = Sample auf der Handy-Uhr. */
    private fun play(net: List<Net>, old: Boolean, drift: Double, mode: Int = 1): FloatArray {
        val res = FloatArray(N * 480 + 48000); var ni = 0
        if (old) {
            val p = JitterPlayerV3(); val out = ShortArray(960)
            for (k in 0 until N) {
                val now = k * 10.0 / (1 + drift)
                while (ni < net.size && net[ni].arrival <= now) { val n = net[ni++]; p.push(n.seq, n.data, n.resume); n.prev?.let { p.pushRedundant(n.seq - 1, it) } }
                p.render(out); for (i in 0 until 480) res[k * 480 + i] = out[i * 2] / 32768f
            }
        } else {
            val p = JitterPlayer(); p.mode = mode; val out = ShortArray(JitterPlayer.CHUNK * 2); val c = JitterPlayer.CHUNK
            for (k in 0 until N * 480 / c) {
                val now = k * c / 48.0 / (1 + drift)
                while (ni < net.size && net[ni].arrival <= now) { val n = net[ni++]; p.push(n.seq, n.data, n.resume, n.arrival); n.prev?.let { p.pushRedundant(n.seq - 1, it) } }
                p.render(out); for (i in 0 until c) res[k * c + i] = out[i * 2] / 32768f
            }
            stats = "Unterläufe ${p.underruns}, PLC ${p.plcFrames}, Skips ${p.skips}, Stille-Skips ${p.silentSkips}, Ziel ${p.targetMs.toInt()} ms"
        }
        return res
    }

    private var stats = ""

    private fun glitches(x: FloatArray): Int {
        var bad = 0
        for (w in 50 until N - 50) {
            if (w in 2950..3400) continue
            val off = w * 480
            var e = 0.0; for (i in 0 until 480) e += x[off + i] * x[off + i]
            if (e < 1e-6) { bad++; continue }
            var best = Double.MAX_VALUE; var f = 994.0
            while (f <= 1006.0) {
                val om = 2 * PI * f / 48000
                var ss = 0.0; var cc = 0.0; var sc = 0.0; var xs = 0.0; var xc = 0.0
                for (i in 0 until 480) { val s = sin(om * i); val c = cos(om * i); val v = x[off + i].toDouble(); ss += s * s; cc += c * c; sc += s * c; xs += v * s; xc += v * c }
                val det = ss * cc - sc * sc; val a = (xs * cc - xc * sc) / det; val b = (xc * ss - xs * sc) / det
                best = min(best, e - (a * xs + b * xc)); f += 0.5
            }
            if (10 * log10(max(best, 1e-12) / e) > -30) bad++
        }
        return bad
    }

    /** Ø Latenz in ms: Piep-Beginn am Handy minus Piep-Beginn am PC (Sekunden 5–29 und 40–59). */
    private fun latency(x: FloatArray, drift: Double): Double {
        val l = ArrayList<Double>(); var i = 48000 * 4
        while (i < x.size) {
            if (abs(x[i]) > 0.3) {
                val tOut = i / 48.0 / (1 + drift)
                val tGen = round(tOut / 1000 - 0.3) * 1000.0        // Piep wurde zur vollen Sekunde erzeugt
                val sec = tGen / 1000
                if (sec in 5.0..29.0 || sec in 40.0..59.0) l += tOut - tGen
                i += 48000 / 2
            } else i++
        }
        return l.average()
    }

    @Test
    fun compareOldAndNew() {
        val sOld = encode(OLD_PC.app, ::sine); val sNew = encode(NEW_PC.app, ::sine)
        val mOld = encode(OLD_PC.app, ::marker); val mNew = encode(NEW_PC.app, ::marker)
        val drift = 0.0003
        val names = listOf("Minimal", "Ausgewogen", "Stabil")
        for ((idx, w) in wifis.withIndex()) {
            val seed = idx + 1
            val gO = glitches(play(network(sOld, OLD_PC, w, seed), true, drift))
            val lO = latency(play(network(mOld, OLD_PC, w, seed), true, drift), drift)
            println(String.format("%-16s ALT v0.3      : Latenz %4.0f ms, %3d gestörte Fenster", w.name, lO, gO))
            for (m in 0..2) {
                val gN = glitches(play(network(sNew, NEW_PC, w, seed), false, drift, m)); val st = stats
                val lN = latency(play(network(mNew, NEW_PC, w, seed), false, drift, m), drift)
                println(String.format("%-16s NEU %-10s: Latenz %4.0f ms, %3d gestörte Fenster [%s]", "", names[m], lN, gN, st))
                if (m == 1) {
                    assertTrue("${w.name}: Latenz nicht besser", lN < lO - 30)
                    assertTrue("${w.name}: zu viele Glitches $gN", gN <= gO + 10)
                }
                if (idx == 0) { assertTrue("Gutes WLAN Latenz $lN", lN < 45); assertTrue("Gutes WLAN Glitches $gN", gN <= 5) }
            }
        }
    }

    @Test
    fun cleanNetworkIsPerfect() {
        val pk = encode(NEW_PC.app, ::sine)
        val net = network(pk, NEW_PC, Wifi("sauber", 1.0, 0.0, 0.0, 0.0, 0.0), 9)
        val g = glitches(play(net, false, 0.0005))
        val l = latency(play(network(encode(NEW_PC.app, ::marker), NEW_PC, Wifi("sauber", 1.0, 0.0, 0.0, 0.0, 0.0), 9), false, 0.0005), 0.0005)
        println(String.format("Sauberes Netz: %d gestörte Fenster, Latenz %.0f ms", g, l))
        assertEquals(0, g); assertTrue(l < 40)
    }
}
