import SwiftUI

/// The software of others in this app, with the texts that their licences ask for. The texts are in English, as they were written.
struct LicencesView: View {
    struct Component: Identifiable, Hashable {
        let id: String
        let name: String
        let licence: String
        let file: String
    }

    static let components = [
        Component(id: "opus", name: "libopus 1.6.1", licence: "BSD 3-Clause", file: "libopus"),
        Component(id: "protobuf", name: "swift-protobuf 1.41.0", licence: "Apache License 2.0, Runtime Library Exception", file: "swift-protobuf"),
    ]

    static func text(_ component: Component) -> String? {
        Bundle.main.url(forResource: component.file, withExtension: "txt").flatMap { try? String(contentsOf: $0, encoding: .utf8) }
    }

    var body: some View {
        List {
            Section {
                ForEach(Self.components) { component in
                    NavigationLink { LicenceText(component: component) } label: {
                        VStack(alignment: .leading, spacing: Spacing.xxs) {
                            Text(verbatim: component.name).font(.body).foregroundStyle(Palette.textPrimary)
                            Text(verbatim: component.licence).font(.footnote).foregroundStyle(Palette.textSecondary)
                        }
                        .environment(\.layoutDirection, .leftToRight)
                    }
                }
            } footer: {
                Text("\(AppBrand.displayName) uses the work of these projects.")
            }
        }
        .navigationTitle("Licences")
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct LicenceText: View {
    let component: LicencesView.Component

    var body: some View {
        ScrollView {
            Text(verbatim: LicencesView.text(component) ?? "")
                .font(.footnote.monospaced())
                .foregroundStyle(Palette.textPrimary)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(Spacing.screen)
        }
        .environment(\.layoutDirection, .leftToRight)
        .navigationTitle(Text(verbatim: component.name))
        .navigationBarTitleDisplayMode(.inline)
    }
}
