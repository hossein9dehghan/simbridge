import SwiftUI

/// The illustration of the idea: a black phone with the SIM, a white phone that uses it,
/// and one line carried from the first to the second. Only on the welcome screen.
struct BridgeHero: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var colorScheme

    private var isAnimated: Bool { !reduceMotion && !LaunchOptions.current.isStill }

    var body: some View {
        GeometryReader { proxy in
            let size = proxy.size
            ZStack {
                if colorScheme == .dark {
                    // Light behind the black phone, so its silhouette reads on black.
                    RadialGradient(colors: [.white.opacity(0.34), .clear], center: .center, startRadius: 0, endRadius: size.height * 0.5)
                        .frame(width: size.height, height: size.height)
                        .position(x: size.width * 0.28, y: size.height * 0.42)
                }
                android(size) { PhoneFrame(isInk: true) }
                iPhone(size) {
                    PhoneFrame(isInk: false).overlay { HeroScreen().padding(size.height * 0.039) }
                }
                TimelineView(.animation(paused: !isAnimated)) { context in
                    let progress = isAnimated ? context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 2.6) / 2.6 : 0.55
                    ZStack {
                        signal(size, progress: progress, color: Palette.textPrimary)
                        // The line flips tone where it crosses the phone of its own color.
                        if colorScheme == .dark {
                            signal(size, progress: progress, color: .black)
                                .mask { iPhone(size) { RoundedRectangle(cornerRadius: size.height * 0.078, style: .continuous) } }
                        } else {
                            signal(size, progress: progress, color: .white)
                                .mask { ZStack { android(size) { RoundedRectangle(cornerRadius: size.height * 0.078, style: .continuous) } } }
                                .mask { ZStack { Color.black; iPhone(size) { RoundedRectangle(cornerRadius: size.height * 0.078, style: .continuous).blendMode(.destinationOut) } }.compositingGroup() }
                        }
                    }
                }
            }
        }
        .environment(\.layoutDirection, .leftToRight)
        .accessibilityHidden(true)
    }

    /// The phone with the SIM, behind.
    private func android(_ size: CGSize, @ViewBuilder content: () -> some View) -> some View {
        content()
            .frame(width: size.height * 0.392, height: size.height * 0.8)
            .rotationEffect(.degrees(-7))
            .position(x: size.width * 0.28, y: size.height * 0.45)
    }

    /// The phone that uses it, in front.
    private func iPhone(_ size: CGSize, @ViewBuilder content: () -> some View) -> some View {
        content()
            .frame(width: size.height * 0.392, height: size.height * 0.8)
            .rotationEffect(.degrees(6))
            .position(x: size.width * 0.70, y: size.height * 0.55)
    }

    private func signal(_ size: CGSize, progress: Double, color: Color) -> some View {
        SignalPath(progress: progress, color: color)
            .frame(width: size.width * 0.46, height: size.height * 0.34)
            .position(x: size.width * 0.475, y: size.height * 0.17)
    }
}

private struct PhoneFrame: View {
    let isInk: Bool
    @Environment(\.colorScheme) private var colorScheme

    private var inkColors: [Color] {
        colorScheme == .dark ? [Color(hex: 0x3D3D3D), Color(hex: 0x0C0C0C)] : [Color(hex: 0x3A3A3A), Color(hex: 0x0E0E0E)]
    }

    var body: some View {
        GeometryReader { proxy in
            let radius = proxy.size.width * 0.2
            let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
            ZStack(alignment: .top) {
                shape
                    .fill(LinearGradient(
                        colors: isInk ? inkColors : [.white, Color(hex: 0xE7E7E7)],
                        startPoint: .topLeading, endPoint: .bottomTrailing
                    ))
                if isInk, colorScheme == .dark {
                    shape.strokeBorder(
                        LinearGradient(colors: [.white.opacity(0.95), .white.opacity(0.45), .white.opacity(0.7)], startPoint: .topLeading, endPoint: .bottomTrailing),
                        lineWidth: max(2, proxy.size.width * 0.02)
                    )
                } else {
                    shape.strokeBorder(isInk ? Color.white.opacity(0.3) : Color.black.opacity(0.12), lineWidth: 1)
                }
                if isInk {
                    Circle().fill(.black).frame(width: proxy.size.width * 0.07)
                        .padding(.top, proxy.size.width * 0.07)
                } else {
                    Capsule().fill(.black).frame(width: proxy.size.width * 0.28, height: proxy.size.width * 0.08)
                        .padding(.top, proxy.size.width * 0.07)
                }
                if isInk {
                    SimCardShape()
                        .fill(LinearGradient(colors: [.white, Color(hex: 0xC9C9C9)], startPoint: .top, endPoint: .bottom))
                        .overlay { SimChip().padding(proxy.size.width * 0.075) }
                        .frame(width: proxy.size.width * 0.36, height: proxy.size.width * 0.46)
                        .frame(maxHeight: .infinity)
                        .offset(x: -proxy.size.width * 0.1)
                }
            }
        }
    }
}

