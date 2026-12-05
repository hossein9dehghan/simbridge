import AVFAudio
import CallKit
import Foundation
import SimBridgeLink
import SimBridgeProtocol
import SwiftUI
import Testing
@testable import SimBridge

@MainActor
final class FakeCallSession: CallSession {
    private(set) var log: [String] = []
    var error: (any Error)?
    func activate() throws {
        if let error { throw error }
        log.append("on")
    }
    func deactivate() { log.append("off") }
}

/// What an iPad has of its own: no earpiece, calls without CallKit, words, a keyboard, two columns. It runs on an iPhone too.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct IPadTests {
    // MARK: Calls without CallKit

    private let session = FakeCallSession()

    /// A connected phone, and calls that go to CallKit first (`usesKit`) or not at all.
    private func world(usesKit: Bool = true) async -> (World, InAppCallSystem, AppModel) {
        let own = InAppCallSystem(session: session)
        let world = World(callSystem: { FallbackCallSystem(kit: usesKit ? $0 : nil, own: own) })
        own.onRinging = { [calls = world.calls] in calls.onChange() }
        let model = world.model()
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        return (world, own, model)
    }

    @Test func aCallThatCallKitTakesIsNotRungHere() async {
        let (world, own, model) = await world()
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        await aMoment()
        #expect(own.ringing.isEmpty && model.ringingInApp == nil && session.log.isEmpty)
        world.system.answer(world.system.ids[0])
        world.link.call(2, .active)
        await eventually("active") { model.activeCall?.phase == .connected }
        #expect(session.log.isEmpty, "the audio session is CallKit's")
    }

    @Test func aCallThatTheUserDoesNotWantToHearStaysSilent() async {
        let (world, own, model) = await world()
        world.system.refuses = true
        world.link.call(1, .ringing)
        await eventually("a card") { model.phoneCalls.count == 1 }
        #expect(own.ringing.isEmpty && model.ringingInApp == nil && world.notifier.posted.allSatisfy { $0.category != .call })
    }

    @Test func withoutCallKitTheAppRingsAndAnswers() async {
        let (world, _, model) = await world()
        world.system.isUnusable = true
        world.link.call(1, .ringing)
        await eventually("rings") { model.ringingInApp != nil }
        await eventually("told") { world.notifier.posted.contains { $0.category == .call } }
        let id = model.ringingInApp!.id
        #expect(world.notifier.posted.last { $0.category == .call }?.identifier == NotificationBuilder.callIdentifier(id))
        #expect(model.activeCall == nil && model.phoneCalls.isEmpty, "not a card of the Android phone")

        model.answerInApp(id)
        await eventually("asked") { world.link.callRequests == ["answer c"] }
        #expect(session.log == ["on"])
        world.link.call(2, .active)
        await eventually("active") { model.activeCall?.phase == .connected }
        #expect(model.ringingInApp == nil)
        model.endCall(id)
        await eventually("ended") { world.link.callRequests.last == "end c" && session.log == ["on", "off"] }
        world.link.call(3, .ended)
        await eventually("over") { model.activeCall == nil && world.calls.calls.isEmpty }
        await eventually("notification gone") { world.notifier.clearedThreads.contains(NotificationBuilder.inAppThread) }
    }

    @Test func declinedOrGivenUpItStopsRinging() async {
        let (world, own, model) = await world(usesKit: false)
        world.link.call(1, .ringing, "a")
        await eventually("rings") { model.ringingInApp != nil }
        #expect(world.system.ids.isEmpty, "CallKit is never asked")
        model.endCall(model.ringingInApp!.id)
        await eventually("rejected") { world.link.callRequests == ["reject a"] && model.ringingInApp == nil }
        world.link.call(2, .ended, "a")
        world.link.call(3, .ringing, "b")
        await eventually("rings again") { model.ringingInApp != nil }
        world.link.call(4, .ended, "b")
        await eventually("silent") { model.ringingInApp == nil && own.ringing.isEmpty }
        #expect(session.log.isEmpty, "nothing was answered")
    }

    @Test func placingWithoutCallKit() async {
        let (world, own, model) = await world()
        world.system.startError = CXErrorCodeRequestTransactionError(.unentitled)
        #expect(await world.calls.place("+15550100", subscriptionID: 1))
        await eventually("placed") { world.link.placed.count == 1 }
        #expect(session.log == ["on"] && own.live.count == 1)
        world.link.call(1, .ended, incoming: false, client: own.live.first!.uuidString)
        await eventually("over") { own.live.isEmpty && session.log == ["on", "off"] && model.activeCall == nil }
        // Every other error is what it was: refused.
        world.system.startError = CXErrorCodeRequestTransactionError(.maximumCallGroupsReached)
        _ = await world.calls.place("+15550100", subscriptionID: 1)
        await aMoment()
        #expect(world.link.placed.count == 1)
    }

    @Test func whereCallKitMayBeUsed() {
        #expect(!FallbackCallSystem.mayUseCallKit(region: .chinaMainland))
        for region in [Locale.Region.germany, .hongKong, .taiwan, nil] { #expect(FallbackCallSystem.mayUseCallKit(region: region)) }
    }

    @Test func theNotificationsButtons() {
        let id = UUID()
        func response(_ action: String, _ identifier: String? = nil) -> NotificationResponse? {
            NotificationResponse(action: action, thread: NotificationBuilder.inAppThread, identifier: identifier ?? NotificationBuilder.callIdentifier(id), text: nil)
        }
        #expect(response(NotificationAction.answer) == .answer(id) && response(NotificationAction.decline) == .decline(id))
        #expect(response("something") == nil && response(NotificationAction.answer, "call-x") == nil)
        let content = NotificationBuilder.call(id, number: "+15550100", name: "Maya", settings: NotificationSettings(showsPreviews: false))
        #expect(!content.title.contains("Maya") && !content.title.contains("555"), "without previews nobody is named")
        #expect(!content.isSilent && !content.isPassive)
    }

    // MARK: No earpiece

    @Test func anIPadHasOnlyItsSpeaker() {
        let speaker = SoundOutputs.Port(type: .builtInSpeaker, uid: "s", name: "Speaker"), airPods = SoundOutputs.Port(type: .bluetoothHFP, uid: "a-tsco", name: "AirPods")
        let alone = SoundOutputs(inputs: [], outputs: [speaker], plugged: nil, hasEarpiece: false)
        #expect(alone.all == [.speaker] && alone.current == .speaker && !alone.hasAccessory)
        #expect(!ActiveCall(number: "1", phase: .connected, audio: .active(isHeard: true), outputs: alone).isAtEar, "the sensor stays off")
        let both = SoundOutputs(inputs: [airPods], outputs: [airPods], plugged: nil, hasEarpiece: false)
        #expect(both.all.map(\.kind) == [.speaker, .bluetooth] && both.current?.kind == .bluetooth)
        #expect(ThisDevice.hasEarpiece == !ThisDevice.isPad)
    }

    // MARK: Words

    @Test func theDeviceIsCalledWhatItIs() {
        let name = ThisDevice.isPad ? "iPad" : "iPhone"
        for language in ["en", "fa"] {
            let bundle = Bundle(path: Bundle.main.path(forResource: language, ofType: "lproj")!)!
            let word = language == "en" ? name : ThisDevice.isPad ? "آیپد" : "آیفون"
            func text(_ key: String) -> String { bundle.localizedString(forKey: key, value: nil, table: nil) }
            #expect(text("This iPhone").contains(word), "\(language)")
            #expect(text("Your Android number, on your iPhone.").contains(word))
            let format = text("On this iPhone and %@")
            #expect(String(format: format, "Galaxy").contains(word) && String(format: format, "Galaxy").contains("Galaxy"))
            // What a button of the Android app is called stays.
            #expect(!text("On your Android phone, open %@ and tap Pair iPhone.").contains(language == "en" ? "iPad" : "آیپد"))
        }
        #expect(String(localized: "This iPhone") == "This \(name)" || Bundle.main.preferredLocalizations.first == "fa")
    }

    @Test func whatIOSAsksForNamesNoDevice() {
        for key in ["NSBluetoothAlwaysUsageDescription", "NSLocalNetworkUsageDescription", "NSContactsUsageDescription", "NSCameraUsageDescription", "NSMicrophoneUsageDescription"] {
            for language in ["en", "fa"] {
                let bundle = Bundle(path: Bundle.main.path(forResource: language, ofType: "lproj")!)!
                let text = bundle.localizedString(forKey: key, value: nil, table: "InfoPlist")
                #expect(text != key && !text.contains("iPhone") && !text.contains("آیفون"), "\(key) \(language)")
            }
        }
    }

    @Test func onlyAnIPadTurns() {
        let info = Bundle.main.infoDictionary ?? [:]
        // What iOS made of the two lists for this device.
        let turns = info["UISupportedInterfaceOrientations"] as? [String] ?? []
        #expect(turns.count == (ThisDevice.isPad ? 4 : 1) || info["UISupportedInterfaceOrientations~ipad"] != nil)
        #expect(info["UIRequiresFullScreen"] == nil, "every size of window")
    }

    // MARK: Columns and keyboard

    @Test func aListBesideItsPagesChoosesThem() {
        var path = [1, 2]
        let binding = Binding { path } set: { path = $0 }
        #expect(binding.selection(isWide: false) == nil, "on an iPhone nothing stays chosen")
        let selection = binding.selection(isWide: true)
        #expect(selection?.wrappedValue == 1)
        selection?.wrappedValue = nil
        #expect(path == [1, 2], "a row that is searched away stays open")
        selection?.wrappedValue = 5
        #expect(path == [5])
    }

    @Test func theMenuBar() async {
        let world = World()
        let model = world.model()
        world.controller.launch()
        model.compose()
        model.find()
        model.show(.calls)
        #expect(model.isCovered && !model.isComposing && model.searchRequest == nil && model.selectedTab == .messages, "not in onboarding")
        world.connect()
        await eventually("app shown") { !model.showsOnboarding }
        model.show(.contacts)
        model.find()
        #expect(model.selectedTab == .contacts && model.searchRequest == .contacts)
        model.show(.keypad)
        model.find()
        #expect(model.selectedTab == .messages && model.searchRequest == .messages)
        model.show(.settings)
        model.isShowingConnection = true
        model.compose()
        #expect(model.selectedTab == .messages && model.isComposing && !model.isShowingConnection)
        // Behind a call nothing happens, until it is hidden.
        model.activeCall = ActiveCall(number: "+15550100", phase: .connected)
        model.show(.calls)
        #expect(model.isCovered && model.selectedTab == .messages)
        model.isCallHidden = true
        model.show(.calls)
        #expect(model.selectedTab == .calls)
    }
}
