using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using Concentus;
using Concentus.Enums;

namespace AudioLink;

/// <summary>
/// Nimmt den Windows-Systemton (WASAPI Loopback) auf, wandelt ihn in 48 kHz Stereo
/// und schickt ihn als Opus (10-ms-Pakete) per UDP an alle angemeldeten Handys.
/// Protokoll (alle Pakete beginnen mit "ALNK"):
///   Handy→PC  [ALNK][1]            HELLO (Keepalive, jede Sekunde)
///   PC→Handy  [ALNK][3][Name]     ACK
///   PC→Handy  [ALNK][4][seq u32 LE][Opus-Paket, 10 ms, 48 kHz Stereo, 128 kbit/s VBR]
///   PC→LAN    "ALNK|B|<Name>"      Beacon (Broadcast Port 49200, alle 2 s)
/// </summary>
sealed class AudioServer : IDisposable
{
    public const int BeaconPort = 49200, ControlPort = 49201;
    const int OutRate = 48000, FrameSamples = 480, Header = 9, Bitrate = 128000; // 10 ms Opus-Frames
    static readonly byte[] Magic = { (byte)'A', (byte)'L', (byte)'N', (byte)'K' };

    readonly UdpClient udp = new(new IPEndPoint(IPAddress.Any, ControlPort));
    readonly Dictionary<IPEndPoint, DateTime> clients = new();
    readonly object gate = new();
    readonly CancellationTokenSource cts = new();
    readonly MMDeviceEnumerator enumerator = new();

    WasapiLoopbackCapture? capture;
    string? captureDeviceId;
    uint seq;

    // Resampler-Zustand
    readonly List<float> pend = new();
    double pos;
    double ratio = 1;
    readonly byte[] packet = new byte[Header + 1400];
    readonly short[] pcm = new short[FrameSamples * 2];
    IOpusEncoder? enc;
    int packetFill;

    public string? LastError { get; private set; }
    public int ClientCount { get { lock (gate) return clients.Count; } }

    public void Start()
    {
        Task.Run(ReceiveLoop);
        Task.Run(MaintenanceLoop);
        Task.Run(BeaconLoop);
    }

    async Task ReceiveLoop()
    {
        while (!cts.IsCancellationRequested)
        {
            try
            {
                var r = await udp.ReceiveAsync(cts.Token);
                var d = r.Buffer;
                if (d.Length < 5 || d[0] != Magic[0] || d[1] != Magic[1] || d[2] != Magic[2] || d[3] != Magic[3]) continue;
                if (d[4] != 1) continue;
                lock (gate) clients[r.RemoteEndPoint] = DateTime.UtcNow;
                var name = Encoding.UTF8.GetBytes(Environment.MachineName);
                var ack = new byte[5 + name.Length];
                Array.Copy(Magic, ack, 4); ack[4] = 3; name.CopyTo(ack, 5);
                await udp.SendAsync(ack, ack.Length, r.RemoteEndPoint);
            }
            catch (OperationCanceledException) { return; }
            catch (Exception) { await Task.Delay(200); }
        }
    }

    async Task BeaconLoop()
    {
        var msg = Encoding.UTF8.GetBytes("ALNK|B|" + Environment.MachineName);
        using var b = new UdpClient { EnableBroadcast = true };
        while (!cts.IsCancellationRequested)
        {
            try
            {
                foreach (var ep in BroadcastTargets()) b.Send(msg, msg.Length, ep);
            }
            catch { /* Netz gerade nicht da */ }
            try { await Task.Delay(2000, cts.Token); } catch { return; }
        }
    }

