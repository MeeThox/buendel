using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace Buendel;

/// <summary>
/// Zeigt die Oberfläche. Es ist dieselbe wie auf dem Handy, ausgeliefert vom Kern auf diesem PC.
/// Gerechnet wird, solange das Fenster offen ist, auch verkleinert. Mit ihm endet alles.
/// </summary>
internal sealed class MainWindow : Form
{
    private static readonly Color Ground = Color.FromArgb(0x16, 0x18, 0x1D);
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    /// <summary>Wunsch der Oberfläche an Windows.</summary>
    private sealed record Wish(string? Do);

    private readonly WebView2 _web = new() { Dock = DockStyle.Fill, DefaultBackgroundColor = Ground };
    private readonly System.Windows.Forms.Timer _power = new() { Interval = 30_000 };
    private readonly RegisteredWaitHandle _front;
    private readonly Kern _kern;
    private Uri? _shown;
    private bool _loaded;
    private bool _awake;

    public MainWindow(Kern kern, EventWaitHandle front)
    {
        _kern = kern;
        Text = "Bündel";
        Icon = new Icon(typeof(MainWindow).Assembly.GetManifestResourceStream("Buendel.ico")!);
        BackColor = Ground;
        ClientSize = new Size(LogicalToDeviceUnits(1180), LogicalToDeviceUnits(780));
        MinimumSize = new Size(LogicalToDeviceUnits(420), LogicalToDeviceUnits(520));
        StartPosition = FormStartPosition.CenterScreen;
        Controls.Add(_web);

        // Beides meldet sich aus fremden Threads.
        var ui = SynchronizationContext.Current!;
        kern.Changed += () => ui.Post(_ => Follow(), null);
        _front = ThreadPool.RegisterWaitForSingleObject(front, (_, _) => ui.Post(_ => ComeForward(), null), null, Timeout.Infinite, false);
        _power.Tick += (_, _) => kern.TellPower();
        _power.Start();
        kern.Start();
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        var dark = 1;
        _ = DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int)); // Dunkle Titelleiste
    }

    protected override async void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        try
        {
            var environment = await CoreWebView2Environment.CreateAsync(null, Path.Combine(Kern.Root, "WebView"));
            await _web.EnsureCoreWebView2Async(environment);
        }
        catch (Exception error)
        {
            if (IsDisposed) return;
            MessageBox.Show(this, $"Das Fenster braucht die WebView2-Laufzeit von Microsoft. Bei Windows 11 ist sie dabei.\n\n{error.Message}", "Bündel");
            Close();
            return;
        }
        var core = _web.CoreWebView2;
        core.Settings.AreDevToolsEnabled = false;
        core.Settings.IsStatusBarEnabled = false;
        core.WebMessageReceived += OnMessage;
        core.NavigationStarting += OnNavigate;
        core.NavigationCompleted += (_, _) =>
        {
            _loaded = true;
            if (_shown is null) ShowProgress();
        };
        core.NewWindowRequested += (_, request) =>
        {
            request.Handled = true;
            OpenOutside(request.Uri);
        };
        ShowStart();
        Follow();
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        _front.Unregister(null);
        _power.Dispose();
        base.OnFormClosed(e);
    }

    /// <summary>Kommt bei jeder Änderung am Kern.</summary>
    private void Follow()
    {
        if (IsDisposed) return;
        if (_awake != _kern.Computing)
        {
            _awake = _kern.Computing;
            // Solange gerechnet wird, schläft der PC nicht ein. Der Bildschirm darf ausgehen.
            _ = SetThreadExecutionState(_awake ? 0x80000001 : 0x80000000);
        }
        if (_web.CoreWebView2 is null) return;
        if (_kern.Address is { } address)
        {
            if (_shown == address) return;
            _shown = address;
            _web.CoreWebView2.Navigate(address.AbsoluteUri);
        }
        else if (_shown is not null) ShowStart();
        else ShowProgress();
    }

    private void ComeForward()
    {
        if (IsDisposed) return;
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Activate();
    }

    private void ShowStart()
    {
        _shown = null;
        _loaded = false;
        using var page = new StreamReader(typeof(MainWindow).Assembly.GetManifestResourceStream("start.html")!);
        _web.CoreWebView2.NavigateToString(page.ReadToEnd());
    }

    private void ShowProgress()
    {
        if (_loaded) Post(new { state = _kern.State.ToString(), problem = _kern.Problem });
    }

    private void Post(object message) => _web.CoreWebView2.PostWebMessageAsJson(JsonSerializer.Serialize(message, Json));

    private async void OnMessage(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        switch (JsonSerializer.Deserialize<Wish>(e.WebMessageAsJson, Json)?.Do)
        {
            case "neu":
                _kern.Retry();
                break;
            case "stand":
                await TellFirewall();
                break;
            case "firewall":
                await Firewall.Ask();
                await TellFirewall();
                break;
        }
    }

    private async Task TellFirewall()
    {
        var open = await Task.Run(() => Firewall.IsOpen(Kern.Java));
        if (!IsDisposed && _shown is not null) Post(new { firewall = open });
    }

    /// <summary>In diesem Fenster läuft nur Bündel selbst. Alles andere gehört in den Browser.</summary>
    private void OnNavigate(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        if (!Uri.TryCreate(e.Uri, UriKind.Absolute, out var target)) return;
        var allowed = _shown is null ? target.Scheme is "about" or "data" : target.Scheme == "http" && target.Authority == _shown.Authority;
        if (allowed) return;
        e.Cancel = true;
        if (e.IsUserInitiated) OpenOutside(e.Uri);
    }

    private static void OpenOutside(string address)
    {
        if (Uri.TryCreate(address, UriKind.Absolute, out var target) && target.Scheme is "http" or "https")
        {
            Process.Start(new ProcessStartInfo(target.AbsoluteUri) { UseShellExecute = true });
        }
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr window, int attribute, ref int value, int size);

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint flags);
}
