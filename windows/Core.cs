// Protocol and policy: the same as linux/bt_autoswitch.py (see docs/superpowers/specs).
using System.Security.Cryptography;
using System.Text;

namespace BtAutoSwitch;

static class Protocol
{
    public const byte Magic = 0xB2; // first byte of a WANT, protocol version 2
    public const ushort Company = 0xFFFF; // Windows sends the message as manufacturer data under this ID
    public const long MaxSkew = 60;

    public static byte[] Key(string code)
    {
        var norm = new string(code.ToUpperInvariant().Where(c => c is >= 'A' and <= 'Z' or >= '0' and <= '9').ToArray());
        return SHA256.HashData(Encoding.ASCII.GetBytes("bt-autoswitch v1:" + norm));
    }

    static byte[] Mac(byte[] key, byte[] body) => HMACSHA256.HashData(key, body)[..7];

    public static byte[] PackWant(byte[] key, ushort sender, long now, long since)
    {
        var age = (ushort)Math.Clamp(now - since, 0, 0xFFFF);
        var n = (uint)now;
        byte[] body = [Magic, (byte)(sender >> 8), (byte)sender, (byte)(n >> 24), (byte)(n >> 16), (byte)(n >> 8), (byte)n,
            (byte)(age >> 8), (byte)age];
        return [.. body, .. Mac(key, body)];
    }

    /// (sender, now, since) of a genuine WANT, else null.
    public static (long Sender, long Now, long Since)? ParseWant(byte[] key, byte[] d)
    {
        if (d.Length != 16 || d[0] != Magic) return null;
        if (!CryptographicOperations.FixedTimeEquals(Mac(key, d[..9]), d[9..])) return null;
        long sender = d[1] << 8 | d[2];
        long now = (long)d[3] << 24 | (long)d[4] << 16 | (long)d[5] << 8 | d[6];
        return (sender, now, now - (d[7] << 8 | d[8]));
    }
}

/// Fresh, genuine WANTs from other devices, collected between ticks (events arrive on other threads).
sealed class Inbox(byte[] key, ushort me)
{
    readonly Dictionary<(long, long), long> seen = new();
    long? pending;

    public void Add(byte[] data, long? wallNow = null)
    {
        var wall = wallNow ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        if (Protocol.ParseWant(key, data) is not { } m) return;
        var (sender, now, since) = m;
        lock (this)
        {
            // a replayed or stale message must not take the headphones
            if (sender == me || Math.Abs(wall - now) > Protocol.MaxSkew || seen.ContainsKey((sender, now))) return;
            foreach (var k in seen.Where(e => wall - e.Value >= 2 * Protocol.MaxSkew).Select(e => e.Key).ToList()) seen.Remove(k);
            seen[(sender, now)] = wall;
            pending = Math.Max(pending ?? since, since);
        }
    }

    public long? Pop() { lock (this) { var p = pending; pending = null; return p; } }
}

sealed record Config(string Address, double Idle = 30, double MinPlay = 2, double Retry = 30, byte[]? Key = null)
{
    public static string Path => System.IO.Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".config", "bt-autoswitch", "config.toml");

    /// key = "value" / key = 30 lines; enough for this file, not general TOML.
    public static Dictionary<string, string> Parse(string text)
    {
        var d = new Dictionary<string, string>();
        foreach (var line in text.Split('\n'))
        {
            var i = line.IndexOf('=');
            if (i < 0) continue;
            var v = line[(i + 1)..].Trim();
            v = v.StartsWith('"') ? new string(v[1..].TakeWhile(c => c != '"').ToArray()) : v.Split('#')[0].Trim();
            d[line[..i].Trim()] = v;
        }
        return d;
    }

    public static Config Load(string text)
    {
        var s = Parse(text);
        if (!s.TryGetValue("address", out var address)) throw new InvalidDataException("needs a line like address = \"AA:BB:CC:DD:EE:FF\"");
        double Num(string k, double dflt) => s.TryGetValue(k, out var v) && double.TryParse(v, System.Globalization.CultureInfo.InvariantCulture, out var x) ? x : dflt;
        return new Config(address, Num("idle_seconds", 30), Num("min_play_seconds", 2),
            Key: s.TryGetValue("code", out var code) && code != "" ? Protocol.Key(code) : null);
    }
}

/// Mirrors step() in linux/bt_autoswitch.py. Times in seconds.
sealed class Policy(Config cfg)
{
    public const double ReleaseEvery = 60;
    double? activeSince, idleSince;
    public double? PlayWall { get; private set; }
    double retryAt, releasedAt = double.NegativeInfinity;
    bool suppressed, wasConnected, expectDisconnect;

    public bool Wants(bool active, bool connected, double now) =>
        active && !connected && !suppressed && activeSince is { } a && now - a >= cfg.MinPlay;

    public string? Step(bool active, bool connected, double now, double wall, long? peerSince = null, bool inCall = false)
    {
        if (active)
        {
            idleSince = null;
            if (activeSince is null) { activeSince = now; PlayWall = wall; }
        }
        else
        {
            activeSince = null;
            PlayWall = null;
            idleSince ??= now;
            if (now - idleSince >= cfg.MinPlay) suppressed = false; // real silence, not a track gap
        }
        if (wasConnected && !connected && active && !expectDisconnect) suppressed = true; // taken over
        if (connected && !wasConnected && !active) idleSince = now;
        expectDisconnect = false;
        wasConnected = connected;

        if (peerSince is { } peer && connected && !inCall && now - releasedAt >= ReleaseEvery && (!active || peer > PlayWall))
        {
            expectDisconnect = true; // last to start playing wins
            suppressed = active;
            idleSince = now;
            releasedAt = now;
            return "disconnect";
        }
        if (active && !connected && !suppressed && now - activeSince >= cfg.MinPlay && now >= retryAt)
        {
            var fast = cfg.Key is not null && now - activeSince < 30; // a peer may be letting go right now
            retryAt = now + (fast ? 2 : cfg.Retry);
            return "connect";
        }
        if (connected && !active && now - idleSince >= cfg.Idle)
        {
            expectDisconnect = true;
            idleSince = now;
            return "disconnect";
        }
        return null;
    }
}
