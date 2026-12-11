using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace AudioLink;

/// <summary>
/// Nimmt den Windows-Systemton (WASAPI Loopback) auf, wandelt ihn in 48 kHz Stereo
/// und schickt ihn als Opus (10-ms-Pakete) per UDP an alle angemeldeten Handys.
/// Protokoll (alle Pakete beginnen mit "ALNK"):
///   Handy→PC  [ALNK][1]            HELLO (Keepalive, jede Sekunde)
///   PC→Handy  [ALNK][3][Name]     ACK
///   PC→Handy  [ALNK][4|5][seq u32 LE][len u16][Opus 10 ms, 48 kHz Stereo, 160 kbit/s][Opus von seq-1]  (5 = nach Pause)
///   PC→LAN    "ALNK|B|<Name>"      Beacon (Broadcast Port 49200, alle 2 s)
/// </summary>
sealed class AudioServer : IDisposable
{
    public const int BeaconPort = 49200, ControlPort = 49201;
    const int Header = 9;
    static readonly byte[] Magic = { (byte)'A', (byte)'L', (byte)'N', (byte)'K' };

    readonly UdpClient udp = new(new IPEndPoint(IPAddress.Any, ControlPort));
    readonly Dictionary<IPEndPoint, DateTime> clients = new();
    readonly object gate = new();
    readonly CancellationTokenSource cts = new();
    readonly MMDeviceEnumerator enumerator = new();

    WasapiCapture? capture;
    string? captureDeviceId;
    uint seq;

    Pipeline? pipeline;
    float[] stereo = Array.Empty<float>();
    readonly byte[] packet = new byte[Header + 2 + 2800];
    readonly byte[] prev = new byte[1400];
    int prevLen;
    readonly System.Diagnostics.Stopwatch sinceSend = System.Diagnostics.Stopwatch.StartNew();

    [ThreadStatic] static bool boosted;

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
        var c = new LowLatencyLoopback(dev);
        var f = c.WaveFormat;
        pipeline = new Pipeline(f.SampleRate, Send);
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
        if (!boosted) { Native.BoostThread(); boosted = true; }
        var f = ((WasapiCapture)s!).WaveFormat;
        int ch = f.Channels, bps = f.BitsPerSample / 8, frames = e.BytesRecorded / f.BlockAlign;
        bool isFloat = f.Encoding == WaveFormatEncoding.IeeeFloat ||
                       (f is WaveFormatExtensible wx && wx.SubFormat == new Guid("00000003-0000-0010-8000-00aa00389b71"));
        var buf = e.Buffer;
        if (stereo.Length < frames * 2) stereo = new float[frames * 2];
        for (int i = 0; i < frames; i++)
        {
            int o = i * f.BlockAlign;
            float l = Read(buf, o, bps, isFloat);
            stereo[i * 2] = l;
            stereo[i * 2 + 1] = ch > 1 ? Read(buf, o + bps, bps, isFloat) : l;
        }
        try { pipeline?.Push(stereo, frames); }
        catch (Exception ex) { LastError = ex.Message; }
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

    void Send(byte[] opus, int len)
    {
        Array.Copy(Magic, packet, 4);
        // Typ 5 = erstes Paket nach einer Pause (Windows liefert bei Stille keine Daten) → Handy weiß: kein Netzproblem
        packet[4] = (byte)(sinceSend.ElapsedMilliseconds > 80 ? 5 : 4);
        sinceSend.Restart();
        BitConverter.TryWriteBytes(packet.AsSpan(5, 4), seq++);
        // [Länge u16][aktuelles Opus-Paket][vorheriges Opus-Paket] → einzelne Verluste werden exakt wiederhergestellt
        BitConverter.TryWriteBytes(packet.AsSpan(Header, 2), (ushort)len);
        Array.Copy(opus, 0, packet, Header + 2, len);
        int red = packet[4] == 5 ? 0 : prevLen;
        Array.Copy(prev, 0, packet, Header + 2 + len, red);
        Array.Copy(opus, prev, len); prevLen = len;
        int total = Header + 2 + len + red;
        IPEndPoint[] targets;
        lock (gate) targets = clients.Keys.ToArray();
        foreach (var t in targets)
            try { udp.Send(packet, total, t); } catch { }
    }

    public void Dispose()
    {
        cts.Cancel();
        StopCapture();
        udp.Dispose();
        enumerator.Dispose();
    }
}

/// <summary>
/// Loopback mit 20-ms-Puffer statt NAudio-Standard 100 ms: NAudio pollt mit halber Puffergröße,
/// also alle 10 ms statt alle 50 ms → keine 50-ms-Schübe mehr, ~20 ms weniger Latenz und viel weniger Jitter.
/// </summary>
sealed class LowLatencyLoopback : WasapiCapture
{
    public LowLatencyLoopback(MMDevice dev) : base(dev, false, 20) { }
    protected override AudioClientStreamFlags GetAudioClientStreamFlags() =>
        AudioClientStreamFlags.Loopback | base.GetAudioClientStreamFlags();
}

static class Native
{
    [System.Runtime.InteropServices.DllImport("winmm.dll")] static extern uint timeBeginPeriod(uint ms);
    [System.Runtime.InteropServices.DllImport("avrt.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    static extern IntPtr AvSetMmThreadCharacteristics(string task, ref uint index);

    /// <summary>1-ms-Timer, damit Thread.Sleep(10) wirklich 10 ms dauert (Standard: 15,6 ms).</summary>
    public static void PreciseTimers() { try { timeBeginPeriod(1); } catch { } }

    /// <summary>Aufnahme-Thread als Echtzeit-Audio-Thread (MMCSS "Pro Audio") einplanen.</summary>
    public static void BoostThread()
    {
        try { uint i = 0; AvSetMmThreadCharacteristics("Pro Audio", ref i); } catch { }
        try { Thread.CurrentThread.Priority = ThreadPriority.Highest; } catch { }
    }
}
