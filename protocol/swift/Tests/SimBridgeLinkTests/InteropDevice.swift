import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// Saving a contact, internet sharing, and what is asked of the phone itself, against the Kotlin desks (`--sync`).
@Suite("Interop device", .serialized, .enabled(if: KotlinPhone.isEnabled), .timeLimit(.minutes(2)))
struct InteropDeviceTests {
    private func start(_ options: [String] = []) async throws -> (KotlinPhone, App) {
        let phone = try await KotlinPhone(options: ["--sync"] + options)
        return (phone, try await App.paired(with: phone))
    }

    private func code(_ app: App, _ make: (inout SBEnvelope) -> Void) async -> SBError.Code? {
        var envelope = SBEnvelope()
        make(&envelope)
        do {
            _ = try await app.client.request(envelope)
            return nil
        } catch LinkError.remote(let code) {
            return code
        } catch {
            return .UNRECOGNIZED(-1)
        }
    }

    private func save(_ id: String, _ name: String, _ number: String, key: String = "") -> (inout SBEnvelope) -> Void {
        {
            $0.saveContact.clientID = id
            $0.saveContact.displayName = name
            $0.saveContact.lookupKey = key
            var phone = SBPhoneNumber()
            phone.number = number
            phone.label = "work"
            $0.saveContact.numbers = [phone]
        }
    }

