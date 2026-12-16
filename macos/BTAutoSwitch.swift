// bt-autoswitch for macOS: the same behaviour and BLE protocol as linux/bt_autoswitch.py.
// Connect the headphones when this Mac plays audio, let them go after 30 s of silence, and
// tell nearby devices over Bluetooth LE when it wants them (see docs/superpowers/specs).
import CoreAudio
import CoreBluetooth
import CryptoKit
import Foundation
import IOBluetooth

let magic: UInt8 = 0xB2  // first byte of a WANT, protocol version 2
let company: UInt16 = 0xFFFF  // Windows sends the message as manufacturer data under this ID
let maxSkew: Int64 = 60
let releaseEvery = 60.0
let advertiseEvery = 5.0

func log(_ s: String) {
    FileHandle.standardError.write((s + "\n").data(using: .utf8)!)
}

// MARK: protocol

func keyFromCode(_ code: String) -> [UInt8] {
    let norm = code.uppercased().filter { ("A"..."Z").contains($0) || ("0"..."9").contains($0) }
    return Array(SHA256.hash(data: Data(("bt-autoswitch v1:" + norm).utf8)))
}

private func mac(_ key: [UInt8], _ body: [UInt8]) -> [UInt8] {
    Array(Array(HMAC<SHA256>.authenticationCode(for: body, using: SymmetricKey(data: key))).prefix(7))
}

func packWant(key: [UInt8], sender: UInt16, now: Int64, since: Int64) -> [UInt8] {
    let age = UInt16(min(max(now - since, 0), 0xFFFF))
    let n = UInt32(truncatingIfNeeded: now)
    let body: [UInt8] = [magic, UInt8(sender >> 8), UInt8(sender & 0xFF),
                         UInt8(n >> 24), UInt8((n >> 16) & 0xFF), UInt8((n >> 8) & 0xFF), UInt8(n & 0xFF),
                         UInt8(age >> 8), UInt8(age & 0xFF)]
    return body + mac(key, body)
}

/// (sender, now, since) of a genuine WANT, else nil.
func parseWant(key: [UInt8], _ d: [UInt8]) -> (sender: Int64, now: Int64, since: Int64)? {
    guard d.count == 16, d[0] == magic else { return nil }
    let want = mac(key, Array(d[0..<9])), got = Array(d[9..<16])
    guard zip(want, got).reduce(UInt8(0), { $0 | ($1.0 ^ $1.1) }) == 0 else { return nil }
    let sender = Int64(d[1]) << 8 | Int64(d[2])
    let now = Int64(d[3]) << 24 | Int64(d[4]) << 16 | Int64(d[5]) << 8 | Int64(d[6])
    return (sender, now, now - (Int64(d[7]) << 8 | Int64(d[8])))
}

/// Fresh, genuine WANTs from other devices, collected between ticks.
final class Inbox {
    let key: [UInt8], me: Int64
    var seen: [String: Int64] = [:]
    var pending: Int64?

    init(key: [UInt8], me: UInt16) { self.key = key; self.me = Int64(me) }

    func add(_ data: [UInt8], wall: Int64 = Int64(Date().timeIntervalSince1970)) {
        guard let m = parseWant(key: key, data) else { return }
        let id = "\(m.sender)/\(m.now)"
        // a replayed or stale message must not take the headphones
        guard m.sender != me, abs(wall - m.now) <= maxSkew, seen[id] == nil else { return }
        seen = seen.filter { wall - $0.value < 2 * maxSkew }
        seen[id] = wall
        pending = max(pending ?? m.since, m.since)
    }

    func pop() -> Int64? { defer { pending = nil }; return pending }
}

// MARK: policy, mirrors step() in linux/bt_autoswitch.py

struct Config {
    var address = ""
    var idle = 30.0, minPlay = 2.0, retry = 30.0
    var key: [UInt8]?
}

struct State {
    var activeSince: Double?, idleSince: Double?, playWall: Double?
    var retryAt = 0.0, releasedAt = -Double.infinity
    var suppressed = false, wasConnected = false, expectDisconnect = false
}

func wants(_ s: State, active: Bool, connected: Bool, now: Double, cfg: Config) -> Bool {
    active && !connected && !s.suppressed && s.activeSince != nil && now - s.activeSince! >= cfg.minPlay
}

