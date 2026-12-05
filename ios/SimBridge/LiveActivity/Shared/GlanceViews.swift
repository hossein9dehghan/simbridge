// In the extension, and in Debug builds of the app for the tests.
#if DEBUG || WIDGET_EXTENSION
import SwiftUI
import WidgetKit

/// The connection as a symbol, with another shape for trouble, so it works without hue (tinted and clear Home Screens, Lock Screen).
struct GlanceMark: View {
    let line: GlanceLine
    var height: CGFloat = 16
    var tint: Color = Palette.textPrimary
    /// The color of a connection that needs attention; nil where hue is lost anyway.
    var alert: Color?

    @Environment(\.widgetRenderingMode) private var renderingMode

    var body: some View {
        Image(systemName: line.symbol)
            .font(.system(size: height * 0.85, weight: .semibold))
            .foregroundStyle(line == .carried || renderingMode != .fullColor ? tint : alert ?? tint)
            .frame(height: height)
            .accessibilityHidden(true)
    }
}

/// `SimBadge` for the extension: SIM 1 is solid, SIM 2 outlined, both carry their number.
struct GlanceSimBadge: View {
    let sim: Int
    var height: CGFloat = 17
    var tint: Color = Palette.textSecondary
    var knockout: Color = Palette.background

    var body: some View {
        Text(sim, format: .number)
            .font(.system(size: height * 0.72, weight: .semibold))
            .foregroundStyle(sim == 1 ? knockout : tint)
            .frame(width: height, height: height)
            .background {
                let shape = RoundedRectangle(cornerRadius: height * 0.26, style: .continuous)
                if sim == 1 { shape.fill(tint) } else { shape.strokeBorder(tint, lineWidth: max(1.25, height * 0.08)) }
            }
            .accessibilityElement()
            .accessibilityLabel(Text("SIM \(sim)", tableName: "Glance"))
    }
}

/// How many are unread, in ink. Outlined where iOS takes the colors away, so the number stays readable.
private struct UnreadCapsule: View {
    let count: Int
    @Environment(\.widgetRenderingMode) private var renderingMode

    private var isInk: Bool { renderingMode == .fullColor }

    var body: some View {
        Text(min(count, 99), format: .number)
            .font(.caption.weight(.bold))
            .foregroundStyle(isInk ? Palette.onBrand : .primary)
            .padding(.horizontal, 7)
            .padding(.vertical, 2)
            .dynamicTypeSize(...DynamicTypeSize.xxLarge)
            .background {
                if isInk { Capsule().fill(Palette.brandFill) } else { Capsule().strokeBorder(.primary, lineWidth: 1.5) }
            }
            .widgetAccentable()
            .privacySensitive()
            .accessibilityLabel(Text("\(count) new messages", tableName: "Glance"))
    }
}

/// Time today, then "Yesterday", then the date. Fits the entry's date, not the moment of drawing.
private struct GlanceDate: View {
    let date: Date
    let now: Date

    var body: some View {
        let calendar = Calendar.current
        if calendar.isDate(date, inSameDayAs: now) {
            Text(date, format: .dateTime.hour().minute())
        } else if let yesterday = calendar.date(byAdding: .day, value: -1, to: now), calendar.isDate(date, inSameDayAs: yesterday) {
            Text("Yesterday", tableName: "Glance")
        } else {
            Text(date, format: .dateTime.day().month(.abbreviated))
        }
    }
}

private struct SenderName: View {
    let item: GlanceData.Item

    var body: some View {
        Group {
            if item.isNumber { PhoneNumberText(number: item.name) } else { Text(verbatim: item.name) }
        }
        .lineLimit(1)
        .font(.subheadline.weight(item.isUnread ? .bold : .semibold))
        .foregroundStyle(Palette.textPrimary)
    }
}

private struct MessageText: View {
    let item: GlanceData.Item

