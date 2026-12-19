using Microsoft.Win32;
using System.ComponentModel;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;

namespace LanPower.Trusted;

internal sealed class MainForm : Form
{
    internal const string Title = "LanPower Trusted";
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunName = "LanPowerTrusted";
    private static readonly Color Accent = Color.FromArgb(27, 88, 194);
    private static readonly Color Muted = Color.FromArgb(77, 96, 120);
    private static readonly Color Warning = Color.FromArgb(171, 56, 43);

    private readonly TrustedServer server;
    private readonly IContainer components = new Container();
    private readonly Icon? appIcon;
    private readonly ComboBox addresses = new() { DropDownStyle = ComboBoxStyle.DropDownList };
    private readonly TextBox pin = new()
    {
        AccessibleName = "配对 PIN", UseSystemPasswordChar = true, ImeMode = ImeMode.Disable,
        PlaceholderText = "设置 6 至 12 位数字 PIN", MaxLength = 32
    };
    private readonly Label pairingState;
    private readonly Button pair;
    private readonly Label devicesTitle;
    private readonly ListBox devices = new()
    {
        AccessibleName = "已信任的手机", BorderStyle = BorderStyle.None,
        IntegralHeight = false, FormattingEnabled = true
    };
    private readonly Button revoke;
    private readonly CheckBox startup = new() { Text = "登录 Windows 时启动", AutoSize = true };
    private readonly CheckBox temporaryWifi = new() { Text = "临时允许当前 Wi-Fi", AutoSize = true };
    private bool exitRequested;
    private bool pairing;
    private long nextAddressCheck;
    internal bool RevokeFailed { get; private set; }

    internal MainForm(TrustedServer server, bool startHidden)
    {
        this.server = server;
        SuspendLayout();
        Text = Title;
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScroll = true;
        ClientSize = new Size(580, 546);
        Font = new Font("Microsoft YaHei UI", 9.5f);
        BackColor = Color.FromArgb(240, 244, 250);
        ForeColor = Color.FromArgb(23, 40, 65);
        appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        Icon = appIcon ?? SystemIcons.Application;

        Caption(this, Title, 16, 7, 300, 40).Font = new Font("Segoe UI", 16, FontStyle.Bold);
        Place(this, startup, 365, 18, 200, 24);
        ConfigureStartup();

        var host = Card(56, 154);
        Caption(host, "电脑地址", 16, 10, 87, 30);
        addresses.AccessibleName = "电脑地址";
        Place(host, addresses, 108, 13, 244, 28);
        Caption(host, "TCP / UDP  8888", 376, 10, 160, 30).ForeColor = Muted;
        Caption(host, "证书指纹", 16, 45, 87, 30);
        var fingerprint = string.Join(" ", server.Fingerprint[..20].Chunk(4).Select(g => new string(g)));
        Caption(host, fingerprint, 106, 45, 312, 30).Font = new Font("Consolas", 13, FontStyle.Bold);
        ActionButton(host, "复制指纹", 423, 44, 107, (_, _) =>
        {
            try { Clipboard.SetText(fingerprint); }
            catch (ExternalException) { Warn("剪贴板正被占用，请稍后重试。"); }
        });
        Caption(host, "请逐组核对手机和电脑上的指纹，完全一致时才输入 PIN。", 16, 81, 520, 28)
            .ForeColor = Muted;

        Place(host, temporaryWifi, 18, 116, 200, 28);
        temporaryWifi.Click += (_, _) => ToggleTemporaryWifi();
        Caption(host, "默认仅允许专用网络。重连或退出后失效。", 217, 114, 319, 28).ForeColor = Muted;

        var setup = Card(220, 118);
        Caption(setup, "添加手机", 16, 7, 160, 30).Font = new Font(Font, FontStyle.Bold);
        pairingState = Caption(setup, "", 180, 7, 350, 30);
        pairingState.TextAlign = ContentAlignment.MiddleRight;
        Place(setup, pin, 18, 47, 388, 28);
        pair = ActionButton(setup, "开启配对", 423, 44, 107, (_, _) => TogglePairing());
        pair.BackColor = Accent;
        pair.ForeColor = Color.White;
        pin.TextChanged += (_, _) => ValidatePin();
        Caption(setup, "设置 6 至 12 位数字 PIN。2 分钟内仅可配对一台手机。", 16, 81, 520, 28)
            .ForeColor = Muted;

        var peers = Card(348, 140);
        devicesTitle = Caption(peers, "", 16, 7, 300, 30);
        devicesTitle.Font = new Font(Font, FontStyle.Bold);
        Caption(peers, "仅响应已信任手机的指令", 316, 7, 214, 30).TextAlign = ContentAlignment.MiddleRight;
        Place(peers, devices, 18, 45, 388, 80);
        devices.Format += (_, e) =>
        {
            if (e.ListItem is PeerInfo peer)
                e.Value = $"ID  {peer.Id[..8]}      {peer.PairedAt.ToLocalTime():yyyy-MM-dd HH:mm:ss} 配对";
        };
        revoke = ActionButton(peers, "撤销信任", 423, 43, 107, (_, _) => RevokeSelected());
        revoke.ForeColor = Warning;
        revoke.Enabled = false;
        devices.SelectedIndexChanged += (_, _) => revoke.Enabled = devices.SelectedItem is PeerInfo;

        Caption(this, "关闭后留在托盘。请停用旧版 LanPowerAgent。", 16, 499, 414, 33)
            .ForeColor = Muted;
        ActionButton(this, "退出程序", 439, 499, 107, (_, _) => ExitProgram());
        var menu = new ContextMenuStrip(components);
        menu.Items.Add("打开 " + Title, null, (_, _) => RestoreWindow());
        menu.Items.Add("退出程序", null, (_, _) => ExitProgram());
        var tray = new NotifyIcon(components) { Icon = Icon, Text = Title, ContextMenuStrip = menu, Visible = true };
        tray.MouseClick += (_, e) => { if (e.Button == MouseButtons.Left) RestoreWindow(); };

        var timer = new System.Windows.Forms.Timer(components) { Interval = 500 };
        timer.Tick += (_, _) => RefreshState();
        VisibleChanged += (_, _) =>
        {
            timer.Enabled = Visible;
            if (Visible)
            {
                nextAddressCheck = 0;
                RefreshState();
            }
        };
        if (startHidden)
        {
            WindowState = FormWindowState.Minimized;
            ShowInTaskbar = false;
            Shown += (_, _) => Hide();
        }
        ResumeLayout(true);
    }

