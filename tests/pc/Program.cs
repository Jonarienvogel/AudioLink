// Testet die PC-Kette (Resampler + Opus) mit einem 1-kHz-Sinus: misst Rauschabstand pro 10-ms-Fenster
// nach Dekodierung. Ein Fenster gilt als "Glitch", wenn der Rest nach Sinus-Fit über -30 dB liegt.
using System.Diagnostics;
using AudioLink;
using Concentus;

int fails = 0;
foreach (int rate in new[] { 48000, 44100, 96000 })
{
    var packets = new List<byte[]>();
    var p = new Pipeline(rate, (b, n) => packets.Add(b[..n]));
    var rnd = new Random(1);
    int total = rate * 10; double ph = 0;
    var sw = Stopwatch.StartNew();
    for (int done = 0; done < total;)
    {
        int n = Math.Min(rnd.Next(64, 1500), total - done); // WASAPI liefert unregelmäßige Blöcke
        var buf = new float[n * 2];
        for (int i = 0; i < n; i++) { float v = 0.5f * MathF.Sin((float)ph); buf[i * 2] = v; buf[i * 2 + 1] = v; ph += 2 * Math.PI * 1000 / rate; }
        p.Push(buf, n); done += n;
    }
    double encMs = sw.Elapsed.TotalMilliseconds / packets.Count;
    var dec = OpusCodecFactory.CreateDecoder(48000, 2);
    var outL = new List<float>(); var tmp = new short[960];
    foreach (var pk in packets) { int n = dec.Decode(pk, tmp, 480); for (int i = 0; i < n; i++) outL.Add(tmp[i * 2] / 32768f); }
    var x = outL.ToArray();
    int bad = 0; double worst = -200; var snrs = new List<double>();
    for (int w = 10; w + 1 < x.Length / 480; w++) // erste 100 ms Einschwingen überspringen
    {
        double r = SineFit.ResidualDb(x, w * 480, 480, 1000, 48000);
        snrs.Add(r); worst = Math.Max(worst, r); if (r > -30) bad++;
    }
    snrs.Sort();
    double expected = total * 48000.0 / rate / 480;
    Console.WriteLine($"{rate,6} Hz: Pakete {packets.Count} (erwartet ~{expected:F0}), Ø {packets.Average(b => b.Length) * 100 * 8 / 1000:F0} kbit/s, " +
                      $"Rest median {snrs[snrs.Count / 2]:F1} dB, schlechtestes Fenster {worst:F1} dB, Glitches {bad}, Encode {encMs:F2} ms/Paket");
    if (bad > 0 || Math.Abs(packets.Count - expected) > 3 || encMs > 3) fails++;
}
Console.WriteLine(fails == 0 ? "PC-TEST OK" : "PC-TEST FEHLGESCHLAGEN");
return fails;

static class SineFit
{
    /// Rest-Energie nach bestem Sinus-Fit (Frequenz ±0,6 % gesucht) relativ zur Fenster-Energie, in dB.
    public static double ResidualDb(float[] x, int off, int n, double f0, double fs)
    {
        double e = 0; for (int i = 0; i < n; i++) e += x[off + i] * x[off + i];
        if (e < 1e-9) return 0; // Stille, wo Ton sein sollte = Glitch
        double best = double.MaxValue;
        for (double f = f0 * 0.994; f <= f0 * 1.006; f += 0.5)
        {
            double ss = 0, cc = 0, sc = 0, xs = 0, xc = 0, w = 2 * Math.PI * f / fs;
            for (int i = 0; i < n; i++) { double s = Math.Sin(w * i), c = Math.Cos(w * i), v = x[off + i]; ss += s * s; cc += c * c; sc += s * c; xs += v * s; xc += v * c; }
            double det = ss * cc - sc * sc, a = (xs * cc - xc * sc) / det, b = (xc * ss - xs * sc) / det;
            best = Math.Min(best, e - (a * xs + b * xc));
        }
        return 10 * Math.Log10(Math.Max(best, 1e-12) / e);
    }
}
