import SwiftUI
import UIKit

/// Motion tokens (U-05). Springs for movement; with Reduce Motion on, movement
/// becomes a short cross-fade and looping effects stop.
enum Motion {
    /// Default for state changes and navigation-like transitions.
    static let standard = Animation.spring(response: 0.4, dampingFraction: 0.86)
    /// Small, quick feedback: toggles, chips, button presses.
    static let snappy = Animation.snappy(duration: 0.26)
    /// Celebratory moments only: pairing success, message sent.
    static let bouncy = Animation.bouncy(duration: 0.55, extraBounce: 0.1)
    /// What every animation becomes when Reduce Motion is on.
    static let reduced = Animation.easeInOut(duration: 0.2)

    static var prefersReducedMotion: Bool { UIAccessibility.isReduceMotionEnabled }

    /// `animation`, or a cross-fade when Reduce Motion is on.
    static func resolved(_ animation: Animation) -> Animation {
        prefersReducedMotion ? reduced : animation
    }
}

/// `withAnimation` that respects Reduce Motion.
func withMotion<Result>(_ animation: Animation = Motion.standard, _ body: () throws -> Result) rethrows -> Result {
    try withAnimation(Motion.resolved(animation), body)
}

extension View {
    /// `.animation(_:value:)` that respects Reduce Motion.
    func motion<V: Equatable>(_ animation: Animation = Motion.standard, value: V) -> some View {
        modifier(MotionModifier(animation: animation, value: value))
    }

    /// Slide-and-fade transition that becomes a plain fade with Reduce Motion.
    func slideTransition(edge: Edge = .bottom) -> some View {
        modifier(SlideTransitionModifier(edge: edge))
    }
}

private struct MotionModifier<V: Equatable>: ViewModifier {
    let animation: Animation
    let value: V
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content.animation(reduceMotion ? Motion.reduced : animation, value: value)
    }
}

private struct SlideTransitionModifier: ViewModifier {
    let edge: Edge
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content.transition(reduceMotion ? .opacity : .move(edge: edge).combined(with: .opacity))
    }
}
