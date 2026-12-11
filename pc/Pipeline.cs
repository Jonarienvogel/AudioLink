using Concentus;
using Concentus.Enums;
using NAudio.Dsp;

namespace AudioLink;

/// <summary>
/// Plattformunabhängige Audio-Kette (ohne WASAPI, damit sie auf jedem OS getestet werden kann):
/// Stereo-Float beliebiger Samplerate → Sinc-Resampler (WDL) → 48 kHz → 10-ms-Opus-Pakete.
/// </summary>
public sealed class Pipeline
{
    public const int OutRate = 48000, FrameSamples = 480, Bitrate = 160000;

    readonly IOpusEncoder enc;
    readonly WdlResampler? rs;
    readonly int inRate;
    readonly short[] pcm = new short[FrameSamples * 2];
    readonly byte[] opus = new byte[1400];
    readonly Action<byte[], int> onPacket;
    float[] rsOut = Array.Empty<float>();
    int fill;

    public Pipeline(int inRate, Action<byte[], int> onPacket)
    {
        this.inRate = inRate;
        this.onPacket = onPacket;
        enc = OpusCodecFactory.CreateEncoder(OutRate, 2, OpusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY); // reiner CELT-Modus: 2,5 statt 6,5 ms Codec-Verzögerung
        enc.Bitrate = Bitrate;
        enc.UseVBR = true;
        enc.UseConstrainedVBR = false;
        enc.Complexity = 10;
        enc.SignalType = OpusSignal.OPUS_SIGNAL_MUSIC;
        if (inRate != OutRate)
        {
            rs = new WdlResampler();
            rs.SetMode(true, 0, true, 64, 32); // Sinc, hohe Qualität
            rs.SetFilterParms();
            rs.SetFeedMode(true);
            rs.SetRates(inRate, OutRate);
        }
    }

    /// <summary>Interleaved Stereo-Float, frames = Anzahl Stereo-Frames.</summary>
    public void Push(float[] st, int frames)
    {
        if (rs == null)
        {
            for (int i = 0; i < frames * 2; i++) Emit(st[i]);
            return;
        }
        rs.ResamplePrepare(frames, 2, out float[] inBuf, out int inOff);
        Array.Copy(st, 0, inBuf, inOff, frames * 2);
        int maxOut = (int)(frames * (double)OutRate / inRate) + 64;
        if (rsOut.Length < maxOut * 2) rsOut = new float[maxOut * 2];
        int outFrames = rs.ResampleOut(rsOut, 0, frames, maxOut, 2);
        for (int i = 0; i < outFrames * 2; i++) Emit(rsOut[i]);
    }

    void Emit(float v)
    {
        pcm[fill++] = (short)Math.Clamp((int)MathF.Round(v * 32767f), short.MinValue, short.MaxValue);
        if (fill < pcm.Length) return;
        fill = 0;
        int len = enc.Encode(pcm, FrameSamples, opus, opus.Length);
        if (len > 1) onPacket(opus, len);
    }
}
