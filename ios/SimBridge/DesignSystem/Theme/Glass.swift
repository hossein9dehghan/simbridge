import SwiftUI

/// Liquid Glass. Use it only for controls that float above content (composer, status
/// accessory, floating buttons), never for content itself such as cards or bubbles.
extension View {
    func glassSurface<S: Shape>(in shape: S, tint: Color? = nil, interactive: Bool = false) -> some View {
        glassEffect(Glass.regular.tint(tint).interactive(interactive), in: shape)
    }
}

extension View {
    /// Content fades out under the bars, as in Apple's apps, also where iOS would draw a line (lists with headers). Set on the
    /// root and on every sheet: sheets do not take it over.
    func softEdges() -> some View { scrollEdgeEffectStyle(.soft, for: .all).escapeCloses() }
}

/// Groups nearby glass shapes so they blend and morph together.
struct GlassGroup<Content: View>: View {
    var spacing: CGFloat = Spacing.m
    @ViewBuilder var content: Content

    var body: some View {
        GlassEffectContainer(spacing: spacing) { content }
    }
}
