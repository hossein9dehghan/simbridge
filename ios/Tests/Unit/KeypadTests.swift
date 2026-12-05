import AVFAudio
import Foundation
import Testing
@testable import SimBridge

@MainActor struct KeypadTests {
    private static let contacts = [
        Contact(id: "1", name: "Maya Chen", phones: [.init(label: .mobile, number: "+1 415 555 0132"), .init(label: .work, number: "+1 415 555 0177")]),
        Contact(id: "2", name: "Nadia Petrova", phones: [.init(label: .mobile, number: "+44 7700 900871")]),
        Contact(id: "3", name: "Zoë Mays", phones: [.init(label: .home, number: "0912 555 0121")]),
        Contact(id: "4", name: "مریم احمدی", phones: [.init(label: .mobile, number: "+98 935 555 0147")]),
    ]
    private let index = DialIndex(contacts)

    private func ids(_ typed: String) -> [String] { index.matches(typed).map(\.contact.id) }

    @Test func numbers() {
        #expect(ids("") == [])
        #expect(ids("4") == [], "one digit is nobody")
        #expect(ids("4155550132") == ["1"])
        #expect(index.matches("4155550132").first?.isComplete == true)
        #expect(index.matches("415555013").first?.isComplete == false)
        #expect(ids("0935555") == ["4"], "the trunk zero is not in the international number")
        #expect(ids("0912555") == ["3"])
        #expect(ids("555").count == 4, "both numbers of one person, and parts of others")
        #expect(ids("07700") == ["2"])
        #expect(ids("*123#") == [], "codes are nobody's number")
        #expect(index.matches("+14155550177").first?.phone.label == .work)
        #expect(ids("۴۱۵۵۵۵۰۱۳۲") == ["1"])
    }

    @Test func names() {
        #expect(ids("6292") == ["1"], "Maya; the number of nobody")
        #expect(ids("2436") == ["1"], "the last name too")
        #expect(ids("963") == ["3"], "Zoë")
        #expect(Set(ids("629")) == ["1", "3"], "Maya and Mays")
        #expect(DialIndex.keys("Zoë") == "963")
        #expect(DialIndex.keys("مریم") == "")
        #expect(ids("6290") == [], "no letter is on the zero")
    }

    @Test func manyMatchesAreLimited() {
        let many = DialIndex((0..<3000).map { Contact(id: "\($0)", name: "Person \($0)", phones: [.init(label: .mobile, number: "+1415555\(1000 + $0)")]) })
        #expect(many.matches("415").count == DialIndex.limit)
    }

    @Test func whatMayBeTyped() {
        #expect(TypedNumber.accepted(" +98 (912) ۵۵۵-0132\u{2069}") == "+989125550132")
        #expect(TypedNumber.accepted("call me") == "")
        #expect(TypedNumber.accepted("*100#") == "*100#")
        #expect(TypedNumber.grouped("09125550132") == "0912 555 0132")
        #expect(TypedNumber.grouped("4155550132") == "415 555 0132")
        #expect(TypedNumber.grouped("*100#") == "*100#")
        #expect(TypedNumber.grouped("112") == "112")
    }

    @Test func everyKeyHasATone() throws {
        for key in "0123456789*#" {
            let data = try #require(KeypadTones.wave(key))
            #expect(data.count == 44 + 16_000 * 130 / 1000 * 2)
            #expect(abs(try AVAudioPlayer(data: data).duration - 0.13) < 0.01)
        }
        #expect(KeypadTones.wave("+") == nil)
    }

    /// The keys stay near 75 points on every iPhone, and everything fits.
    @Test(arguments: [(320, 500), (375, 600), (390, 700), (402, 740), (440, 820), (390, 560)] as [(CGFloat, CGFloat)])
    func sizes(_ width: CGFloat, _ height: CGFloat) {
        let layout = KeypadLayout(CGSize(width: width, height: height), taken: 150)
        #expect(layout.width <= width - 32)
        #expect(layout.key >= KeypadLayout.smallest && layout.key <= KeypadLayout.largest)
        #expect(layout.key * 5 + layout.row * 4 + 150 <= height + 1 || layout.key == KeypadLayout.smallest)
        if width >= 390, height >= 700 { #expect(layout.key >= 75) }
    }
}