    static IEnumerable<IPEndPoint> BroadcastTargets()
    {
        yield return new IPEndPoint(IPAddress.Broadcast, BeaconPort);
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily != AddressFamily.InterNetwork || ua.IPv4Mask == null) continue;
                var ip = ua.Address.GetAddressBytes();
                var m = ua.IPv4Mask.GetAddressBytes();
                var bc = new byte[4];
                for (int i = 0; i < 4; i++) bc[i] = (byte)(ip[i] | ~m[i]);
                yield return new IPEndPoint(new IPAddress(bc), BeaconPort);
            }
        }
    }

    async Task MaintenanceLoop()
    {
        while (!cts.IsCancellationRequested)
        {
            try
            {
                int n;
                lock (gate)
                {
                    var now = DateTime.UtcNow;
                    foreach (var k in clients.Where(c => now - c.Value > TimeSpan.FromSeconds(4)).Select(c => c.Key).ToList())
                        clients.Remove(k);
                    n = clients.Count;
                }
                if (n > 0)
                {
                    string? cur = null;
                    try { cur = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia).ID; } catch { }
                    if (capture != null && cur != null && cur != captureDeviceId) StopCapture(); // Ausgabegerät gewechselt
                    if (capture == null) StartCapture();
                }
                else if (capture != null) StopCapture();
            }
            catch (Exception ex) { LastError = ex.Message; StopCapture(); }
            try { await Task.Delay(1000, cts.Token); } catch { return; }
        }
    }

    void StartCapture()
    {
        var dev = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        var c = new WasapiLoopbackCapture(dev);
        var f = c.WaveFormat;
        ratio = f.SampleRate / (double)OutRate;
        pend.Clear(); pos = 0; packetFill = 0;
        enc = OpusCodecFactory.CreateEncoder(OutRate, 2, OpusApplication.OPUS_APPLICATION_AUDIO);
        enc.Bitrate = Bitrate; enc.UseVBR = true; enc.Complexity = 6;
        c.DataAvailable += OnData;
        c.RecordingStopped += (_, e) =>
        {
            if (e.Exception != null) LastError = e.Exception.Message;
            if (ReferenceEquals(capture, c)) { capture = null; }
        };
        capture = c;
        captureDeviceId = dev.ID;
        c.StartRecording();
        LastError = null;
    }

    void StopCapture()
    {
        var c = capture;
        capture = null;
        if (c == null) return;
        try { c.DataAvailable -= OnData; c.StopRecording(); c.Dispose(); } catch { }
    }

    void OnData(object? s, WaveInEventArgs e)
    {
        var f = ((WasapiLoopbackCapture)s!).WaveFormat;
        int ch = f.Channels, bps = f.BitsPerSample / 8, frames = e.BytesRecorded / f.BlockAlign;
        bool isFloat = f.Encoding == WaveFormatEncoding.IeeeFloat ||
                       (f is WaveFormatExtensible wx && wx.SubFormat == new Guid("00000003-0000-0010-8000-00aa00389b71"));
        var buf = e.Buffer;
        for (int i = 0; i < frames; i++)
        {
            int o = i * f.BlockAlign;
            float l = Read(buf, o, bps, isFloat);
            float r = ch > 1 ? Read(buf, o + bps, bps, isFloat) : l;
            pend.Add(l); pend.Add(r);
        }
        // linear resample → 48 kHz
        while ((int)pos + 1 < pend.Count / 2)
        {
            int i = (int)pos; float t = (float)(pos - i);
            float l = pend[i * 2] + (pend[i * 2 + 2] - pend[i * 2]) * t;
            float r = pend[i * 2 + 1] + (pend[i * 2 + 3] - pend[i * 2 + 1]) * t;
            Emit(l); Emit(r);
            pos += ratio;
        }
        int drop = (int)pos;
        if (drop > 0) { pend.RemoveRange(0, Math.Min(drop * 2, pend.Count)); pos -= drop; }
    }

    static float Read(byte[] b, int o, int bps, bool isFloat)
    {
        if (isFloat && bps == 4) return BitConverter.ToSingle(b, o);
        return bps switch
        {
            2 => BitConverter.ToInt16(b, o) / 32768f,
            3 => ((b[o] << 8 | b[o + 1] << 16 | b[o + 2] << 24) >> 8) / 8388608f,
            4 => BitConverter.ToInt32(b, o) / 2147483648f,
            _ => 0f
        };
    }

    void Emit(float v)
    {
        pcm[packetFill++] = (short)Math.Clamp((int)Math.Round(v * 32767f), short.MinValue, short.MaxValue);
        if (packetFill < pcm.Length) return;
        packetFill = 0;
        int len;
        try { len = enc!.Encode(pcm, FrameSamples, packet.AsSpan(Header), 1400); }
        catch (Exception ex) { LastError = ex.Message; return; }
        if (len <= 1) return;
        Array.Copy(Magic, packet, 4);
        packet[4] = 4; // Opus
        BitConverter.TryWriteBytes(packet.AsSpan(5, 4), seq++);
        IPEndPoint[] targets;
        lock (gate) targets = clients.Keys.ToArray();
        foreach (var t in targets)
            try { udp.Send(packet, Header + len, t); } catch { }
    }

    public void Dispose()
    {
        cts.Cancel();
        StopCapture();
        udp.Dispose();
        enumerator.Dispose();
    }
}
