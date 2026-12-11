package app.audiolink

import io.github.jaredmdobson.concentus.OpusDecoder
import java.util.TreeMap
import kotlin.math.ceil

/**
 * Adaptiver Jitter-Puffer mit Drift-Ausgleich. Ohne Android-Abhängigkeiten, damit er auf der JVM testbar ist.
 *
 *  - Netz-Thread: push() mit Ankunftszeit. Wiedergabe-Thread: render() im Takt der Soundkarte (5-ms-Blöcke).
 *  - Puffergröße = gemessene Paket-Verspätung (Quantil der letzten 5 s) + Reserve, plus Gedächtnis für
 *    wiederkehrende WLAN-Hänger (Spitzen der letzten 30–60 s). Gutes WLAN → ~20–30 ms, schlechtes automatisch mehr.
 *  - mode: 0 = Minimal (nur Quantil), 1 = Ausgewogen (Median wiederkehrender Spitzen), 2 = Stabil (größte Spitze).
 *  - Zu viel im Puffer (Uhr-Drift, nach Aussetzern): Tempo minimal anpassen (≤0,4 %), leise Frames überspringen,
 *    bei großem Überschuss einzelne 10-ms-Frames mit 2,5-ms-Überblendung auslassen.
 *  - Verlorene/verspätete Pakete: Opus-Concealment (max. 3 in Folge), sonst sanft aus- und wieder einblenden.
 */
class JitterPlayer {
    companion object {
        const val RATE = 48000
        const val FRAME = 480            // Opus-Frame: 10 ms
        const val CHUNK = 240            // Ausgabe-Block: 5 ms
        const val MIN_TARGET_MS = 20.0
        const val MAX_TARGET_MS = 300.0
        const val START_TARGET_MS = 40.0
        const val WINDOW = 500           // Pakete (5 s) für die Jitter-Statistik
        private val QUANTILE = doubleArrayOf(0.98, 0.99, 0.995)
        private val MARGIN = doubleArrayOf(8.0, 10.0, 15.0)
        private val PEAK_HORIZON_MS = doubleArrayOf(0.0, 30000.0, 60000.0)
        private const val XF = 120       // 2,5 ms Überblendung
    }

    var underruns = 0; private set
    var plcFrames = 0; private set
    var lateDrops = 0; private set
    var skips = 0; private set
    var silentSkips = 0; private set
    @Volatile var targetMs = START_TARGET_MS; private set
    @Volatile var mode = 1

    private val packets = TreeMap<Long, ByteArray>()
    private var nextSeq = -1L
    private var lastExt = -1L
    private var lastRaw = 0
    private var dec = OpusDecoder(RATE, 2)
    private val decBuf = ShortArray(FRAME * 2 * 6)
    private val xfBuf = ShortArray(XF * 2)
    private var fifo = FloatArray(RATE * 2)
    private var fifoLen = 0          // Stereo-Frames; Index 0 = 1 Frame Vorgeschichte für die Interpolation
    private var pos = 1.0
    private var playing = false
    private var starved = false
    private var emptyPlcRun = 0
    private var avgLevel = 0.0
    private var skipCooldown = 0

    // Jitter-Statistik
    private val delays = DoubleArray(WINDOW)
    private val sorted = DoubleArray(WINDOW)
    private var dCount = 0
    private var dIdx = 0
    private var sinceCalc = 0
    private var jitterTarget = START_TARGET_MS
    private var windowMin = 0.0
    private var minValid = false
    private var quant = 0.0
    private val peakT = DoubleArray(64)
    private val peakH = DoubleArray(64)
    private var peakN = 0
    private var bonus = 0.0

    private fun unwrap(raw: Int): Long {
        if (lastExt < 0) { lastExt = raw.toLong() and 0xFFFFFFFFL; lastRaw = raw; return lastExt }
        val d = raw - lastRaw
        val ext = lastExt + d
        if (d > 0) { lastExt = ext; lastRaw = raw }
        return ext
    }

    /** Redundante Kopie des Vorgängerpakets: füllt nur Lücken. */
    @Synchronized
    fun pushRedundant(rawSeq: Int, data: ByteArray) {
        if (lastExt < 0 || nextSeq < 0) return
        val s = lastExt + (rawSeq - lastRaw)
        if (s >= nextSeq && !packets.containsKey(s)) packets[s] = data
    }

