import SimBridgeLink
import SwiftUI

/// What is kept where, what went where, and what this screen cannot prove.
struct PrivacyView: View {
    @Environment(AppModel.self) private var model
    @State private var sizes = Sizes()
    @State private var asksReset = false

    private struct Sizes {
        var messages: Int64?
        var pictures: Int64?
        var transfers: Int64?
        var documents: Int64?
    }

    var body: some View {
        List {
            Section {
                Text("Everything goes directly between your two phones, encrypted by \(AppBrand.displayName) itself. There is no account, no server and no statistics.")
            }
            Section {
                Kept(symbol: "message.fill", title: "Messages, calls, contacts", size: sizes.messages, text: "Copies from the Android phone. Encrypted by iOS until the first unlock after a restart, in no backup. Gone when you unpair here; if the Android phone ends the pairing, messages stay until another phone is paired.")
                Kept(symbol: "photo.fill", title: "Pictures of messages", size: sizes.pictures, text: "Small ones that were shown, and the ones you opened. Protected in the same way, and gone together with the messages.")
                Kept(symbol: "arrow.up.arrow.down", title: "Files under way", size: sizes.transfers, text: "Until they have arrived, or a day passed.")
                Kept(symbol: "folder.fill", title: "Files that arrived", size: sizes.documents, text: "In the Files app. They are yours: they are in your backups, and unpairing leaves them.")
                Kept(symbol: "key.fill", title: "Keys", text: "The secret key is made in this iPhone’s Secure Enclave and never leaves it. The rest of the pairing is in the Keychain, for this iPhone only.")
                Kept(symbol: "person.crop.circle.fill", title: "This iPhone’s contacts", text: "Read for names and pictures, in memory only, never sent.")
                Kept(symbol: "app.badge.fill", title: "Android notifications", text: "In memory only. What iOS shows in Notification Center stays there until it is removed.")
                Kept(symbol: "clock.arrow.circlepath", title: "Connection history and counters", text: "Times, kinds and numbers of bytes. No names, numbers or texts. They leave this iPhone only when you share them.")
            } header: {
                Text("On this iPhone")
            }
            Section {
                Text("Your messages, calls and contacts are there as always. \(AppBrand.displayName) there keeps scheduled texts until they are sent, your block list, and files until they are fetched or a day passed. Its own privacy screen says more.")
            } header: {
                Text("On the Android phone")
            }
            counters
            Section {
                Text("These are \(AppBrand.displayName)’s own counts. iOS gives no app a count of all that it sends, so they can’t prove that nothing else was sent.")
                Text("Check from outside: Settings, Cellular shows what this app used there. Turn it off for \(AppBrand.displayName), everything still works. The App Privacy Report (Settings, Privacy & Security) lists every address that an app contacted. A router’s log does too.")
                Text("What can’t be seen at all: how Apple and the makers of the Android phone treat what they show, such as notifications, and what your carrier sees of calls and texts.")
            } header: {
                Text("What this proves")
            }
            Section {
                if let policy = AppBrand.privacyPolicy {
                    Link("Privacy Policy", destination: policy)
                } else {
                    LabeledContent("Privacy Policy") { Text("Not published yet") }
                }
            }
        }
        .navigationTitle("Privacy")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            model.traffic.update()
            sizes = Sizes(
                messages: await DiskUse.size(of: StoreLocation.standard.directory), pictures: await DiskUse.size(of: model.media.pictures.directory),
                transfers: await DiskUse.size(of: model.files.disk.directory), documents: await DiskUse.size(of: model.files.disk.documents)
            )
        }
        .refreshable { model.traffic.update() }
        .confirmationDialog("Begin counting again?", isPresented: $asksReset, titleVisibility: .visible) {
            Button("Begin Again") { model.traffic.reset() }
        }
    }

    private var counters: some View {
        Section {
            CountRow(title: "Bluetooth", symbol: "dot.radiowaves.left.and.right", count: model.traffic.total.bluetooth)
            CountRow(title: "Local network", symbol: "wifi", count: model.traffic.total.network)
            LabeledContent("Internet") { Text("No connections in this app") }
            Button("Begin Counting Again") { asksReset = true }
        } header: {
            Text("Sent and received")
        } footer: {
            Text("Since \(model.traffic.since.formatted(.dateTime.day().month().year().hour().minute())), messages, files and call sound together, encryption included.")
        }
    }
}

private struct Kept: View {
    let symbol: String
    let title: LocalizedStringKey
    var size: Int64?
    let text: LocalizedStringKey

    var body: some View {
        HStack(alignment: .top, spacing: Spacing.m) {
            IconTile(systemImage: symbol)
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(title).foregroundStyle(Palette.textPrimary)
                if let size { Text(size, format: .byteCount(style: .file)).font(.subheadline.monospacedDigit()).foregroundStyle(Palette.textSecondary) }
                Text(text).font(.footnote).foregroundStyle(Palette.textSecondary)
            }
        }
        .padding(.vertical, Spacing.xxs)
        .accessibilityElement(children: .combine)
    }
}

private struct CountRow: View {
    let title: LocalizedStringKey
    let symbol: String
    let count: LinkBytes.Count

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.xxs) {
            Label(title, systemImage: symbol).foregroundStyle(Palette.textPrimary)
            Text("Sent \(Int64(clamping: count.sent).formatted(.byteCount(style: .file))), received \(Int64(clamping: count.received).formatted(.byteCount(style: .file)))")
                .font(.subheadline.monospacedDigit())
                .foregroundStyle(Palette.textSecondary)
        }
        .accessibilityElement(children: .combine)
    }
}
