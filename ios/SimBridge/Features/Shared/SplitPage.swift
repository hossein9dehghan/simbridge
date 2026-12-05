import SwiftUI

extension EnvironmentValues {
    /// The window has room for a list and what is chosen in it. Not the size class of a view: a column of a wide window is narrow.
    @Entry var isWide = false
}

/// A list and what is chosen in it: side by side where there is room, one after the other everywhere else.
struct SplitPage<Item: Hashable, Root: View, Detail: View>: View {
    @Binding var path: [Item]
    /// Beside the list while nothing is chosen.
    let placeholder: EmptyStateView
    /// The lines of a page are kept short enough to be read. Not for a conversation, which has bubbles.
    var isReadable = true
    @ViewBuilder let root: Root
    @ViewBuilder let detail: (Item) -> Detail
    @Environment(\.isWide) private var isWide
    @State private var detailWidth: CGFloat = 0

    private static var readable: CGFloat { 680 }
    private var margin: CGFloat { isReadable ? max((detailWidth - Self.readable) / 2, 0) : 0 }

    var body: some View {
        if isWide {
            NavigationSplitView(columnVisibility: .constant(.all)) {
                root
                    .scrollContentBackground(.hidden)
                    .background { Palette.background.ignoresSafeArea() }
                    .overlay(alignment: .trailing) { Rectangle().fill(Palette.stroke).frame(width: 1).ignoresSafeArea() }
                    .navigationSplitViewColumnWidth(min: 320, ideal: 360, max: 420)
                    .toolbar(removing: .sidebarToggle)
            } detail: {
                // The first page is chosen in the list; the others are pushed.
                NavigationStack(path: Binding { Array(path.dropFirst()) } set: { path = path.prefix(1) + $0 }) {
                    ZStack {
                        if let first = path.first { detail(first).id(first).safeAreaPadding(.horizontal, margin) } else { placeholder }
                    }
                    .navigationDestination(for: Item.self) { detail($0).safeAreaPadding(.horizontal, margin) }
                }
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { detailWidth = $0 }
            }
            .navigationSplitViewStyle(.balanced)
        } else {
            NavigationStack(path: $path) {
                root.navigationDestination(for: Item.self, destination: detail)
            }
        }
    }
}

extension View {
    /// Beside the buttons that iPadOS puts in the corner of a window. A navigation bar does it by itself.
    @ViewBuilder func besideWindowButtons() -> some View {
        if ThisDevice.isPad { containerCornerOffset(.horizontal) } else { self }
    }
}

extension Binding {
    /// For the list of a `SplitPage`. Nil where the list is a page of its own: there a row is a link, and nothing stays chosen.
    func selection<Item: Hashable>(isWide: Bool) -> Binding<Item?>? where Value == [Item] {
        guard isWide else { return nil }
        return Binding<Item?> { wrappedValue.first } set: { if let item = $0 { wrappedValue = [item] } }
    }
}
