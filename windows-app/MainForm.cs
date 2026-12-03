using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Security.Principal;

namespace NexusTouchpadPC;

internal sealed class MainForm : Form
{
    private const string FirewallRule = "NexusTouchpad UDP 50506";

    private readonly AppConfig _config;
    private readonly NetworkServer _server;
    private string _pin = AppConfig.NewPin();

    private readonly Label _title = MakeLabel("NexusTouchpad", 15F, FontStyle.Bold, 20, 14, 230, 32);
    private readonly Label _themeLabel = MakeLabel("Dark mode", 9F, FontStyle.Regular, 260, 20, 88, 22);
    private readonly ToggleSwitch _themeToggle = new() { Location = new Point(354, 19) };

    private readonly Panel _idCard = new() { Bounds = new Rectangle(20, 58, 380, 112) };
    private readonly Label _idCaption = MakeLabel("APP ID", 8.5F, FontStyle.Bold, 14, 8, 120, 18);
    private readonly Label _idValue = MakeLabel("", 28F, FontStyle.Bold, 10, 28, 240, 62);
    private readonly Button _copyButton = MakeButton("Copy", 258, 24, 108, 32);
    private readonly Button _newIdButton = MakeButton("Regenerate ID", 258, 66, 108, 32);

    private readonly Panel _pinCard = new() { Bounds = new Rectangle(20, 180, 380, 92) };
    private readonly Label _pinCaption = MakeLabel("PIN", 8.5F, FontStyle.Bold, 14, 8, 120, 18);
    private readonly Label _pinValue = MakeLabel("", 26F, FontStyle.Bold, 10, 28, 240, 56);
    private readonly Button _newPinButton = MakeButton("New PIN", 258, 30, 108, 32);

    private readonly Label _statusDot = MakeLabel("●", 14F, FontStyle.Regular, 18, 282, 24, 28);
    private readonly Label _statusText = MakeLabel("Disconnected", 10F, FontStyle.Bold, 44, 286, 356, 22);

    private readonly Label _ipCaption = MakeLabel("LOCAL IPv4", 8.5F, FontStyle.Bold, 20, 318, 200, 18);
    private readonly ListBox _ipList = new()
    {
        Bounds = new Rectangle(20, 340, 380, 76),
        BorderStyle = BorderStyle.FixedSingle,
        IntegralHeight = false,
    };

    private readonly CheckBox _cloudCheck = new()
    {
        Text = "Allow control through Cloud Relay (less secure)",
        Bounds = new Rectangle(20, 428, 380, 24),
    };
    private readonly Label _serviceText = MakeLabel("", 8.5F, FontStyle.Regular, 20, 460, 380, 20);