    var body: some View {
        Group {
            if item.isOutgoing {
                Text("You: \(Text(verbatim: "\u{2068}\(item.text)\u{2069}"))", tableName: "Glance")
            } else {
                Text(verbatim: item.text)
            }
        }
        .font(.footnote)
        .foregroundStyle(Palette.textSecondary)
    }
}

extension GlanceLine {
    /// The connection in words; the mark says it without them.
    var words: Text {
        switch self {
        case .carried: Text("Connected", tableName: "Glance")
        case .searching: Text("Not checked lately", tableName: "Glance")
        case .broken: Text("Not connected", tableName: "Glance")
        }
    }

    var symbol: String {
        switch self {
        case .carried: "iphone.radiowaves.left.and.right"
        case .searching: "iphone.badge.exclamationmark"
        case .broken: "iphone.slash"
        }
    }

    var alert: Color { self == .searching ? Palette.warning : Palette.danger }
}

/// How many are new, where there is no room for messages or the user hides them.
private struct CountWords: View {
    let unread: Int

    static func text(_ unread: Int) -> Text {
        unread == 0 ? Text("No new messages", tableName: "Glance") : Text("\(unread) new messages", tableName: "Glance")
    }

    var body: some View { Self.text(unread).privacySensitive() }
}

// MARK: - Home Screen

/// The newest message. Connected is quiet: words appear only when the line needs attention.
struct SmallGlance: View {
    let data: GlanceData
    let now: Date

    var body: some View {
        let line = data.line(at: now)
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: Spacing.s) {
                GlanceMark(line: line, height: 18, alert: line.alert).widgetAccentable()
                Spacer(minLength: 0)
                if data.unread > 0 { UnreadCapsule(count: data.unread) }
            }
            .accessibilityElement(children: .combine)
            .accessibilityLabel(line.words)
            if line != .carried {
                line.words.font(.caption.weight(.semibold)).foregroundStyle(line.alert).lineLimit(1).minimumScaleFactor(0.6).padding(.top, Spacing.xs)
            }
            Spacer(minLength: Spacing.xs)
            if let item = data.items.first {
                // With large text the date goes first, then lines of the message.
                ViewThatFits(in: .vertical) {
                    message(item, lines: 3, showsDate: true)
                    message(item, lines: 2, showsDate: true)
                    message(item, lines: 2, showsDate: false)
                    message(item, lines: 1, showsDate: false)
                }
                .privacySensitive()
                .accessibilityElement(children: .combine)
            } else {
                CountWords(unread: data.unread).font(.subheadline.weight(.semibold)).foregroundStyle(Palette.textPrimary)
                if let latest = data.latest {
                    GlanceDate(date: latest, now: now).font(.caption2).foregroundStyle(Palette.textTertiary)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .dynamicTypeSize(...DynamicTypeSize.accessibility2)
        .widgetURL((data.items.first.map { GlanceLink.thread($0.id) } ?? .messages).url)
    }

    private func message(_ item: GlanceData.Item, lines: Int, showsDate: Bool) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            SenderName(item: item).minimumScaleFactor(0.8)
            MessageText(item: item).lineLimit(lines)
            if showsDate { GlanceDate(date: item.date, now: now).font(.caption2).foregroundStyle(Palette.textTertiary).padding(.top, 1) }
        }
    }
}

/// The last conversations, as many as fit.
struct MediumGlance: View {
    let data: GlanceData
    let now: Date

