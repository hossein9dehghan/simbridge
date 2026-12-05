import Foundation
import SimBridgeProtocol

/// Where the sound of a call goes now, for the call screen.
public struct SoundWay: Sendable, Hashable {
    public var kind: TransportKind
    public var level: WayLevel
    public var reason: WayReason
    /// The same sound goes on both ways at the moment.
    public var isDoubled = false
    /// Every way there is is bad.
    public var isWeak = false
}

/// What `LinkClient` keeps of the sound that is open.
struct Carrier {
    let channel: AudioChannel
    var chooser: WayChooser
    var reason: WayReason
    /// The phone knows two ways. Found out while the sound runs.
    var knowsTwoWays = false
    var isOpening = false
    var nextPing: Duration = .zero
    var nextSignal: Duration = .zero
    var nextQuestion: Duration = .zero
    var lastSpoke: Duration?
    var level: (shown: WayLevel, new: WayLevel, since: Duration)
}

/// Keeps the sound of a call on the best way there is (audio.md, "Two ways"; WayChooser decides).
extension LinkClient {
    static let carryInterval: Duration = .milliseconds(50)
    /// Between two Pings in a call, for the round trip.
    static let callPing: Duration = .seconds(2)
    static let signalInterval: Duration = .seconds(1)
    /// The phone has said nothing anywhere for this long: silence is then no fault of a way.
    static let quietAfter: Duration = .seconds(3)
    /// The level on the screen changes when it was another for this long.
    static let levelSettles: Duration = .seconds(1)

    func carry(_ channel: AudioChannel) {
        let now = dependencies.clock.now
        let kind = channel.transport
        for other in TransportKind.allCases { meters[other]!.opened() }
        carrier = Carrier(
            channel: channel, chooser: WayChooser(primary: kind, now: now), reason: hasOther(than: kind) ? .first : .onlyWay,
            level: (.strong, .strong, now)
        )
        Task { [weak self, clock = dependencies.clock] in
            while !channel.isEnded {
                do { try await clock.sleep(until: clock.now + Self.carryInterval) } catch { break }
                guard !channel.isEnded, let self else { break }
                await self.step(channel)
            }
            await self?.endCarrying(channel)
        }
        publishSound()
    }

    /// For tests that change the way themselves.
    func stopCarrying() { carrier = nil }

    private func endCarrying(_ channel: AudioChannel) {
        guard carrier?.channel === channel else { return }
        carrier = nil
        publishSound()
    }

    private func step(_ channel: AudioChannel) async {
        guard carrier?.channel === channel else { return }
        let now = dependencies.clock.now
        take(channel.takeEvents())
        if carrier?.knowsTwoWays == false { await askForTwoWays(channel) }
        guard var carrier, carrier.channel === channel else { return }
        let kind = channel.transport
        // A transport that died without a word. With another one, its sessions end, and the sound goes on there.
        let silence = carrier.lastSpoke.map { now - $0 } ?? channel.silence
        let isSilent = carrier.knowsTwoWays ? (meters[kind]!.silence(now) ?? silence) >= Self.audioSilence : channel.silence >= Self.audioSilence
        if isSilent, now >= carrier.nextQuestion, hasOther(than: kind) {
            carrier.nextQuestion = now + Self.questionInterval
            self.carrier = carrier
            Task { _ = await check(kind) }
        }
        guard carrier.knowsTwoWays else {
            publishSound()
            return
        }
        measure(&carrier, now)
        let speaks = carrier.lastSpoke.map { now - $0 < Self.quietAfter } ?? false
        let flowing = channel.flowing, open = channel.open
        var ways: [TransportKind: WayChooser.Way] = [:]
        for kind in TransportKind.allCases {
            let (waiting, unacknowledged, dropped, sent) = channel.sending(on: kind)
            meters[kind]!.sending(waiting: waiting, unacknowledged: unacknowledged, dropped: dropped, sent: sent > 0, now: now)
            meters[kind]!.flows(flowing.contains(kind), now: now)
            ways[kind] = .init(
                sample: meters[kind]!.sample(speaks: speaks, now: now), isOpen: open.contains(kind),
                isPossible: selector.confirmed.contains(kind) && !carrier.isOpening
            )
        }
        carrier.chooser.isSaving = dependencies.isSaving()
        let decision = carrier.chooser.decide(ways, now: now)
        if let reason = decision.moved { carrier.reason = reason }
        if let opens = decision.opens {
            carrier.isOpening = true
            Task { await join(channel, on: opens) }
        }
        let level = ways[decision.primary]!.sample.level
        if level != carrier.level.new { carrier.level = (carrier.level.shown, level, now) }
        if now - carrier.level.since >= Self.levelSettles { carrier.level.shown = carrier.level.new }
        self.carrier = carrier
        if let reason = decision.moved {
            channel.setPrimary(decision.primary)
            historyContinuation.yield(.soundMoved(decision.primary, reason))
            // What is said about the call goes where its sound is.
            prefer(decision.primary == .ble && selector.confirmed.contains(.tcp) ? .ble : nil)
        }
        channel.setPatient(decision.isWeak)
        for kind in open {
            let wanted = decision.flowing.contains(kind)
            if wanted != flowing.contains(kind) {
                await channel.setFlow(wanted, on: kind)
                meters[kind]!.flows(wanted, now: now)
            }
        }
        publishSound()
    }

