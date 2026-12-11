package app.audiolink

import io.github.jaredmdobson.concentus.OpusDecoder
import java.util.TreeMap
import kotlin.math.ceil

/**
 * Adaptiver Jitter-Puffer mit Drift-Ausgleich. Bewusst ohne Android-Abhängigkeiten, damit er auf der JVM testbar ist.
 *
 *  - Netz-Thread ruft push(), Wiedergabe-Thread ruft render() im Takt der Soundkarte (immer genau 10 ms).
 *  - Pakete werden nach Sequenznummer sortiert; nichts wird verworfen, nur weil es im Schwall kommt.
 *  - Unterschiedliche Uhren von PC und Handy (typisch 0,01–0,1 %) werden durch minimales, unhörbares
 *    Nachregeln der Abspielgeschwindigkeit (max. ±0,3 %, 4-Punkt-Hermite-Interpolation) ausgeglichen
 *    statt durch Wegwerfen von Paketen.
 *  - Puffergröße passt sich an: nach Aussetzern größer, nach 15 s Ruhe wieder kleiner.
 *  - Einzelne verlorene oder verspätete Pakete überbrückt Opus-PLC (max. 3 in Folge).
 */
class JitterPlayerV3 {
    companion object {
        const val RATE = 48000
        const val FRAME = 480
        const val MIN_TARGET_MS = 30.0
        const val MAX_TARGET_MS = 250.0
        const val START_TARGET_MS = 50.0
    }

    var underruns = 0; private set
    var plcFrames = 0; private set
    var lateDrops = 0; private set
    var overflowDrops = 0; private set
    @Volatile var targetMs = START_TARGET_MS; private set

    private val packets = TreeMap<Long, ByteArray>()
    private var nextSeq = -1L
    private var lastExt = -1L
    private var lastRaw = 0
    private var dec = OpusDecoder(RATE, 2)
    private val decBuf = ShortArray(FRAME * 2 * 6)
    private var fifo = FloatArray(RATE * 2)
    private var fifoLen = 0          // Stereo-Frames, Index 0 = 1 Frame Vorgeschichte
    private var pos = 1.0
    private var playing = false
    private var starved = false
    private var emptyPlcRun = 0
    private var avgLevel = 0.0
    private var frames = 0L
    private var lastStress = 0L
    private var fadeIn = 0

    private fun unwrap(raw: Int): Long {
        if (lastExt < 0) { lastExt = raw.toLong() and 0xFFFFFFFFL; lastRaw = raw; return lastExt }
        val d = raw - lastRaw
        val ext = lastExt + d
        if (d > 0) { lastExt = ext; lastRaw = raw }
        return ext
    }

    /** Redundante Kopie des Vorgängerpakets: füllt nur Lücken, zählt sonst nichts. */
    @Synchronized
    fun pushRedundant(rawSeq: Int, data: ByteArray) {
        if (lastExt < 0 || nextSeq < 0) return
        val s = lastExt + (rawSeq - lastRaw)
        if (s >= nextSeq && !packets.containsKey(s)) packets[s] = data
    }

    @Synchronized
    fun push(rawSeq: Int, data: ByteArray, resume: Boolean) {
        var s = unwrap(rawSeq)
        if (nextSeq >= 0 && (s - nextSeq > 3000 || nextSeq - s > 3000)) {   // PC neu gestartet o. ä.
            packets.clear(); fifoLen = 0; pos = 1.0; playing = false; dec = OpusDecoder(RATE, 2)
            lastExt = rawSeq.toLong() and 0xFFFFFFFFL; lastRaw = rawSeq; s = lastExt; nextSeq = s
        }
        if (starved) {
            starved = false
            if (!resume) { underruns++; stress(20.0) }   // echter Aussetzer (nicht nur Pause am PC)
        }
        if (nextSeq >= 0 && s < nextSeq) { lateDrops++; return }
        packets[s] = data
        if (nextSeq < 0) nextSeq = s
    }

    private fun stress(addMs: Double) {
        targetMs = (targetMs + addMs).coerceAtMost(MAX_TARGET_MS)
        lastStress = frames
    }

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

    /** Dekodiert das nächste Paket (oder Concealment). false = nichts da. */
    private fun decodeNext(): Boolean {
        val d = packets.remove(nextSeq)
        val n = when {
            d != null -> { emptyPlcRun = 0; nextSeq++; dec.decode(d, 0, d.size, decBuf, 0, FRAME * 6, false) }
            packets.isNotEmpty() -> { plcFrames++; nextSeq++; dec.decode(null, 0, 0, decBuf, 0, FRAME, false) } // verloren
            emptyPlcRun < 3 -> { plcFrames++; emptyPlcRun++; stress(5.0); dec.decode(null, 0, 0, decBuf, 0, FRAME, false) } // verspätet: überbrücken, nicht weiterzählen
            else -> return false
        }
        appendDecoded(n)
        return true
    }

    /** Füllt out (FRAME Stereo-Samples). Rückgabe false = nichts hörbar (Puffer füllt sich / Pause). */
    @Synchronized
    fun render(out: ShortArray): Boolean {
        frames++
        if (frames - lastStress > 1500 && targetMs > MIN_TARGET_MS) {   // 15 s ohne Probleme → Puffer verkleinern
            targetMs = (targetMs - 5).coerceAtLeast(MIN_TARGET_MS); lastStress = frames
        }
        val level = levelMs()
        if (!playing) {
            if (packets.isNotEmpty() && level >= targetMs) {
                playing = true; fadeIn = FRAME / 2; avgLevel = level; emptyPlcRun = 0
                if (fifoLen == 0) { fifoLen = 1; fifo[0] = 0f; fifo[1] = 0f; pos = 1.0 }
            } else { out.fill(0); return false }
        }
        // Nach langem WLAN-Hänger kommt alles auf einmal: Überschuss einmalig verwerfen statt ewig hinterherzuhinken
        if (level > targetMs + 250 && packets.size > 2) {
            while (levelMs() > targetMs && packets.size > 1) { packets.pollFirstEntry(); overflowDrops++; nextSeq = packets.firstKey() }
        }
        avgLevel += (levelMs() - avgLevel) * 0.02
        val ratio = 1.0 + ((avgLevel - targetMs) * 0.0001).coerceIn(-0.003, 0.003)
        val need = ceil(pos + FRAME * ratio).toInt() + 3
        while (fifoLen < need) if (!decodeNext()) break

        if (fifoLen < need) {   // Unterlauf: Rest ausblenden, dann neu puffern
            val avail = (fifoLen - pos.toInt() - 1).coerceIn(0, FRAME)
            for (k in 0 until FRAME) for (c in 0..1) {
                val v = if (k < avail) fifo[(pos.toInt() + k) * 2 + c] * (1f - k.toFloat() / avail) else 0f
                out[k * 2 + c] = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
            fifoLen = 0; pos = 1.0; playing = false; starved = true
            return avail > 0
        }

        for (k in 0 until FRAME) {
            val i = pos.toInt(); val t = (pos - i).toFloat()
            val g = if (fadeIn > 0) 1f - fadeIn-- .toFloat() / (FRAME / 2) else 1f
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
}
