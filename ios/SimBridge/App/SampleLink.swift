#if DEBUG
import AVFAudio
import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// Stands in for the phone in the sample mode (screenshots, interface checks) and while unit tests run.
/// Nothing is sent anywhere.
nonisolated final class SampleLink: LinkService {
    let messages: AsyncStream<LinkMessage>
    private let incoming: AsyncStream<LinkMessage>.Continuation
    private let isConnected: Bool
    private let transport: Transport
    private let controls = SampleControls()

    init(isConnected: Bool, transport: Transport) {
        (messages, incoming) = AsyncStream.makeStream()
        self.isConnected = isConnected
        self.transport = transport
    }

    @MainActor static var device: DeviceStatus? {
        LaunchOptions.current.isSample ? MockData.forCurrentLanguage().device : nil
    }

    func statusUpdates() async -> AsyncStream<LinkStatus> {
        let options = await MainActor.run { LaunchOptions.current }
        return AsyncStream { continuation in
            var status = LinkStatus()
            status.wifiProblem = options.wifiProblem
            status.hasTunnel = options.isVPNOn
            status.phase = isConnected ? .connected(transport) : .searching
            status.bluetooth = .ready
            continuation.yield(status)
        }
    }

    func start() async throws {
        var envelope = SBEnvelope()
        envelope.simList.sims = [1, 2].map { index in
            var sim = SBSim()
            sim.subscriptionID = Int32(index)
            sim.slotIndex = UInt32(index - 1)
            return sim
        }
        envelope.simList.defaultSmsSubscriptionID = 1
        incoming.yield(LinkMessage(envelope: envelope, acknowledge: nil))
    }

    func setForeground(_ foreground: Bool) async {}
    func retryNow() async {}
    func pair(with url: String) async throws {}
    func cancelPairing() async {}
    func unpair() async throws {}
    func setCallActive(_ callActive: Bool) async {}
    let history = AsyncStream<LinkHistoryEvent> { $0.finish() }
    func verify() async {}
    func refresh(within time: Duration) async -> Bool { isConnected }
    func setMode(_ mode: ConnectionMode) async {}
    func openAudio(callID: String) async throws -> any CallSound { throw LinkError.audioUnavailable }

    func request(_ envelope: SBEnvelope, timeout: Duration) async throws -> SBEnvelope {
        guard isConnected else { throw LinkError.notConnected }
        var reply = SBEnvelope()
        reply.ack = SBAck()
        let incoming = incoming
        func tell(_ state: SBCallState) {
            var envelope = SBEnvelope()
            envelope.callState = state
            incoming.yield(LinkMessage(envelope: envelope, acknowledge: nil))
        }
        switch envelope.payload {
        case .placeCall(let place):
            Task {
                var call = SBCallState()
                call.callID = place.clientCallID
                call.clientCallID = place.clientCallID
                call.address = place.address
                call.subscriptionID = place.subscriptionID
                for (index, state) in [SBCallState.State.dialing, .active].enumerated() {
                    try? await Task.sleep(for: .seconds(index * 3))
                    call.state = state
                    call.sequence = UInt64(index + 1)
                    tell(call)
                }
            }
            return reply
        case .endCall(let end):
            var call = SBCallState()
            call.callID = end.callID
            call.state = .ended
            call.sequence = 100
            tell(call)
            return reply
        case .setMuted, .sendDtmf: return reply
        case .ringDevice(let request):
            reply.ringState.ringing = request.action == .start
            reply.ringState.endsInS = 60
            return reply
        case .ussdRequest(let request):
            reply.ussdState.clientID = request.clientID
            reply.ussdState.state = .answered
            reply.ussdState.text = MockData.forCurrentLanguageIsPersian ? "موجودی شما ۱۲۳٬۴۵۰ ریال است." : "Your balance is $12.34. Valid until 2026-12-31."
            return reply
        case .checkupRequest:
            reply.checkupReport.manufacturer = "Samsung"
            reply.checkupReport.model = "Galaxy S24"
            reply.checkupReport.androidRelease = "16"
            reply.checkupReport.appVersion = "0.1.0"
            func item(_ check: SBCheckupItem.Check, _ severity: SBCheckupItem.Severity, _ reason: SBCheckupItem.Reason = .unspecified, _ value: UInt32 = 0) -> SBCheckupItem {
                var item = SBCheckupItem()
                item.check = check
                item.severity = severity
                item.reason = reason
                item.value = value
                return item
            }
            reply.checkupReport.items = [
                item(.helper, .problem, .notConnected), item(.battery, .warning, .maySleep), item(.helperKey, .warning, .expiresSoon, 6),
                item(.permissionSaveContacts, .note, .notAllowed), item(.link, .ok), item(.bluetooth, .ok), item(.permissionSms, .ok),
            ]
            return reply
        case .soundTestRequest(let request):
            func result(_ step: SBSoundTestState.Step, _ outcome: SBSoundTestState.Outcome) -> SBSoundTestState.Result {
                var result = SBSoundTestState.Result()
                result.step = step
                result.outcome = outcome
                return result
            }
            reply.soundTestState.phase = request.action == .start ? .running : .done
            reply.soundTestState.step = .headset
            reply.soundTestState.leftS = 17
            reply.soundTestState.results = [result(.plain, .works), result(.headset, .works), result(.mute, .noSound)]
            return reply
        case .problemReportRequest:
            reply.problemReport.allowed = true
            reply.problemReport.text = "SimBridge problem report, Android\napp=0.1.0 android=16 sdk=36\nmanufacturer=samsung model=SM-S921B\n\n[state]\nlink=ON bluetooth=READY helper=CONNECTED block=-\n"
            return reply
        case .phoneAccessRequest:
            reply.phoneAccess.messages = .on
            reply.phoneAccess.calls = .on
            reply.phoneAccess.contacts = true
            return reply
        case .rowsRequest(let request):
            reply.rowsState.kind = request.kind
            reply.rowsState.same = true
            return reply
        case .rowsCheck(let request):
            reply.rowsChecked.kind = request.kind
            reply.rowsChecked.count = UInt32(request.ids.count)
            return reply
        case .markThreadRead: return reply
        case .controlRequest(let request):
            let options = await MainActor.run { LaunchOptions.current }
            reply.controlState = await controls.answer(request, look: options.controls, isAirplane: options.isAirplane)
            return reply
        case .sharingRequest(let request):
            var state = SBSharingState()
            state.state = request.action == .off ? .off : .on
            state.ssid = "My Android"
            state.passphrase = "sample-only-42"
            state.security = .wpa2
            state.clientsKnown = true
            state.clients = 1
            state.internet = .mobile
            state.mayDropWifi = true
            state.bluetooth.state = request.action == .bluetoothOff || request.action == .off ? .off : .on
            state.bluetooth.name = "My Android"
            state.bluetooth.clientsKnown = true
            state.vpn.state = .on
            state.vpn.pacURL = "http://192.168.43.1:8787/proxy.pac"
            reply.sharingState = state
            return reply
        default: break
        }
        guard case .sendSms(let sms) = envelope.payload else { throw LinkError.notConnected }
        Task {
            for state in [SBSmsStatus.State.sent, .delivered] {
                try? await Task.sleep(for: .seconds(1))
                var report = SBEnvelope()
                report.smsStatus.clientMessageID = sms.clientMessageID
                report.smsStatus.state = state
                incoming.yield(LinkMessage(envelope: report, acknowledge: nil))
            }
        }
        return reply
    }
}

