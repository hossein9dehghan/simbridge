import SwiftUI

/// What is read and deleted on both phones, and what is not yet.
struct BothPhonesView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        List {
            Section {
                row("Read messages", model.rows.messages)
                row("Delete messages", model.rows.messages)
            } footer: {
                footer(model.rows.messages, on: "Messages you read here are read on the Android phone too, and you can delete them on both phones.", off: "What you read or delete here stays as it is on the Android phone.")
            }
            Section {
                row("Delete calls", model.rows.calls)
            } footer: {
                footer(model.rows.calls, on: "You can delete calls on both phones.", off: "Calls you delete here stay in the Android phone’s list.")
            }
            Section {
                LabeledContent { Text("On") } label: { Text("Read or deleted on the Android phone") }
            } footer: {
                Text("What you read or delete on the Android phone is read or deleted here too. Much at once is deleted here only after a second look.")
            }
        }
        .navigationTitle("Reading and Deleting")
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.rows.ask() }
        .refreshable { await model.rows.ask() }
    }

    private func row(_ title: LocalizedStringKey, _ access: PhoneRows.Access) -> some View {
        LabeledContent {
            switch access {
            case .on: Text("Both phones")
            case .notYet: Text("Waiting")
            default: Text("This iPhone")
            }
        } label: { Text(title) }
            .accessibilityElement(children: .combine)
    }

    @ViewBuilder private func footer(_ access: PhoneRows.Access, on: LocalizedStringKey, off: LocalizedStringKey) -> some View {
        switch access {
        case .on: Text(on)
        case .notYet: Text("Switched on on the Android phone, but Android’s permission is missing. Open \(AppBrand.displayName) there, under Reading and deleting.")
        case .off: Text("\(Text(off)) To change that, open \(AppBrand.displayName) on the Android phone and switch it on under Reading and deleting. It is off until you want it.")
        case .unknown: Text(off)
        }
    }
}
