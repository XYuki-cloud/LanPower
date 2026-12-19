using System.Collections.Concurrent;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using LanPower.Trusted;

static void Check(bool condition, string name)
{
    if (!condition) throw new InvalidOperationException(name);
    Console.WriteLine($"PASS {name}");
}

static byte[] Pin(string value) => Encoding.ASCII.GetBytes(value.PadRight(12, (char)0));

static byte[] Frame(byte[] credentials, byte[] challenge)
{
    byte[] body = [1, ..credentials[..16]];
    byte[] message = [..challenge, ..body];
    return [..body, ..HMACSHA256.HashData(credentials[16..], message)];
}

var directory = Directory.CreateTempSubdirectory("LanPower-tests-");
var clock = new TestClock();
try
{
    if (args is ["--interop"] or ["--emulator"])
    {
        var actions = new ConcurrentQueue<byte>();
        using var server = new TrustedServer(new TrustStore(directory.FullName, clock), actions.Enqueue);
        server.Start();
        string once = args[0] == "--emulator" ? "00172953" : RandomNumberGenerator.GetInt32(10000000, 100000000).ToString();
        server.BeginPairing(once);
        // Only the local test runner receives this temporary fixture through a private pipe.
        Console.WriteLine($"{server.Port} {server.Fingerprint}" + (args[0] == "--interop" ? " " + once : ""));
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(45));
        while (await Console.In.ReadLineAsync(timeout.Token) is string line)
        {
            if (line == "quit") break;
            if (line == "revoke")
                foreach (var p in server.Devices) server.Revoke(p.Id);
            Console.WriteLine("done:" + string.Join(",", actions));
        }
        return;
    }

    var lan = new LocalNetwork(IPAddress.Parse("192.168.2.3"), IPAddress.Parse("255.255.255.0"), []);
    Check(lan.Contains(IPAddress.Parse("192.168.2.220")) && !lan.Contains(IPAddress.Parse("192.168.3.1")) &&
        !lan.Contains(IPAddress.Parse("203.0.113.1")), "local network mask and scope");
    Console.WriteLine("Eligible private LAN interfaces: " + TrustedServer.LocalAddresses().Length);
    var publicWifi = LocalNetwork.Read(true).Where(n => n.IsPublicWifi).ToArray();
    Console.WriteLine("Public Wi-Fi candidates (disabled): " + publicWifi.Length);
    Check(!LocalNetwork.Granted && !LocalNetwork.Read().Any(n => n.IsPublicWifi), "public Wi-Fi denied by default");
    if (publicWifi.Length == 1)
    {
        // Scope is this test process only. No server has been started.
        Check(LocalNetwork.TryGrant(publicWifi[0]) && LocalNetwork.Read().Any(n => n.IsPublicWifi),
            "temporary local connection opt-in");
        LocalNetwork.ClearGrant();
        Check(!LocalNetwork.Read().Any(n => n.IsPublicWifi), "temporary grant can be cancelled");
    }
    byte[] first, other;
    byte[] challenge = [.."LP2C"u8, ..RandomNumberGenerator.GetBytes(32)];
    string originalFingerprint;
    using (var trust = new TrustStore(directory.FullName, clock))
    {
        originalFingerprint = trust.Fingerprint;
        var pin = Pin("042819");
        Check(trust.Pair(pin) == null, "closed by default");
        foreach (var invalid in new[] { "", "1", "1234567890123", "abcdef", "１２３４５６" })
        {
            try { trust.BeginPairing(invalid); throw new Exception("Invalid PIN accepted"); }
            catch (ArgumentException) { }
        }
        trust.BeginPairing("042819");
        clock.Advance(120);
        Check(trust.Pair(pin) == null, "expiry");
        trust.BeginPairing("042819");
        for (int i = 0; i < 5; i++) if (trust.Pair(Pin("123456")) != null) throw new Exception();
        Check(trust.Pair(pin) == null && trust.RemainingAttempts == 0, "global attempt limit");
        trust.BeginPairing("042819");
        trust.CancelPairing();
        Check(trust.Pair(pin) == null, "cancel");
        trust.BeginPairing("042819");
        var attempts = await Task.WhenAll(Enumerable.Range(0, 8).Select(_ => Task.Run(() => trust.Pair(pin))));
        first = attempts.Single(a => a != null)!;
        Check(first.Length == 48 && trust.Devices.Count == 1, "only one concurrent pairing succeeds");
        trust.BeginPairing("042819");
        other = trust.Pair(pin)!;
        Check(!first[16..].SequenceEqual(other[16..]), "unique keys with same PIN");
        var frame = Frame(first, challenge);
        Check(trust.Authorize(challenge, frame), "valid signed command");
        byte[] fresh = [.."LP2C"u8, ..RandomNumberGenerator.GetBytes(32)];
        Check(!trust.Authorize(fresh, frame), "old response rejected on fresh connection");
        frame[0] = 4;
        Check(!trust.Authorize(challenge, frame), "modified command");
        frame[0] = 1;
        frame[1] ^= 1;
        Check(!trust.Authorize(challenge, frame), "unknown device");
        Check(!trust.Authorize(challenge, new byte[49]) && !trust.Authorize(challenge, frame[..48]), "unauthenticated or truncated");
        Check(trust.DiscoveryReply(new byte[52]) == null && trust.DiscoveryReply("LP2D"u8.ToArray()) == null,
            "no anonymous discovery");
        byte[] raw = File.ReadAllBytes(Path.Combine(directory.FullName, "identity.bin"));
        Check(raw.AsSpan().IndexOf(Encoding.UTF8.GetBytes(Convert.ToBase64String(first[16..]))) < 0 &&
            raw.AsSpan().IndexOf(first.AsSpan(16)) < 0, "no readable key in settings");
    }
    using (var reopened = new TrustStore(directory.FullName, clock))
    {
        Check(reopened.Fingerprint == originalFingerprint && reopened.Authorize(challenge, Frame(first, challenge)),
            "identity and authorization survive restart");
        reopened.Revoke(Convert.ToHexString(first[..16]));
    }
    using (var reopened = new TrustStore(directory.FullName, clock))
    {
        Check(!reopened.Authorize(challenge, Frame(first, challenge)) && reopened.Authorize(challenge, Frame(other, challenge)),
            "persistent per-device revocation");
    }
}
finally
{
    var identity = Path.Combine(directory.FullName, "identity.bin");
    File.Delete(identity);
    directory.Delete();
}

sealed class TestClock : TimeProvider
{
    private long time;
    public override long GetTimestamp() => time;
    public override long TimestampFrequency => 1;
    public void Advance(int seconds) => time += seconds;
}
