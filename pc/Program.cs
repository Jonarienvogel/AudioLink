using System.Drawing;
using System.Drawing.Drawing2D;
using Microsoft.Win32;

namespace AudioLink;

static class Program
{
    [STAThread]
    static void Main()
    {
        using var mutex = new Mutex(true, "AudioLink.SingleInstance", out bool first);
        if (!first) return;
        Native.PreciseTimers();
        ApplicationConfiguration.Initialize();
        Application.Run(new TrayApp());
    }
}

/// <summary>Autostart via HKCU\...\Run (kein Admin nötig).</summary>
static class Autostart
{
    const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    const string Name = "AudioLink";

    public static bool Enabled
    {
        get { using var k = Registry.CurrentUser.OpenSubKey(RunKey); return k?.GetValue(Name) != null; }
    }

    public static void Set(bool on)
    {
        using var k = Registry.CurrentUser.CreateSubKey(RunKey);
        if (on) k.SetValue(Name, $"\"{Environment.ProcessPath}\"");
        else k.DeleteValue(Name, false);
    }

    /// <summary>Beim allerersten Start Autostart einschalten.</summary>
    public static void InitFirstRun()
    {
        using var k = Registry.CurrentUser.CreateSubKey(@"Software\AudioLink");
        if (k.GetValue("Initialized") == null) { Set(true); k.SetValue("Initialized", 1); }
    }
}

sealed class TrayApp : ApplicationContext
{
    readonly NotifyIcon tray;
    readonly AudioServer server = new();
    readonly ToolStripMenuItem statusItem = new("Starte…") { Enabled = false };
    readonly ToolStripMenuItem autoItem = new("Mit Windows starten") { CheckOnClick = true };
    readonly System.Windows.Forms.Timer timer = new() { Interval = 1000 };

    public TrayApp()
    {
        Autostart.InitFirstRun();
        autoItem.Checked = Autostart.Enabled;
        autoItem.CheckedChanged += (_, _) => Autostart.Set(autoItem.Checked);

        var menu = new ContextMenuStrip();
        menu.Items.Add(statusItem);
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(autoItem);
        menu.Items.Add("Beenden", null, (_, _) => Exit());

        tray = new NotifyIcon { Icon = MakeIcon(), Visible = true, ContextMenuStrip = menu, Text = "AudioLink" };
        timer.Tick += (_, _) => UpdateStatus();
        timer.Start();
        server.Start();
        UpdateStatus();
    }

    void UpdateStatus()
    {
        int n = server.ClientCount;
        string s = n > 0 ? $"Streamt an {n} Gerät{(n > 1 ? "e" : "")}" : "Wartet auf Handy";
        if (server.LastError != null) s = "Fehler: " + server.LastError;
        statusItem.Text = s;
        tray.Text = ("AudioLink – " + s).Length > 63 ? "AudioLink" : "AudioLink – " + s;
    }

    void Exit()
    {
        timer.Stop();
        tray.Visible = false;
        server.Dispose();
        tray.Dispose();
        Application.Exit();
    }

    static Icon MakeIcon()
    {
        using var bmp = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            using var bg = new SolidBrush(Color.FromArgb(30, 136, 229));
            g.FillEllipse(bg, 1, 1, 30, 30);
            using var pen = new Pen(Color.White, 3f) { StartCap = LineCap.Round, EndCap = LineCap.Round };
            g.DrawArc(pen, 6, 8, 16, 16, -50, 100);
            g.DrawArc(pen, 2, 3, 26, 26, -50, 100);
            using var wh = new SolidBrush(Color.White);
            g.FillEllipse(wh, 7, 13, 6, 6);
        }
        return Icon.FromHandle(bmp.GetHicon());
    }
}
