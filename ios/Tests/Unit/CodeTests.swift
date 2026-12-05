import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
import UserNotifications
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct CodeTests {
    @Test(arguments: [
        ("482913 is your Harbor Bank verification code. It expires in 10 minutes.", "482913"),
        ("Your code: 1234", "1234"),
        ("G-482913 is your verification code.", "482913"),
        ("Use 123-456 to verify your account", "123456"),
        ("Your OTP is 778 211. Do not share it.", "778211"),
        ("رمز پویا: ۴۸۲۹۱۳\nمبلغ: ۱٬۲۵۰٬۰۰۰ ریال\nاین رمز را به هیچ‌کس ندهید.", "482913"),
        ("بانک\nمبلغ:1,250,000\nرمز:90817263\nزمان:12:30:45", "90817263"),
        ("کد تأیید شما ۱۲۳۴۵ است", "12345"),
        ("كد تاييد: ٥٥٦٦٧٧", "556677"),
        ("کدتان ۹۹۸۸ است. مبلغ ۲۵۰۰۰۰ تومان", "9988"),
        ("مبلغ ۲۵۰۰۰۰ ریال کارت *۱۲۳۴ رمز ۶۵۴۳۲۱", "654321"),
        ("Security code 4821 for card x9933, $1200", "4821"),
        ("@example.com #482913 is your code", "482913"),
    ])
    func found(_ text: String, _ code: String) { #expect(VerificationCode.find(in: text) == code) }

    @Test(arguments: [
        "See you at 1930", "Call me on 09125550132", "Your statement 2026 is ready", "واریز ۲۵۰۰۰۰ ریال به کارت شما", "مانده: 1,250,000 ریال رمز خود را به کسی ندهید",
        "کد ملی ۰۰۱۲۳۴۵۶ ثبت شد", "Your promo code SAVE is valid until 12/11/2026", "Barcode 123456", "Order 12345678901 code", "کد رهگیری ۱۲۳۴۵۶۷", "Pay $4821 with your password", "", "رمز",
    ])
    func notFound(_ text: String) { #expect(VerificationCode.find(in: text) == nil) }

    @Test func theNotificationHasTheButtonAndNotTheCode() throws {
        let notice = IncomingNotice(messageID: UUID(), threadID: UUID(), address: "MyBank", text: "رمز: ۴۸۲۹۱۳")
        let content = try #require(NotificationBuilder.incoming(notice, name: nil, settings: .init()))
        #expect(content.category == .announcementCode)
        #expect(!content.identifier.contains("482913") && !content.thread.contains("482913"))
        #expect(NotificationBuilder.incoming(notice, name: nil, settings: .init(showsPreviews: false))?.category == .announcement)
        var person = notice
        person.address = "+15550100"
        #expect(NotificationBuilder.incoming(person, name: nil, settings: .init())?.category == .messageCode)
        person.text = "hello"
        #expect(NotificationBuilder.incoming(person, name: nil, settings: .init())?.category == .message)
        #expect(NotificationResponse(action: NotificationAction.copyCode, thread: notice.threadID.uuidString, identifier: content.identifier, text: nil) == .copyCode(notice.messageID))
        #expect(NotificationResponse(action: NotificationAction.copyCode, thread: notice.threadID.uuidString, identifier: "failed-x", text: nil) == nil)
    }

    @Test func theTextIsLookedUpByItsID() async throws {
        let store = try await MessageStore.inMemory()
        guard case .announce(let notice) = try await store.receive(phoneSMS(1, "Your code: 1234"), reading: nil) else { return #expect(Bool(false)) }
        #expect(try await store.text(of: notice.messageID) == "Your code: 1234")
        #expect(try await store.text(of: UUID()) == nil)
    }

    @Test func messagesAreFoundHoweverTheyAreTyped() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.receive(phoneSMS(1, "می‌رسم خانهٔ شما، کتابِ آبی", from: "+15550100", thread: 1), reading: nil)
        _ = try await store.receive(phoneSMS(2, "شماره ۰۹۱۲۵۵۵۰۱۳۲", from: "+15550101", at: 1_800_000_001_000, thread: 2), reading: nil)
        func addresses(_ text: String) async throws -> [String] { try await store.search(text).map(\.address) }
        #expect(try await addresses("ميرسم") == ["+15550100"])
        #expect(try await addresses("كتاب") == ["+15550100"])
        #expect(try await addresses("خانه") == ["+15550100"])
        #expect(try await addresses("0912555") == ["+15550101"])
        #expect(try await addresses("نیست") == [])
    }

    @Test func thousandsOfMessages() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.addHistory((1...1800).map { phoneSMS($0, $0 == 3 ? "کتابِ كهنه" : "پیام شماره \($0)", at: 1_700_000_000_000 + $0 * 1000) })
        #expect(try await store.search("کتاب کهنه").count == 1, "in the oldest part")
    }

    @Test func theSimOfAPerson() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect()
        var list = SBEnvelope()
        list.simList.sims = [1, 2].map { index in
            var sim = SBSim()
            sim.subscriptionID = Int32(index * 10)
            sim.slotIndex = UInt32(index - 1)
            return sim
        }
        world.link.tell { [list] in $0 = list }
        await eventually("sims") { model.device.sims.count == 2 }
        let contact = Contact(id: "a", name: "A", phones: [PhoneNumber(label: .mobile, number: "+989125550132"), PhoneNumber(label: .home, number: "021 5550 0146")])
        #expect(model.wantedSim(for: "+989125550132") == nil)
        model.setWantedSim(.two, for: contact)
        #expect(model.wantedSim(for: "0912 555 0132") == .two && model.wantedSim(for: "02155500146") == .two)
        #expect(model.wantedSim(for: "MyBank") == nil && model.wantedSim(for: "+15550100") == nil)
        // A reply from a notification, in a conversation that was on the other SIM.
        world.link.deliverSMS(1, id: 1, from: "+989125550132", "hi")
        await eventually("stored") { !world.link.acknowledged.isEmpty }
        let thread = try #require(try await world.store().onlyThread())
        await world.controller.reply("yes", in: thread.id)
        #expect(world.link.sent.last?.subscriptionID == 20)
        // Kept.
        let again = SimChoices { await world.store() }
        await eventually("kept") {
            await again.load()
            return again.subscription(for: "+989125550132") == 20
        }
        model.setWantedSim(nil, for: contact)
        #expect(model.wantedSim(for: "0912 555 0132") == nil)
        // A SIM that is gone counts for nothing.
        model.setWantedSim(.two, for: contact)
        list.simList.sims.removeLast()
        world.link.tell { [list] in $0 = list }
        await eventually("one sim") { model.device.sims.count == 1 }
        #expect(model.wantedSim(for: "0912 555 0132") == nil)
    }
}