    private void ToggleTemporaryWifi()
    {
        if (!temporaryWifi.Checked)
        {
            LocalNetwork.ClearGrant();
            server.CancelPairing();
        }
        else
        {
            var candidates = LocalNetwork.Read(true).Where(n => n.IsPublicWifi).ToArray();
            if (candidates.Length != 1)
                Warn("请连接一个使用局域网 IPv4 的公用 Wi-Fi。专用网络可直接使用。");
            else if (MessageBox.Show(this,
                $"本次连接允许来自 {candidates[0].Address} 所在局域网的配对和加密连接。只在你信任的 Wi-Fi 上使用。\n\n仍需通过身份验证。此选项不会修改 Windows 防火墙。",
                Title, MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) == DialogResult.Yes &&
                !LocalNetwork.TryGrant(candidates[0]))
                Warn("网络已变更，请刷新后重试。");
        }
        nextAddressCheck = 0;
        RefreshState();
    }

    private void RefreshState()
    {
        if (Environment.TickCount64 >= nextAddressCheck)
        {
            nextAddressCheck = Environment.TickCount64 + 5000;
            string[] current;
            try { current = TrustedServer.LocalAddresses(); }
            catch (NetworkInformationException) { current = []; }
            temporaryWifi.Checked = LocalNetwork.Granted;
            if (!addresses.Items.Cast<string>().SequenceEqual(current))
            {
                var old = addresses.SelectedItem;
                addresses.Items.Clear();
                addresses.Items.AddRange(current);
                if (current.Length > 0)
                    addresses.SelectedIndex = Math.Max(0, Array.IndexOf(current, old as string));
            }
        }

        var peers = server.Devices;
        if (!devices.Items.OfType<PeerInfo>().SequenceEqual(peers) || devices.Items.Count == 0)
        {
            devices.Items.Clear();
            devicesTitle.Text = $"已信任的手机  ({peers.Count})";
            devices.Enabled = peers.Count > 0;
            if (peers.Count == 0) devices.Items.Add("尚未配对手机");
            foreach (var peer in peers) devices.Items.Add(peer);
            revoke.Enabled = false;
        }

        int seconds = server.PairingSeconds;
        int attempts = server.RemainingAttempts;
        pairing = seconds > 0 && attempts > 0;
        pin.Enabled = !pairing;
        pair.Text = pairing ? "取消配对" : "开启配对";
        pairingState.Text = pairing
            ? $"剩余 {seconds / 60:00}:{seconds % 60:00}     还可尝试 {attempts} 次"
            : addresses.Items.Count > 0 ? "配对已关闭" : "未找到专用网络 IPv4";
        pairingState.ForeColor = pairing ? Accent : Muted;
        ValidatePin();
    }