    /** @param nowMs Ankunftszeit (monotone Uhr, ms) */
    @Synchronized
    fun push(rawSeq: Int, data: ByteArray, resume: Boolean, nowMs: Double) {
        var s = unwrap(rawSeq)
        if (nextSeq >= 0 && (s - nextSeq > 3000 || nextSeq - s > 3000)) {   // PC neu gestartet o. ä.
            packets.clear(); fifoLen = 0; pos = 1.0; playing = false; dec = OpusDecoder(RATE, 2)
            lastExt = rawSeq.toLong() and 0xFFFFFFFFL; lastRaw = rawSeq; s = lastExt; nextSeq = s; dCount = 0; minValid = false
        }
        if (resume) { dCount = 0; dIdx = 0; minValid = false }      // nach Pause am PC: Zeitbezug neu aufbauen
        if (starved) {
            starved = false
            if (!resume) { underruns++; bonus = (bonus + 10).coerceAtMost(100.0) }
        }
        // Verspätung messen (auch für Pakete, die zu spät kommen – genau die zählen)
        val x = nowMs - s * 10.0
        delays[dIdx] = x; dIdx = (dIdx + 1) % WINDOW; if (dCount < WINDOW) dCount++
        if (minValid) {   // Spitze = deutlich verspäteter als normaler Jitter (typisch: WLAN-Hänger)
            val rel = x - windowMin
            if (rel > quant + 15) {
                if (peakN > 0 && nowMs - peakT[peakN - 1] < 300) peakH[peakN - 1] = maxOf(peakH[peakN - 1], rel)
                else {
                    if (peakN == peakT.size) { System.arraycopy(peakT, 1, peakT, 0, peakN - 1); System.arraycopy(peakH, 1, peakH, 0, peakN - 1); peakN-- }
                    peakT[peakN] = nowMs; peakH[peakN] = rel; peakN++
                }
            }
        }
        if (++sinceCalc >= 25) { sinceCalc = 0; recalcJitter(nowMs) }

        if (nextSeq >= 0 && s < nextSeq) { lateDrops++; return }
        packets[s] = data
        if (nextSeq < 0) nextSeq = s
    }

    private fun recalcJitter(nowMs: Double) {
        if (dCount < 40) return
        val m = mode.coerceIn(0, 2)
        var mn = Double.MAX_VALUE
        for (i in 0 until dCount) if (delays[i] < mn) mn = delays[i]
        windowMin = mn; minValid = true
        for (i in 0 until dCount) sorted[i] = delays[i] - mn
        java.util.Arrays.sort(sorted, 0, dCount)
        quant = sorted[(QUANTILE[m] * (dCount - 1)).toInt()]
        // alte Spitzen vergessen
        var keep = 0
        for (i in 0 until peakN) if (nowMs - peakT[i] <= PEAK_HORIZON_MS[2]) { peakT[keep] = peakT[i]; peakH[keep] = peakH[i]; keep++ }
        peakN = keep
        val recent = (0 until peakN).filter { nowMs - peakT[it] <= PEAK_HORIZON_MS[m] }.map { peakH[it] }.sorted()
        val peak = when {
            m == 1 && recent.size >= 2 -> recent[recent.size / 2]
            m == 2 && recent.isNotEmpty() -> recent.last()
            else -> 0.0
        }
        jitterTarget = maxOf(quant, peak) + MARGIN[m]
    }

    private fun updateTarget() { targetMs = (jitterTarget + bonus).coerceIn(MIN_TARGET_MS, MAX_TARGET_MS) }

    /** Gepufferte Zeit in ms (Pakete inkl. Lücken + bereits dekodierte Samples). */
    private fun levelMs(): Double {
        val pk = if (packets.isEmpty()) 0L else packets.lastKey() - nextSeq + 1
        return pk * 10.0 + (fifoLen - pos).coerceAtLeast(0.0) * 1000.0 / RATE
    }

    fun bufferMs(): Int = synchronized(this) { levelMs().toInt() }

    private fun appendDecoded(n: Int) {
        if ((fifoLen + n) * 2 > fifo.size) fifo = fifo.copyOf((fifoLen + n) * 4)
        for (i in 0 until n * 2) fifo[fifoLen * 2 + i] = decBuf[i] / 32768f
        fifoLen += n
    }

    private fun quiet(n: Int): Boolean {
        var e = 0L
        for (i in 0 until n * 2) e += decBuf[i] * decBuf[i]
        return e < n * 2L * 33 * 33    // < -60 dBFS
    }

