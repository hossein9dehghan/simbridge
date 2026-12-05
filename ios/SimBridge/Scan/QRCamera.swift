import AVFoundation
import SwiftUI

/// The camera, as far as scanning needs it. Codes go to one consumer and are never kept or logged.
nonisolated final class QRCamera: NSObject, @unchecked Sendable {
    enum Access: Sendable, Equatable { case notAsked, allowed, denied, restricted }

    enum Event: Sendable, Equatable {
        case running
        /// Another app or a call uses it, or it is too warm. It continues by itself.
        case interrupted
        case failed
        case code(String)
    }

    let session = AVCaptureSession()
    let events: AsyncStream<Event>
    private let continuation: AsyncStream<Event>.Continuation
    /// Everything that changes the session runs here, also the metadata callbacks.
    private let queue = DispatchQueue(label: "dev.simbridge.camera")
    private var isConfigured = false
    private var observers: [any NSObjectProtocol] = []

    override init() {
        (events, continuation) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(16))
        super.init()
    }

    deinit {
        for observer in observers { NotificationCenter.default.removeObserver(observer) }
        continuation.finish()
    }

    static var access: Access {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .notDetermined: .notAsked
        case .authorized: .allowed
        case .restricted: .restricted
        default: .denied
        }
    }

    static func requestAccess() async -> Access {
        _ = await AVCaptureDevice.requestAccess(for: .video)
        return access
    }

    static var hasCamera: Bool { AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) != nil }

    /// Call only with access, otherwise the system would ask here.
    func start() {
        queue.async { [self] in
            guard isConfigured || configure() else {
                continuation.yield(.failed)
                return
            }
            if !session.isRunning { session.startRunning() }
            continuation.yield(session.isRunning ? .running : .failed)
        }
    }

    func stop() {
        queue.async { [self] in
            if session.isRunning { session.stopRunning() }
        }
    }

    private func configure() -> Bool {
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
              let input = try? AVCaptureDeviceInput(device: device) else { return false }
        let output = AVCaptureMetadataOutput()
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        guard session.canAddInput(input), session.canAddOutput(output) else { return false }
        session.addInput(input)
        session.addOutput(output)
        // Also beside the windows of other apps.
        if session.isMultitaskingCameraAccessSupported { session.isMultitaskingCameraAccessEnabled = true }
        guard output.availableMetadataObjectTypes.contains(.qr) else { return false }
        output.setMetadataObjectsDelegate(self, queue: queue)
        output.metadataObjectTypes = [.qr]
        if device.isFocusModeSupported(.continuousAutoFocus), (try? device.lockForConfiguration()) != nil {
            device.focusMode = .continuousAutoFocus
            if device.isAutoFocusRangeRestrictionSupported { device.autoFocusRangeRestriction = .near }
            device.unlockForConfiguration()
        }
        observe()
        isConfigured = true
        return true
    }

    private func observe() {
        let center = NotificationCenter.default
        func on(_ name: Notification.Name, _ action: @escaping @Sendable (QRCamera) -> Void) {
            observers.append(center.addObserver(forName: name, object: session, queue: nil) { [weak self] _ in
                if let self { action(self) }
            })
        }
        on(AVCaptureSession.wasInterruptedNotification) { $0.continuation.yield(.interrupted) }
        on(AVCaptureSession.interruptionEndedNotification) { $0.continuation.yield(.running) }
        on(AVCaptureSession.runtimeErrorNotification) { $0.start() }
    }
}

extension QRCamera: AVCaptureMetadataOutputObjectsDelegate {
    nonisolated func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        for case let object as AVMetadataMachineReadableCodeObject in objects {
            if let text = object.stringValue { continuation.yield(.code(text)) }
        }
    }
}

/// The live camera image.
struct CameraPreview: UIViewRepresentable {
    let session: AVCaptureSession

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
        private var rotation: AVCaptureDevice.RotationCoordinator?
        private var observers: [any NSObjectProtocol] = []

        /// The picture stays upright while the iPad is turned. An iPhone's window does not turn.
        func followRotation(of session: AVCaptureSession) {
            guard ThisDevice.isPad, let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) else { return }
            let rotation = AVCaptureDevice.RotationCoordinator(device: device, previewLayer: previewLayer)
            self.rotation = rotation
            observers = [
                rotation.observe(\.videoRotationAngleForHorizonLevelPreview) { [weak self] _, _ in Task { @MainActor in self?.turn() } },
                // Before it runs there may be no connection to turn.
                NotificationCenter.default.addObserver(forName: AVCaptureSession.didStartRunningNotification, object: session, queue: .main) { [weak self] _ in
                    Task { @MainActor in self?.turn() }
                },
            ]
        }

        private func turn() {
            guard let angle = rotation?.videoRotationAngleForHorizonLevelPreview, let connection = previewLayer.connection, connection.isVideoRotationAngleSupported(angle) else { return }
            connection.videoRotationAngle = angle
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            turn()
        }
    }

    func makeUIView(context: Context) -> PreviewView {
        let view = PreviewView()
        view.backgroundColor = .black
        view.previewLayer.videoGravity = .resizeAspectFill
        view.previewLayer.session = session
        view.followRotation(of: session)
        return view
    }

    func updateUIView(_ view: PreviewView, context: Context) {}
}
