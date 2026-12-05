import SwiftUI
import UniformTypeIdentifiers

/// Encrypted copies of messages and calls, made and read only by hand.
struct BackupView: View {
    @Environment(AppModel.self) private var model
    @State private var passphrase = ""
    @State private var again = ""
    @State private var importPassphrase = ""
    @State private var isChoosing = false

    private var backup: Backup { model.backup }
    private var isGood: Bool { passphrase.count >= BackupFile.shortestPassphrase && passphrase == again }

    var body: some View {
        List {
            Section {
                SecureField("Passphrase", text: $passphrase).textContentType(.newPassword).accessibilityIdentifier("backupPassphrase")
                SecureField("Repeat passphrase", text: $again).textContentType(.newPassword).accessibilityIdentifier("backupPassphraseAgain")
                if let file = backup.file {
                    ShareLink(item: file) { Label("Share Backup…", systemImage: "square.and.arrow.up") }.accessibilityIdentifier("shareBackup")
                } else {
                    Button("Make Backup") { make() }.disabled(!isGood || backup.isWorking).accessibilityIdentifier("makeBackup")
                }
            } header: {
                Text("Make a backup")
            } footer: {
                VStack(alignment: .leading, spacing: Spacing.s) {
                    Text("Messages and the call list in one encrypted file. Pictures, contacts and settings are not in it. At least \(BackupFile.shortestPassphrase) characters.")
                    Text("Without the passphrase nobody can open the file, also we cannot. Nothing is put into iCloud unless you save the file there.")
                }
            }

            Section {
                SecureField("Passphrase of the backup", text: $importPassphrase).textContentType(.password).accessibilityIdentifier("importPassphrase")
                Button("Choose File…") { isChoosing = true }.disabled(importPassphrase.isEmpty || backup.isWorking).accessibilityIdentifier("chooseBackup")
                if let found = backup.found {
                    VStack(alignment: .leading, spacing: Spacing.xs) {
                        Text("Backup of \(found.created.formatted(date: .long, time: .shortened))").foregroundStyle(Palette.textPrimary)
                        Text("\(found.messages) messages, \(found.calls) calls").font(.subheadline).foregroundStyle(Palette.textSecondary)
                        if !found.isSamePhone {
                            Text("Made with another Android phone. Its pictures can’t be loaded from this one.").font(.footnote).foregroundStyle(Palette.warning)
                        }
                    }
                    Button("Import") { Task { await backup.restore() } }.disabled(backup.isWorking).accessibilityIdentifier("importBackup")
                }
                if let restored = backup.restored {
                    Text("\(restored.messages) messages and \(restored.calls) calls were added.").foregroundStyle(Palette.textPrimary)
                }
            } header: {
                Text("Import a backup")
            } footer: {
                Text("What is here stays as it is. Unpairing removes the imported messages too.")
            }

            if backup.isWorking || backup.problem != nil {
                Section {
                    if backup.isWorking {
                        HStack(spacing: Spacing.m) {
                            ProgressView()
                            Text("One moment…").foregroundStyle(Palette.textSecondary)
                        }
                    } else if let problem = backup.problem {
                        Text(words(problem)).foregroundStyle(Palette.danger)
                    }
                }
            }
        }
        .navigationTitle("Backup")
        .navigationBarTitleDisplayMode(.inline)
        .fileImporter(isPresented: $isChoosing, allowedContentTypes: [.data]) { result in
            guard case .success(let url) = result else { return }
            let passphrase = importPassphrase
            Task { await backup.open(url, passphrase: passphrase) }
        }
        .onDisappear {
            passphrase = ""
            again = ""
            importPassphrase = ""
            backup.discard()
        }
    }

    private func make() {
        let chosen = passphrase
        Task {
            await backup.make(passphrase: chosen)
            passphrase = ""
            again = ""
        }
    }

    private func words(_ problem: Backup.Problem) -> LocalizedStringKey {
        switch problem {
        case .notOurs: "This is not a backup of \(AppBrand.displayName)."
        case .tooNew: "This backup was made by a newer version. Update the app."
        case .cannotOpen: "The passphrase is wrong, or the file was changed."
        case .damaged: "The file can be opened, but something is missing in it."
        case .tooLarge: "The file is too large."
        case .noRoom: "The backup could not be written. Is there enough space?"
        case .notNow: "It didn’t work. Try again."
        }
    }
}
