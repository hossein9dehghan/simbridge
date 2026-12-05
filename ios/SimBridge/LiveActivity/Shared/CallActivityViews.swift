// In the extension, and in Debug builds of the app for the tests.
#if DEBUG || WIDGET_EXTENSION
import SwiftUI
import WidgetKit

extension CallActivityAttributes.ContentState {
    /// What is true now, in one line.
    func words(isStale: Bool) -> Text {
        if isStale { return Text("May be over. Open the app to check.", tableName: "Glance") }
        if isLinkLost { return Text("Connection lost. The call may go on, on the Android phone.", tableName: "Glance") }
        switch place {
        case .androidPhone:
            if endFailed { return Text("Not ended. Use the Android phone.", tableName: "Glance") }
            return switch phase {
            case .ringing: Text("Ringing on the Android phone", tableName: "Glance")
            case .dialing: Text("Calling on the Android phone", tableName: "Glance")
            case .connected: Text("In progress on the Android phone", tableName: "Glance")
            case .held: Text("On hold on the Android phone", tableName: "Glance")
            case .ending: Text("Ending…", tableName: "Glance")
            }
        case .thisPhone:
            switch sound {
            case .connecting: return Text("Connecting the sound…", tableName: "Glance")
            case .onAndroidPhone: return Text("Speak and listen on the Android phone.", tableName: "Glance")
            case .listenOnly: return Text("You hear the call, but nobody hears you here.", tableName: "Glance")
            case .here, nil:
                return switch route {
                case .bluetooth: Text("Carried over Bluetooth", tableName: "Glance")
                case .wifi: Text("Carried over Wi‑Fi", tableName: "Glance")
                case nil: Text("Carried by the Android phone", tableName: "Glance")
                }
            }
        }
    }

    /// The same in the few letters of the Dynamic Island.
    var needsAttention: Bool { isLinkLost || endFailed || sound == .onAndroidPhone || sound == .listenOnly }

    func isEndable(isStale: Bool) -> Bool { place == .androidPhone && phase != .ending && !isLinkLost && !isStale }
    func timer(isStale: Bool) -> Date? { place == .androidPhone && phase == .connected && !isLinkLost && !isStale ? connectedAt : nil }
    func line(isStale: Bool) -> GlanceLine { isStale ? .searching : line }
}

struct CallerName: View {
    let state: CallActivityAttributes.ContentState

    var body: some View {
        Group {
            if state.place == .thisPhone {
                Text("Second line", tableName: "Glance")
            } else if state.name.isEmpty {
                Text("Call", tableName: "Glance")
            } else if state.isNumber {
                PhoneNumberText(number: state.name).privacySensitive()
            } else {
                Text(verbatim: state.name).privacySensitive()
            }
        }
        .lineLimit(1)
        .font(.headline)
    }
}

/// Counts up by itself; digits do not jump.
struct CallTimer: View {
    let since: Date

    var body: some View {
        Text(since, style: .timer).monospacedDigit().lineLimit(1).minimumScaleFactor(0.6)
    }
}

struct EndPhoneCallButton: View {
    let callID: String
    var size: CGFloat = 44

    var body: some View {
        Button(intent: EndPhoneCallIntent(callID: callID)) {
            Image(systemName: "phone.down.fill")
                .font(.system(size: size * 0.42, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: size, height: size)
                .background(Palette.dangerFill, in: Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("End Call on the Android Phone", tableName: "Glance"))
    }
}

/// On the Lock Screen, and where there is no Dynamic Island. For a call of this iPhone it stands below CallKit's and says only
/// what CallKit does not know.
struct LockScreenCall: View {
    let state: CallActivityAttributes.ContentState
    var isStale = false

    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let line = state.line(isStale: isStale)
        HStack(spacing: Spacing.m) {
            CallMark(isLost: line == .broken, height: 24, tint: Palette.callGreen)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: Spacing.s) {
                    CallerName(state: state).minimumScaleFactor(0.8).foregroundStyle(Palette.textPrimary).layoutPriority(1)
                    if let sim = state.sim { GlanceSimBadge(sim: sim) }
                    if !typeSize.isAccessibilitySize {
                        Spacer(minLength: 0)
                        timer.multilineTextAlignment(.trailing).frame(maxWidth: 56, alignment: .trailing)
                    }
                }
                if typeSize.isAccessibilitySize { timer.multilineTextAlignment(.leading) }
                state.words(isStale: isStale)
                    .font(.footnote)
                    .foregroundStyle(Palette.textSecondary)
                    .lineLimit(typeSize.isAccessibilitySize ? 3 : 2)
                    .minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            if state.isEndable(isStale: isStale) { EndPhoneCallButton(callID: state.callID) }
        }
        .padding(Spacing.l)
    }

    @ViewBuilder private var timer: some View {
        if let since = state.timer(isStale: isStale) {
            CallTimer(since: since).font(.headline).foregroundStyle(Palette.textPrimary)
        }
    }
}

// MARK: - Dynamic Island: always black

private struct CallMark: View {
    let isLost: Bool
    let height: CGFloat
    let tint: Color

    var body: some View {
        Image(systemName: isLost ? GlanceLine.broken.symbol : "phone.fill")
            .font(.system(size: height * 0.95, weight: .medium))
            .foregroundStyle(isLost ? Palette.danger : tint)
            .accessibilityHidden(true)
    }
}

struct IslandMark: View {
    let state: CallActivityAttributes.ContentState
    var isStale = false
    var height: CGFloat = 13

    var body: some View {
        CallMark(isLost: state.isLinkLost, height: height, tint: .white)
    }
}

struct IslandCompactTrailing: View {
    let state: CallActivityAttributes.ContentState
    var isStale = false

    var body: some View {
        if state.needsAttention || isStale {
            Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(Palette.warning)
                .accessibilityLabel(state.words(isStale: isStale))
        } else if let since = state.timer(isStale: isStale) {
            CallTimer(since: since).font(.system(size: 14, weight: .semibold)).multilineTextAlignment(.trailing).foregroundStyle(.white).frame(maxWidth: 46, alignment: .trailing)
        } else if let sim = state.sim {
            GlanceSimBadge(sim: sim, tint: .white, knockout: .black)
        }
    }
}

/// Beside CallKit's island during a call of this iPhone: the SIM, or that the line needs attention.
struct IslandMinimal: View {
    let state: CallActivityAttributes.ContentState
    var isStale = false

    var body: some View {
        Group {
            if state.needsAttention || isStale {
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(Palette.warning)
            } else if let sim = state.sim {
                GlanceSimBadge(sim: sim, tint: .white, knockout: .black)
            } else {
                Image(systemName: "phone.fill").foregroundStyle(.white)
            }
        }
        .accessibilityLabel(state.words(isStale: isStale))
    }
}

struct IslandBottom: View {
    let state: CallActivityAttributes.ContentState
    var isStale = false

    var body: some View {
        HStack(spacing: Spacing.m) {
            VStack(alignment: .leading, spacing: 2) {
                CallerName(state: state).foregroundStyle(.white)
                state.words(isStale: isStale).font(.footnote).foregroundStyle(.white.opacity(0.75)).lineLimit(2).minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            if state.isEndable(isStale: isStale) { EndPhoneCallButton(callID: state.callID) }
        }
    }
}
#endif