    private readonly NotifyIcon _tray = new();
    private readonly ContextMenuStrip _trayMenu = new();
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 500 };

    private int _ticks;
    private bool _exiting;
    private bool _trayHintShown;
    private Color _muted;

    public MainForm(AppConfig config)
    {
        _config = config;
        _server = new NetworkServer(config.AppId, _pin);

        BuildLayout();
        BuildTray();

        _themeToggle.Checked = config.DarkMode;
        _themeToggle.CheckedChanged += (_, _) =>
        {
            _config.DarkMode = _themeToggle.Checked;
            _config.Save();
            ApplyTheme();
        };

        _copyButton.Click += (_, _) => CopyAppId();
        _idValue.Click += (_, _) => CopyAppId();
        _idValue.Cursor = Cursors.Hand;

        _newIdButton.Click += (_, _) =>
        {
            _config.AppId = AppConfig.NewAppId();
            _config.Save();
            _server.SetCredentials(_config.AppId, _pin);
            ShowCredentials();
        };

        _newPinButton.Click += (_, _) =>
        {
            _pin = AppConfig.NewPin();
            _server.SetCredentials(_config.AppId, _pin);
            ShowCredentials();
        };

        _cloudCheck.CheckedChanged += (_, _) => OnCloudToggled();

        _server.ApprovalRequested += peer =>
        {
            if (IsHandleCreated) BeginInvoke(new Action(() => AskApproval(peer)));
        };

        _timer.Tick += (_, _) => RefreshStatus();

        ShowCredentials();
        ApplyTheme();
    }

    protected override void OnLoad(EventArgs e)
    {
        base.OnLoad(e);
        Task.Run(EnsureFirewallRule);
        _server.Start();
        RefreshIps();
        RefreshStatus();
        _timer.Start();
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        ApplyTitleBarTheme();
    }

    protected override void OnResize(EventArgs e)
    {
        base.OnResize(e);
        if (WindowState == FormWindowState.Minimized && !_exiting) HideToTray();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (e.CloseReason == CloseReason.UserClosing && !_exiting)
        {
            e.Cancel = true;
            HideToTray();
            return;
        }

        _exiting = true;
        _timer.Stop();
        _tray.Visible = false;
        _server.Dispose();
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _timer.Dispose();
            _tray.Dispose();
            _trayMenu.Dispose();
            _server.Dispose();
        }
        base.Dispose(disposing);
    }

    private void BuildLayout()
    {
        SuspendLayout();
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        Text = "NexusTouchpad";
        Font = new Font("Segoe UI", 9F);
        ClientSize = new Size(420, 500);
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        Icon = SystemIcons.Application;

        _idCard.Controls.AddRange(new Control[] { _idCaption, _idValue, _copyButton, _newIdButton });
        _pinCard.Controls.AddRange(new Control[] { _pinCaption, _pinValue, _newPinButton });
        Controls.AddRange(new Control[]
        {
            _title, _themeLabel, _themeToggle, _idCard, _pinCard,
            _statusDot, _statusText, _ipCaption, _ipList, _cloudCheck, _serviceText,
        });

        ResumeLayout(false);
        PerformLayout();
    }

    private void BuildTray()
    {
        _trayMenu.Items.Add("Open NexusTouchpad", null, (_, _) => ShowFromTray());
        _trayMenu.Items.Add("Exit", null, (_, _) =>
        {
            _exiting = true;
            Close();
        });

        _tray.Icon = SystemIcons.Application;
        _tray.Text = "NexusTouchpad";
        _tray.ContextMenuStrip = _trayMenu;
        _tray.DoubleClick += (_, _) => ShowFromTray();
        _tray.Visible = true;
    }

    private static Label MakeLabel(string text, float size, FontStyle style, int x, int y, int w, int h) => new()
    {
        Text = text,
        Font = new Font("Segoe UI", size, style),
        Bounds = new Rectangle(x, y, w, h),
        TextAlign = ContentAlignment.MiddleLeft,
        BackColor = Color.Transparent,
    };

    private static Button MakeButton(string text, int x, int y, int w, int h) => new()
    {
        Text = text,
        Bounds = new Rectangle(x, y, w, h),
        FlatStyle = FlatStyle.Flat,
        Cursor = Cursors.Hand,
    };

    private void ApplyTheme()
    {
        bool dark = _config.DarkMode;
        Color back = dark ? Color.FromArgb(18, 20, 26) : Color.FromArgb(244, 246, 250);
        Color card = dark ? Color.FromArgb(30, 33, 43) : Color.White;
        Color text = dark ? Color.FromArgb(236, 238, 244) : Color.FromArgb(26, 28, 36);
        Color button = dark ? Color.FromArgb(48, 53, 68) : Color.FromArgb(232, 235, 243);
        Color accent = dark ? Color.FromArgb(110, 168, 255) : Color.FromArgb(32, 98, 214);
        _muted = dark ? Color.FromArgb(148, 155, 172) : Color.FromArgb(100, 107, 122);

        BackColor = back;
        ForeColor = text;
        _idCard.BackColor = card;
        _pinCard.BackColor = card;

        _title.ForeColor = text;
        _statusText.ForeColor = text;
        _idValue.ForeColor = accent;
        _pinValue.ForeColor = text;
        foreach (var label in new[] { _themeLabel, _idCaption, _pinCaption, _ipCaption, _serviceText })
            label.ForeColor = _muted;

        foreach (var b in new[] { _copyButton, _newIdButton, _newPinButton })
        {
            b.BackColor = button;
            b.ForeColor = text;
            b.FlatAppearance.BorderSize = 0;
        }

        _ipList.BackColor = card;
        _ipList.ForeColor = text;
        _cloudCheck.ForeColor = text;
        _themeToggle.Invalidate();

        ApplyTitleBarTheme();
        RefreshStatus();
        Invalidate(true);
    }

    private void ApplyTitleBarTheme()
    {
        if (!IsHandleCreated) return;
        int dark = _config.DarkMode ? 1 : 0;
        _ = DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    private void ShowCredentials()
    {
        _idValue.Text = $"{_config.AppId[..3]}-{_config.AppId[3..]}";
        _pinValue.Text = _pin;
    }

    private void CopyAppId()
    {
        try
        {
            Clipboard.SetText(_config.AppId);
            _copyButton.Text = "Copied";
            _ticks = 0;
        }
        catch (ExternalException)
        {
            _copyButton.Text = "Try again";
        }
    }

    private void OnCloudToggled()
    {
        if (_cloudCheck.Checked)
        {
            var answer = MessageBox.Show(this,
                "Cloud Relay uses a public, unencrypted broker, and the PIN is visible there. " +
                "A stranger who finds it could control this PC.\n\n" +
                "Enable it only while you need it. Continue?",
                "Cloud Relay", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2);
            if (answer != DialogResult.Yes)
            {
                _cloudCheck.Checked = false;
                return;
            }
        }
        _server.SetCloudEnabled(_cloudCheck.Checked);
    }

    private void AskApproval(string peer)
    {
        if (_exiting) return;
        ShowFromTray();
        var answer = MessageBox.Show(this,
            $"Allow the device at {peer} to control this PC's mouse and keyboard?\n\n" +
            "(Press \"New PIN\" to reset all decisions.)",
            "New device", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2);
        _server.ResolveApproval(peer, answer == DialogResult.Yes);
    }

    private void RefreshStatus()
    {
        _ticks++;
        if (_ticks == 4) _copyButton.Text = "Copy";
        if (_ticks % 10 == 0) RefreshIps();

        var link = _server.PollLink();
        _statusText.Text = link.Kind switch
        {
            LinkKind.Lan => $"Connected via LAN Direct ({link.Peer})",
            LinkKind.Cloud => "Connected via Cloud Relay",
            _ => "Disconnected",
        };
        _statusDot.ForeColor = link.Kind switch
        {
            LinkKind.Lan => Color.FromArgb(52, 199, 120),
            LinkKind.Cloud => Color.FromArgb(240, 170, 50),
            _ => _muted,
        };

        string udp = _server.UdpError is null ? $"UDP {NetworkServer.UdpPort} ready" : $"UDP error: {_server.UdpError}";
        string broker = _server.BrokerOnline ? "Broker online" : "Broker offline";
        _serviceText.Text = $"{udp}  ·  {broker}";
    }

    private void RefreshIps()
    {
        var ips = NetworkServer.GetLocalIPv4();
        if (ips.Length == 0) ips = new[] { "No network" };
        if (_ipList.Items.Cast<string>().SequenceEqual(ips)) return;
        _ipList.Items.Clear();
        _ipList.Items.AddRange(ips.Cast<object>().ToArray());
    }

    private void HideToTray()
    {
        Hide();
        if (_trayHintShown) return;
        _trayHintShown = true;
        _tray.ShowBalloonTip(2000, "NexusTouchpad", "Still running in the system tray.", ToolTipIcon.Info);
    }

    private void ShowFromTray()
    {
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    private static void EnsureFirewallRule()
    {
        try
        {
            using var identity = WindowsIdentity.GetCurrent();
            if (!new WindowsPrincipal(identity).IsInRole(WindowsBuiltInRole.Administrator)) return;
            if (RunNetsh($"advfirewall firewall show rule name=\"{FirewallRule}\"") == 0) return;
            RunNetsh($"advfirewall firewall add rule name=\"{FirewallRule}\" dir=in action=allow " +
                     $"protocol=UDP localport={NetworkServer.UdpPort} remoteip=localsubnet");
        }
        catch (Exception)
        {
            // Best effort.
        }
    }

    private static int RunNetsh(string arguments)
    {
        using var process = Process.Start(new ProcessStartInfo
        {
            FileName = Path.Combine(Environment.SystemDirectory, "netsh.exe"),
            Arguments = arguments,
            UseShellExecute = false,
            CreateNoWindow = true,
        });
        if (process == null || !process.WaitForExit(5000)) return -1;
        return process.ExitCode;
    }
}

internal sealed class ToggleSwitch : CheckBox
{
    public ToggleSwitch()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer, true);
        AutoSize = false;
        Size = new Size(46, 24);
        Cursor = Cursors.Hand;
        AccessibleName = "Dark mode";
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        g.Clear(Parent?.BackColor ?? SystemColors.Control);
        g.SmoothingMode = SmoothingMode.AntiAlias;

        int h = Height - 2;
        int w = Width - 2;
        using var track = new GraphicsPath();
        track.AddArc(1, 1, h, h, 90, 180);
        track.AddArc(1 + w - h, 1, h, h, 270, 180);
        track.CloseFigure();

        using var trackBrush = new SolidBrush(Checked ? Color.FromArgb(62, 130, 247) : Color.FromArgb(170, 176, 190));
        g.FillPath(trackBrush, track);

        int knob = h - 6;
        int x = Checked ? 1 + w - knob - 3 : 4;
        g.FillEllipse(Brushes.White, x, 4, knob, knob);
    }
}