func step(_ state: State, active: Bool, connected: Bool, now: Double, cfg: Config,
          wall: Double = 0, peerSince: Int64? = nil, inCall: Bool = false) -> (State, String?) {
    var s = state
    if active {
        s.idleSince = nil
        if s.activeSince == nil { s.activeSince = now; s.playWall = wall }
    } else {
        s.activeSince = nil
        s.playWall = nil
        if s.idleSince == nil { s.idleSince = now }
        if now - s.idleSince! >= cfg.minPlay { s.suppressed = false }  // real silence, not a track gap
    }
    if s.wasConnected && !connected && active && !s.expectDisconnect { s.suppressed = true }  // taken over
    if connected && !s.wasConnected && !active { s.idleSince = now }
    s.expectDisconnect = false
    s.wasConnected = connected

    if let peer = peerSince, connected, !inCall, now - s.releasedAt >= releaseEvery,
       !active || Double(peer) > s.playWall! {
        s.expectDisconnect = true  // last to start playing wins
        s.suppressed = active
        s.idleSince = now
        s.releasedAt = now
        return (s, "disconnect")
    }
    if active && !connected && !s.suppressed && now - s.activeSince! >= cfg.minPlay && now >= s.retryAt {
        let fast = cfg.key != nil && now - s.activeSince! < 30  // a peer may be letting go right now
        s.retryAt = now + (fast ? 2 : cfg.retry)
        return (s, "connect")
    }
    if connected && !active && now - s.idleSince! >= cfg.idle {
        s.expectDisconnect = true
        s.idleSince = now
        return (s, "disconnect")
    }
    return (s, nil)
}

// MARK: settings: ~/.config/bt-autoswitch/config.toml, same file as on Linux

let configURL = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".config/bt-autoswitch/config.toml")

/// key = "value" / key = 30 lines; enough for this file, not general TOML.
func parseSettings(_ text: String) -> [String: String] {
    var out: [String: String] = [:]
    for line in text.split(separator: "\n") {
        let parts = line.split(separator: "=", maxSplits: 1)
        guard parts.count == 2 else { continue }
        var v = parts[1].trimmingCharacters(in: .whitespaces)
        if v.hasPrefix("\"") { v = String(v.dropFirst().prefix { $0 != "\"" }) }
        else { v = String(v.prefix { $0 != "#" }).trimmingCharacters(in: .whitespaces) }
        out[parts[0].trimmingCharacters(in: .whitespaces)] = v
    }
    return out
}

func loadConfig() -> Config {
    guard let text = try? String(contentsOf: configURL, encoding: .utf8),
          let address = parseSettings(text)["address"] else {
        log("bt-autoswitch: \(configURL.path): needs a line like address = \"AA:BB:CC:DD:EE:FF\"")
        exit(1)
    }
    let s = parseSettings(text)
    var cfg = Config(address: address)
    if let v = s["idle_seconds"].flatMap(Double.init) { cfg.idle = v }
    if let v = s["min_play_seconds"].flatMap(Double.init) { cfg.minPlay = v }
    if let code = s["code"], !code.isEmpty { cfg.key = keyFromCode(code) }
    return cfg
}

func ensureCode() -> String {
    let text = (try? String(contentsOf: configURL, encoding: .utf8)) ?? ""
    if let c = parseSettings(text)["code"], !c.isEmpty { return c }
    let alphabet = Array("ABCDEFGHJKLMNPQRSTUVWXYZ23456789")
    let code = (0..<4).map { _ in String((0..<4).map { _ in alphabet.randomElement()! }) }.joined(separator: "-")
    let trimmed = text.hasSuffix("\n") || text.isEmpty ? text : text + "\n"
    try? (trimmed + "code = \"\(code)\"  # type this into the phone app\n").write(to: configURL, atomically: true, encoding: .utf8)
    return code
}

/// The 16-byte message as a 128-bit UUID, bytes in the order of its written form (as BlueZ and Android do).
func uuid(_ d: [UInt8]) -> CBUUID {
    let t = (d[0], d[1], d[2], d[3], d[4], d[5], d[6], d[7], d[8], d[9], d[10], d[11], d[12], d[13], d[14], d[15])
    return CBUUID(nsuuid: UUID(uuid: t))
}