    @Test func savingAContact() async throws {
        let (phone, app) = try await start(["--contacts-ms", "2000"])
        // Pushes come to an iPhone that has a token.
        var ask = SBEnvelope()
        ask.contactsSyncRequest = SBContactsSyncRequest()
        guard case .contactsPage(let all) = try await app.client.request(ask).payload else { return #expect(Bool(false)) }
        #expect(!all.contacts.contains { $0.displayName == "Zed Saved" })
        var envelope = SBEnvelope()
        save("one", "Zed Saved", "+1 555 0177")(&envelope)
        let first: SBEnvelope
        do { first = try await app.client.request(envelope) } catch { Issue.record("\(error) \(phone.lines.suffix(8))"); return }
        guard case .contactSaved(let saved) = first.payload else { return #expect(Bool(false)) }
        #expect(!saved.lookupKey.isEmpty)
        // The same wish again is the same contact.
        guard case .contactSaved(let again) = try await app.client.request(envelope).payload else { return #expect(Bool(false)) }
        #expect(again.lookupKey == saved.lookupKey)
        // It comes like any other change, once.
        await soon("pushed") { app.contacts.contains { $0.displayName == "Zed Saved" } }
        #expect(Set(app.contacts.filter { $0.displayName == "Zed Saved" }.map(\.lookupKey)) == [saved.lookupKey])
        // One more number.
        var more = SBEnvelope()
        save("two", "", "+1 555 0178", key: saved.lookupKey)(&more)
        guard case .contactSaved = try await app.client.request(more).payload else { return #expect(Bool(false)) }
        await soon("both numbers") { app.contacts.last { $0.displayName == "Zed Saved" }?.numbers.count == 2 }
        #expect(await code(app, save("three", "X", "+1 555 0179", key: "nobody")) == .notFound)
        #expect(await code(app, save("four", "X", "abc")) == .invalidArgument)
    }

    @Test func aContactThatMayNotBeSaved() async throws {
        let (phone, app) = try await start()
        phone.command("contact save denied")
        #expect(await code(app, save("one", "X", "+15550179")) == .permissionDenied)
        phone.command("contact save allowed")
        _ = await phone.status()
        #expect(await code(app, save("one", "X", "+15550179")) == nil, "the same id, allowed now")
    }

    @Test func sharing() async throws {
        let (phone, app) = try await start()
        func ask(_ action: SBSharingRequest.Action) async throws -> SBSharingState? {
            var envelope = SBEnvelope()
            envelope.sharingRequest.action = action
            guard case .sharingState(let state) = try await app.client.request(envelope).payload else { return nil }
            return state
        }
        #expect(try await ask(.get)?.state == .off)
        #expect(try await ask(.on)?.state == .starting)
        await soon("on") { app.sharing.last?.state == .on }
        let on = try #require(app.sharing.last)
        #expect(!on.ssid.isEmpty && !on.passphrase.isEmpty)
        phone.command("sharing clients 2")
        await soon("clients") { app.sharing.last?.clients == 2 }
        #expect([.stopping, .off].contains(try await ask(.off)?.state))
        await soon("off") { app.sharing.last?.state == .off }
        phone.command("sharing next carrier")
        _ = await phone.status()
        _ = try await ask(.on)
        await soon("failed") { app.sharing.last?.state == .failed && app.sharing.last?.failure == .carrier }
        // Nothing of it was refused: the session is the same.
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
    }

    @Test func sharingOverBluetoothAndTheVPN() async throws {
        let (phone, app) = try await start()
        func ask(_ action: SBSharingRequest.Action) async throws -> SBSharingState? {
            var envelope = SBEnvelope()
            envelope.sharingRequest.action = action
            guard case .sharingState(let state) = try await app.client.request(envelope).payload else { return nil }
            return state
        }
        let before = try #require(try await ask(.get))
        #expect(before.hasBluetooth && before.bluetooth.state == .off && before.bluetooth.name == "Harness phone")
        #expect(before.vpn.state == .notAllowed && before.vpn.pacURL.isEmpty)
        let on = try #require(try await ask(.bluetoothOn))
        #expect(on.bluetooth.state == .on && on.bluetooth.undoInS == 60 && on.state == .off)
        #expect(try await ask(.get)?.bluetooth.undoInS == 0, "the question is the proof")
        phone.command("sharing undone")
        await soon("undone") { app.sharing.last?.bluetooth.failure == .undone }
        phone.command("sharing vpn on")
        await soon("vpn") { app.sharing.last?.vpn.state == .on }
        #expect(app.sharing.last?.vpn.pacURL == "http://192.168.43.1:8787/proxy.pac")
        phone.command("sharing vpn none")
        await soon("no vpn") { app.sharing.last?.vpn.state == .noVpn }
        #expect(try await ask(.bluetoothOff)?.bluetooth.state == .off)
    }

    @Test func networkModes() async throws {
        let (phone, app) = try await start()
        var get = SBEnvelope()
        get.controlRequest.action = .get
        guard case .controlState(let state) = try await app.client.request(get).payload else { return #expect(Bool(false)) }
        let item = try #require(state.items.first { $0.control == .networkMode1 })
        #expect(item.known && item.value == 5 && item.options == [5, 4, 3, 2])
        var set = SBEnvelope()
        set.controlRequest.action = .set
        set.controlRequest.control = .networkMode1
        set.controlRequest.value = 4
        guard case .controlState(let begun) = try await app.client.request(set).payload else { return #expect(Bool(false)) }
        #expect(begun.items.first { $0.control == .networkMode1 }?.working == true)
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
        set.controlRequest.value = 1
        do {
            _ = try await app.client.request(set)
            Issue.record("no such option")
        } catch LinkError.remote(.invalidArgument) {}
    }

    @Test func ringing() async throws {
        let (phone, app) = try await start()
        func ask(_ action: SBRingDevice.Action) async throws -> SBRingState? {
            var envelope = SBEnvelope()
            envelope.ringDevice.action = action
            guard case .ringState(let state) = try await app.client.request(envelope).payload else { return nil }
            return state
        }
        #expect(try await ask(.get)?.ringing == false)
        #expect(try await ask(.start)?.ringing == true)
        phone.command("find touch")
        await soon("found") { app.rings.last.map { !$0.ringing && $0.ended == .onPhone } == true }
        _ = try await ask(.start)
        #expect(try await ask(.stop)?.ended == .byRemote)
    }

    @Test func serviceCodes() async throws {
        let (phone, app) = try await start()
        func ask(_ id: String, _ action: SBUssdRequest.Action = .run, _ text: String = "", changes: Bool = false) async throws -> SBUssdState? {
            var envelope = SBEnvelope()
            envelope.ussdRequest.clientID = id
            envelope.ussdRequest.action = action
            envelope.ussdRequest.code = text
            envelope.ussdRequest.changesService = changes
            guard case .ussdState(let state) = try await app.client.request(envelope).payload else { return nil }
            return state
        }
        phone.command("ussd next text Balance 100")
        _ = await phone.status()
        #expect(try await ask("a", .run, "*141#")?.state == .running)
        await soon("answered") { app.ussd.last.map { $0.clientID == "a" && $0.state == .answered && !$0.text.isEmpty } == true }
        #expect(try await ask("a", .get)?.state == .answered)
        let forwarding = try await ask("c", .run, "**21*15550100#")
        #expect(forwarding?.state == .failed && forwarding?.failure == .changesService)
        #expect(await code(app) { $0.ussdRequest.clientID = "nobody"; $0.ussdRequest.action = .get } == .notFound)
        #expect(await code(app) { $0.ussdRequest.clientID = "e"; $0.ussdRequest.action = .run; $0.ussdRequest.code = "*#06#" } == .invalidArgument)
    }

    @Test func controls() async throws {
        let (phone, app) = try await start()
        func ask(_ change: (inout SBControlRequest) -> Void) async throws -> SBControlState? {
            var envelope = SBEnvelope()
            change(&envelope.controlRequest)
            guard case .controlState(let state) = try await app.client.request(envelope).payload else { return nil }
            return state
        }
        let first = try #require(try await ask { $0.action = .get })
        #expect(first.allowed && first.items.count == 17)
        let begun = try await ask { $0.action = .set; $0.control = .airplaneMode; $0.value = 1 }
        #expect(begun?.items.first { $0.control == .airplaneMode }?.working == true)
        await soon("on, and to be proven") { app.controls.last?.items.contains { $0.control == .airplaneMode && $0.value == 1 && $0.undoInS > 0 } == true }
        #expect(try await ask { $0.action = .get }?.items.first { $0.control == .airplaneMode }?.undoInS == 0)
        phone.command("control next fails")
        _ = await phone.status()
        _ = try await ask { $0.action = .set; $0.control = .flashlight; $0.value = 1 }
        await soon("failed") { app.controls.last?.items.contains { $0.control == .flashlight && $0.value == 0 && $0.failed == .failed } == true }
        phone.command("control allow off")
        await soon("switched off there") { app.controls.last?.allowed == false }
        #expect(try await ask { $0.action = .set; $0.control = .flashlight; $0.value = 1 }?.allowed == false)
        phone.command("control allow on")
        #expect(await code(app) { $0.controlRequest.action = .set; $0.controlRequest.control = .restart; $0.controlRequest.value = 1 } == .invalidArgument)
        // Nothing of it was refused: the session is the same.
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
    }

    @Test func checkup() async throws {
        let (phone, app) = try await start()
        var envelope = SBEnvelope()
        envelope.checkupRequest = SBCheckupRequest()
        guard case .checkupReport(let report) = try await app.client.request(envelope).payload else { return #expect(Bool(false)) }
        #expect(!report.items.isEmpty)
        phone.command("checkup BATTERY WARNING MAY_SLEEP")
        await soon("changed") { app.checkups.last?.items.contains { $0.check == .battery && $0.severity == .warning && $0.reason == .maySleep } == true }
    }
}

extension App {
    var contacts: [SBContact] { envelopes.compactMap { if case .contactsPage(let page) = $0.payload { page.contacts } else { nil } }.flatMap { $0 } }
    var sharing: [SBSharingState] { envelopes.compactMap { if case .sharingState(let state) = $0.payload { state } else { nil } } }
    var rings: [SBRingState] { envelopes.compactMap { if case .ringState(let state) = $0.payload { state } else { nil } } }
    var ussd: [SBUssdState] { envelopes.compactMap { if case .ussdState(let state) = $0.payload { state } else { nil } } }
    var controls: [SBControlState] { envelopes.compactMap { if case .controlState(let state) = $0.payload { state } else { nil } } }
    var checkups: [SBCheckupReport] { envelopes.compactMap { if case .checkupReport(let report) = $0.payload { report } else { nil } } }
}
