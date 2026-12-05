import SwiftUI

/// What chosen apps show as notifications on the Android phone. Apart from texts and calls, and only to read.
struct MirrorView: View {
    @Environment(AppModel.self) private var model

    private var mirror: MirroredNotifications { model.mirror }

    var body: some View {
        List {
            Section {
                Toggle("Show Android notifications", isOn: Binding { mirror.isEnabled } set: { mirror.setEnabled($0) })
                    .tint(.green)
                    .accessibilityIdentifier("mirror")
            } footer: {
                Text("What apps show on the Android phone, to read here: no answers, no pictures. You choose the apps there, one by one. Messages of chats and banks may be among them. They stay in this iPhone’s memory and are gone when \(AppBrand.displayName) ends.")
            }
            if mirror.isEnabled {
                state
                if !mirror.items.isEmpty {
                    Section {
                        ForEach(mirror.items) { MirrorRow(item: $0) }
                    } header: {
                        Text("On the Android phone now")
                    } footer: {
                        Text("One-time codes are left out: Android or \(AppBrand.displayName) there hides them.")
                    }
                }
                if !mirror.knownApps.isEmpty {
                    Section {
                        ForEach(mirror.knownApps, id: \.self) { app in
                            Picker(selection: Binding { mirror.choice(app) } set: { mirror.set($0, for: app) }) {
                                Text("Notify quietly").tag(MirroredNotifications.AppChoice.notify)
                                Text("List only").tag(MirroredNotifications.AppChoice.listOnly)
                                Text("Off").tag(MirroredNotifications.AppChoice.off)
                            } label: {
                                Text(verbatim: BidiText.isolated(app))
                            }
                            .tint(Palette.textSecondary)
                        }
                    } header: {
                        Text("Apps")
                    } footer: {
                        Text("Quietly: in Notification Center, without sound and banner, and only while \(AppBrand.displayName) is not open. On the lock screen iOS shows what you allow there under Previews.")
                    }
                }
            }
        }
        .motion(value: mirror.items)
        .navigationTitle("Android Notifications")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await mirror.ask() }
    }

    @ViewBuilder private var state: some View {
        if mirror.needsUpdate {
            Section { Text("The \(AppBrand.displayName) app on your Android phone can’t do this yet. Update it there.").foregroundStyle(Palette.textSecondary) }
        } else if !model.connection.isUsable {
            Section { Text("The Android phone is not connected. What is shown here may be old.").foregroundStyle(Palette.textSecondary) }
        } else {
            switch mirror.phoneState {
            case .off:
                Section { Text("Switched off on the Android phone. Open \(AppBrand.displayName) there, then Notifications on iPhone, and switch it on.") }
            case .notAllowed:
                Section { Text("The Android phone does not let \(AppBrand.displayName) read notifications. Allow “notification access” there.") }
            case .on where mirror.apps == 0:
                Section { Text("No app is chosen. Choose the apps in \(AppBrand.displayName) on the Android phone.") }
            case .on where mirror.items.isEmpty:
                Section { Text("Nothing there right now.").foregroundStyle(Palette.textSecondary) }
            case .on, .unknown: EmptyView()
            }
        }
    }
}

private struct MirrorRow: View {
    let item: MirroredNotifications.Item
    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Spacing.s)) : AnyLayout(HStackLayout(alignment: .top, spacing: Spacing.m))
        layout {
            icon
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                let head = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 0)) : AnyLayout(HStackLayout(alignment: .firstTextBaseline))
                head {
                    Text(verbatim: BidiText.isolated(item.appName)).font(.footnote).foregroundStyle(Palette.textSecondary)
                    if !typeSize.isAccessibilitySize { Spacer(minLength: Spacing.s) }
                    ListDateText(date: item.date).font(.footnote).foregroundStyle(Palette.textSecondary)
                }
                if item.isHidden {
                    Text("Content hidden").italic().foregroundStyle(Palette.textSecondary)
                } else {
                    if !item.title.isEmpty { Text(verbatim: item.title).font(.headline).naturalDirection(for: item.title) }
                    if !item.text.isEmpty { Text(verbatim: item.text).lineLimit(8).naturalDirection(for: item.text) }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .foregroundStyle(Palette.textPrimary)
        .padding(.vertical, Spacing.xxs)
        .accessibilityElement(children: .combine)
        .contextMenu {
            if !item.text.isEmpty { Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = item.text } }
            Button("List Only for This App", systemImage: "bell.slash") { model.mirror.set(.listOnly, for: item.appName) }
            Button("Hide This App", systemImage: "eye.slash") { model.mirror.set(.off, for: item.appName) }
        }
        .task(id: item.appID) { await model.mirror.loadIcon(item.appID) }
    }

    @ViewBuilder private var icon: some View {
        if let image = model.mirror.icons[item.appID] {
            Image(uiImage: image)
                .resizable()
                .scaledToFit()
                .frame(width: 32, height: 32)
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                .accessibilityHidden(true)
        } else {
            IconTile(systemImage: "app.badge.fill")
        }
    }
}
