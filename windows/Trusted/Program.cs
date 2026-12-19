using System.Net.Sockets;
using System.Security.Principal;

namespace LanPower.Trusted;

internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException);
        ApplicationConfiguration.Initialize();
        bool startHidden = args.Contains("--tray", StringComparer.OrdinalIgnoreCase);
        try
        {
            using var identity = WindowsIdentity.GetCurrent();
            using var instance = new Mutex(false, $@"Local\LanPower.Trusted.{identity.User}", out bool first);
            if (!first)
            {
                if (!startHidden)
                    MessageBox.Show("程序已在运行，请从系统托盘打开。", MainForm.Title);
                return;
            }

            bool revokeFailed;
            using (var server = new TrustedServer())
            {
                server.Start();
                using var window = new MainForm(server, startHidden);
                Application.Run(window);
                revokeFailed = window.RevokeFailed;
            }
            if (revokeFailed)
                ShowError("撤销未能保存，程序已停止。请先检查配置文件权限。重新启动时，该手机可能仍受信任。");
        }
        catch (SocketException)
        {
            ShowError("无法监听局域网端口。请确认 TCP 和 UDP 8888 可用，并停用旧版 LanPowerAgent。");
        }
        catch (Exception)
        {
            ShowError("程序已停止。请检查当前用户的配置文件和访问权限。");
        }
    }

    private static void ShowError(string message) =>
        MessageBox.Show(message, MainForm.Title, MessageBoxButtons.OK, MessageBoxIcon.Error);
}
