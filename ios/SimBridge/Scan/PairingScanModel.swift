import SwiftUI

/// The steps of scanning and pairing. The camera and the link come from outside, so the steps can be tested.
@Observable
final class PairingScanModel {
    enum Phase: Equatable {
        /// The system asks for the camera.
        case askingForCamera
        case cameraDenied
        /// Not allowed by a restriction, for example Screen Time.
        case cameraRestricted
        case noCamera
        case searching
        case interrupted
        case pairing
        case paired
        case failed(PairingProblem)
    }

    private(set) var phase = Phase.askingForCamera
    /// Some other QR code is in the picture.
    private(set) var showsWrongCode = false

    @ObservationIgnored private var filter = ScannedCodeFilter()
    @ObservationIgnored private let pair: (String) async throws(PairingProblem) -> Void
    @ObservationIgnored private var wrongCodeTask: Task<Void, Never>?

    init(pair: @escaping (String) async throws(PairingProblem) -> Void) {
        self.pair = pair
    }

    func cameraAccess(_ access: QRCamera.Access, hasCamera: Bool) {
        guard phase != .pairing, phase != .paired else { return }
        if case .failed = phase { return }
        switch access {
        case .notAsked: phase = .askingForCamera
        case .denied: phase = .cameraDenied
        case .restricted: phase = .cameraRestricted
        case .allowed: phase = hasCamera ? .searching : .noCamera
        }
    }

    func cameraEvent(_ event: QRCamera.Event) async {
        switch event {
        case .running: if phase == .interrupted { phase = .searching }
        case .interrupted: if phase == .searching { phase = .interrupted }
        case .failed: if phase == .searching { phase = .noCamera }
        case .code(let code): if phase == .searching { await scanned(code) }
        }
    }

    func scanned(_ code: String) async {
        switch filter.scanned(code) {
        case .ignore: break
        case .reject: wrongCode()
        case .pair(let code):
            wrongCodeTask?.cancel()
            showsWrongCode = false
            Haptics.play(.tap)
            withMotion(Motion.bouncy) { phase = .pairing }
            do {
                try await pair(code)
                withMotion { phase = .paired }
            } catch {
                filter.reset(mayRepeat: error.keepsCode)
                Haptics.play(.error)
                withMotion { phase = .failed(error) }
            }
        }
    }

    func scanAgain() {
        guard case .failed = phase else { return }
        withMotion { phase = .searching }
    }

    private func wrongCode() {
        wrongCodeTask?.cancel()
        if !showsWrongCode { withMotion { showsWrongCode = true } }
        wrongCodeTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(2.5))
            guard !Task.isCancelled else { return }
            withMotion { self?.showsWrongCode = false }
        }
    }
}