/// Does at once what CallKit would ask the user's phone for. The sample mode and unit tests show no system calls.
final class LoopbackCallSystem: CallSystem {
    private final class Action: CallAction {
        func fulfill() {}
        func fail() {}
    }

    weak var delegate: (any CallSystemDelegate)?
    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void) {
        guard LaunchOptions.isLoopbackCalls else { return }
        Task {
            try? await Task.sleep(for: .seconds(3))
            delegate?.performAnswer(id, Action())
            activate()
        }
    }
    /// What CallKit does. This is the only place that activates the session itself, and it never runs with CallKit.
    private func activate() {
        guard LaunchOptions.isLoopbackCalls else { return }
        if LaunchOptions.isRealAudio {
            let session = AVAudioSession.sharedInstance()
            try? session.setCategory(.playAndRecord)
            try? session.setActive(true)
        }
        delegate?.audioActivated()
    }
    func update(_ id: UUID, number: String?, name: String?) {}
    func reportConnecting(_ id: UUID) {}
    func reportConnected(_ id: UUID) {}
    func reportEnded(_ id: UUID, _ reason: CallEndReason) { delegate?.audioDeactivated() }
    func requestStart(_ id: UUID, number: String) async throws {
        delegate?.performStart(id, number: number, Action())
        activate()
    }
    func requestEnd(_ id: UUID) async throws {
        delegate?.performEnd(id, Action())
        delegate?.audioDeactivated()
    }
    func allowHolding(_ id: UUID, _ isAllowed: Bool) {}
    func request(_ wishes: [CallWish]) async throws {
        for wish in wishes {
            switch wish {
            case .held(let id, let isHeld): delegate?.performHeld(id, isHeld, Action())
            case .answer(let id): delegate?.performAnswer(id, Action())
            case .end(let id): delegate?.performEnd(id, Action())
            }
        }
    }
    func requestMute(_ id: UUID, _ isMuted: Bool) async throws { delegate?.performMute(id, isMuted, Action()) }
    func requestTones(_ id: UUID, _ digits: String) async throws { delegate?.performTones(id, digits, Action()) }
}

