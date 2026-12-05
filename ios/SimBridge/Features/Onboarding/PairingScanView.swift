import CoreImage.CIFilterBuiltins
import SwiftUI

/// Scans the pairing code on the Android phone and pairs with it.
struct PairingScanView: View {
    let back: () -> Void
    let paired: () -> Void

    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.scenePhase) private var scenePhase
    @State private var scan: PairingScanModel?
    @State private var camera = QRCamera()
    @State private var showsHelp = false
    @State private var sweep = false

    private var phase: PairingScanModel.Phase { scan?.phase ?? .askingForCamera }
    private var isFound: Bool { phase == .pairing || phase == .paired }
    private var isSample: Bool { LaunchOptions.current.isSample }

    var body: some View {
        ZStack {
            background
            VStack(spacing: 0) {
                topBar
                Spacer(minLength: Spacing.l)
                if case .failed(let problem) = phase {
                    problemView(symbol: "exclamationmark.triangle.fill", title: problem.title, message: problem.message, needsSettings: problem.needsSettings) {
                        PrimaryButton(title: "Scan Again", systemImage: "qrcode.viewfinder") { scan?.scanAgain() }
                    }
                } else if let blocked {
                    blocked
                } else {
                    viewfinder
                }
                Spacer(minLength: Spacing.l)
                if showsInstructions { instructions }
            }
        }
        .environment(\.colorScheme, .dark)
        .preferredColorScheme(.dark)
        .task { await run() }
        .onChange(of: scenePhase) {
            // Back from Settings, perhaps with access now.
            if scenePhase == .active, !isSample { checkCamera() }
        }
        .onChange(of: phase) { phaseChanged() }
        .onChange(of: showsHelp) { updateCamera() }
        .onDisappear { camera.stop() }
        .sheet(isPresented: $showsHelp) { PairingHelpSheet().softEdges() }
    }

    // MARK: Steps

    private func run() async {
        let scan = PairingScanModel { [model] code throws(PairingProblem) in try await model.pair(with: code) }
        self.scan = scan
        #if DEBUG
        if isSample {
            scan.cameraAccess(.allowed, hasCamera: true)
            guard !LaunchOptions.current.isStill else { return }
            try? await Task.sleep(for: .seconds(3.2))
            if !Task.isCancelled { await scan.scanned("simbridge://pair?sample") }
            return
        }
        if let code = LaunchOptions.pairingCode {
            scan.cameraAccess(.allowed, hasCamera: true)
            await scan.scanned(code)
            return
        }
        #endif
        checkCamera()
        if QRCamera.access == .notAsked {
            let access = await QRCamera.requestAccess()
            scan.cameraAccess(access, hasCamera: QRCamera.hasCamera)
        }
        updateCamera()
        for await event in camera.events {
            // Pairing must not hold up the camera's other events.
            Task { await scan.cameraEvent(event) }
        }
    }

    private func checkCamera() {
        scan?.cameraAccess(QRCamera.access, hasCamera: QRCamera.hasCamera)
        updateCamera()
    }

    private func updateCamera() {
        guard !isSample else { return }
        if QRCamera.access == .allowed, phase == .searching || phase == .interrupted, !showsHelp {
            camera.start()
        } else {
            camera.stop()
        }
    }

    private func phaseChanged() {
        updateCamera()
        guard phase == .paired else { return }
        Task {
            // Time to see the check mark.
            try? await Task.sleep(for: .seconds(0.6))
            paired()
        }
    }

    private func goBack() {
        if phase == .pairing { model.cancelPairing() }
        back()
    }

    // MARK: Views

    @ViewBuilder private var background: some View {
        #if DEBUG
        if isSample { CameraMock(isFocused: isFound) } else { cameraBackground }
        #else
        cameraBackground
        #endif
    }

    private var cameraBackground: some View {
        ZStack {
            Color.black
            if phase == .searching || phase == .pairing || phase == .paired { CameraPreview(session: camera.session) }
            LinearGradient(colors: [.clear, .black.opacity(0.85)], startPoint: .center, endPoint: .bottom)
            Color.black.opacity(isFound ? 0.55 : 0)
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }

    /// Why the camera cannot be used.
    private var blocked: AnyView? {
        switch phase {
        case .cameraDenied:
            AnyView(problemView(symbol: "camera.fill", title: "The camera is off", message: "Allow the camera for \(AppBrand.displayName) in Settings. It is only used to scan the pairing code.", needsSettings: true) { EmptyView() })
        case .cameraRestricted:
            AnyView(problemView(symbol: "camera.fill", title: "The camera is restricted", message: "A restriction on this iPhone, such as Screen Time, blocks the camera. Allow it there to scan the code.", needsSettings: false) { EmptyView() })
        case .noCamera:
            AnyView(problemView(symbol: "camera.fill", title: "No camera", message: "The camera of this device can’t be used, so the pairing code can’t be scanned.", needsSettings: false) { EmptyView() })
        default:
            nil
        }
    }

    private func problemView(
        symbol: String, title: LocalizedStringKey, message: LocalizedStringKey, needsSettings: Bool, @ViewBuilder action: () -> some View
    ) -> some View {
        ScrollView {
            VStack(spacing: Spacing.xl) {
                Image(systemName: symbol)
                    .font(.system(size: 34, weight: .semibold))
                    .foregroundStyle(.black)
                    .frame(width: 84, height: 84)
                    .background(.white, in: RoundedRectangle.card(24))
                    .accessibilityHidden(true)
                VStack(spacing: Spacing.s) {
                    Text(title).font(.title2.weight(.bold)).foregroundStyle(.white).accessibilityAddTraits(.isHeader)
                    Text(message).font(.subheadline).foregroundStyle(.white.opacity(0.78))
                }
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                VStack(spacing: Spacing.m) {
                    if needsSettings { PrimaryButton(title: "Open Settings", systemImage: "gearshape", action: openAppSettings) }
                    action()
                }
            }
            .padding(.horizontal, Spacing.xxxl)
            .frame(maxWidth: .infinity)
        }
        .scrollBounceBehavior(.basedOnSize)
        .defaultScrollAnchor(.center)
        .dynamicTypeSize(...DynamicTypeSize.accessibility3)
    }

    private var showsInstructions: Bool {
        switch phase {
        case .askingForCamera, .searching, .interrupted, .pairing, .paired: true
        default: false
        }
    }

    private var topBar: some View {
        HStack {
            Button(action: goBack) {
                Image(systemName: "chevron.backward")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: Size.minTouch, height: Size.minTouch)
                    .glassSurface(in: Circle(), interactive: true)
            }
            .accessibilityLabel(Text("Back"))
            .besideWindowButtons()
            Spacer()
            Button { showsHelp = true } label: {
                Text("Help")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, Spacing.l)
                    .frame(minHeight: Size.minTouch)
                    .glassSurface(in: Capsule(), interactive: true)
            }
            .besideWindowButtons()
        }
        .buttonStyle(.plain)
        .padding(.horizontal, Spacing.l)
        .padding(.top, Spacing.s)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }

    private var viewfinder: some View {
        let side: CGFloat = typeSize.isAccessibilitySize ? 230 : 280
        return ZStack {
            #if DEBUG
            if isSample {
                QRMock()
                    .frame(width: side * 0.62, height: side * 0.62)
                    .padding(side * 0.06)
                    .background(.white, in: RoundedRectangle.card(20))
                    .rotation3DEffect(.degrees(isFound ? 0 : 5), axis: (x: 1, y: -0.8, z: 0.15))
                    .scaleEffect(isFound ? 1.06 : 1)
            }
            #endif
            if phase == .searching, !reduceMotion {
                Rectangle()
                    .fill(LinearGradient(colors: [.clear, .white.opacity(0.9), .clear], startPoint: .leading, endPoint: .trailing))
                    .frame(width: side * 0.9, height: 2)
                    .blendMode(.difference)
                    .offset(y: sweep ? side * 0.4 : -side * 0.4)
                    .onAppear {
                        withAnimation(.easeInOut(duration: 1.7).repeatForever(autoreverses: true)) { sweep = true }
                    }
            }
            ViewfinderCorners()
                .stroke(.white, style: StrokeStyle(lineWidth: 5, lineCap: .round, lineJoin: .round))
                .frame(width: side, height: side)
                .scaleEffect(isFound ? 0.9 : 1)
            if isFound {
                Group {
                    if phase == .pairing, !isSample {
                        ProgressView().controlSize(.large).tint(.white)
                    } else {
                        Image(systemName: "checkmark")
                            .font(.system(size: 34, weight: .bold))
                            .foregroundStyle(.white)
                    }
                }
                    .frame(width: 76, height: 76)
                    .background(.black, in: Circle())
                    .transition(.scale.combined(with: .opacity))
            }
        }
        .accessibilityElement()
        .accessibilityLabel(Text("Camera. Looking for the pairing code."))
    }

    private var instructions: some View {
        VStack(spacing: Spacing.s) {
            Group {
                if isFound { Text("Code found") } else { Text("Scan the pairing code") }
            }
            .font(.title2.weight(.bold))
            .foregroundStyle(.white)
            hint
                .font(.subheadline)
                .foregroundStyle(.white.opacity(0.78))
        }
        .multilineTextAlignment(.center)
        .contentTransition(.opacity)
        .fixedSize(horizontal: false, vertical: true)
        .padding(.horizontal, Spacing.xxxl)
        .padding(.bottom, Spacing.huge)
        .dynamicTypeSize(...DynamicTypeSize.accessibility3)
    }

    @ViewBuilder private var hint: some View {
        if phase == .pairing, !isSample {
            Text("Pairing… If iOS asks for Bluetooth and the local network, allow both: that is how the phones find each other.")
        } else if isFound {
            Text("Pairing…")
        } else if phase == .interrupted {
            Text("Another app is using the camera.")
        } else if scan?.showsWrongCode == true {
            Text("That is not a pairing code. On your Android phone, open \(AppBrand.displayName) and tap Pair iPhone.")
        } else {
            Text("On your Android phone, open \(AppBrand.displayName) and tap Pair iPhone.")
        }
    }
}

