import SwiftUI

/// First run (U-06): what it is, how it works, why it asks, scan, connected.
struct OnboardingFlow: View {
    let finish: () -> Void

    private enum Step: Int, CaseIterable { case welcome, howItWorks, permissions, pairing, paired }

    @State private var step: Step

    init(finish: @escaping () -> Void) {
        self.finish = finish
        let initial: Step = switch LaunchOptions.current.screen {
        case .howItWorks: .howItWorks
        case .permissions: .permissions
        case .pairing: .pairing
        case .paired: .paired
        default: .welcome
        }
        _step = State(initialValue: initial)
    }

    var body: some View {
        ZStack {
            if step == .pairing {
                PairingScanView(back: { go(.permissions) }, paired: { go(.paired) })
                    .transition(.opacity)
            } else {
                Palette.background.ignoresSafeArea()
                VStack(spacing: 0) {
                    if step != .welcome, step != .paired { topBar }
                    switch step {
                    case .welcome: WelcomeStep { go(.howItWorks) }
                    case .howItWorks: HowItWorksStep { go(.permissions) }
                    case .permissions: PermissionsStep { go(.pairing) }
                    case .paired: PairedStep(finish: finish)
                    case .pairing: EmptyView()
                    }
                }
                .transition(.opacity)
            }
        }
    }

    private var topBar: some View {
        HStack {
            Button {
                go(Step(rawValue: step.rawValue - 1) ?? .welcome)
            } label: {
                Image(systemName: "chevron.backward")
                    .font(.system(size: 17, weight: .semibold))
                    .frame(width: 30, height: 30)
            }
            .buttonStyle(.glass)
            .buttonBorderShape(.circle)
            .accessibilityLabel(Text("Back"))
            .besideWindowButtons()
            Spacer()
        }
        .padding(.horizontal, Spacing.l)
        .padding(.top, Spacing.s)
    }

    private func go(_ next: Step) {
        withMotion(Motion.standard) { step = next }
    }
}

/// Scrollable content with the actions pinned under it. At accessibility sizes the actions
/// follow the text instead, so nothing is ever read through a button.
private struct OnboardingPage<Content: View, Actions: View>: View {
    @ViewBuilder var content: Content
    @ViewBuilder var actions: Actions

    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.isWide) private var isWide

    var body: some View {
        if typeSize.isAccessibilitySize {
            ScrollView {
                VStack(spacing: Spacing.xxl) {
                    content
                    VStack(spacing: Spacing.l) { actions }
                }
                .padding(.horizontal, Spacing.xxl)
                .padding(.bottom, Spacing.xxl)
                .modifier(WideColumn())
            }
        } else {
            ScrollView {
                content
                    .padding(.horizontal, Spacing.xxl)
                    .padding(.bottom, Spacing.l)
                    .modifier(WideColumn())
            }
            .scrollBounceBehavior(.basedOnSize)
            .defaultScrollAnchor(isWide ? .center : nil, for: .alignment)
            .safeAreaBar(edge: .bottom) {
                VStack(spacing: Spacing.m) { actions }
                    .padding(.horizontal, Spacing.xxl)
                    .padding(.vertical, isWide ? Spacing.xxl : Spacing.s)
                    .modifier(WideColumn())
            }
        }
    }
}

/// In the middle of a wide window.
private struct WideColumn: ViewModifier {
    @Environment(\.isWide) private var isWide

    func body(content: Content) -> some View {
        if isWide { content.frame(maxWidth: 540).frame(maxWidth: .infinity) } else { content }
    }
}

private struct OnboardingTitle: View {
    let title: LocalizedStringKey
    var message: LocalizedStringKey?

    var body: some View {
        VStack(spacing: Spacing.m) {
            Text(title)
                .font(.largeTitle.weight(.bold))
                .foregroundStyle(Palette.textPrimary)
                .accessibilityAddTraits(.isHeader)
            if let message {
                Text(message).foregroundStyle(Palette.textSecondary)
            }
        }
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity)
        .dynamicTypeSize(...DynamicTypeSize.accessibility3)
    }
}

/// A symbol, a title and a sentence, as iOS explains what is new.
private struct FeatureRow: View {
    let systemImage: String
    let title: LocalizedStringKey
    let detail: LocalizedStringKey

