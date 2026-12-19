using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;

namespace LanPower.Trusted;

internal sealed record PeerInfo(string Id, DateTimeOffset PairedAt);

internal sealed class TrustStore : IDisposable
{
    private sealed class Peer
    {
        public required PeerInfo Info { get; init; }
        public required byte[] Key { get; init; }
    }

    private sealed record State(byte[] Pfx, List<Peer> Peers);
    private readonly object gate = new();
    private readonly string path;
    private readonly TimeProvider clock;
    private State state;
    private byte[]? pin;
    private long opened;
    private int attempts;
    public X509Certificate2 Certificate { get; }
    public string Fingerprint => Certificate.GetCertHashString(HashAlgorithmName.SHA256);
    public IReadOnlyList<PeerInfo> Devices { get { lock (gate) return state.Peers.Select(p => p.Info).ToArray(); } }

    public TrustStore(string directory, TimeProvider clock)
    {
        this.clock = clock;
        Directory.CreateDirectory(directory);
        path = Path.Combine(directory, "identity.bin");
        if (File.Exists(path))
        {
            var plain = ProtectedData.Unprotect(File.ReadAllBytes(path), null, DataProtectionScope.CurrentUser);
            try { state = JsonSerializer.Deserialize<State>(plain) ?? throw new InvalidDataException(); }
            finally { CryptographicOperations.ZeroMemory(plain); }
        }
        else
        {
            using var rsa = RSA.Create(2048);
            var request = new CertificateRequest("CN=LanPower Trusted", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            request.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
            request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
            request.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(new OidCollection { new("1.3.6.1.5.5.7.3.1") }, false));
            using var cert = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(10));
            state = new State(cert.Export(X509ContentType.Pfx), []);
            Save(state, false);
        }
        // Schannel needs a named key container. The temporary import belongs to the current user.
        Certificate = new X509Certificate2(state.Pfx, (string?)null, X509KeyStorageFlags.UserKeySet);
        if (!Certificate.HasPrivateKey) throw new CryptographicException("电脑身份缺少私钥。");
    }

    private void Save(State next, bool overwrite = true)
    {
        var plain = JsonSerializer.SerializeToUtf8Bytes(next);
        var temp = path + "." + Guid.NewGuid().ToString("N");
        try
        {
            File.WriteAllBytes(temp, ProtectedData.Protect(plain, null, DataProtectionScope.CurrentUser));
            File.Move(temp, path, overwrite);
            state = next;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(plain);
            File.Delete(temp);
        }
    }

    public int PairingSeconds
    {
        get
        {
            lock (gate)
            {
                if (pin is null) return 0;
                var left = 120 - (int)clock.GetElapsedTime(opened).TotalSeconds;
                if (left > 0) return left;
                CancelPairing();
                return 0;
            }
        }
    }

    public int RemainingAttempts { get { lock (gate) return PairingSeconds > 0 ? attempts : 0; } }

    public void BeginPairing(string value)
    {
        if (value.Length is < 6 or > 12 || !value.All(char.IsAsciiDigit))
            throw new ArgumentException("请输入 6 至 12 位数字 PIN。");
        lock (gate)
        {
            if (state.Peers.Count >= 16) throw new InvalidOperationException("最多可配对 16 台手机，请先撤销旧设备。");
            CancelPairing();
            pin = new byte[12];
            Encoding.ASCII.GetBytes(value, pin);
            attempts = 5;
            opened = clock.GetTimestamp();
        }
    }

    public void CancelPairing()
    {
        lock (gate)
        {
            if (pin != null) CryptographicOperations.ZeroMemory(pin);
            pin = null;
            attempts = 0;
        }
    }

    // All clients share one attempt budget. Saving and consuming the PIN are atomic.
    public byte[]? Pair(ReadOnlySpan<byte> submitted)
    {
        lock (gate)
        {
            if (PairingSeconds == 0) return null;
            if (!CryptographicOperations.FixedTimeEquals(pin, submitted))
            {
                if (--attempts == 0) CancelPairing();
                return null;
            }
            CancelPairing();
            var id = RandomNumberGenerator.GetBytes(16);
            var peer = new Peer
            {
                Info = new PeerInfo(Convert.ToHexString(id), clock.GetUtcNow()),
                Key = RandomNumberGenerator.GetBytes(32)
            };
            Save(state with { Peers = [..state.Peers, peer] });
            return [..id, ..peer.Key];
        }
    }

    public void Revoke(string id)
    {
        lock (gate)
        {
            var peer = state.Peers.SingleOrDefault(p => p.Info.Id == id);
            if (peer == null) return;
            Save(state with { Peers = state.Peers.Where(p => p != peer).ToList() });
            CryptographicOperations.ZeroMemory(peer.Key);
        }
    }

    // One server-generated challenge and at most one request per TLS connection.
    public bool Authorize(byte[] challenge, byte[] frame)
    {
        if (challenge.Length != 36 || !challenge.AsSpan(0, 4).SequenceEqual("LP2C"u8) ||
            frame.Length != 49 || frame[0] > 4) return false;
        string id = Convert.ToHexString(frame, 1, 16);
        lock (gate)
        {
            var peer = state.Peers.SingleOrDefault(p => p.Info.Id == id);
            if (peer == null) return false;
            byte[] message = [..challenge, ..frame.AsSpan(0, 17)];
            return CryptographicOperations.FixedTimeEquals(HMACSHA256.HashData(peer.Key, message), frame.AsSpan(17));
        }
    }

    // Discovery carries no stable identifier, device name or LAN configuration.
    public byte[]? DiscoveryReply(byte[] packet)
    {
        if (packet.Length != 52 || !packet.AsSpan(0, 4).SequenceEqual("LP2D"u8)) return null;
        lock (gate)
        {
            foreach (var peer in state.Peers)
            {
                var expected = HMACSHA256.HashData(peer.Key, packet.AsSpan(0, 20));
                if (!CryptographicOperations.FixedTimeEquals(expected, packet.AsSpan(20))) continue;
                byte[] reply = [.."LP2R"u8, ..packet.AsSpan(4, 16)];
                return [..reply, ..HMACSHA256.HashData(peer.Key, reply)];
            }
            return null;
        }
    }

    public void Dispose()
    {
        lock (gate)
        {
            CancelPairing();
            foreach (var peer in state.Peers) CryptographicOperations.ZeroMemory(peer.Key);
            state.Peers.Clear();
            CryptographicOperations.ZeroMemory(state.Pfx);
            Certificate.Dispose();
        }
    }
}
