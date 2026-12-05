import AppIntents
import Foundation
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// N-44: links, texts and messages that hold a number. Nothing is dialled because of any of them.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct DialTests {
    private let world = World()

    private func start() async -> (AppModel, SecondLine) {
        let model = world.model()
        world.controller.launch()
        world.connect()
        await eventually("ready") { !model.isLoading && !model.showsOnboarding && world.controller.status.transport != nil }
        return (model, SecondLine(model: model))
    }

    private func link(_ text: String, tel: Bool = false) throws -> DialLink? { DialLink(try #require(URL(string: text)), acceptsTel: tel) }

    // MARK: Links

    @Test func bothNotationsAndEveryWayToWriteANumber() throws {
        for text in ["simbridge://dial?number=+49%2030%20901820", "simbridge:call?number=+4930901820", "simbridge://call?number=%2B4930901820", "SimBridge://Dial/?number=+49-30-901820"] {
            guard case .number(let number) = try link(text) else {
                Issue.record("\(text)")
                continue
            }
            #expect(AddressMatcher.digits(number) == "4930901820" && number.hasPrefix("+"), "\(text)")
        }
        let persian = try #require("simbridge://dial?number=۰۹۱۲۵۵۵۰۱۳۲".addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed))
        #expect(try link(persian) == .number("09125550132"))
        #expect(try link("simbridge://dial?number=030901820&other=1") == .number("030901820"))
    }

    @Test func whatNoLinkMayCall() throws {
        for number in ["112", "911", "110", "+112", "%2B911"] { #expect(try link("simbridge://dial?number=\(number)") == .refused(.emergency), "\(number)") }
        for number in ["*100%23", "**21*5550100%23", "*%2306%23", "%2A21%23"] { #expect(try link("simbridge://dial?number=\(number)") == .refused(.serviceCode), "\(number)") }
        for number in ["", "abc", "0800-FLOWERS", "5550100,1", "5550100;2", "123456789012345678901", String(repeating: "1", count: 65), "555%000100", "555%0A0100"] {
            #expect(try link("simbridge://dial?number=\(number)") == .refused(.invalidNumber), "\(number)")
        }
        #expect(try link("simbridge://dial") == .refused(.invalidNumber))
        #expect(try link("simbridge://dial?number=5550100&number=5550111") == .refused(.invalidNumber), "which one is not ours to guess")
    }

    @Test func everythingElseIsNoneOfItsBusiness() throws {
        for text in ["simbridge://pair?v=1&k=abc&number=5550100", "simbridge://pair", "simbridge://dialog?number=5550100", "simbridge://dial/x?number=5550100", "simbridge:", "https://example.org/dial?number=5550100", "dev-simbridge-glance://calls", "tel:5550100"] {
            #expect(try link(text) == nil, "\(text)")
        }
    }

    @Test func telLinksOnlyAsACallingApp() throws {
        #expect(!DialLink.isCallingApp, "switched on by a build setting only")
        #expect(try link("tel:+1-646-555-0188", tel: true).map { "\($0)".filter(\.isNumber) } == "16465550188")
        #expect(try link("tel:5550100;phone-context=+1646", tel: true) == .number("5550100"))
        #expect(try link("tel:112", tel: true) == .refused(.emergency))
        #expect(try link("tel:*100%23", tel: true) == .refused(.serviceCode))
        #expect(try link("tel:", tel: true) == .refused(.invalidNumber))
    }

    @Test func aLinkLeadsToAQuestionAndNeverToACall() async throws {
        let (model, _) = await start()
        model.open(try #require(URL(string: "simbridge://dial?number=+16465550188")))
        #expect(model.dialQuestion?.numbers == ["+16465550188"] && model.dialQuestion?.source == .link)
        await aMoment()
        #expect(world.link.placed.isEmpty && world.system.ids.isEmpty)
        // A newer link takes its place.
        model.open(try #require(URL(string: "simbridge://dial?number=+16465550199")))
        #expect(model.dialQuestion?.numbers == ["+16465550199"])
        model.dialQuestion = nil
        model.open(try #require(URL(string: "simbridge://dial?number=112")))
        #expect(model.dialQuestion == nil && model.callProblem == .emergency)
        model.open(try #require(URL(string: "simbridge://pair?v=1")))
        model.open(try #require(URL(string: "dev-simbridge-glance://calls")))
        #expect(model.dialQuestion == nil && model.selectedTab == .calls, "the other links are as they were")
        await aMoment()
        #expect(world.link.placed.isEmpty)
        model.placeAsked("+16465550188", sim: .one)
        await eventually("after the yes") { world.link.placed.map(\.address) == ["+16465550188"] }
        model.open(try #require(URL(string: "simbridge://dial?number=+16465550199")))
        #expect(model.dialQuestion == nil && model.callProblem == .busy)
    }

    @Test func withoutAPhoneALinkSaysSo() async throws {
        let model = world.model()
        world.controller.launch()
        world.link.set(.unpaired)
        await eventually("known") { world.controller.status.isPaired == false }
        model.open(try #require(URL(string: "simbridge://dial?number=+16465550188")))
        #expect(model.dialQuestion == nil && model.callProblem == .notConnected)
    }

    // MARK: Numbers in text

    private func numbers(_ text: String) -> [String] { NumberFinder.numbers(in: text).map { ($0.number.hasPrefix("+") ? "+" : "") + AddressMatcher.digits($0.number) } }

    @Test func findsNumbersAsTheyAreWritten() {
        #expect(numbers("Call me: +49 30 901820 or 0912 555 0132.") == ["+4930901820", "09125550132"])
        #expect(numbers("شماره‌ام ۰۹۱۲۵۵۵۰۱۳۲ است، یا +۹۸ ۲۱ ۸۸۷۷ ۶۶۵۵") == ["09125550132", "+982188776655"])
        #expect(numbers("Tel. (646) 555-0188") == ["6465550188"])
        #expect(numbers("00491711234567 / 00491711234567") == ["00491711234567"], "each once")
        #expect(numbers("no number here") == [])
        let text = "به ۰۹۱۲۵۵۵۰۱۳۲ زنگ بزن"
        let found = NumberFinder.ranges(in: text)
        #expect(found.count == 1 && found.first.map { String(text[$0.range]) } == "۰۹۱۲۵۵۵۰۱۳۲", "the place in the text as it is written")
    }

    @Test func codesCardsAndAmountsAreNoNumbers() {
        for text in [
            "Your code is 48213907", "کد تایید شما: ۰۴۸۲۱۳۹", "Verification code 0482139", "Card 6037 9917 1234 5678", "Pay 12,500,000 Rial", "Dial *100*1234567# now",
            "IBAN DE89370400440532013000", "https://example.org/0912555013", "Order 2026-11-25", "112", "##002#", "a@0912555013201", "account 0912555013201234567",
        ] { #expect(numbers(text) == [], "\(text)") }
    }

    @Test func aMessageWithManyNumbersIsCutAndALongOneIsFast() {
        let many = (0..<100).map { "0912555\(String(format: "%04d", $0))" }.joined(separator: ", ")
        #expect(NumberFinder.ranges(in: many).count == NumberFinder.most)
        let start = ContinuousClock.now
        _ = NumberFinder.ranges(in: String(repeating: "0912 ", count: 4_000))
        _ = NumberFinder.ranges(in: String(repeating: "1", count: 20_000))
        #expect(ContinuousClock.now - start < .seconds(5))
        #expect(NumberFinder.ranges(in: String(repeating: "0912 555 0132 ", count: 3_000)).isEmpty, "nobody's message")
    }

    @Test func theLinksOfABubbleStayInIt() throws {
        let text = "Call 0912 555 0132 or +49 30 901820"
        let linked = NumberText.linked(text)
        #expect(String(linked.characters).filter { !"\u{2066}\u{2069}".contains($0) } == text, "nothing but the direction of the numbers is added")
        let links = linked.runs.compactMap(\.link)
        #expect(links.count == 2)
        #expect(links.compactMap { NumberText.number($0, in: text)?.text } == ["0912 555 0132", "+49 30 901820"])
        for other in ["tel:112", "dev-simbridge-number:9", "dev-simbridge-number:x", "simbridge://dial?number=5550100"] {
            #expect(NumberText.number(try #require(URL(string: other)), in: text) == nil)
        }
        #expect(NumberText.linked("Your code is 482139").runs.allSatisfy { $0.link == nil }, "a code is copied, not called")
    }

    // MARK: The shortcut

    @Test func theShortcutOffersWhatItFinds() async throws {
        let (model, line) = await start()
        try line.askToCall(numbersIn: "Office +49 30 901820, mobile 0912 555 0132")
        #expect(model.dialQuestion?.numbers.map(AddressMatcher.digits) == ["4930901820", "09125550132"] && model.dialQuestion?.source == .text)
        try line.askToCall(numbersIn: " 5550100 ")
        #expect(model.dialQuestion?.numbers == ["5550100"], "a number alone")
        #expect(throws: SecondLineError.noNumber) { try line.askToCall(numbersIn: "hello") }
        #expect(throws: SecondLineError.noNumber) { try line.askToCall(numbersIn: "") }
        #expect(throws: SecondLineError.emergency) { try line.askToCall(numbersIn: "112") }
        #expect(throws: SecondLineError.cannotCall) { try line.askToCall(numbersIn: "*100#") }
        await aMoment()
        #expect(world.link.placed.isEmpty && world.system.ids.isEmpty)
    }
}