/// Bytes of a 128-bit UUID in written order; nil for 16/32-bit ones. Goes through the string:
/// CBUUID.data's byte order is not documented.
func bytes(_ u: CBUUID) -> [UInt8]? {
    guard let x = UUID(uuidString: u.uuidString) else { return nil }
    return withUnsafeBytes(of: x.uuid) { Array($0) }
}

// MARK: audio

/// Some app uses the default output (or input) device. Like Linux, an open silent stream counts.
func deviceRunning(_ which: AudioObjectPropertySelector) -> Bool {
    var dev = AudioDeviceID(0)
    var size = UInt32(MemoryLayout<AudioDeviceID>.size)
    var addr = AudioObjectPropertyAddress(mSelector: which, mScope: kAudioObjectPropertyScopeGlobal,
                                          mElement: kAudioObjectPropertyElementMain)
    guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &addr, 0, nil, &size, &dev) == noErr
    else { return false }
    var running: UInt32 = 0
    size = UInt32(MemoryLayout<UInt32>.size)
    addr.mSelector = kAudioDevicePropertyDeviceIsRunningSomewhere
    guard AudioObjectGetPropertyData(dev, &addr, 0, nil, &size, &running) == noErr else { return false }
    return running != 0
}

// MARK: BLE

final class Radio: NSObject, CBCentralManagerDelegate, CBPeripheralManagerDelegate {
    private var central: CBCentralManager!
    private var peripheral: CBPeripheralManager!
    private var payload: [UInt8]?
    private let onData: ([UInt8]) -> Void

    init(onData: @escaping ([UInt8]) -> Void) {
        self.onData = onData
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
        peripheral = CBPeripheralManager(delegate: self, queue: nil)
    }

    func centralManagerDidUpdateState(_ c: CBCentralManager) {
        if c.state == .poweredOn {
            c.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
        } else if c.state == .unauthorized {
            log("bt-autoswitch: Bluetooth not allowed: System Settings > Privacy & Security > Bluetooth")
        }
    }

    func centralManager(_ c: CBCentralManager, didDiscover p: CBPeripheral,
                        advertisementData ad: [String: Any], rssi: NSNumber) {
        for key in [CBAdvertisementDataServiceUUIDsKey, CBAdvertisementDataOverflowServiceUUIDsKey] {
            for u in ad[key] as? [CBUUID] ?? [] { if let b = bytes(u) { onData(b) } }
        }
        if let m = ad[CBAdvertisementDataManufacturerDataKey] as? Data, m.count == 18, m[m.startIndex] == 0xFF,
           m[m.startIndex + 1] == 0xFF {  // company ID, little-endian
            onData(Array(m.dropFirst(2)))
        }
    }

    func peripheralManagerDidUpdateState(_ p: CBPeripheralManager) { advertise(payload) }

    /// macOS can advertise only a name and service UUIDs: the 16-byte message is one UUID.
    func advertise(_ data: [UInt8]?) {
        payload = data
        guard peripheral.state == .poweredOn else { return }
        peripheral.stopAdvertising()
        if let d = data { peripheral.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [uuid(d)]]) }
    }
}

// MARK: self-test (run by CI; mirrors linux/test_bt_autoswitch.py)

