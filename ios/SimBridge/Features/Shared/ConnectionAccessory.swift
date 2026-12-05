import SimBridgeProtocol
import SwiftUI

/// The connection on root screens (U-10): a small symbol, one tap from the details. When something needs attention,
/// `ConnectionAccessory` adds the words.
struct ConnectionButton: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        Button { model.isShowingConnection = true } label: { ConnectionSymbol(state: model.connection, isQuiet: !model.needsConnectionNotice) }
            .accessibilityLabel(Text("Connection"))
            .accessibilityValue(model.connectionSummary)
            .accessibilityHint(Text("Shows connection details"))
    }
}

/// Monochrome while all is well; hue and another shape when something needs attention.
struct ConnectionSymbol: View {
    let state: ConnectionState
    var isQuiet = false

    var body: some View {
        Image(systemName: isQuiet ? ConnectionState.connected.symbol : state.symbol)
            .symbolEffect(.variableColor.iterative, isActive: state == .connecting && !isQuiet && !LaunchOptions.current.isStill)
            .foregroundStyle(state.isUsable || isQuiet ? Palette.textPrimary : state.tint)
            .accessibilityHidden(true)
    }
}

extension View {
    /// The main thing to do on a root screen, where the thumb is: above the trailing end of the tab bar.
    /// In a wide window it is in the bar of the list.
    func rootAction(_ title: LocalizedStringKey, systemImage: String, action: @escaping () -> Void) -> some View {
        modifier(RootAction(title: title, systemImage: systemImage, action: action))
    }
}

private struct RootAction: ViewModifier {
    let title: LocalizedStringKey
    let systemImage: String
    let action: () -> Void
    @Environment(\.isWide) private var isWide

    func body(content: Content) -> some View {
        if isWide {
            content.toolbar { ToolbarItem(placement: .topBarTrailing) { Button(title, systemImage: systemImage, action: action) } }
        } else {
            content
                .contentMargins(.bottom, 84, for: .scrollContent)
                .overlay(alignment: .bottomTrailing) {
                    Button(action: action) {
                        Label(title, systemImage: systemImage)
                            .labelStyle(.iconOnly)
                            .font(.system(size: 20, weight: .medium))
                            .frame(width: 44, height: 44)
                    }
                    .buttonStyle(.glass)
                    .buttonBorderShape(.circle)
                    .padding(.trailing, Spacing.xl)
                    .padding(.bottom, Spacing.m)
                }
        }
    }
}

extension AppModel {
    /// What to say about Wi-Fi: nothing while it carries the connection, is not allowed, or is simply not there and not needed.
    var shownWifiProblem: WifiProblem? {
        guard connectionMode.allows(.tcp), let wifiProblem else { return nil }
        // Without Bluetooth the state itself says it.
        return wifiProblem == .notOnWifi ? nil : wifiProblem
    }

    var connectionSummary: Text {
        connection.isUsable ? Text("Connected over \(Text(transport.title))") : Text(connection.title)
    }
}

/// Above the tab bar, only while something needs attention: what is wrong, the short way out, and Try Again when trying
/// again can help. Tapping it explains more.
struct ConnectionAccessory: View {
    @Environment(AppModel.self) private var model
    @Environment(\.tabViewBottomAccessoryPlacement) private var placement
    @Environment(\.dynamicTypeSize) private var typeSize

    private var isInline: Bool { placement == .inline }

    var body: some View {
        HStack(spacing: Spacing.m) {
            Button { model.isShowingConnection = true } label: {
                HStack(spacing: Spacing.m) {
                    ConnectionSymbol(state: model.connection)
                    VStack(alignment: .leading, spacing: 0) {
                        model.connectionSummary
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(Palette.textPrimary)
                        if !isInline, let hint = model.connection.shortHint, typeSize <= .xLarge {
                            Text(hint)
                                .font(.caption2)
                                .foregroundStyle(Palette.textSecondary)
                        }
                    }
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
                    Spacer(minLength: 0)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
            }
            .accessibilityElement(children: .combine)
            .accessibilityHint(Text("Shows connection details"))
            if model.connection == .disconnected, !isInline {
                Button("Try Again") { model.reconnect() }
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(Palette.textPrimary)
                    .frame(minHeight: Size.minTouch)
                    .contentShape(Rectangle())
                    .fixedSize()
            } else {
                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(Palette.textTertiary)
                    .accessibilityHidden(true)
            }
        }
        .buttonStyle(.plain)
        .padding(.horizontal, Spacing.l)
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .motion(value: model.connection)
    }
}
