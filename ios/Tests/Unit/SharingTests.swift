import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct SharingTests {
    private static let fast = InternetSharing.Timing(off: .milliseconds(120), start: .milliseconds(120), proof: .milliseconds(60))

    private func message(_ state: SBSharingState.State, _ change: (inout SBSharingState) -> Void = { _ in }) -> SBSharingState {
        var message = SBSharingState()
        message.state = state
        change(&message)
        return message
    }

    private func reply(_ state: SBSharingState) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.sharingState = state
        return envelope
    }

    private func actions(_ link: FakeLink) -> [SBSharingRequest.Action] {
        link.requests.compactMap { if case .sharingRequest(let request) = $0.payload { request.action } else { nil } }
    }

    @Test func onAndOffOnlyByTheUser() async {
        let link = FakeLink()
        link.set(.connected(.wifi))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        link.answer = { [self] _ in reply(message(.off)) }
        sharing.opened()
        await eventually("asked") { sharing.state?.phase == .off }
        link.answer = { [self] _ in reply(message(.starting)) }
        await sharing.set(true)
        #expect(sharing.state?.isOn == true && sharing.state?.isBusy == true)
        sharing.receive(message(.on) {
            $0.ssid = "Net"
            $0.passphrase = "secret"
            $0.clientsKnown = true
            $0.clients = 2
        }, session: 1)
        #expect(sharing.state?.phase == .on && sharing.state?.name == "Net" && sharing.state?.devices == 2)
        link.answer = { [self] _ in reply(message(.stopping)) }
        await sharing.set(false)
        sharing.receive(message(.off), session: 1)
        #expect(sharing.state?.phase == .off && sharing.problem == nil)
        await aMoment()
        #expect(actions(link) == [.get, .on, .off])
    }

    @Test func afterALostSessionItIsAskedForAndNotRepeated() async {
        let world = World()
        _ = world.model()
        world.controller.launch()
        world.link.answer = { [self] in
            guard case .sharingRequest(let request) = $0.payload else { return FakeLink.accept($0) }
            if request.action == .on { throw LinkError.connectionLost }
            return reply(message(.on))
        }
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        let sharing = world.controller.sharing
        await sharing.set(true)
        #expect(sharing.problem == .noAnswer)
        sharing.opened()
        await eventually("asked") { sharing.state?.phase == .on }
        sharing.closed()
        world.link.set(.searching)
        world.connect(.bluetooth)
        await eventually("asked again on the new session") { actions(world.link).filter { $0 == .get }.count == 2 }
        #expect(actions(world.link).filter { $0 == .on }.count == 1)
    }

    @Test func notAskedWhenNobodyLooks() async {
        let world = World()
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        await aMoment()
        #expect(actions(world.link).isEmpty)
    }

    @Test func aRefusalToGoOffIsSaid() async {
        let link = FakeLink()
        link.set(.connected(.wifi))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        link.answer = { [self] _ in reply(message(.on)) }
        await sharing.set(false)
        await eventually("said") { sharing.problem == .stillOn }
        sharing.receive(message(.off), session: 1)
        #expect(sharing.problem == nil)
    }

    @Test func startingThatNeverEndsIsAskedAbout() async {
        let link = FakeLink()
        link.set(.connected(.wifi))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        link.answer = { [self] envelope in
            reply(envelope.sharingRequest.action == .on ? message(.starting) : message(.failed) { $0.failure = .carrier })
        }
        await sharing.set(true)
        await eventually("failed") { sharing.state?.phase == .failed && sharing.state?.failure == .carrier }
    }

    @Test(arguments: [(SBError.Code.unsupported, InternetSharing.Problem.needsUpdate), (.busy, .tooOften)])
    func errors(_ code: SBError.Code, _ problem: InternetSharing.Problem) async {
        let link = FakeLink()
        let sharing = InternetSharing(link: link, timing: Self.fast)
        await sharing.set(true)
        #expect(sharing.problem == .notConnected)
        link.set(.connected(.wifi))
        link.answer = { _ in throw LinkError.remote(code) }
        await sharing.set(true)
        #expect(sharing.problem == problem)
    }

    // MARK: Bluetooth

    private func bluetooth(_ state: SBSharingState.State, _ change: (inout SBBluetoothSharing) -> Void = { _ in }) -> SBSharingState {
        message(.off) {
            $0.bluetooth.state = state
            $0.bluetooth.name = "Phone"
            change(&$0.bluetooth)
        }
    }

    @Test func bluetoothIsASwitchOfItsOwn() async {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        link.answer = { [self] _ in reply(bluetooth(.off)) }
        sharing.opened()
        await eventually("asked") { sharing.state?.bluetooth?.phase == .off }
        #expect(sharing.state?.bluetooth?.name == "Phone")
        link.answer = { [self] _ in reply(bluetooth(.starting)) }
        await sharing.setBluetooth(true)
        #expect(sharing.state?.bluetooth?.phase == .starting && sharing.state?.isOn == false)
        sharing.receive(bluetooth(.on) {
            $0.clientsKnown = true
            $0.clients = 1
            $0.endsInS = 600
        }, session: 1)
        #expect(sharing.state?.bluetooth?.devices == 1 && sharing.state?.bluetooth?.endsIn == .seconds(600))
        link.answer = { [self] _ in reply(bluetooth(.stopping)) }
        await sharing.setBluetooth(false)
        sharing.receive(bluetooth(.off), session: 1)
        await aMoment()
        #expect(actions(link) == [.get, .bluetoothOn, .bluetoothOff] && sharing.bluetoothProblem == nil)
    }

    @Test func nothingIsSentToAPhoneThatDoesNotKnowBluetooth() async {
        let link = FakeLink()
        link.set(.connected(.wifi))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        link.answer = { [self] _ in reply(message(.off)) }
        await sharing.setBluetooth(true)
        sharing.opened()
        await eventually("asked") { sharing.state != nil }
        await sharing.setBluetooth(true)
        #expect(sharing.state?.bluetooth == nil && sharing.state?.vpn == nil)
        #expect(actions(link) == [.get])
    }

    @Test func thePhoneHearsFromHereUntilBluetoothIsSure() async {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        var left = 3
        link.answer = { [self] _ in
            left -= 1
            return reply(bluetooth(.on) { $0.undoInS = left > 0 ? 50 : 0 })
        }
        sharing.receive(bluetooth(.on) { $0.undoInS = 60 }, session: 1)
        sharing.receive(bluetooth(.on) { $0.undoInS = 59 }, session: 1)
        await eventually("sure") { sharing.state?.bluetooth?.undoIn == nil }
        await aMoment()
        #expect(actions(link) == [.get, .get, .get], "one after the other")
    }

    @Test func withoutALinkTheNextSessionAsksAboutBluetooth() async {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        link.answer = { _ in throw LinkError.notConnected }
        sharing.receive(bluetooth(.on) { $0.undoInS = 60 }, session: 1)
        await eventually("tried") { actions(link).count == 1 }
        await aMoment()
        #expect(actions(link).count == 1)
        link.answer = { [self] _ in reply(bluetooth(.failed) { $0.failure = .undone }) }
        sharing.connected()
        await eventually("said") { sharing.state?.bluetooth?.failure == .undone }
    }

    @Test func problemsOfBluetoothAreItsOwn() async {
        let link = FakeLink()
        link.set(.connected(.wifi))
        let sharing = InternetSharing(link: link, timing: Self.fast)
        sharing.receive(bluetooth(.off), session: 1)
        for (code, problem) in [(SBError.Code.invalidArgument, InternetSharing.Problem.needsUpdate), (.busy, .tooOften), (.unsupported, .needsUpdate)] {
            link.answer = { _ in throw LinkError.remote(code) }
            await sharing.setBluetooth(true)
            #expect(sharing.bluetoothProblem == problem && sharing.problem == nil)
        }
        link.answer = { [self] _ in reply(bluetooth(.on)) }
        await sharing.setBluetooth(false)
        #expect(sharing.bluetoothProblem == nil)
        await eventually("still on") { sharing.bluetoothProblem == .stillOn }
        sharing.receive(bluetooth(.off), session: 1)
        #expect(sharing.bluetoothProblem == nil)
        sharing.reset()
        #expect(sharing.state == nil)
    }

    // MARK: VPN

    @Test func theVPNAndItsAddress() {
        func vpn(_ state: SBVpnSharing.State, _ address: String) -> InternetSharing.State.VPN? {
            InternetSharing.State(message(.on) {
                $0.vpn.state = state
                $0.vpn.pacURL = address
            })?.vpn
        }
        #expect(vpn(.on, "http://192.168.43.1:8787/proxy.pac")?.address == "http://192.168.43.1:8787/proxy.pac")
        #expect(vpn(.noVpn, "http://10.0.0.1:8788/proxy.pac")?.phase == .noVPN)
        #expect(vpn(.notAllowed, "")?.phase == .notAllowed && vpn(.notShared, "")?.address == nil && vpn(.failed, "")?.phase == .failed)
        #expect(vpn(.UNRECOGNIZED(9), "") == nil)
        for bad in ["https://192.168.43.1:1/proxy.pac", "http://evil.example:80/proxy.pac", "http://8.8.8.8:80/proxy.pac", "http://192.168.43.1:8787/other", "http://192.168.43.1:8787/proxy.pac?x", "javascript:1"] {
            #expect(vpn(.on, bad)?.address == nil, "\(bad)")
        }
    }

    @Test func anOldSessionSaysNothing() {
        let sharing = InternetSharing(link: FakeLink(), timing: Self.fast)
        sharing.receive(message(.on), session: 3)
        sharing.receive(message(.off), session: 2)
        #expect(sharing.state?.phase == .on)
        sharing.receive(message(.UNRECOGNIZED(99)), session: 4)
        #expect(sharing.state?.phase == .on)
        sharing.reset()
        #expect(sharing.state == nil)
    }

    @Test func theCodeForCameras() {
        #expect(WifiCode.text(name: "My;Net", password: #"a\b:c"#, isOpen: false) == #"WIFI:T:WPA;S:My\;Net;P:a\\b\:c;;"#)
        #expect(WifiCode.text(name: "Open", password: "", isOpen: true) == "WIFI:T:nopass;S:Open;;")
    }
}
