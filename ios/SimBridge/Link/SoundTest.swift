import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// The test of how the Android phone is kept silent in calls (device.md). The phone does it; this iPhone starts it, for the user's touch, and shows what came of it.
@Observable
final class SoundTest {
    typealias Step = SBSoundTestState.Step
    typealias Outcome = SBSoundTestState.Outcome

    private(set) var state: SBSoundTestState?
    private(set) var problem: PhoneRequestProblem?
    private(set) var isAsking = false
    /// What the user said about each step, until the next test.
    private(set) var heard: [Step: Bool] = [:]

    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored private let pause: @Sendable (Duration) async throws -> Void
    @ObservationIgnored private var watch: Task<Void, Never>?

    init(link: any LinkService, pause: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) }) {
        self.link = link
        self.pause = pause
    }

    var isRunning: Bool { state?.phase == .running }

    /// Why it can't be started; nil when it can.
    var unavailable: SBSoundTestState.Unavailable? {
        guard let state else { return .needsHelper }
        return state.unavailable == .unspecified ? nil : state.unavailable
    }

    /// Steps after which only a person can say whether the phone was silent.
    func asks(about step: Step) -> Bool {
        guard let state, !isRunning, !state.confirmed, step == .headset || step == .mute else { return false }
        return state.results.contains { $0.step == step && $0.outcome == .works }
    }

    func opened() {
        watch?.cancel()
        watch = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.ask(.get)
                guard (try? await self.pause(self.isRunning ? .seconds(1) : .seconds(3))) != nil else { return }
            }
        }
    }

    func closed() {
        watch?.cancel()
        watch = nil
    }

    func start() async {
        heard = [:]
        await ask(.start)
    }

    func stop() async { await ask(.stop) }

    func listened(_ step: Step, silent: Bool) async {
        heard[step] = silent
        await ask(.listened, step: step, silent: silent)
    }

    func reset() {
        state = nil
        problem = nil
        heard = [:]
    }

    private func ask(_ action: SBSoundTestRequest.Action, step: Step = .unspecified, silent: Bool = false) async {
        var envelope = SBEnvelope()
        envelope.soundTestRequest.action = action
        envelope.soundTestRequest.step = step
        envelope.soundTestRequest.silent = silent
        isAsking = action != .get
        defer { isAsking = false }
        do {
            guard case .soundTestState(let state) = try await link.request(envelope).payload else { return problem = .needsUpdate }
            problem = nil
            self.state = state
        } catch {
            problem = PhoneRequestProblem(error)
        }
    }
}