    var body: some View {
        HStack(spacing: Spacing.l) {
            Image(systemName: systemImage)
                .font(.system(size: 28))
                .foregroundStyle(Palette.textPrimary)
                .frame(width: 44)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(title).font(.headline).foregroundStyle(Palette.textPrimary)
                Text(detail).font(.subheadline).foregroundStyle(Palette.textSecondary)
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
    }
}

private struct WelcomeStep: View {
    let next: () -> Void
    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        OnboardingPage {
            VStack(spacing: Spacing.xl) {
                BridgeHero()
                    .containerRelativeFrame(.vertical) { height, _ in typeSize.isAccessibilitySize ? 150 : min(280, height * 0.4) }
                    .padding(.top, Spacing.huge)
                OnboardingTitle(
                    title: "Your Android number, on your iPhone.",
                    message: AppFeatures.callAudio
                        ? "Text and call from the SIM in your Android phone. No SIM swap, no account."
                        : "Text from the SIM in your Android phone. No SIM swap, no account."
                )
                if model.lostPairing {
                    Label("The pairing with your Android phone ended. Scan a new code to connect again.", systemImage: "exclamationmark.triangle.fill")
                        .font(.subheadline)
                        .foregroundStyle(Palette.textPrimary)
                        .padding(Spacing.l)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Palette.brandSoft, in: RoundedRectangle.card(Radius.l))
                }
            }
        } actions: {
            PrimaryButton(title: "Get Started", action: next)
            Text("Direct between your phones. No servers.")
            .font(.footnote)
            .foregroundStyle(Palette.textSecondary)
            .frame(maxWidth: .infinity)
        }
    }
}

private struct HowItWorksStep: View {
    let next: () -> Void

    var body: some View {
        OnboardingPage {
            VStack(spacing: Spacing.huge) {
                OnboardingTitle(title: "Three steps to set up.")
                VStack(spacing: Spacing.xxxl) {
                    FeatureRow(systemImage: "arrow.down.app", title: "Install the Android app", detail: "Open it on your Android phone and follow the setup.")
                    FeatureRow(systemImage: "qrcode.viewfinder", title: "Scan the pairing code", detail: "The Android app shows a code. Point this iPhone at it once.")
                    FeatureRow(systemImage: "iphone.radiowaves.left.and.right", title: "Keep the phones nearby", detail: "They talk to each other over Bluetooth, or over your Wi‑Fi.")
                }
            }
            .padding(.top, Spacing.xxxl)
        } actions: {
            PrimaryButton(title: "Continue", action: next)
        }
    }
}

private struct PermissionsStep: View {
    let next: () -> Void

    var body: some View {
        OnboardingPage {
            VStack(spacing: Spacing.xxxl) {
                OnboardingTitle(title: "Why it asks", message: "iOS will ask for each of these once, when it’s first needed.")
                VStack(spacing: Spacing.xxl) {
                    FeatureRow(systemImage: "dot.radiowaves.left.and.right", title: "Bluetooth", detail: "Connects to your Android phone. Required.")
                    FeatureRow(systemImage: "network", title: "Local network", detail: "Uses your Wi‑Fi when both phones are on it.")
                    FeatureRow(systemImage: "camera", title: "Camera", detail: "Scans the pairing code.")
                    FeatureRow(systemImage: "mic", title: "Microphone", detail: "Carries your voice during calls.")
                    FeatureRow(systemImage: "bell", title: "Notifications", detail: AppFeatures.callAudio ? "Tells you about new texts and missed calls." : "Tells you about new texts.")
                }
            }
            .padding(.top, Spacing.xxl)
        } actions: {
            PrimaryButton(title: "Scan Pairing Code", systemImage: "qrcode.viewfinder", action: next)
        }
    }
}

private struct PairedStep: View {
    let finish: () -> Void
    @Environment(AppModel.self) private var model
    @State private var appeared = LaunchOptions.current.isStill

    var body: some View {
        OnboardingPage {
            VStack(spacing: Spacing.xxxl) {
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 76))
                    .foregroundStyle(Palette.success)
                    .symbolEffect(.bounce, value: appeared)
                    .padding(.top, 96)
                    .accessibilityHidden(true)
                OnboardingTitle(title: "Your phones are paired", message: "This iPhone and your Android phone know each other now.")
                if !model.device.sims.isEmpty {
                    VStack(spacing: Spacing.m) {
                        ForEach(model.device.sims) { sim in
                            HStack(spacing: Spacing.s) {
                                SimBadge(slot: sim.slot)
                                Text(verbatim: sim.carrier).foregroundStyle(Palette.textPrimary)
                                Spacer(minLength: Spacing.s)
                                if !sim.number.isEmpty { PhoneNumberText(number: sim.number).foregroundStyle(Palette.textSecondary) }
                            }
                        }
                    }
                    .padding(Spacing.l)
                    .background(Palette.groupedBackground, in: RoundedRectangle.card(Radius.xl))
                }
            }
        } actions: {
            PrimaryButton(title: "Open Messages", action: finish)
        }
        .onAppear {
            guard !appeared else { return }
            Haptics.play(.success)
            appeared = true
        }
    }
}