final class NoRunTime: RunTime {
    func hold(_ expired: @escaping @MainActor () -> Void) {}
    func release() {}
}

extension MockData {
    nonisolated static var forCurrentLanguageIsPersian: Bool { Bundle.main.preferredLocalizations.first?.hasPrefix("fa") == true }

    /// The sample conversations as the phone would report them.
    func fill(_ store: MessageStore, isLong: Bool) async {
        var id = 0
        if isLong {
            let start = Int(Date.now.timeIntervalSince1970 * 1000) - 400 * 60_000
            _ = try? await store.addHistory((1...400).map { index in
                PhoneSMS(
                    id: 100_000 + index, threadID: 0, address: "+16465550188", text: "Line \(index)", dateMs: start + index * 60_000,
                    isOutgoing: index % 3 == 0, status: .delivered, subscriptionID: 1
                )
            })
        }
        for (index, thread) in threads.enumerated() {
            var last: UUID?
            for message in thread.messages {
                id += 1
                let sms = PhoneSMS(
                    id: id, threadID: index + 1, address: thread.address, text: message.text,
                    dateMs: Int(message.date.timeIntervalSince1970 * 1000), isOutgoing: message.direction == .outgoing,
                    status: message.status == .failed ? .failed : .delivered, subscriptionID: message.sim?.rawValue ?? 0
                )
                guard let received = try? await store.receive(sms, reading: nil) else { continue }
                switch received {
                case .announce(let notice): last = notice.threadID
                case .known(let thread): last = thread
                }
            }
            guard let last else { continue }
            _ = try? await store.markRead(last)
            if thread.unreadCount > 0 { try? await store.markUnread(last, count: thread.unreadCount) }
            if thread.isPinned { try? await store.setPinned(true, last) }
            // Somebody who writes often.
            if index == 4 { try? await store.setMuted(true, last) }
        }
        _ = try? await store.addMMS(pictureMessages, isNews: false, reading: nil)
    }
}
#endif
