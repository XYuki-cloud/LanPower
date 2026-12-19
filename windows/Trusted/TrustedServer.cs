using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;

namespace LanPower.Trusted;

internal sealed class TrustedServer : IDisposable
{
    private readonly TrustStore trust;
    private readonly TcpListener listener;
    private readonly Socket udp = new(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    private readonly SemaphoreSlim clients = new(12);
    private readonly CancellationTokenSource stop = new();
    private readonly Action<byte> perform;
    private readonly bool testing;
    private int busy;
    public string Fingerprint => trust.Fingerprint;
    public int PairingSeconds => trust.PairingSeconds;
    public int RemainingAttempts => trust.RemainingAttempts;
    public IReadOnlyList<PeerInfo> Devices => trust.Devices;
    public void BeginPairing(string pin) => trust.BeginPairing(pin);
    public void CancelPairing() => trust.CancelPairing();
    public void Revoke(string id) => trust.Revoke(id);
    public static string[] LocalAddresses() => LocalNetwork.Read().Select(n => n.Address.ToString()).ToArray();
    internal int Port => ((IPEndPoint)listener.LocalEndpoint).Port;

    public TrustedServer()
    {
        trust = new TrustStore(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "LanPower.Trusted"), TimeProvider.System);
        listener = new TcpListener(IPAddress.Any, 8888);
        perform = PowerActions.Execute;
    }

    // The test harness has no production action delegate, identity or network binding.
    internal TrustedServer(TrustStore store, Action<byte> onCommand)
    {
        trust = store;
        testing = true;
        listener = new TcpListener(IPAddress.Loopback, 0);
        perform = onCommand;
    }

    public void Start()
    {
        listener.ExclusiveAddressUse = true;
        listener.Start(16);
        udp.ExclusiveAddressUse = true;
        udp.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.PacketInformation, true);
        udp.Bind(listener.LocalEndpoint);
        _ = Task.Run(() => AcceptLoop(stop.Token));
        _ = Task.Run(() => DiscoveryLoop(stop.Token));
    }

    private async Task AcceptLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                var client = await listener.AcceptTcpClientAsync(token);
                if (!clients.Wait(0)) { client.Dispose(); continue; }
                _ = Task.Run(() => HandleClient(client, token));
            }
            catch (Exception) when (token.IsCancellationRequested) { return; }
            catch (SocketException) { await Task.Delay(100); }
        }
    }

    private async Task HandleClient(TcpClient client, CancellationToken stopToken)
    {
        using (client)
        using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(stopToken))
        try
        {
            var local = ((IPEndPoint)client.Client.LocalEndPoint!).Address;
            var remote = ((IPEndPoint)client.Client.RemoteEndPoint!).Address;
            var network = testing ? new LocalNetwork(local, IPAddress.Broadcast, new byte[6]) :
                LocalNetwork.Read().FirstOrDefault(n => n.Address.Equals(local) && n.Contains(remote));
            if (network == null) return;
            deadline.CancelAfter(TimeSpan.FromSeconds(6));
            var token = deadline.Token;
            client.NoDelay = true;
            using var tls = new SslStream(client.GetStream());
            await tls.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
            {
                ServerCertificate = trust.Certificate,
                EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
                AllowRenegotiation = false,
                AllowTlsResume = false
            }, token);
            if (tls.NegotiatedCipherSuite is not (TlsCipherSuite.TLS_AES_128_GCM_SHA256 or
                TlsCipherSuite.TLS_AES_256_GCM_SHA384 or TlsCipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 or
                TlsCipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384)) return;

            byte[] challenge = [.."LP2C"u8, ..RandomNumberGenerator.GetBytes(32)];
            await tls.WriteAsync(challenge, token);
            var frame = new byte[49];
            await tls.ReadExactlyAsync(frame.AsMemory(0, 1), token);
            if (frame[0] == 0x50)
            {
                await Pair(tls, network.Mac, token);
                return;
            }
            await tls.ReadExactlyAsync(frame.AsMemory(1), token);
            token.ThrowIfCancellationRequested();
            if (!trust.Authorize(challenge, frame))
            {
                await tls.WriteAsync(new byte[] { 0 }, token);
                return;
            }
            if (frame[0] == 0)
            {
                await tls.WriteAsync(new byte[] { 1 }, token);
                return;
            }
            if (Interlocked.Exchange(ref busy, 1) != 0)
            {
                await tls.WriteAsync(new byte[] { 2 }, token);
                return;
            }
            try
            {
                // Acknowledge acceptance before suspend can take down the connection.
                await tls.WriteAsync(new byte[] { 1 }, token);
                await tls.FlushAsync(token);
                await Task.Delay(200, stopToken);
                if (trust.Authorize(challenge, frame)) perform(frame[0]);
            }
            finally { Volatile.Write(ref busy, 0); }
        }
        catch (Exception ex) when (ex is IOException or AuthenticationException or OperationCanceledException or
            SocketException or ObjectDisposedException or CryptographicException or UnauthorizedAccessException or
            System.ComponentModel.Win32Exception or InvalidOperationException) { /* Isolate a failed client. */ }
        finally { clients.Release(); }
    }

    private async Task Pair(SslStream tls, byte[] mac, CancellationToken token)
    {
        var pin = new byte[12];
        byte[]? credentials = null;
        try
        {
            await tls.ReadExactlyAsync(pin, token);
            token.ThrowIfCancellationRequested();
            credentials = trust.Pair(pin);
            if (credentials == null)
            {
                await tls.WriteAsync(new byte[] { 0 }, token);
                return;
            }
            byte[] name = Encoding.UTF8.GetBytes(Environment.MachineName);
            if (name.Length > 255) name = [];
            await tls.WriteAsync(new byte[] { 1 }, token);
            await tls.WriteAsync(credentials, token);
            await tls.WriteAsync(mac, token);
            await tls.WriteAsync(new byte[] { (byte)name.Length }, token);
            await tls.WriteAsync(name, token);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(pin);
            if (credentials != null) CryptographicOperations.ZeroMemory(credentials);
        }
    }

    private async Task DiscoveryLoop(CancellationToken token)
    {
        var buffer = new byte[53];
        while (!token.IsCancellationRequested)
        {
            try
            {
                var packet = await udp.ReceiveMessageFromAsync(buffer.AsMemory(), SocketFlags.None,
                    new IPEndPoint(IPAddress.Any, 0), token);
                if (packet.ReceivedBytes != 52 || packet.SocketFlags.HasFlag(SocketFlags.Truncated)) continue;
                var reply = trust.DiscoveryReply(buffer[..52]);
                if (reply == null) continue;
                var remote = (IPEndPoint)packet.RemoteEndPoint;
                if (!testing && !LocalNetwork.Read().Any(n => n.Index == packet.PacketInformation.Interface &&
                    n.Contains(remote.Address))) continue;
                await udp.SendToAsync(reply, SocketFlags.None, remote, token);
            }
            catch (Exception) when (token.IsCancellationRequested) { return; }
            catch (SocketException) { await Task.Delay(50); }
        }
    }

    public void Dispose()
    {
        stop.Cancel();
        listener.Stop();
        udp.Dispose();
        trust.Dispose();
    }
}
