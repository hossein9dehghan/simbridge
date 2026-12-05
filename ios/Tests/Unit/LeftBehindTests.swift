import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// N-11: told once, and only when the phone is really away.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct LeftBehindTests {
    private final class Network: FamiliarNetwork {
        var isFamiliar = false { didSet { onChange() } }
        var onChange: () -> Void = {}
        var learned = 0
        var forgotten = 0
        func learn() { learned += 1 }
        func forget() { forgotten += 1 }
    }

    private final class Phone {
        let notifier = FakeNotifier()
        let network = Network()
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        var settings = LeftBehindSettings()
        var now = Date(timeIntervalSince1970: 1_800_000_000)
        var status = LinkStatus()
        private(set) var watch: LeftBehindWatch!

        init() { start() }

        /// As if iOS had ended the app and started it again.
        func start() {
            var utc = Calendar(identifier: .gregorian)
            utc.timeZone = .gmt
            watch = LeftBehindWatch(notifier: notifier, network: network, defaults: defaults, settings: { [unowned self] in settings }, now: { [unowned self] in now }, calendar: { utc }, hold: .zero)
        }

        func link(_ phase: LinkStatus.Phase, bluetooth: BluetoothAvailability = .ready, mode: ConnectionMode = .automatic) {
            status.phase = phase
            status.bluetooth = bluetooth
            status.mode = mode
            watch.changed(status)
        }

        func pass(_ minutes: Double) { now += minutes * 60 }

        /// After what is on its way to the notification center.
        func waiting() async -> TimeInterval? {
            for _ in 0..<20 { try? await Task.sleep(for: .milliseconds(3)) }
            return notifier.scheduled[NotificationBuilder.leftBehindIdentifier]?.delay
        }

        func near() {
            link(.connected(.bluetooth))
            pass(5)
        }
    }

    @Test func toldAfterAWhileAndTakenBackOnReturn() async {
        let phone = Phone()
        phone.near()
        #expect(await phone.waiting() == nil)
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
        #expect(phone.notifier.scheduled.values.first?.content.body.isEmpty == false)
        phone.link(.connecting)
        phone.link(.searching)
        #expect(phone.notifier.schedulings == 1, "nothing moves while it is away")
        phone.pass(4)
        phone.link(.connected(.bluetooth))
        #expect(await phone.waiting() == nil)
    }

    @Test func gapsNeverFlicker() async {
        let phone = Phone()
        for _ in 0..<30 {
            phone.near()
            phone.link(.searching)
            phone.pass(0.1)
        }
        phone.link(.connected(.bluetooth))
        #expect(await phone.waiting() == nil)
    }

    /// Scheduling and taking back in the same moment: the last one counts.
    @Test func takingBackNeverOvertakes() async {
        let phone = Phone()
        phone.near()
        phone.link(.searching)
        phone.link(.connected(.bluetooth))
        #expect(await phone.waiting() == nil)
        phone.pass(3)
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
    }

    @Test func onlyOnce() async {
        let phone = Phone()
        phone.near()
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
        phone.pass(11)
        phone.watch.look()
        phone.link(.searching)
        #expect(phone.notifier.schedulings == 1)
        // It appears for a moment at the edge of the range: still the same absence.
        phone.link(.connected(.bluetooth))
        phone.pass(0.5)
        phone.link(.searching)
        #expect(await phone.waiting() == nil)
        // Near again, and away again.
        phone.near()
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
    }

    @Test func notForAPhoneThatWasNeverNear() async {
        let phone = Phone()
        phone.link(.searching)
        phone.pass(60)
        phone.link(.connected(.bluetooth))
        phone.pass(0.5)
        phone.link(.searching)
        #expect(await phone.waiting() == nil)
    }

    @Test(arguments: [BluetoothAvailability.poweredOff, .unauthorized]) func notWithoutBluetooth(_ bluetooth: BluetoothAvailability) async {
        let phone = Phone()
        phone.near()
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
        phone.link(.searching, bluetooth: bluetooth)
        #expect(await phone.waiting() == nil, "the user switched it off")
        phone.pass(90)
        phone.link(.searching)
        #expect(await phone.waiting() == LeftBehindWatch.soonest, "on again, and nobody there: a moment to come back first")
    }

    @Test func notWithWifiOnlyNorWhenSwitchedOff() async {
        let phone = Phone()
        phone.near()
        phone.link(.searching, mode: .wifiOnly)
        #expect(await phone.waiting() == nil)
        let other = Phone()
        other.settings.isOn = false
        other.near()
        other.link(.searching)
        #expect(await other.waiting() == nil)
        other.settings.isOn = true
        other.settings.minutes = 30
        other.watch.settingsChanged()
        #expect(await other.waiting() == 1800)
        other.settings.minutes = 5
        other.watch.settingsChanged()
        #expect(await other.waiting() == 300)
        other.settings.isOn = false
        other.watch.settingsChanged()
        #expect(await other.waiting() == nil)
    }

    @Test func quietOnAFamiliarWifiAndNotAfterLeavingIt() async {
        let phone = Phone()
        phone.network.isFamiliar = true
        phone.near()
        phone.link(.searching)
        #expect(await phone.waiting() == nil)
        phone.pass(0.2)
        phone.network.isFamiliar = false
        #expect(await phone.waiting() == 588)
        phone.network.isFamiliar = true
        #expect(await phone.waiting() == nil, "back home, where the phone may be")
        phone.settings.isQuietOnWifi = false
        phone.watch.settingsChanged()
        #expect(await phone.waiting() == 588)
        // Noticed only later.
        let late = Phone()
        late.network.isFamiliar = true
        late.near()
        late.link(.searching)
        late.pass(40)
        late.network.isFamiliar = false
        #expect(await late.waiting() == LeftBehindWatch.soonest)
    }

    @Test func learnsWhereBothAre() {
        let phone = Phone()
        phone.link(.connected(.bluetooth))
        #expect(phone.network.learned == 0)
        phone.link(.connected(.wifi))
        #expect(phone.network.learned == 1)
        phone.status.wifiSession = 4
        phone.link(.connected(.bluetooth))
        #expect(phone.network.learned == 2)
        phone.link(.unpaired)
        #expect(phone.network.forgotten == 1)
    }

    @Test func notAtNight() async {
        let phone = Phone()
        phone.settings.isQuietAtNight = true
        // 22:55 UTC.
        let day = Date(timeIntervalSince1970: 20_833 * 86_400)
        phone.now = day.addingTimeInterval(22 * 3600 + 50 * 60)
        phone.near()
        phone.link(.searching)
        let morning: TimeInterval = (65 + 7 * 60) * 60
        #expect(await phone.waiting() == morning, "in the morning")
        var settings = LeftBehindSettings()
        settings.isQuietAtNight = true
        settings.nightFrom = 60
        settings.nightTo = 120
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = .gmt
        #expect(settings.allowed(day + 59 * 60, utc) == day + 59 * 60)
        #expect(settings.allowed(day + 60 * 60, utc) == day + 120 * 60)
        #expect(settings.allowed(day + 120 * 60, utc) == day + 120 * 60)
        settings.nightTo = 60
        #expect(settings.allowed(day + 60 * 60, utc) == day + 60 * 60)
    }

    /// iOS ends apps. A pending one stays with iOS; a loss that nobody saw counts from the next launch.
    @Test func theAppWasEndedMeanwhile() async {
        let phone = Phone()
        phone.near()
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
        phone.start()
        phone.link(.stopped)
        phone.link(.searching)
        #expect(phone.notifier.schedulings == 1, "it is there already")
        phone.pass(20)
        phone.start()
        phone.link(.searching)
        #expect(phone.notifier.schedulings == 1, "told already")
        phone.near()
        #expect(await phone.waiting() == nil)
        phone.start()
        phone.link(.locked)
        #expect(await phone.waiting() == nil)
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
    }

    @Test func unpairingEndsIt() async {
        let phone = Phone()
        phone.near()
        phone.link(.searching)
        #expect(await phone.waiting() == 600)
        phone.link(.unpaired)
        #expect(await phone.waiting() == nil)
        phone.link(.searching)
        #expect(await phone.waiting() == nil)
    }

    @Test func throughTheController() async {
        let world = World()
        world.controller.launch()
        world.connect(.bluetooth)
        world.link.set(bluetooth: .ready)
        await eventually("connected") { world.controller.status.transport != nil }
        world.now += 300
        world.link.set(.searching)
        await eventually("waits") { world.notifier.scheduled[NotificationBuilder.leftBehindIdentifier]?.delay == 600 }
        world.connect(.bluetooth)
        await eventually("taken back") { world.notifier.scheduled.isEmpty }
    }

    @Test func routers() {
        #expect(RouterNetwork.telling(["192.168.1.1", "fe80::1%en0"]) == ["fe80::1"])
        #expect(RouterNetwork.telling(["192.168.1.1"]) == ["192.168.1.1"])
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        let network = RouterNetwork(defaults: defaults)
        var changes = 0
        network.onChange = { changes += 1 }
        #expect(!network.isFamiliar)
        network.learn()
        network.set(routers: ["fe80::1%en0", "10.0.0.1"])
        #expect(!network.isFamiliar && changes == 1)
        network.learn()
        #expect(network.isFamiliar)
        network.set(routers: ["fe80::2%en0", "10.0.0.1"])
        #expect(!network.isFamiliar, "another router with the same IPv4 address")
        network.set(routers: ["fe80::1%en0"])
        #expect(RouterNetwork(defaults: defaults).isFamiliar == false && network.isFamiliar)
        #expect(!defaults.dictionaryRepresentation().description.contains("fe80::1"), "only digests are kept")
        for i in 0..<30 {
            network.set(routers: ["fe80::a\(i)"])
            network.learn()
        }
        network.set(routers: ["fe80::1"])
        #expect(!network.isFamiliar, "the oldest go")
        network.forget()
        network.set(routers: ["fe80::a29"])
        #expect(!network.isFamiliar)
    }
}
