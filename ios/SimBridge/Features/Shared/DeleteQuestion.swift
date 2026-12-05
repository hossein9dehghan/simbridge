import SwiftUI

/// What the user wants to delete, before it is asked.
enum DeleteRequest: Equatable {
    case thread(MessageThread)
    case messages([Message.ID])
    case calls([CallRecord])
    case allCalls

    var isCalls: Bool {
        switch self {
        case .calls, .allCalls: true
        case .thread, .messages: false
        }
    }
}

extension View {
    /// Asks before anything is deleted, and says on which phones.
    func deleteQuestion(_ request: Binding<DeleteRequest?>, done: @escaping () -> Void = {}) -> some View { modifier(DeleteQuestion(request: request, done: done)) }
}

private struct DeleteQuestion: ViewModifier {
    @Binding var request: DeleteRequest?
    let done: () -> Void
    @Environment(AppModel.self) private var model

    func body(content: Content) -> some View {
        content
            .confirmationDialog(request.map(title) ?? Text(verbatim: ""), isPresented: Binding { request != nil } set: { if !$0 { request = nil } }, titleVisibility: .visible, presenting: request) { wish in
                if model.deletesThere(wish) { Button("Delete on Both Phones", role: .destructive) { delete(wish, everywhere: true) } }
                Button("Delete on This iPhone", role: .destructive) { delete(wish, everywhere: false) }
            } message: { wish in
                if model.deletesThere(wish) {
                    Text("On both phones it is gone for good: it can’t be undone, and the Android phone keeps no copy.")
                } else {
                    localOnly(wish)
                }
            }
    }

    private func delete(_ wish: DeleteRequest, everywhere: Bool) {
        withMotion { model.delete(wish, everywhere: everywhere) }
        done()
    }

    private func title(_ wish: DeleteRequest) -> Text {
        switch wish {
        case .thread: Text("Delete this conversation?")
        case .messages(let ids): ids.count == 1 ? Text("Delete this message?") : Text("Delete \(ids.count) messages?")
        case .calls(let records):
            records.reduce(0) { $0 + max($1.members.count, 1) } == 1 ? Text("Delete this call?") : Text("Delete \(records.reduce(0) { $0 + max($1.members.count, 1) }) calls?")
        case .allCalls: Text("Delete all calls?")
        }
    }

    /// Why not on both.
    private func localOnly(_ wish: DeleteRequest) -> Text {
        if model.rows.needsUpdate || !model.connection.isUsable || !model.rows.isKnown {
            return model.connection.isUsable || model.rows.needsUpdate
                ? Text("It is deleted on this iPhone only. The Android phone keeps its copy.")
                : Text("It is deleted on this iPhone only: the Android phone is not connected and keeps its copy.")
        }
        return Text("It is deleted on this iPhone only. The Android phone keeps its copy. To delete on both, open \(AppBrand.displayName) there and switch it on under Reading and deleting.")
    }
}

extension AppModel {
    /// The Android phone lets this be deleted there now.
    func deletesThere(_ wish: DeleteRequest) -> Bool {
        guard connection.isUsable else { return false }
        return switch wish {
        case .thread, .messages: rows.messages == .on
        case .calls, .allCalls: rows.calls == .on
        }
    }
}

/// After it did not work as asked.
struct DeleteProblem: Identifiable, Equatable {
    let outcome: PhoneRows.Outcome
    var id: String { "\(outcome)" }

    var text: Text {
        switch outcome {
        case .done: Text(verbatim: "")
        case .kept(let count): Text("\(count) stayed on the Android phone and here: something else has their place there, or Android did not let them go.")
        case .pending: Text("The connection was lost before the Android phone answered. It is asked again as soon as it is back; until then it stays here.")
        case .notConnected: Text("The Android phone is not connected. Nothing was deleted.")
        case .notAllowed: Text("The Android phone did not let it be deleted. Open \(AppBrand.displayName) there and look under Reading and deleting. Nothing was deleted here.")
        case .changed: Text("It has changed on the Android phone meanwhile, so nothing was deleted. Try again in a moment.")
        case .busy: Text("The Android phone was asked too often. Nothing more was deleted. Try again in a minute.")
        case .failed: Text("It could not be deleted on the Android phone. Nothing was deleted here.")
        }
    }
}
