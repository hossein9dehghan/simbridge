// Writes the app icon for Icon Composer and Xcode: the brand mark, two SIM cards of which one is cut out of the other, as two
// layers of glass on a dark ground. iOS makes the dark, tinted and clear looks, and every size, from them.
// Run from the repository: swift ios/scripts/generate-icon.swift
import CoreGraphics
import Foundation

let size: CGFloat = 1024
let folder = URL(fileURLWithPath: CommandLine.arguments[0]).deletingLastPathComponent()
    .appendingPathComponent("../SimBridge/AppIcon.icon").standardizedFileURL

/// Like `SimCardShape`, with the y axis down.
func sim(_ rect: CGRect) -> CGPath {
    let radius = min(rect.width, rect.height) * 0.2
    let cut = min(rect.width, rect.height) * 0.36
    let path = CGMutablePath()
    path.move(to: CGPoint(x: rect.minX + radius, y: rect.minY))
    path.addArc(tangent1End: CGPoint(x: rect.maxX - cut, y: rect.minY), tangent2End: CGPoint(x: rect.maxX, y: rect.minY + cut), radius: radius / 2)
    path.addArc(tangent1End: CGPoint(x: rect.maxX, y: rect.minY + cut), tangent2End: CGPoint(x: rect.maxX, y: rect.maxY), radius: radius / 2)
    path.addArc(tangent1End: CGPoint(x: rect.maxX, y: rect.maxY), tangent2End: CGPoint(x: rect.minX, y: rect.maxY), radius: radius)
    path.addArc(tangent1End: CGPoint(x: rect.minX, y: rect.maxY), tangent2End: CGPoint(x: rect.minX, y: rect.minY), radius: radius)
    path.addArc(tangent1End: CGPoint(x: rect.minX, y: rect.minY), tangent2End: CGPoint(x: rect.maxX, y: rect.minY), radius: radius)
    path.closeSubpath()
    return path
}

func svg(_ path: CGPath) -> String {
    var d: [String] = []
    func at(_ p: CGPoint) -> String { String(format: "%.2f %.2f", p.x, p.y) }
    path.applyWithBlock { element in
        let p = element.pointee.points
        switch element.pointee.type {
        case .moveToPoint: d.append("M" + at(p[0]))
        case .addLineToPoint: d.append("L" + at(p[0]))
        case .addQuadCurveToPoint: d.append("Q" + at(p[0]) + " " + at(p[1]))
        case .addCurveToPoint: d.append("C" + at(p[0]) + " " + at(p[1]) + " " + at(p[2]))
        case .closeSubpath: d.append("Z")
        @unknown default: break
        }
    }
    return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"1024\" height=\"1024\" viewBox=\"0 0 1024 1024\"><path fill=\"#FFFFFF\" d=\"\(d.joined())\"/></svg>\n"
}

let box = CGRect(x: 0, y: 0, width: size, height: size).insetBy(dx: size * 0.225, dy: size * 0.225)
let card = CGSize(width: box.width * 0.62, height: box.height * 0.76)
let back = sim(CGRect(origin: box.origin, size: card))
let front = sim(CGRect(x: box.maxX - card.width, y: box.maxY - card.height, width: card.width, height: card.height))

func gray(_ value: Double) -> String { String(format: "srgb:%.5f,%.5f,%.5f,1.00000", value, value, value) }
func group(_ file: String) -> [String: Any] {
    [
        "layers": [["image-name": file, "name": (file as NSString).deletingPathExtension, "glass": true]],
        "shadow": ["kind": "neutral", "opacity": 0.5], "translucency": ["enabled": true, "value": 0.2], "specular": true,
    ]
}
let icon: [String: Any] = [
    "fill": ["linear-gradient": [gray(Double(0x2E) / 255), gray(Double(0x0B) / 255)]],
    // The first is in front.
    "groups": [group("front.svg"), group("back.svg")],
    "supported-platforms": ["squares": ["iOS"]],
]

let assets = folder.appendingPathComponent("Assets")
try? FileManager.default.removeItem(at: folder)
try FileManager.default.createDirectory(at: assets, withIntermediateDirectories: true)
try svg(back.subtracting(front)).write(to: assets.appendingPathComponent("back.svg"), atomically: true, encoding: .utf8)
try svg(front.subtracting(back)).write(to: assets.appendingPathComponent("front.svg"), atomically: true, encoding: .utf8)
try JSONSerialization.data(withJSONObject: icon, options: [.prettyPrinted, .sortedKeys]).write(to: folder.appendingPathComponent("icon.json"))