    private void ValidatePin() =>
        pair.Enabled = pairing || (addresses.Items.Count > 0 && pin.TextLength is >= 6 and <= 12
            && pin.Text.All(char.IsAsciiDigit));

    private void TogglePairing()
    {
        try
        {
            if (pairing) server.CancelPairing();
            else server.BeginPairing(pin.Text);
        }
        catch (InvalidOperationException) { Warn("最多可配对 16 台手机，请先撤销旧设备。"); }
        finally
        {
            ClearPin();
            RefreshState();
        }
    }

    private void ClearPin()
    {
        pin.Clear();
        pin.ClearUndo();
    }

    private void RevokeSelected()
    {
        if (devices.SelectedItem is not PeerInfo peer) return;
        if (MessageBox.Show(this, $"撤销手机 {peer.Id[..8]} 的信任？再次使用需重新配对。",
                Title, MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2)
            != DialogResult.Yes) return;
        try { server.Revoke(peer.Id); }
        catch (Exception)
        {
            // Stop listening before showing the error. The old key may still be valid.
            RevokeFailed = true;
            ExitProgram();
            return;
        }
        RefreshState();
    }

    private void ConfigureStartup()
    {
        var command = $"\"{Application.ExecutablePath}\" --tray";
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey);
            startup.Checked = string.Equals(key?.GetValue(RunName) as string, command,
                StringComparison.OrdinalIgnoreCase);
        }
        catch (Exception) { startup.Enabled = false; }

        // Only a user click may change the current user's Run entry.
        startup.Click += (_, _) =>
        {
            try
            {
                using var key = Registry.CurrentUser.CreateSubKey(RunKey);
                if (startup.Checked) key.SetValue(RunName, command);
                else key.DeleteValue(RunName, false);
            }
            catch (Exception)
            {
                startup.Checked = !startup.Checked;
                Warn("无法修改当前用户的登录启动项。");
            }
        };
    }

    private void RestoreWindow()
    {
        ShowInTaskbar = true;
        WindowState = FormWindowState.Normal;
        Show();
        Activate();
    }

    private void ExitProgram()
    {
        exitRequested = true;
        Close();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        server.CancelPairing();
        ClearPin();
        if (!exitRequested && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
        }
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            components.Dispose();
            appIcon?.Dispose();
        }
        base.Dispose(disposing);
    }

    private void Warn(string message) =>
        MessageBox.Show(this, message, Title, MessageBoxButtons.OK, MessageBoxIcon.Warning);

    private Panel Card(int y, int height) =>
        Place(this, new Panel { BackColor = Color.White }, 16, y, 548, height);

    private static Label Caption(Control parent, string text, int x, int y, int w, int h) =>
        Place(parent, new Label { Text = text, TextAlign = ContentAlignment.MiddleLeft }, x, y, w, h);

    private static Button ActionButton(Control parent, string text, int x, int y, int w, EventHandler clicked)
    {
        var button = Place(parent, new Button
        {
            Text = text, FlatStyle = FlatStyle.Flat, ForeColor = Accent,
            BackColor = Color.FromArgb(231, 239, 252), Cursor = Cursors.Hand
        }, x, y, w, 33);
        button.FlatAppearance.BorderSize = 0;
        button.Click += clicked;
        return button;
    }

    private static T Place<T>(Control parent, T control, int x, int y, int width, int height) where T : Control
    {
        control.SetBounds(x, y, width, height);
        parent.Controls.Add(control);
        return control;
    }
}
