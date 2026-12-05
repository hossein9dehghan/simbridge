import SwiftUI
import UIKit

/// Over the typed number: Copy and Paste of the system (which need no permission to paste), and a hardware keyboard.
struct NumberInput: UIViewRepresentable {
    let number: String
    /// Takes the keys of a hardware keyboard.
    let isActive: Bool
    let insert: (String) -> Void
    let paste: (String) -> Void
    let delete: () -> Void
    let call: () -> Void

    func makeUIView(context: Context) -> Field { Field() }

    func updateUIView(_ view: Field, context: Context) {
        view.input = self
        guard isActive != view.isFirstResponder else { return }
        // Not while SwiftUI updates.
        Task { [isActive] in
            if isActive, view.window != nil { view.becomeFirstResponder() } else if !isActive { view.resignFirstResponder() }
        }
    }

    final class Field: UIView, UIKeyInput {
        var input: NumberInput?
        /// No keyboard on the screen: the keypad is it.
        private let noKeyboard = UIView(frame: .zero)
        private lazy var menu = UIEditMenuInteraction(delegate: nil)

        override init(frame: CGRect) {
            super.init(frame: frame)
            isAccessibilityElement = false
            addInteraction(menu)
            addGestureRecognizer(UILongPressGestureRecognizer(target: self, action: #selector(held)))
            addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped)))
        }

        @available(*, unavailable) required init?(coder: NSCoder) { fatalError() }

        override var canBecomeFirstResponder: Bool { true }
        override var inputView: UIView? { noKeyboard }
        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil, input?.isActive == true { becomeFirstResponder() }
        }

        var hasText: Bool { input?.number.isEmpty == false }

        func insertText(_ text: String) {
            if text == "\n" || text == "\r" { input?.call() } else { input?.insert(text) }
        }

        func deleteBackward() { input?.delete() }

        @objc private func held(_ gesture: UILongPressGestureRecognizer) {
            if gesture.state == .began { show(gesture.location(in: self)) }
        }

        @objc private func tapped(_ gesture: UITapGestureRecognizer) { show(gesture.location(in: self)) }

        private func show(_ point: CGPoint) {
            becomeFirstResponder()
            menu.presentEditMenu(with: UIEditMenuConfiguration(identifier: nil, sourcePoint: point))
        }

        override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool {
            switch action {
            case #selector(copy(_:)): hasText
            case #selector(paste(_:)): UIPasteboard.general.hasStrings
            default: false
            }
        }

        override func copy(_ sender: Any?) { UIPasteboard.general.string = input?.number }
        override func paste(_ sender: Any?) { if let text = UIPasteboard.general.string { input?.paste(text) } }
    }
}
