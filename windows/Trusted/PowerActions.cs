using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace LanPower.Trusted;

internal static class PowerActions
{
    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    private struct Privileges { public uint Count; public long Luid; public uint Attributes; }

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool OpenProcessToken(IntPtr process, uint access, out SafeAccessTokenHandle handle);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool LookupPrivilegeValue(string? system, string name, out long luid);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool AdjustTokenPrivileges(SafeAccessTokenHandle token, bool disable,
        ref Privileges change, int size, out Privileges previous, out int written);

    public static void Execute(byte action)
    {
        switch (action)
        {
            case 1:
            case 2:
                Suspend(action == 2 ? PowerState.Hibernate : PowerState.Suspend);
                break;
            case 3:
            case 4:
                using (Process.Start(new ProcessStartInfo(
                    Path.Combine(Environment.SystemDirectory, "shutdown.exe"),
                    action == 3 ? "/r /t 0" : "/s /t 0") { UseShellExecute = false, CreateNoWindow = true })) { }
                break;
            default: throw new ArgumentOutOfRangeException(nameof(action));
        }
    }

    private static void Suspend(PowerState state)
    {
        if (!OpenProcessToken(new IntPtr(-1), 0x28, out var token)) return;
        using (token)
        {
            var change = new Privileges { Count = 1, Attributes = 2 };
            int size = Marshal.SizeOf<Privileges>();
            if (!LookupPrivilegeValue(null, "SeShutdownPrivilege", out change.Luid) ||
                !AdjustTokenPrivileges(token, false, ref change, size, out var previous, out _) ||
                Marshal.GetLastWin32Error() != 0) return;
            try { Application.SetSuspendState(state, false, false); }
            finally { AdjustTokenPrivileges(token, false, ref previous, size, out _, out _); }
        }
    }
}