    private func take(_ events: [AudioChannel.WayEvent]) {
        for event in events {
            switch event {
            case .arrived(let kind, let index, let inTime, let at):
                meters[kind]!.arrived(index: index, inTime: inTime, now: at)
                carrier?.lastSpoke = at
            case .reported(let kind, let report, let index, let at):
                meters[kind]!.reported(report, index: index, now: at)
            case .closed(let kind):
                meters[kind]!.opened()
            }
        }
    }

    /// The first FLOW also asks for reports.
    private func askForTwoWays(_ channel: AudioChannel) async {
        guard selector.mode == .automatic || !channel.flowing.isEmpty else { return }
        for session in sessions.values where session.confirmed {
            guard await session.runner.knows(.twoWays) else { continue }
            guard carrier?.channel === channel, carrier?.knowsTwoWays == false else { return }
            carrier?.knowsTwoWays = true
            await channel.setFlow(true, on: channel.transport)
            return
        }
    }

    private func measure(_ carrier: inout Carrier, _ now: Duration) {
        if now >= carrier.nextPing {
            carrier.nextPing = now + Self.callPing
            for kind in selector.confirmed { ping(kind) }
        }
        if now >= carrier.nextSignal, let runner = sessions[.ble]?.runner {
            carrier.nextSignal = now + Self.signalInterval
            Task {
                guard let dBm = await runner.transport.signal() else { return }
                meters[.ble]!.signal(dBm, now: dependencies.clock.now)
            }
        }
    }

    /// Measures the round trip of one session.
    func ping(_ kind: TransportKind) {
        guard let runner = sessions[kind]?.runner, pinging.insert(kind).inserted else { return }
        Task {
            let time = await runner.roundTrip(within: Self.pingTimeout)
            pinging.remove(kind)
            guard sessions[kind]?.runner === runner else { return }
            meters[kind]!.pinged(time, now: dependencies.clock.now)
        }
    }

    /// A second connection for the sound that runs.
    private func join(_ channel: AudioChannel, on kind: TransportKind) async {
        var isOpen = false
        if let runner = sessions[kind]?.runner, let link = try? await connectAudio(via: runner) {
            meters[kind]!.opened()
            do {
                try await withDeadline(dependencies.clock.now + Self.joinTimeout, clock: dependencies.clock) { try await channel.join(link) }
                isOpen = true
            } catch {
                await link.close()
            }
        }
        guard carrier?.channel === channel else { return }
        carrier?.isOpening = false
        carrier?.chooser.opened(isOpen)
    }

    func publishSound() {
        let sound = carrier.map { carrier in
            SoundWay(
                kind: carrier.channel.transport, level: carrier.level.shown, reason: carrier.reason,
                isDoubled: carrier.channel.flowing.count > 1, isWeak: carrier.chooser.isBothWeak
            )
        }
        publish(sound: sound)
    }

    // MARK: - Control

    /// Where messages go from now on, instead of where the rule of transport.md sends them.
    func prefer(_ kind: TransportKind?) {
        guard selector.preferred != kind else { return }
        selector.preferred = kind
        historyContinuation.yield(.messagesMoved(selector.active ?? kind ?? .tcp))
        refresh()
    }

    /// Outside calls, with the app open: a Wi-Fi that is slow or says nothing is left to itself, until it is good again.
    func watchControl() async {
        guard foreground, carrier == nil, selector.confirmed == [.tcp, .ble], let runner = sessions[.tcp]?.runner, await runner.knows(.use) else {
            control = (0, 0)
            return
        }
        ping(.tcp)
        let sample = meters[.tcp]!.sample(speaks: false, now: dependencies.clock.now)
        // Of the last Ping: this one is on its way.
        if sample.missedPings >= 2 || (sample.roundTrip ?? .zero) > .milliseconds(800) {
            control = (control.bad + 1, 0)
            if control.bad >= 2 { prefer(.ble) }
        } else if sample.missedPings == 0, (sample.roundTrip ?? .seconds(9)) < .milliseconds(250) {
            control = (0, control.good + 1)
            if control.good >= 3 { prefer(nil) }
        } else {
            control = (0, 0)
        }
    }
}
