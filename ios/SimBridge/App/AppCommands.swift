import SwiftUI

/// The menu bar of an iPad, and the shortcuts of a keyboard.
struct AppCommands: Commands {
    let model: AppModel

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button("New Message", systemImage: "square.and.pencil") { model.compose() }
                .keyboardShortcut("n")
                .disabled(model.isCovered)
        }
        CommandGroup(replacing: .appSettings) {
            tab("Settings", "gearshape", .settings, ",")
        }
        CommandGroup(before: .sidebar) {
            tab("Messages", "message", .messages, "1")
            tab("Calls", "phone", .calls, "2")
            tab("Contacts", "person.crop.circle", .contacts, "3")
            tab("Keypad", "circle.grid.3x3.fill", .keypad, "4")
            tab("Settings", "gearshape", .settings, "5")
            Divider()
        }
    }

    private func tab(_ title: LocalizedStringKey, _ systemImage: String, _ tab: AppTab, _ key: KeyEquivalent) -> some View {
        Button(title, systemImage: systemImage) { model.show(tab) }
            .keyboardShortcut(key)
            .disabled(model.isCovered)
    }
}

extension View {
    /// The search field of this list can be asked for with the keyboard.
    func searchedByKeyboard(_ tab: AppTab, isSearching: Binding<Bool>) -> some View { modifier(SearchedByKeyboard(tab: tab, isSearching: isSearching)) }

    /// What Escape does here, and Command with a period, which iPadOS takes for the same.
    func escape(_ action: @escaping () -> Void) -> some View { modifier(EscapeKey(action: action)) }

    /// Escape closes a sheet.
    func escapeCloses() -> some View { modifier(EscapeCloses()) }

    /// Command and F looks in the lists. Not in the menu: iPadOS has an entry of its own there with these keys, for the text on the screen.
    func findsInLists(_ model: AppModel) -> some View {
        background {
            if ThisDevice.isPad { Button("Find") { model.find() }.keyboardShortcut("f").opacity(0).accessibilityHidden(true) }
        }
    }

    /// Return on the keyboard of an iPad, as in Messages there; with Shift or Option it is a new line, as on the screen's keyboard.
    func sendsWithReturn(_ send: @escaping () -> Void) -> some View {
        onKeyPress(keys: [.return], phases: .down) { press in
            guard ThisDevice.isPad, press.modifiers.isDisjoint(with: [.shift, .option]) else { return .ignored }
            send()
            return .handled
        }
    }
}

private struct EscapeKey: ViewModifier {
    let action: () -> Void

    func body(content: Content) -> some View {
        content.background {
            if ThisDevice.isPad { Button("Close", action: action).keyboardShortcut(.escape, modifiers: []).opacity(0).accessibilityHidden(true) }
        }
    }
}

private struct EscapeCloses: ViewModifier {
    @Environment(\.isPresented) private var isPresented
    @Environment(\.dismiss) private var dismiss

    func body(content: Content) -> some View {
        if isPresented, ThisDevice.isPad { content.escape { dismiss() } } else { content }
    }
}

private struct SearchedByKeyboard: ViewModifier {
    let tab: AppTab
    @Binding var isSearching: Bool
    @Environment(AppModel.self) private var model

    func body(content: Content) -> some View {
        content.onChange(of: model.searchRequest, initial: true) {
            guard model.searchRequest == tab else { return }
            model.searchRequest = nil
            isSearching = true
        }
    }
}