    var body: some View {
        let line = data.line(at: now)
        VStack(alignment: .leading, spacing: Spacing.xs) {
            HStack(spacing: Spacing.s) {
                GlanceMark(line: line, height: 16, alert: line.alert).widgetAccentable()
                line.words.font(.caption.weight(.semibold)).foregroundStyle(line == .carried ? Palette.textSecondary : line.alert).lineLimit(1)
                Spacer(minLength: 0)
                if data.unread > 0 { UnreadCapsule(count: data.unread) }
            }
            .accessibilityElement(children: .combine)
            if data.items.isEmpty {
                Spacer(minLength: 0)
                CountWords(unread: data.unread).font(.headline).foregroundStyle(Palette.textPrimary)
                if let latest = data.latest {
                    GlanceDate(date: latest, now: now).font(.caption).foregroundStyle(Palette.textTertiary)
                }
                Spacer(minLength: 0)
            } else {
                ViewThatFits(in: .vertical) {
                    rows(3)
                    rows(2)
                    rows(1)
                }
                Spacer(minLength: 0)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .widgetURL(GlanceLink.messages.url)
    }

    private func rows(_ count: Int) -> some View {
        VStack(alignment: .leading, spacing: Spacing.xs) {
            ForEach(data.items.prefix(count)) { item in
                Link(destination: GlanceLink.thread(item.id).url) {
                    VStack(alignment: .leading, spacing: 1) {
                        HStack(alignment: .firstTextBaseline, spacing: Spacing.s) {
                            SenderName(item: item)
                            Spacer(minLength: 0)
                            GlanceDate(date: item.date, now: now).font(.caption2).foregroundStyle(Palette.textTertiary).fixedSize()
                        }
                        MessageText(item: item).lineLimit(1)
                    }
                    .privacySensitive()
                    .accessibilityElement(children: .combine)
                }
            }
        }
    }
}

// MARK: - Lock Screen

// Everybody can read a Lock Screen: no name and no text there, whatever iOS redacts.

struct CircularGlance: View {
    let data: GlanceData
    let now: Date

    var body: some View {
        let line = data.line(at: now)
        ZStack {
            AccessoryWidgetBackground()
            VStack(spacing: 3) {
                GlanceMark(line: line, height: 22, tint: .primary).widgetAccentable()
                if data.unread > 0 {
                    Text(min(data.unread, 99), format: .number).font(.system(size: 17, weight: .semibold)).privacySensitive()
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(line.words)
        .accessibilityValue(CountWords.text(data.unread))
        .widgetURL(GlanceLink.messages.url)
    }
}

struct RectangularGlance: View {
    let data: GlanceData
    let now: Date

    var body: some View {
        let line = data.line(at: now)
        VStack(alignment: .leading, spacing: 2) {
            HStack(spacing: 6) {
                GlanceMark(line: line, height: 13, tint: .primary)
                line.words.font(.headline).lineLimit(1).minimumScaleFactor(0.8)
            }
            .widgetAccentable()
            CountWords(unread: data.unread).font(.subheadline).lineLimit(1).minimumScaleFactor(0.8)
            if let latest = data.latest {
                GlanceDate(date: latest, now: now).font(.caption).foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .widgetURL(GlanceLink.messages.url)
    }
}

/// One line above the clock: only text and a symbol are possible there.
struct InlineGlance: View {
    let data: GlanceData
    let now: Date

    var body: some View {
        let line = data.line(at: now)
        Label {
            if line == .carried, data.unread > 0 { CountWords(unread: data.unread) } else { line.words }
        } icon: {
            Image(systemName: line == .carried ? "simcard" : "exclamationmark.triangle")
        }
        .widgetURL(GlanceLink.messages.url)
    }
}

/// Nothing is known: not paired, not opened since the installation, or no App Group.
struct EmptyGlance: View {
    var isSmall = true

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s) {
            GlanceMark(line: .broken, height: isSmall ? 22 : 14, tint: isSmall ? Palette.textPrimary : .primary).widgetAccentable()
            if isSmall { Spacer(minLength: 0) }
            Text("Open \(AppBrand.displayName) to connect your Android phone.", tableName: "Glance")
                .font(isSmall ? .footnote : .caption)
                .foregroundStyle(isSmall ? AnyShapeStyle(Palette.textSecondary) : AnyShapeStyle(.primary))
                .minimumScaleFactor(0.8)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
    }
}
#endif