func selfTest() -> Never {
    var failed = 0
    func check(_ ok: Bool, _ what: String, line: Int = #line) {
        if !ok { failed += 1; log("FAIL line \(line): \(what)") }
    }
    let key = keyFromCode("ABCD-EFGH-JKLM-NPQR")
    let vector = packWant(key: key, sender: 0x0102, now: 1_800_000_000, since: 1_799_999_990)
    check(vector.map { String(format: "%02x", $0) }.joined() == "b201026b49d200000a0409eee0a70186", "vector")
    check(keyFromCode("abcd efgh-jklm npqr") == key, "code normalisation")
    check(parseWant(key: key, vector)! == (0x0102, 1_800_000_000, 1_799_999_990), "round trip")
    var bad = vector; bad[4] ^= 1
    check(parseWant(key: key, bad) == nil, "tamper")
    check(bytes(uuid(vector)) == vector, "uuid keeps byte order")
    check(uuid(vector).uuidString.lowercased() == "b201026b-49d2-0000-0a04-09eee0a70186", "uuid text as on Linux")

    let box = Inbox(key: key, me: 1)
    box.add(packWant(key: key, sender: 1, now: 1000, since: 990), wall: 1000)
    box.add(packWant(key: key, sender: 2, now: 900, since: 890), wall: 1000)
    check(box.pop() == nil, "own and stale ignored")
    let m = packWant(key: key, sender: 2, now: 1000, since: 995)
    box.add(m, wall: 1001); box.add(m, wall: 1002)
    check(box.pop() == 995, "fresh accepted once")

    let cfg = Config(address: "x", key: key)
    func run(_ seq: [(Double, Bool, Bool, Int64?)]) -> [Double] {
        var s = State(), out: [Double] = []
        for (t, a, c, p) in seq {
            let r = step(s, active: a, connected: c, now: t, cfg: cfg, wall: 1000 + t, peerSince: p)
            s = r.0
            if r.1 != nil { out.append(t) }
        }
        return out
    }
    check(run((0..<45).map { (Double($0), true, false, nil) }) == stride(from: 2.0, through: 30, by: 2).map { $0 },
          "fast retry")
    check(run((0..<31).map { (Double($0), false, true, nil) }) == [30], "idle release")
    check(run((0..<130).map { (Double($0), true, true, $0 % 5 == 0 ? 2000 : nil) }) == [0, 60, 120],
          "release at most once a minute")
    check(run([(0, true, true, nil), (5, true, true, 999)]).isEmpty, "older player keeps")
    log(failed == 0 ? "self-test ok" : "self-test: \(failed) failed")
    exit(failed == 0 ? 0 : 1)
}

// MARK: main

let args = CommandLine.arguments.dropFirst()
if args.first == "--self-test" { selfTest() }
if args.first == "--code" { _ = loadConfig(); print(ensureCode()); exit(0) }
if args.first == "--list" {
    for case let d as IOBluetoothDevice in IOBluetoothDevice.pairedDevices() ?? [] {
        print("\(d.addressString!.uppercased().replacingOccurrences(of: "-", with: ":")) \(d.name ?? "?")")
    }
    exit(0)
}

let cfg = loadConfig()
guard let headphones = IOBluetoothDevice(addressString: cfg.address) else {
    log("bt-autoswitch: not a Bluetooth address: \(cfg.address)")
    exit(1)
}
log("bt-autoswitch: watching \(cfg.address)")
let me = UInt16.random(in: 0...UInt16.max)
let inbox = cfg.key.map { Inbox(key: $0, me: me) }
let radio = inbox.map { box in Radio { box.add($0) } }
var state = State()
var lastAdvertised: Double?

Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { _ in
    let active = deviceRunning(kAudioHardwarePropertyDefaultOutputDevice)
    let inCall = deviceRunning(kAudioHardwarePropertyDefaultInputDevice)
    let connected = headphones.isConnected()
    let now = ProcessInfo.processInfo.systemUptime, wall = Date().timeIntervalSince1970
    let (next, action) = step(state, active: active || inCall, connected: connected, now: now, cfg: cfg,
                              wall: wall, peerSince: inbox?.pop(), inCall: inCall)
    state = next
    if let radio, let key = cfg.key {
        // before the action: a connect blocks for seconds, the others should hear us first
        if wants(state, active: active || inCall, connected: connected, now: now, cfg: cfg) {
            if lastAdvertised == nil || now - lastAdvertised! >= advertiseEvery {
                radio.advertise(packWant(key: key, sender: me, now: Int64(wall), since: Int64(state.playWall!)))
                lastAdvertised = now
            }
        } else if lastAdvertised != nil {
            radio.advertise(nil)
            lastAdvertised = nil
        }
    }
    if action == "connect" {
        let r = headphones.openConnection()
        log("connect \(cfg.address): \(r == kIOReturnSuccess ? "ok" : "failed (\(r))")")
    } else if action == "disconnect" {
        let r = headphones.closeConnection()
        log("disconnect \(cfg.address): \(r == kIOReturnSuccess ? "ok" : "failed (\(r))")")
    }
}
RunLoop.main.run()
