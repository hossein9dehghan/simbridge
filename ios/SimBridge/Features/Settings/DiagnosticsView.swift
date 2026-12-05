import SwiftUI

/// The history of the connection, for a problem report. The user looks at it and decides whether to share it.
struct DiagnosticsView: View {
    @Environment(AppModel.self) private var model
    @State private var entries: [HistoryEntry] = []
    @State private var report = ""

    var body: some View {
        List {
            Section {
                ForEach(entries.reversed()) { entry in
                    VStack(alignment: .leading, spacing: Spacing.xxs) {
                        Text(entry.kind.text).font(.body).foregroundStyle(Palette.textPrimary)
                        Text(entry.date, format: .dateTime.day().month(.abbreviated).hour().minute().second())
                            .font(.footnote)
                            .foregroundStyle(Palette.textSecondary)
                    }
                    .accessibilityElement(children: .combine)
                }
            } header: {
                Text("Connection history")
            } footer: {
                Text("Times and kinds of events only: no numbers, names or messages. It stays on this iPhone until you share it. The last \(ConnectionHistory.capacity) events are kept.")
            }
        }
        .overlay {
            if entries.isEmpty {
                ContentUnavailableView("Nothing yet", systemImage: "list.bullet.clipboard")
            }
        }
        .navigationTitle("Diagnostics")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                ShareLink(item: report) { Image(systemName: "square.and.arrow.up") }
                    .disabled(entries.isEmpty)
                    .accessibilityLabel(Text("Share history"))
            }
        }
        .task { await load() }
        .refreshable { await load() }
    }

    private func load() async {
        entries = await model.history.all()
        report = await model.history.text(app: AppBrand.version, system: UIDevice.current.systemVersion)
    }
}

extension HistoryEntry.Kind {
    var text: LocalizedStringKey {
        switch self {
        case .launched(inBackground: true): "App started in the background"
        case .launched: "App started"
        case .foreground: "App opened"
        case .background: "App left"
        case .refresh(connected: true): "Background refresh: connected"
        case .refresh: "Background refresh: not connected"
        case .mode(let mode): "Connection set to \(mode)"
        case .bluetoothOn: "Bluetooth is on"
        case .bluetoothOff: "Bluetooth is off"
        case .connected: "Bluetooth connected"
        case .disconnected(let reason): "Bluetooth disconnected (\(reason))"
        case .restored: "Started again by iOS for Bluetooth"
        case .woken(let seconds): "Awake again after \(Duration.seconds(seconds).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .narrow)))"
        case .sessionOpened(let kind): "Session opened (\(kind))"
        case .sessionClosed(let kind, let reason): "Session closed (\(kind), \(reason))"
        case .soundOpened(let kind): "Call sound opened (\(kind))"
        case .soundClosed(let kind): "Call sound closed (\(kind))"
        case .soundMoved(let kind, let reason): "Call sound moved to \(kind) (\(reason))"
        case .messagesMoved(let kind): "Messages moved to \(kind)"
        case .checked(let kind, answered: true): "The phone answered (\(kind))"
        case .checked(let kind, _): "The phone did not answer (\(kind))"
        }
    }
}