/// Contact pads of a SIM card.
private struct SimChip: View {
    var body: some View {
        GeometryReader { proxy in
            let shape = RoundedRectangle(cornerRadius: proxy.size.width * 0.18, style: .continuous)
            let size = proxy.size
            ZStack {
                shape.strokeBorder(.black, lineWidth: 1.5)
                Path { path in
                    for y in [0.36, 0.66] {
                        path.move(to: CGPoint(x: 0, y: size.height * y))
                        path.addLine(to: CGPoint(x: size.width * 0.34, y: size.height * y))
                        path.move(to: CGPoint(x: size.width * 0.66, y: size.height * y))
                        path.addLine(to: CGPoint(x: size.width, y: size.height * y))
                    }
                    path.addRoundedRect(
                        in: CGRect(x: size.width * 0.34, y: size.height * 0.24, width: size.width * 0.32, height: size.height * 0.52),
                        cornerSize: CGSize(width: 2, height: 2)
                    )
                }
                .stroke(.black, lineWidth: 1.5)
            }
        }
        .padding(.top, 8)
    }
}

/// Abstract conversation on the iPhone.
private struct HeroScreen: View {
    var body: some View {
        GeometryReader { proxy in
            let w = proxy.size.width
            VStack(spacing: w * 0.07) {
                Circle()
                    .fill(LinearGradient(colors: [Color(hex: 0x4A4A4A), Color(hex: 0x171717)], startPoint: .top, endPoint: .bottom))
                    .frame(width: w * 0.3, height: w * 0.3)
                    .padding(.top, w * 0.24)
                Capsule().fill(.black.opacity(0.16)).frame(width: w * 0.42, height: w * 0.055)
                Spacer(minLength: 0)
                bubble(w * 0.62, incoming: true, width: w)
                bubble(w * 0.48, incoming: true, width: w)
                bubble(w * 0.7, incoming: false, width: w)
                Capsule()
                    .strokeBorder(.black.opacity(0.14), lineWidth: 1)
                    .frame(height: w * 0.17)
                    .overlay(alignment: .trailing) {
                        Circle().fill(.black).frame(width: w * 0.12).padding(.trailing, w * 0.03)
                    }
                    .padding(.top, w * 0.04)
            }
        }
    }

    private func bubble(_ bubbleWidth: CGFloat, incoming: Bool, width: CGFloat) -> some View {
        RoundedRectangle(cornerRadius: width * 0.09, style: .continuous)
            .fill(incoming ? Color(hex: 0xD9D9D9) : Color(hex: 0x0E0E0E))
            .frame(width: bubbleWidth, height: width * 0.18)
            .frame(maxWidth: .infinity, alignment: incoming ? .leading : .trailing)
    }
}

/// A dotted arc with a solid stretch travelling along it.
private struct SignalPath: View {
    let progress: Double
    let color: Color

    var body: some View {
        let tail = max(0, progress - 0.22)
        ZStack {
            ForEach([tail > 0.03 ? 0 : 1, 2], id: \.self) { part in
                Arc()
                    .trim(from: part == 0 ? 0 : min(1, progress + 0.03), to: part == 0 ? tail - 0.03 : 1)
                    .stroke(color.opacity(0.5), style: StrokeStyle(lineWidth: 2.5, lineCap: .round, dash: [0.1, 8]))
            }
            Arc()
                .trim(from: tail, to: progress)
                .stroke(color, style: StrokeStyle(lineWidth: 3.5, lineCap: .round))
        }
    }
}

nonisolated private struct Arc: Shape {
    func path(in rect: CGRect) -> Path {
        var path = Path()
        path.move(to: CGPoint(x: rect.minX, y: rect.maxY))
        path.addCurve(
            to: CGPoint(x: rect.maxX, y: rect.maxY * 0.86),
            control1: CGPoint(x: rect.minX + rect.width * 0.02, y: rect.minY - rect.height * 0.25),
            control2: CGPoint(x: rect.maxX - rect.width * 0.1, y: rect.minY - rect.height * 0.35)
        )
        return path
    }
}

/// A SIM card outline: rounded, with the top-trailing corner cut. Never mirrored, like the real card.
nonisolated private struct SimCardShape: InsettableShape {
    /// Corner radius and size of the cut; by default a share of the card.
    var radius: CGFloat?
    var cut: CGFloat?
    var insetAmount: CGFloat = 0
    var layoutDirectionBehavior: LayoutDirectionBehavior { .fixed }

    func path(in fullRect: CGRect) -> Path {
        let rect = fullRect.insetBy(dx: insetAmount, dy: insetAmount)
        let radius = max((self.radius ?? min(rect.width, rect.height) * 0.2) - insetAmount, 0.5)
        let cut = self.cut ?? min(rect.width, rect.height) * 0.36
        let soft = radius * 0.5
        var path = Path()
        path.move(to: CGPoint(x: rect.minX + radius, y: rect.minY))
        path.addArc(tangent1End: CGPoint(x: rect.maxX - cut, y: rect.minY), tangent2End: CGPoint(x: rect.maxX, y: rect.minY + cut), radius: soft)
        path.addArc(tangent1End: CGPoint(x: rect.maxX, y: rect.minY + cut), tangent2End: CGPoint(x: rect.maxX, y: rect.maxY), radius: soft)
        path.addArc(tangent1End: CGPoint(x: rect.maxX, y: rect.maxY), tangent2End: CGPoint(x: rect.minX, y: rect.maxY), radius: radius)
        path.addArc(tangent1End: CGPoint(x: rect.minX, y: rect.maxY), tangent2End: CGPoint(x: rect.minX, y: rect.minY), radius: radius)
        path.addArc(tangent1End: CGPoint(x: rect.minX, y: rect.minY), tangent2End: CGPoint(x: rect.maxX, y: rect.minY), radius: radius)
        path.closeSubpath()
        return path
    }

    func inset(by amount: CGFloat) -> SimCardShape {
        var copy = self
        copy.insetAmount += amount
        return copy
    }
}

#Preview {
    BridgeHero().frame(height: 370).padding()
}
