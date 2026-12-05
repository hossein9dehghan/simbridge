import ActivityKit
import SwiftUI
import WidgetKit

// Shows what the app wrote. The extension never connects, asks or stores anything itself.

@main
struct SimBridgeWidgets: WidgetBundle {
    var body: some Widget {
        SecondLineWidget()
        CallActivityWidget()
    }
}

nonisolated struct GlanceEntry: TimelineEntry {
    var date: Date
    /// Nil: nothing is known.
    var data: GlanceData?
}

nonisolated struct GlanceProvider: TimelineProvider {
    func placeholder(in context: Context) -> GlanceEntry { GlanceEntry(date: .now, data: .sample) }

    func getSnapshot(in context: Context, completion: @escaping (GlanceEntry) -> Void) {
        // The gallery shows invented messages, not the user's.
        completion(GlanceEntry(date: .now, data: context.isPreview ? .sample : GlanceFile.shared.read()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<GlanceEntry>) -> Void) {
        let now = Date.now
        let data = GlanceFile.shared.read()
        var entries = [GlanceEntry(date: now, data: data)]
        if let data {
            // When "connected" is too old to be claimed, and when "today" becomes "yesterday".
            let midnight = Calendar.current.nextDate(after: now, matching: DateComponents(hour: 0), matchingPolicy: .nextTime)
            let later = [data.isConnected ? data.trustedUntil : nil, midnight].compactMap { $0 }.filter { $0 > now }.sorted()
            entries += later.map { GlanceEntry(date: $0, data: data) }
        }
        // The app asks for a new one when something changes. Nothing to read: before the first unlock, or not paired; look again.
        completion(Timeline(entries: entries, policy: data == nil ? .after(now.addingTimeInterval(3600)) : .atEnd))
    }
}

struct SecondLineWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "dev.simbridge.ios.widgets.line", provider: GlanceProvider()) { entry in
            SecondLineWidgetView(entry: entry)
                .containerBackground(Palette.background, for: .widget)
        }
        .configurationDisplayName(Text("Second line", tableName: "Glance"))
        .description(Text("The latest messages of your Android phone, and whether it is connected.", tableName: "Glance"))
        .supportedFamilies([.systemSmall, .systemMedium, .accessoryCircular, .accessoryRectangular, .accessoryInline])
    }
}

private struct SecondLineWidgetView: View {
    let entry: GlanceEntry
    @Environment(\.widgetFamily) private var family

    var body: some View {
        if let data = entry.data {
            switch family {
            case .systemMedium: MediumGlance(data: data, now: entry.date)
            case .accessoryCircular: CircularGlance(data: data, now: entry.date)
            case .accessoryRectangular: RectangularGlance(data: data, now: entry.date)
            case .accessoryInline: InlineGlance(data: data, now: entry.date)
            default: SmallGlance(data: data, now: entry.date)
            }
        } else {
            switch family {
            case .accessoryCircular:
                ZStack {
                    AccessoryWidgetBackground()
                    GlanceMark(line: .broken, height: 22, tint: .primary)
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text("Not connected", tableName: "Glance"))
            case .accessoryInline: Label { Text("Not connected", tableName: "Glance") } icon: { Image(systemName: "simcard") }
            case .accessoryRectangular: EmptyGlance(isSmall: false)
            default: EmptyGlance()
            }
        }
    }
}

struct CallActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: CallActivityAttributes.self) { context in
            LockScreenCall(state: context.state, isStale: context.isStale)
                .activityBackgroundTint(Palette.background)
                .activitySystemActionForegroundColor(Palette.textPrimary)
                .widgetURL(GlanceLink.calls.url)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    IslandMark(state: context.state, isStale: context.isStale, height: 22).padding(.leading, Spacing.s)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Group {
                        if let since = context.state.timer(isStale: context.isStale) {
                            CallTimer(since: since).font(.headline).multilineTextAlignment(.trailing).foregroundStyle(.white).frame(maxWidth: 70, alignment: .trailing)
                        } else if let sim = context.state.sim {
                            GlanceSimBadge(sim: sim, height: 22, tint: .white, knockout: .black)
                        }
                    }
                    .padding(.trailing, Spacing.s)
                }
                DynamicIslandExpandedRegion(.bottom) {
                    IslandBottom(state: context.state, isStale: context.isStale).padding(.horizontal, Spacing.s)
                }
            } compactLeading: {
                IslandMark(state: context.state, isStale: context.isStale, height: 12)
            } compactTrailing: {
                IslandCompactTrailing(state: context.state, isStale: context.isStale)
            } minimal: {
                IslandMinimal(state: context.state, isStale: context.isStale)
            }
            .keylineTint(.white)
            .widgetURL(GlanceLink.calls.url)
        }
    }
}

nonisolated extension GlanceData {
    /// Invented, for the widget gallery.
    static var sample: GlanceData {
        func text(_ key: String.LocalizationValue) -> String { String(localized: key, table: "Glance") }
        func item(_ id: Int, _ name: String, _ text: String, minutes: Double, isUnread: Bool = false) -> Item {
            Item(
                id: UUID(uuidString: "00000000-0000-0000-0000-00000000000\(id)")!, name: name, isNumber: false, text: text,
                date: .now.addingTimeInterval(-minutes * 60), isOutgoing: false, isUnread: isUnread
            )
        }
        return GlanceData(
            isConnected: true, since: .now, checkedAt: .now, unread: 2, latest: .now,
            items: [
                item(1, text("Maya"), text("See you at seven."), minutes: 4, isUnread: true),
                item(2, text("Daniel"), text("Thanks, that works for me."), minutes: 38, isUnread: true),
                item(3, text("Leila"), text("I’ll call you later."), minutes: 95),
            ]
        )
    }
}
