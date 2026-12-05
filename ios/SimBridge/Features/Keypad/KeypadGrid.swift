import SwiftUI

/// The sizes of an iPhone's keypad: keys of about 75 points, smaller only where there is no room.
nonisolated struct KeypadLayout: Equatable {
    static let smallest: CGFloat = 52
    static let largest: CGFloat = 86

    let key: CGFloat
    var column: CGFloat { key * 0.32 }
    var row: CGFloat { key * 0.2 }
    var width: CGFloat { key * 3 + column * 2 }

    /// `rows` counts the row of the call button; `taken` is the height of what else is on the screen.
    init(_ size: CGSize, rows: CGFloat = 5, taken: CGFloat) {
        let byHeight = (size.height - taken) / (rows + (rows - 1) * 0.2)
        key = min(max(min(size.width * 0.195, byHeight), Self.smallest), Self.largest)
    }
}

/// The twelve keys. Left to right in every language, like every phone.
struct KeypadGrid: View {
    let layout: KeypadLayout
    var fill: Color? = Palette.keypadKey
    var tint: Color = Palette.textPrimary
    let press: (Character) -> Void
    /// The last zero was meant as a plus.
    var plus: (() -> Void)?

    private static let keys: [[(digit: Character, letters: String)]] = [
        [("1", ""), ("2", "ABC"), ("3", "DEF")],
        [("4", "GHI"), ("5", "JKL"), ("6", "MNO")],
        [("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ")],
        [("*", ""), ("0", "+"), ("#", "")],
    ]

    var body: some View {
        // Near keys do not flow together: the keys are further apart than this.
        GlassGroup(spacing: 0) { keys }
            .environment(\.layoutDirection, .leftToRight)
    }

    private var keys: some View {
        VStack(spacing: layout.row) {
            ForEach(0..<4, id: \.self) { row in
                HStack(spacing: layout.column) {
                    ForEach(0..<3, id: \.self) { column in
                        let key = Self.keys[row][column]
                        KeypadKey(
                            digit: key.digit, letters: key.letters == "+" && plus == nil ? "" : key.letters, size: layout.key, fill: fill, tint: tint,
                            press: press, hold: key.digit == "0" ? plus : nil
                        )
                    }
                }
            }
        }
    }
}

private struct KeypadKey: View {
    let digit: Character
    let letters: String
    let size: CGFloat
    let fill: Color?
    let tint: Color
    let press: (Character) -> Void
    let hold: (() -> Void)?

    @State private var isDown = false
    @Environment(\.locale) private var locale

    private var isSign: Bool { !digit.isNumber }

    var body: some View {
        VStack(spacing: -size * 0.02) {
            Text(verbatim: isSign ? String(digit) : BidiText.localizedDigits(String(digit), locale: locale))
                .font(.system(size: size * (digit == "*" ? 0.62 : 0.47)))
                // The asterisk of a font hangs above the middle.
                .offset(y: digit == "*" ? size * 0.12 : 0)
            if !isSign {
                Text(verbatim: letters.isEmpty ? " " : letters)
                    .font(.system(size: size * (letters == "+" ? 0.2 : 0.135), weight: letters == "+" ? .regular : .bold))
                    .tracking(letters == "+" ? 0 : size * 0.025)
                    .frame(height: size * 0.16)
            }
        }
        .foregroundStyle(tint)
        .frame(width: size, height: size)
        .overlay { Circle().fill(tint.opacity(isDown ? 0.22 : 0)) }
        .glassSurface(in: Circle())
        // On plain white or black clear glass is hardly seen.
        .background(fill ?? .clear, in: Circle())
        .animation(isDown ? nil : .easeOut(duration: 0.3), value: isDown)
        .contentShape([.interaction, .hoverEffect], Circle())
        .hoverEffect()
        .touchDown($isDown, hold: hold) { press(digit) }
        .accessibilityElement()
        .accessibilityLabel(Text(verbatim: String(digit)))
        .accessibilityAddTraits([.isButton, .isKeyboardKey])
        .accessibilityAction { press(digit) }
        .modifier(PlusAction(hold: hold))
        .accessibilityShowsLargeContentViewer { Text(verbatim: String(digit)) }
    }
}

extension View {
    /// Acts when it is touched, and once more when it is held for half a second.
    func touchDown(_ isDown: Binding<Bool>, hold: (() -> Void)? = nil, _ action: @escaping () -> Void) -> some View {
        overlay { TouchArea(isDown: isDown, action: action, hold: hold).accessibilityHidden(true) }
    }
}

/// Every touch counts, also two on the same key in one moment: a SwiftUI gesture lost one of them now and then.
private struct TouchArea: UIViewRepresentable {
    @Binding var isDown: Bool
    let action: () -> Void
    let hold: (() -> Void)?

    func makeUIView(context: Context) -> Area {
        let area = Area()
        area.isExclusiveTouch = false
        return area
    }

    func updateUIView(_ view: Area, context: Context) { view.touch = self }

    final class Area: UIView {
        var touch: TouchArea?
        private var holding: Task<Void, Never>?

        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
            touch?.isDown = true
            touch?.action()
            holding?.cancel()
            guard touch?.hold != nil else { return }
            holding = Task { [weak self] in
                try? await Task.sleep(for: .seconds(0.5))
                if !Task.isCancelled { self?.touch?.hold?() }
            }
        }

        override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) { up() }
        override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) { up() }

        private func up() {
            holding?.cancel()
            touch?.isDown = false
        }
    }
}

private struct PlusAction: ViewModifier {
    let hold: (() -> Void)?

    func body(content: Content) -> some View {
        if let hold {
            content.accessibilityAction(named: Text("Plus")) { hold() }
        } else {
            content
        }
    }
}
