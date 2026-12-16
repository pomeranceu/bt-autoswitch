// bt-autoswitch for Windows: connect the headphones when this PC plays audio, let them go after
// 30 s of silence, and talk to the other devices over Bluetooth LE (see docs/superpowers/specs).
using System.Runtime.InteropServices.WindowsRuntime;
using BtAutoSwitch;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Advertisement;

var logPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "bt-autoswitch", "log.txt");
void Log(string s)
{
    try
    {
        Directory.CreateDirectory(Path.GetDirectoryName(logPath)!);
        if (File.Exists(logPath) && new FileInfo(logPath).Length > 1_000_000) File.Delete(logPath);
        File.AppendAllText(logPath, $"{DateTime.Now:yyyy-MM-dd HH:mm:ss} {s}\n");
    }
    catch (IOException) { }
}

if (args.FirstOrDefault() == "--self-test") return SelfTest.Run();

Config cfg;
try { cfg = Config.Load(File.ReadAllText(Config.Path)); }
catch (Exception e) when (e is IOException or InvalidDataException)
{
    Log($"{Config.Path}: {e.Message}");
    return 1;
}
var address = Convert.ToUInt64(cfg.Address.Replace(":", ""), 16);
Log($"watching {cfg.Address}");

var me = (ushort)Random.Shared.Next(0x10000);
var inbox = cfg.Key is { } k ? new Inbox(k, me) : null;
BluetoothLEAdvertisementPublisher? publisher = null;
BluetoothLEAdvertisementWatcher? watcher = null;
if (inbox is not null)
{
    watcher = new BluetoothLEAdvertisementWatcher { ScanningMode = BluetoothLEScanningMode.Passive };
    watcher.Received += (_, a) =>
    {
        foreach (var m in a.Advertisement.ManufacturerData)
            if (m.CompanyId == Protocol.Company) inbox.Add(m.Data.ToArray());
        foreach (var u in a.Advertisement.ServiceUuids) inbox.Add(u.ToByteArray(bigEndian: true));
    };
    watcher.Stopped += (_, a) => Log($"BLE scan stopped ({a.Error})");
    watcher.Start();
    Log("BLE handoff on");
}

void Advertise(byte[]? payload)
{
    publisher?.Stop();
    publisher = null;
    if (payload is null) return;
    publisher = new BluetoothLEAdvertisementPublisher();
    publisher.Advertisement.ManufacturerData.Add(new BluetoothLEManufacturerData(Protocol.Company, payload.AsBuffer()));
    try { publisher.Start(); }
    catch (Exception e) { Log($"advertise: failed ({e.Message})"); } // Bluetooth off
}

BluetoothDevice? device = null;
bool Connected()
{
    try
    {
        device ??= BluetoothDevice.FromBluetoothAddressAsync(address).AsTask().Result;
        return device?.ConnectionStatus == BluetoothConnectionStatus.Connected;
    }
    catch (Exception) { device = null; return false; } // Bluetooth off or the adapter went away
}

var policy = new Policy(cfg);
double? lastAdvertised = null;
var clock = System.Diagnostics.Stopwatch.StartNew();
var tick = 0;
while (true)
{
    // Bluetooth was off or the adapter reset: the watcher stops for good, start it again
    if (watcher is not null && ++tick % 30 == 0 && watcher.Status != BluetoothLEAdvertisementWatcherStatus.Started)
    {
        try { watcher.Start(); } catch (Exception) { }
    }
    var inCall = Audio.Recording();
    var active = Audio.Playing() || inCall;
    var connected = Connected();
    var now = clock.Elapsed.TotalSeconds;
    var wall = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 1000.0;
    var action = policy.Step(active, connected, now, wall, inbox?.Pop(), inCall);
    if (inbox is not null && cfg.Key is { } key)
    {
        // before the action: a connect blocks for seconds, the others should hear us first
        if (policy.Wants(active, connected, now))
        {
            if (lastAdvertised is null || now - lastAdvertised >= 5)
            {
                Advertise(Protocol.PackWant(key, me, (long)wall, (long)policy.PlayWall!.Value));
                lastAdvertised = now;
            }
        }
        else if (lastAdvertised is not null)
        {
            Advertise(null);
            lastAdvertised = null;
        }
    }
    if (action is not null)
    {
        var ok = Audio.BtAudio(cfg.Address, action == "connect");
        Log($"{action} {cfg.Address}: {(ok ? "ok" : "failed")}");
    }
    Thread.Sleep(1000);
}

static class SelfTest
{
    /// Run by CI; mirrors linux/test_bt_autoswitch.py. Exit code 0 = pass.
    public static int Run()
    {
        var failed = new List<string>();
        void Check(bool ok, string what) { if (!ok) failed.Add(what); }
        var key = Protocol.Key("ABCD-EFGH-JKLM-NPQR");
        var v = Protocol.PackWant(key, 0x0102, 1_800_000_000, 1_799_999_990);
        Check(Convert.ToHexString(v).ToLowerInvariant() == "b201026b49d200000a0409eee0a70186", "vector");
        Check(Protocol.Key("abcd efgh-jklm npqr").SequenceEqual(key), "code normalisation");
        Check(Protocol.ParseWant(key, v) == (0x0102, 1_800_000_000, 1_799_999_990), "round trip");
        var bad = (byte[])v.Clone(); bad[4] ^= 1;
        Check(Protocol.ParseWant(key, bad) is null, "tamper");
        Check(new Guid(v, bigEndian: true).ToByteArray(bigEndian: true).SequenceEqual(v), "uuid keeps byte order");

        var box = new Inbox(key, 1);
        box.Add(Protocol.PackWant(key, 1, 1000, 990), 1000);
        box.Add(Protocol.PackWant(key, 2, 900, 890), 1000);
        Check(box.Pop() is null, "own and stale ignored");
        var m = Protocol.PackWant(key, 2, 1000, 995);
        box.Add(m, 1001); box.Add(m, 1002);
        Check(box.Pop() == 995, "fresh accepted once");

        var cfg = new Config("x", Key: key);
        List<int> Run(IEnumerable<(int T, bool Active, bool Connected, long? Peer)> seq)
        {
            var p = new Policy(cfg);
            return seq.Where(x => p.Step(x.Active, x.Connected, x.T, 1000 + x.T, x.Peer) is not null).Select(x => x.T).ToList();
        }
        Check(Run(Enumerable.Range(0, 45).Select(t => (t, true, false, (long?)null)))
            .SequenceEqual(Enumerable.Range(1, 15).Select(i => 2 * i)), "fast retry");
        Check(Run(Enumerable.Range(0, 31).Select(t => (t, false, true, (long?)null))).SequenceEqual([30]), "idle release");
        Check(Run(Enumerable.Range(0, 130).Select(t => (t, true, true, t % 5 == 0 ? 2000L : (long?)null)))
            .SequenceEqual([0, 60, 120]), "release at most once a minute");
        Check(Run([(0, true, true, null), (5, true, true, 999L)]).Count == 0, "older player keeps");

        File.WriteAllText("self-test.txt", failed.Count == 0 ? "ok" : string.Join("\n", failed));
        return failed.Count == 0 ? 0 : 1;
    }
}
