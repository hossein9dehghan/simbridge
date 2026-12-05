import SwiftUI

extension SoundProblem {
    /// What to do about it on the Android phone.
    nonisolated var adviceText: String {
        let app = AppBrand.displayName
        return switch self {
        case .helperOff: String(localized: "Call audio is off there. Open \(app) on the Android phone and turn it on.")
        case .helperStarting: String(localized: "Call audio is starting on the Android phone. That takes a few seconds.")
        case .noWifi: String(localized: "To start call audio, the Android phone needs a Wi‑Fi network for a moment. Turn on Wi‑Fi there: the rest goes by itself.")
        case .developerOptionsOff: String(localized: "Developer options are off on the Android phone. Turn them on in Android’s Settings, and Wireless debugging in them.")
        case .wirelessDebuggingOff: String(localized: "Wireless debugging is off on the Android phone. Turn it on in Developer options: the rest goes by itself.")
        case .otherWifi: String(localized: "Wireless debugging is not allowed in this Wi‑Fi network yet. Turn it on once on the Android phone, or go back to your usual network.")
        case .notPaired: String(localized: "Android no longer knows \(app) for call audio. Open \(app) on the Android phone and pair it again.")
        case .oldAndroid: String(localized: "The sound of calls on this iPhone needs Android 11 or later on the Android phone. Everything else works.")
        case .notConnected: String(localized: "Open \(app) on the Android phone. It says what call audio needs.")
        }
    }
}

/// One quiet line where calls are placed; a tap says more. Not for what passes by itself.
struct SoundNotice: View {
    @Environment(AppModel.self) private var model

    static func isShown(_ model: AppModel) -> Bool { model.soundProblem.map { !$0.isPassing } ?? false }

    var body: some View {
        Button { model.isShowingConnection = true } label: {
            HStack(spacing: Spacing.s) {
                Image(systemName: "speaker.slash").accessibilityHidden(true)
                Text("No call sound on this iPhone")
                Image(systemName: "chevron.forward").font(.caption2.weight(.semibold)).foregroundStyle(Palette.textTertiary).accessibilityHidden(true)
            }
            .font(.footnote)
            .foregroundStyle(Palette.textSecondary)
            .frame(minHeight: Size.minTouch)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityHint(Text("Shows what to do"))
        .accessibilityIdentifier("soundNotice")
    }
}