    /** Dekodiert das nächste Paket (oder Concealment). false = nichts da. */
    private fun decodeNext(): Boolean {
        val excess = levelMs() - targetMs
        val d = packets.remove(nextSeq)
        var n: Int
        when {
            d != null -> {
                emptyPlcRun = 0; nextSeq++
                n = dec.decode(d, 0, d.size, decBuf, 0, FRAME * 6, false)
                if (skipCooldown > 0) skipCooldown--
                if (excess > 10 && quiet(n)) { silentSkips++; return true }        // Stille weglassen: unhörbar
                val d2 = packets[nextSeq]
                if (excess > 40 && skipCooldown == 0 && d2 != null) {              // großer Überschuss: 10 ms überblendet auslassen
                    packets.remove(nextSeq); nextSeq++
                    System.arraycopy(decBuf, 0, xfBuf, 0, XF * 2)
                    n = dec.decode(d2, 0, d2.size, decBuf, 0, FRAME * 6, false)
                    for (k in 0 until XF) {
                        val w = k.toFloat() / XF
                        for (c in 0..1) decBuf[k * 2 + c] = (xfBuf[k * 2 + c] * (1 - w) + decBuf[k * 2 + c] * w).toInt().toShort()
                    }
                    skips++; skipCooldown = 3
                }
            }
            packets.isNotEmpty() -> { plcFrames++; nextSeq++; n = dec.decode(null, 0, 0, decBuf, 0, FRAME, false) }   // verloren
            emptyPlcRun < 3 -> { plcFrames++; emptyPlcRun++; bonus = (bonus + 2).coerceAtMost(100.0); n = dec.decode(null, 0, 0, decBuf, 0, FRAME, false) } // verspätet
            else -> return false
        }
        appendDecoded(n)
        return true
    }

    /** Füllt out (CHUNK Stereo-Samples). Rückgabe false = nichts hörbar (Puffer füllt sich / Pause). */
    @Synchronized
    fun render(out: ShortArray): Boolean {
        bonus = (bonus - 0.01).coerceAtLeast(0.0)     // 2 ms pro Sekunde abbauen
        updateTarget()
        val level = levelMs()
        if (!playing) {
            if (packets.isNotEmpty() && level >= targetMs) {
                playing = true; avgLevel = level; emptyPlcRun = 0
                fifoLen = 1; fifo[0] = 0f; fifo[1] = 0f; pos = 1.0
                fadeIn = CHUNK
            } else { out.fill(0); return false }
        }
        if (level > targetMs + 300 && packets.size > 2) {   // Notbremse nach sehr langem Hänger
            while (levelMs() > targetMs && packets.size > 1) { packets.pollFirstEntry(); nextSeq = packets.firstKey() }
        }
        avgLevel += (level - avgLevel) * 0.01
        val ratio = 1.0 + ((avgLevel - targetMs) * 0.0002).coerceIn(-0.004, 0.004)
        val need = ceil(pos + CHUNK * ratio).toInt() + 3
        while (fifoLen < need) if (!decodeNext()) break

        if (fifoLen < need) {   // Unterlauf: Rest ausblenden, dann neu puffern
            val avail = (fifoLen - pos.toInt() - 1).coerceIn(0, CHUNK)
            for (k in 0 until CHUNK) for (c in 0..1) {
                val v = if (k < avail) fifo[(pos.toInt() + k) * 2 + c] * (1f - k.toFloat() / avail) else 0f
                out[k * 2 + c] = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
            fifoLen = 0; pos = 1.0; playing = false; starved = true
            return avail > 0
        }

        for (k in 0 until CHUNK) {
            val i = pos.toInt(); val t = (pos - i).toFloat()
            val g = if (fadeIn > 0) 1f - fadeIn-- .toFloat() / CHUNK else 1f
            for (c in 0..1) {
                val xm1 = fifo[(i - 1) * 2 + c]; val x0 = fifo[i * 2 + c]
                val x1 = fifo[(i + 1) * 2 + c]; val x2 = fifo[(i + 2) * 2 + c]
                val c1 = 0.5f * (x1 - xm1)
                val c2 = xm1 - 2.5f * x0 + 2f * x1 - 0.5f * x2
                val c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1)
                val v = (((c3 * t + c2) * t + c1) * t + x0) * g
                out[k * 2 + c] = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
            pos += ratio
        }
        val consume = pos.toInt() - 1
        if (consume > 0) {
            System.arraycopy(fifo, consume * 2, fifo, 0, (fifoLen - consume) * 2)
            fifoLen -= consume; pos -= consume
        }
        return true
    }

    private var fadeIn = 0
}