/// This app's page in the Settings app.
func openAppSettings() {
    if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
}

#if DEBUG
/// A blurred room with a lit desk, standing in for the camera image.
private struct CameraMock: View {
    let isFocused: Bool

    var body: some View {
        ZStack {
            Color(hex: 0x0D0D0D)
            RadialGradient(colors: [Color(hex: 0x575757), .clear], center: .init(x: 0.5, y: 0.44), startRadius: 20, endRadius: 360)
            RadialGradient(colors: [Color(hex: 0x3A3A3A), .clear], center: .init(x: 0.1, y: 0.08), startRadius: 0, endRadius: 220)
            LinearGradient(colors: [.clear, .black.opacity(0.85)], startPoint: .center, endPoint: .bottom)
            Color.black.opacity(isFocused ? 0.35 : 0)
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }
}

private struct QRMock: View {
    private static let image: CGImage? = {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data("simbridge://pair/sample-only".utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        return CIContext().createCGImage(output, from: output.extent)
    }()

    var body: some View {
        if let image = Self.image {
            Image(decorative: image, scale: 1)
                .interpolation(.none)
                .resizable()
                .aspectRatio(1, contentMode: .fit)
        }
    }
}

#endif

nonisolated private struct ViewfinderCorners: Shape {
    func path(in rect: CGRect) -> Path {
        let radius = rect.width * 0.15
        let arm = rect.width * 0.08
        var path = Path()
        let corners: [(CGPoint, CGFloat)] = [
            (CGPoint(x: rect.minX, y: rect.minY), 0), (CGPoint(x: rect.maxX, y: rect.minY), 90),
            (CGPoint(x: rect.maxX, y: rect.maxY), 180), (CGPoint(x: rect.minX, y: rect.maxY), 270),
        ]
        for (corner, angle) in corners {
            var piece = Path()
            piece.move(to: CGPoint(x: 0, y: radius + arm))
            piece.addLine(to: CGPoint(x: 0, y: radius))
            piece.addArc(tangent1End: .zero, tangent2End: CGPoint(x: radius, y: 0), radius: radius)
            piece.addLine(to: CGPoint(x: radius + arm, y: 0))
            path.addPath(piece, transform: CGAffineTransform(translationX: corner.x, y: corner.y).rotated(by: angle * .pi / 180))
        }
        return path
    }
}

private struct PairingHelpSheet: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: Spacing.xl) {
                    row("app.badge.checkmark", "No code on the Android phone?", "Finish its setup first. The code appears once every step is done.")
                    row("clock.fill", "The code expired?", "Show a new one on the Android phone and scan that.")
                    row("sun.max.fill", "The camera can’t read it?", "Turn up the Android phone’s brightness and hold this iPhone a little further away.")
                }
                .padding(Spacing.screen)
            }
            .navigationTitle("Help")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button(role: .close) { dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func row(_ image: String, _ title: LocalizedStringKey, _ detail: LocalizedStringKey) -> some View {
        HStack(alignment: .top, spacing: Spacing.l) {
            IconTile(systemImage: image)
            VStack(alignment: .leading, spacing: Spacing.xs) {
                Text(title).font(.headline)
                Text(detail).font(.subheadline).foregroundStyle(Palette.textSecondary)
            }
        }
        .accessibilityElement(children: .combine)
    }
}
