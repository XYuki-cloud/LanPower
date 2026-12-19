using System.Net;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;

namespace LanPower.Trusted;

internal sealed record LocalNetwork(IPAddress Address, IPAddress Mask, byte[] Mac, int Index = 0,
    bool IsPublicWifi = false, Guid Connection = default, long Connected = 0)
{
    // IDispatch cannot marshal the adapter GUID. Bind the first six INetworkConnection
    // methods in Windows SDK netlistmgr.h order, including the unused slots.
    [ComImport, Guid("DCB00005-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
    private interface INetworkConnection
    {
        void GetNetwork();
        void GetIsConnectedToInternet();
        void GetIsConnected();
        void GetConnectivity();
        Guid GetConnectionId();
        Guid GetAdapterId();
    }

    [ComImport, Guid("DCB00002-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
    private interface INetwork
    {
        void GetName();
        void SetName();
        void GetDescription();
        void SetDescription();
        void GetNetworkId();
        void GetDomainType();
        void GetNetworkConnections();
        void GetTimeCreatedAndConnected(out uint createdLow, out uint createdHigh, out uint low, out uint high);
    }

    // Explicit, short-lived permission in this process only. A new connection or
    // address cannot inherit the grant, even if Windows reuses the adapter GUID.
    private static LocalNetwork? temporary;
    public static void ClearGrant() => Interlocked.Exchange(ref temporary, null);
    public static bool Granted => Volatile.Read(ref temporary) != null;
    public static bool TryGrant(LocalNetwork choice)
    {
        if (!choice.IsPublicWifi || choice.Connection == Guid.Empty || choice.Connected <= 0 ||
            !Read(true).Any(n => n.Matches(choice))) return false;
        Volatile.Write(ref temporary, choice);
        return true;
    }

    private bool Matches(LocalNetwork? other) => other != null && IsPublicWifi && other.IsPublicWifi &&
        Connection == other.Connection && Connected == other.Connected && Address.Equals(other.Address) &&
        Index == other.Index && Mask.Equals(other.Mask);

    private static bool PrivateV4(byte[] v) => v.Length == 4 && (v[0] == 10 ||
        v[0] == 172 && v[1] is >= 16 and <= 31 || v[0] == 192 && v[1] == 168);

    public bool Contains(IPAddress client)
    {
        byte[] a = Address.GetAddressBytes(), b = client.GetAddressBytes(), mask = Mask.GetAddressBytes();
        if (!PrivateV4(b) || !PrivateV4(a) || mask.Length != 4) return false;
        for (int i = 0; i < 4; i++)
            if ((a[i] & mask[i]) != (b[i] & mask[i])) return false;
        return true;
    }

    public static LocalNetwork[] Read(bool includePublicWifi = false)
    {
        try
        {
            var profiles = new Dictionary<Guid, (int Category, Guid Connection, long Connected)>();
            var type = Type.GetTypeFromCLSID(new Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B"), true)!;
            dynamic manager = Activator.CreateInstance(type)!;
            foreach (dynamic network in manager.GetNetworks(1)) // NLM_ENUM_NETWORK_CONNECTED
            {
                int category = (int)network.GetCategory();
                ((INetwork)network).GetTimeCreatedAndConnected(out _, out _, out var low, out var high);
                foreach (INetworkConnection c in network.GetNetworkConnections())
                {
                    var id = c.GetAdapterId();
                    if (!profiles.TryAdd(id, (category, c.GetConnectionId(), ((long)high << 32) | low)))
                        profiles[id] = (-1, Guid.Empty, 0);
                }
            }
            var result = new List<LocalNetwork>();
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up || !Guid.TryParse(nic.Id, out var guid) ||
                    !profiles.TryGetValue(guid, out var profile) || nic.NetworkInterfaceType is not
                    (NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet))
                    continue;
                var wifi = profile.Category == 0 && nic.NetworkInterfaceType == NetworkInterfaceType.Wireless80211;
                if (profile.Category != 1 && !wifi) continue;
                var mac = nic.GetPhysicalAddress().GetAddressBytes();
                foreach (var addr in nic.GetIPProperties().UnicastAddresses)
                    if (PrivateV4(addr.Address.GetAddressBytes()) && addr.PrefixLength is >= 8 and <= 30)
                        result.Add(new LocalNetwork(addr.Address, addr.IPv4Mask, mac.Length == 6 ? mac : new byte[6], nic.GetIPProperties().GetIPv4Properties().Index,
                            wifi, profile.Connection, profile.Connected));
            }
            var grant = Volatile.Read(ref temporary);
            if (grant != null && !result.Any(n => n.Matches(grant)))
                Interlocked.CompareExchange(ref temporary, null, grant);
            return result.Where(n => includePublicWifi || !n.IsPublicWifi || n.Matches(grant)).ToArray();
        }
        catch (Exception ex) when (ex is COMException or NetworkInformationException or InvalidCastException or
            Microsoft.CSharp.RuntimeBinder.RuntimeBinderException)
        {
            return []; // No private profile can be established.
        }
    }
}
