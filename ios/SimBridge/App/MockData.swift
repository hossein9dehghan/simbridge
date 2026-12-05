import Foundation
import UIKit

#if DEBUG

/// Sample content. English and Persian sets are written separately (not translated) so
/// each language is judged with realistic text. Numbers are from fictional ranges where
/// such a range exists (US 555-01xx, UK 07700 900xxx).
struct MockData {
    var device: DeviceStatus
    var contacts: [Contact]
    var threads: [MockThread]
    var calls: [CallRecord]
    /// Not on the Android phone yet.
    var drafts: [ContactDraft] = []

    /// A moment ago, the same during a launch.
    private static let pictureDate = Int(Date.now.timeIntervalSince1970) * 1000 - 5 * 60_000

    /// A picture from the first person, and a group.
    var pictureMessages: [PhoneMMS] {
        let isPersian = MockData.forCurrentLanguageIsPersian
        let first = contacts.filter { $0.places.contains(.android) }.prefix(3).map(\.primaryNumber)
        guard first.count == 3, let sender = threads.first?.address else { return [] }
        let picture = MMSPart(id: 1, type: "image/jpeg", size: 840_000, name: "lake.jpg", hasThumbnail: true)
        let document = MMSPart(id: 2, type: "application/pdf", size: 220_000, name: isPersian ? "نقشه.pdf" : "Map.pdf", hasThumbnail: false)
        let date = Self.pictureDate
        return [
            PhoneMMS(id: 1, threadID: 901, dateMs: date - 1_000, isOutgoing: false, subscriptionID: 1, sender: sender, text: isPersian ? "اینجا را ببین!" : "Look at this place!", parts: [picture]),
            PhoneMMS(id: 2, threadID: 902, dateMs: date - 7_300_000, isOutgoing: false, subscriptionID: 1, sender: first[0], recipients: [first[1], first[2]], isGroup: true, text: isPersian ? "جمعه بریم کوه؟" : "Hike on Friday?"),
            PhoneMMS(id: 3, threadID: 902, dateMs: date - 7_200_000, isOutgoing: false, subscriptionID: 1, sender: first[1], recipients: [first[0], first[2]], isGroup: true, text: isPersian ? "من هستم. نقشه را فرستادم." : "I’m in. Here is the map.", parts: [document]),
            PhoneMMS(id: 4, threadID: 902, dateMs: date - 7_100_000, isOutgoing: false, subscriptionID: 1, sender: first[0], recipients: [first[1], first[2]], isGroup: true, text: "", parts: [picture]),
            PhoneMMS(id: 5, threadID: 902, dateMs: date - 7_000_000, isOutgoing: false, subscriptionID: 1, sender: first[2], recipients: [first[0], first[1]], isGroup: true, text: "", isNotDownloaded: true),
        ]
    }

    /// Drawn, by the key that the app looks for.
    var pictures: [(key: String, jpeg: Data)] {
        pictureMessages.flatMap { mms in mms.parts.filter(\.isPicture).map { "\(mms.dateMs)-\(mms.id)-\($0.id)" } }.map { key in
            let size = CGSize(width: 320, height: 240)
            let jpeg = UIGraphicsImageRenderer(size: size).jpegData(withCompressionQuality: 0.8) { context in
                UIColor(white: 0.82, alpha: 1).setFill()
                context.fill(CGRect(origin: .zero, size: size))
                UIColor(white: 0.97, alpha: 1).setFill()
                context.cgContext.fillEllipse(in: CGRect(x: 220, y: 30, width: 50, height: 50))
                for (index, shade) in [0.55, 0.4, 0.25].enumerated() {
                    UIColor(white: shade, alpha: 1).setFill()
                    let path = UIBezierPath()
                    path.move(to: CGPoint(x: -20, y: 240))
                    path.addLine(to: CGPoint(x: 70 + index * 70, y: 90 + index * 35))
                    path.addLine(to: CGPoint(x: 200 + index * 70, y: 240))
                    path.fill()
                }
            }
            return (key, jpeg)
        }
    }

    var mirrored: [MirroredNotifications.Item] {
        let isPersian = MockData.forCurrentLanguageIsPersian
        return [
            .init(id: "m1", appID: "a", appName: isPersian ? "گفتگو" : "Chatter", title: isPersian ? "سارا" : "Sara", text: isPersian ? "رسیدم. کجایی؟" : "I’m here. Where are you?", date: .now.addingTimeInterval(-120), isHidden: false),
            .init(id: "m2", appID: "b", appName: isPersian ? "بانک نمونه" : "Sample Bank", title: "", text: "", date: .now.addingTimeInterval(-1800), isHidden: true),
            .init(id: "m3", appID: "c", appName: isPersian ? "تقویم" : "Planner", title: isPersian ? "جلسهٔ تیم" : "Team meeting", text: isPersian ? "ساعت ۱۵، اتاق ۲" : "15:00, room 2", date: .now.addingTimeInterval(-5400), isHidden: false),
        ]
    }

    func scheduled(_ thread: UUID, _ other: UUID) -> [ScheduledText] {
        let isPersian = MockData.forCurrentLanguageIsPersian
        return [
            ScheduledText(id: "s1", threadID: thread, address: threads[0].address, text: isPersian ? "تولدت مبارک! 🎂" : "Happy birthday! 🎂", subscriptionID: 1, sendAt: .now.addingTimeInterval(57_600), state: .waiting),
            ScheduledText(id: "s2", threadID: other, address: threads[1].address, text: isPersian ? "یادت نره کلید را بیاوری." : "Don’t forget to bring the key.", subscriptionID: 2, sendAt: .now.addingTimeInterval(-7200), state: .missed),
        ]
    }

    var files: [FileTransfer] {
        let isPersian = MockData.forCurrentLanguageIsPersian
        func file(_ id: String, _ direction: FileTransfer.Direction, _ name: String, _ type: String, _ size: Int64, _ state: FileTransfer.State, _ received: Int64 = 0, _ failure: FileTransfer.Failure? = nil) -> FileTransfer {
            FileTransfer(id: id, direction: direction, name: name, type: type, size: size, sha256: Data(), state: state, failure: failure, received: received, createdAt: .now, movedAt: .now)
        }
        return [
            file("1", .fromPhone, isPersian ? "قرارداد اجاره.pdf" : "Lease agreement.pdf", "application/pdf", 1_240_000, .asking),
            file("2", .toPhone, "IMG_0421.HEIC", "image/heic", 3_400_000, .running, 2_100_000),
            file("3", .toPhone, isPersian ? "فیلم سفر.mov" : "Trip to the lake.mov", "video/quicktime", 184_000_000, .waitingForWifi),
            file("4", .fromPhone, "20261122_183011.jpg", "image/jpeg", 4_800_000, .running, 900_000),
            file("5", .toPhone, isPersian ? "فهرست خرید.txt" : "Shopping list.txt", "text/plain", 900, .done, 900),
            file("6", .fromPhone, "receipt.png", "image/png", 320_000, .expired),
            file("7", .toPhone, "backup.zip", "application/zip", 900_000_000, .failed, 0, .noSpace),
        ]
    }

    /// Where the sample contacts are kept: some on one phone, some on both, some under another name there.
    private static func placed(_ contacts: [Contact], iPhone: Set<String>, both: [String: String?]) -> [Contact] {
        contacts.map { contact in
            var contact = contact
            if iPhone.contains(contact.name) {
                contact.bookID = contact.id
            } else {
                contact.androidKey = contact.id
                contact.android = ContactSnapshot(
                    lookupKey: contact.id, name: both[contact.name].flatMap { $0 } ?? contact.name,
                    numbers: contact.phones.enumerated().map { ContactNumber(number: $1.number, normalized: $1.plain, label: $1.label.key, rowID: $0 + 1, kind: $1.label.key) },
                    isStarred: contact.phones.count > 1,
                    emails: contact.phones.count > 1 ? [ContactEmail(address: "sample@example.com", label: "home", rowID: 1, kind: "home")] : [], version: "sample"
                )
                if let other = both[contact.name] {
                    contact.bookID = contact.id
                    contact.otherName = other
                }
            }
            return contact
        }
    }

    static func forCurrentLanguage() -> MockData {
        Bundle.main.preferredLocalizations.first?.hasPrefix("fa") == true ? persian() : english()
    }

    private static func ago(days: Int = 0, hours: Int = 0, minutes: Int = 0) -> Date {
        Date.now.addingTimeInterval(-Double(days * 86_400 + hours * 3_600 + minutes * 60))
    }

    private static func incoming(_ text: String, _ date: Date, _ sim: SimSlot = .one) -> Message {
        Message(text: text, date: date, direction: .incoming, sim: sim)
    }

    private static func outgoing(_ text: String, _ date: Date, _ sim: SimSlot = .one, _ status: DeliveryStatus = .delivered) -> Message {
        Message(text: text, date: date, direction: .outgoing, status: status, sim: sim)
    }

    // MARK: English

    static func english() -> MockData {
        let maya = Contact(name: "Maya Chen", phones: [.init(label: .mobile, number: "+1 415 555 0132"), .init(label: .work, number: "+1 415 555 0177")])
        let daniel = Contact(name: "Daniel Okafor", phones: [.init(label: .mobile, number: "+44 7700 900417")])
        let sofia = Contact(name: "Sofia Marin", phones: [.init(label: .mobile, number: "+1 212 555 0198")])
        let amir = Contact(name: "Amir Haddad", phones: [.init(label: .mobile, number: "+1 646 555 0110")])
        let mom = Contact(name: "Mom", phones: [.init(label: .home, number: "+1 503 555 0146"), .init(label: .mobile, number: "+1 503 555 0121")])
        let contacts = [
            maya, daniel, sofia, amir, mom,
            Contact(name: "Ava Lindqvist", phones: [.init(label: .mobile, number: "+1 206 555 0153")]),
            Contact(name: "Ben Carter", phones: [.init(label: .work, number: "+1 312 555 0184")]),
            Contact(name: "Dr. Priya Nair", phones: [.init(label: .work, number: "+1 415 555 0166")]),
            Contact(name: "Elena Rossi", phones: [.init(label: .mobile, number: "+44 7700 900552")]),
            Contact(name: "Felix Baumann", phones: [.init(label: .mobile, number: "+1 917 555 0137")]),
            Contact(name: "Grace Kim", phones: [.init(label: .mobile, number: "+1 408 555 0191")]),
            Contact(name: "Jonah Reed", phones: [.init(label: .mobile, number: "+1 718 555 0142")]),
            Contact(name: "Lucas Almeida", phones: [.init(label: .mobile, number: "+1 305 555 0129")]),
            Contact(name: "Nadia Petrova", phones: [.init(label: .mobile, number: "+44 7700 900871")]),
            Contact(name: "Tom Whitaker", phones: [.init(label: .work, number: "+1 617 555 0105")]),
        ].sorted { $0.name.localizedCompare($1.name) == .orderedAscending }
        let allContacts = placed(
            contacts, iPhone: ["Ben Carter", "Felix Baumann", "Lucas Almeida"],
            both: ["Maya Chen": "Maya (Design)", "Mom": nil, "Daniel Okafor": nil, "Dr. Priya Nair": "Clinic"]
        )

        let threads = [
            MockThread(contact: maya, address: maya.primaryNumber, messages: [
                incoming("Hey! Did you get the keys to the new place?", ago(days: 1, hours: 2)),
                outgoing("Yes, picked them up today 🎉", ago(days: 1, hours: 1, minutes: 54)),
                outgoing("It’s even brighter than in the photos.", ago(days: 1, hours: 1, minutes: 53)),
                incoming("So happy for you. Housewarming when?", ago(days: 1, hours: 1, minutes: 40)),
                incoming("Are we still on for dinner tonight?", ago(minutes: 22)),
                incoming("I found a tiny ramen place two blocks from you, they only seat twelve people so we should go early", ago(minutes: 21)),
                outgoing("Perfect. 7:30 works for me", ago(minutes: 6)),
                outgoing("I’ll text you when I leave the office.", ago(minutes: 5)),
                incoming("Great, see you there!", ago(minutes: 2)),
            ], unreadCount: 1, isPinned: true),
            MockThread(contact: daniel, address: daniel.primaryNumber, messages: [
                incoming("Hi, it’s Daniel. Is this still your number?", ago(hours: 3)),
                outgoing("Yes. For work, use my other line.", ago(hours: 2, minutes: 58)),
                outgoing("The contract looks good to me.", ago(hours: 2, minutes: 40), .two),
                incoming("Sent the signed copy. If anything is missing, the office is at +1 646 555 0142.", ago(minutes: 47), .two),
            ], unreadCount: 2, isPinned: true, sim: .two),
            MockThread(contact: mom, address: mom.primaryNumber, messages: [
                incoming("Call me when you have a minute, nothing urgent ❤️", ago(hours: 3)),
            ], isPinned: true),
            MockThread(contact: nil, address: "Harbor Bank", messages: [
                incoming("Your statement for October is ready.", ago(days: 20)),
                incoming("482913 is your Harbor Bank verification code. It expires in 10 minutes. Never share it.", ago(minutes: 12)),
            ], unreadCount: 1),
            MockThread(contact: sofia, address: sofia.primaryNumber, messages: [
                incoming("Can you bring the projector on Thursday?", ago(hours: 6), .two),
                outgoing("Sure, I’ll drop it off before ten.", ago(hours: 5), .two, .failed),
            ], sim: .two),
            MockThread(contact: nil, address: "+1 646 555 0173", messages: [
                incoming("Hi, I’m outside with your package. The front desk is closed, where should I leave it?", ago(hours: 9)),
            ]),
            MockThread(contact: amir, address: amir.primaryNumber, messages: [
                incoming("How was the trip?", ago(days: 1, hours: 4)),
                outgoing("Unreal. I’ll send photos tonight.", ago(days: 1, hours: 3)),
            ]),
            MockThread(contact: nil, address: "Parcel+", messages: [
                incoming("Your parcel arrives tomorrow between 10:00 and 12:00.", ago(days: 2), .two),
            ], sim: .two),
            MockThread(contact: contacts.first { $0.name == "Grace Kim" }, address: "+1 408 555 0191", messages: [
                outgoing("Happy birthday, Grace!", ago(days: 4)),
                incoming("Thank you!! Coffee next week?", ago(days: 4)),
            ]),
            MockThread(contact: contacts.first { $0.name == "Jonah Reed" }, address: "+1 718 555 0142", messages: [
                incoming("Game moved to Sunday, same court.", ago(days: 6)),
            ]),
        ]

        let calls = [
            CallRecord(contact: mom, number: mom.primaryNumber, date: ago(minutes: 38), kind: .missed, count: 2),
            CallRecord(contact: maya, number: maya.primaryNumber, date: ago(hours: 2), kind: .outgoing, duration: 412),
            CallRecord(contact: nil, number: "+1 646 555 0173", date: ago(hours: 4), kind: .declined),
            CallRecord(contact: daniel, number: daniel.primaryNumber, date: ago(hours: 7), kind: .incoming, duration: 1_284, sim: .two),
            CallRecord(contact: contacts.first { $0.name == "Dr. Priya Nair" }, number: "+1 415 555 0166", date: ago(days: 1, hours: 1), kind: .outgoing, duration: 95),
            CallRecord(contact: sofia, number: sofia.primaryNumber, date: ago(days: 1, hours: 6), kind: .missed, sim: .two),
            CallRecord(contact: amir, number: amir.primaryNumber, date: ago(days: 2), kind: .incoming, duration: 233),
            CallRecord(contact: nil, number: "+44 7700 900008", date: ago(days: 3), kind: .missed),
            CallRecord(contact: maya, number: maya.primaryNumber, date: ago(days: 4), kind: .incoming, duration: 48),
            CallRecord(contact: contacts.first { $0.name == "Ben Carter" }, number: "+1 312 555 0184", date: ago(days: 5), kind: .outgoing, duration: 610, sim: .two),
        ]

        let device = DeviceStatus(name: "My Android", battery: 0.82, isCharging: false, sims: [
            SimCard(slot: .one, carrier: "Northline", number: "+1 415 555 0100", signal: 4, network: "5G"),
            SimCard(slot: .two, carrier: "Vela Mobile", number: "+44 7700 900100", signal: 2, network: "LTE"),
        ], lastSync: ago(minutes: 1))
        return MockData(
            device: device, contacts: allContacts, threads: threads, calls: calls,
            drafts: [ContactDraft(id: "1", name: "Olivia Grant", numbers: [ContactNumber(number: "+1 415 555 0119", normalized: "", label: "mobile")])]
        )
    }

    // MARK: Persian

    static func persian() -> MockData {
        let maryam = Contact(name: "مریم احمدی", phones: [.init(label: .mobile, number: "+98 912 555 0132"), .init(label: .work, number: "+98 21 5550 0177")])
        let reza = Contact(name: "رضا کریمی", phones: [.init(label: .mobile, number: "+98 935 555 0147")])
        let sara = Contact(name: "سارا محمدی", phones: [.init(label: .mobile, number: "+98 919 555 0198")])
        let ali = Contact(name: "علی نوری", phones: [.init(label: .mobile, number: "+98 901 555 0110")])
        let mom = Contact(name: "مامان", phones: [.init(label: .home, number: "+98 21 5550 0146"), .init(label: .mobile, number: "+98 912 555 0121")])
        let contacts = [
            maryam, reza, sara, ali, mom,
            Contact(name: "آرش تهرانی", phones: [.init(label: .mobile, number: "+98 912 555 0153")]),
            Contact(name: "بهار صادقی", phones: [.init(label: .work, number: "+98 21 5550 0184")]),
            Contact(name: "دکتر پارسا", phones: [.init(label: .work, number: "+98 21 5550 0166")]),
            Contact(name: "الهه رستمی", phones: [.init(label: .mobile, number: "+98 936 555 0152")]),
            Contact(name: "حسین فراهانی", phones: [.init(label: .mobile, number: "+98 917 555 0137")]),
            Contact(name: "گلناز کاظمی", phones: [.init(label: .mobile, number: "+98 914 555 0191")]),
            Contact(name: "Jonah Reed", phones: [.init(label: .mobile, number: "+1 718 555 0142")]),
            Contact(name: "کیان مرادی", phones: [.init(label: .mobile, number: "+98 903 555 0129")]),
            Contact(name: "نگار شریفی", phones: [.init(label: .mobile, number: "+98 933 555 0171")]),
            Contact(name: "یاسمن بهرامی", phones: [.init(label: .work, number: "+98 21 5550 0105")]),
        ].sorted { $0.name.compare($1.name, locale: Locale(identifier: "fa")) == .orderedAscending }
        let allContacts = placed(
            contacts, iPhone: ["بهار صادقی", "حسین فراهانی", "Jonah Reed"],
            both: ["مریم احمدی": "Maryam", "مامان": nil, "رضا کریمی": nil, "دکتر پارسا": "مطب"]
        )

        let threads = [
            MockThread(contact: maryam, address: maryam.primaryNumber, messages: [
                incoming("سلام! کلید خونه‌ی جدید رو گرفتی؟", ago(days: 1, hours: 2)),
                outgoing("آره، امروز صبح گرفتم 🎉", ago(days: 1, hours: 1, minutes: 54)),
                outgoing("از توی عکس‌ها هم پرنورتره.", ago(days: 1, hours: 1, minutes: 53)),
                incoming("خیلی خوشحالم برات. کی دور هم جمع بشیم؟", ago(days: 1, hours: 1, minutes: 40)),
                incoming("شام امشب سر جاشه؟", ago(minutes: 22)),
                incoming("یه رستوران کوچیک دو خیابون پایین‌تر از خونه‌تون پیدا کردم، فقط دوازده تا جا داره، بهتره زود بریم", ago(minutes: 21)),
                outgoing("عالیه. ساعت ۷:۳۰ خوبه", ago(minutes: 6)),
                outgoing("از شرکت که راه افتادم پیام می‌دم.", ago(minutes: 5)),
                incoming("باشه، می‌بینمت!", ago(minutes: 2)),
            ], unreadCount: 1, isPinned: true),
            MockThread(contact: reza, address: reza.primaryNumber, messages: [
                incoming("سلام، رضا هستم. هنوز همین شماره رو داری؟", ago(hours: 3)),
                outgoing("آره. برای کار به خط دومم پیام بده.", ago(hours: 2, minutes: 58)),
                outgoing("قرارداد از نظر من مشکلی نداره.", ago(hours: 2, minutes: 40), .two),
                incoming("نسخه‌ی امضاشده رو فرستادم. اگه چیزی کم بود، شماره‌ی دفتر ۰۲۱ ۸۸۷۷ ۶۶۵۵ است.", ago(minutes: 47), .two),
            ], unreadCount: 2, isPinned: true, sim: .two),
            MockThread(contact: mom, address: mom.primaryNumber, messages: [
                incoming("هر وقت فرصت داشتی زنگ بزن، کار فوری نیست ❤️", ago(hours: 3)),
            ], isPinned: true),
            MockThread(contact: nil, address: "Harbor Bank", messages: [
                incoming("صورت‌حساب مهرماه شما آماده است.", ago(days: 20)),
                incoming("رمز پویا: ۴۸۲۹۱۳\nمبلغ: ۱٬۲۵۰٬۰۰۰ ریال\nاین رمز را به هیچ‌کس ندهید.", ago(minutes: 12)),
            ], unreadCount: 1),
            MockThread(contact: sara, address: sara.primaryNumber, messages: [
                incoming("پنجشنبه می‌تونی پروژکتور رو بیاری؟", ago(hours: 6), .two),
                outgoing("حتماً، قبل از ده می‌رسونم.", ago(hours: 5), .two, .failed),
            ], sim: .two),
            MockThread(contact: nil, address: "+98 921 555 0173", messages: [
                incoming("سلام، با بسته‌تون جلوی در هستم. نگهبانی نیست، کجا بذارمش؟", ago(hours: 9)),
            ]),
            MockThread(contact: ali, address: ali.primaryNumber, messages: [
                incoming("سفر چطور بود؟", ago(days: 1, hours: 4)),
                outgoing("فوق‌العاده. شب عکس‌ها رو می‌فرستم.", ago(days: 1, hours: 3)),
            ]),
            MockThread(contact: nil, address: "پست‌یار", messages: [
                incoming("بسته‌ی شما فردا بین ساعت ۱۰ تا ۱۲ می‌رسد.", ago(days: 2), .two),
            ], sim: .two),
            MockThread(contact: contacts.first { $0.name == "گلناز کاظمی" }, address: "+98 914 555 0191", messages: [
                outgoing("تولدت مبارک گلناز جان!", ago(days: 4)),
                incoming("مرسی! هفته‌ی بعد بریم قهوه؟", ago(days: 4)),
            ]),
            MockThread(contact: contacts.first { $0.name == "Jonah Reed" }, address: "+1 718 555 0142", messages: [
                incoming("Game moved to Sunday, same court.", ago(days: 6)),
            ]),
        ]

        let calls = [
            CallRecord(contact: mom, number: mom.primaryNumber, date: ago(minutes: 38), kind: .missed, count: 2),
            CallRecord(contact: maryam, number: maryam.primaryNumber, date: ago(hours: 2), kind: .outgoing, duration: 412),
            CallRecord(contact: nil, number: "+98 921 555 0173", date: ago(hours: 4), kind: .declined),
            CallRecord(contact: reza, number: reza.primaryNumber, date: ago(hours: 7), kind: .incoming, duration: 1_284, sim: .two),
            CallRecord(contact: contacts.first { $0.name == "دکتر پارسا" }, number: "+98 21 5550 0166", date: ago(days: 1, hours: 1), kind: .outgoing, duration: 95),
            CallRecord(contact: sara, number: sara.primaryNumber, date: ago(days: 1, hours: 6), kind: .missed, sim: .two),
            CallRecord(contact: ali, number: ali.primaryNumber, date: ago(days: 2), kind: .incoming, duration: 233),
            CallRecord(contact: nil, number: "+98 21 5550 0008", date: ago(days: 3), kind: .missed),
            CallRecord(contact: maryam, number: maryam.primaryNumber, date: ago(days: 4), kind: .incoming, duration: 48),
            CallRecord(contact: contacts.first { $0.name == "بهار صادقی" }, number: "+98 21 5550 0184", date: ago(days: 5), kind: .outgoing, duration: 610, sim: .two),
        ]

        let device = DeviceStatus(name: "My Android", battery: 0.82, isCharging: false, sims: [
            SimCard(slot: .one, carrier: "آوانت", number: "+98 912 555 0100", signal: 4, network: "5G"),
            SimCard(slot: .two, carrier: "همراز", number: "+98 935 555 0100", signal: 2, network: "LTE"),
        ], lastSync: ago(minutes: 1))
        return MockData(
            device: device, contacts: allContacts, threads: threads, calls: calls,
            drafts: [ContactDraft(id: "1", name: "نسرین یوسفی", numbers: [ContactNumber(number: "+98 912 555 0119", normalized: "", label: "mobile")])]
        )
    }
}

/// A sample conversation; `SampleLink` puts it into the store.
struct MockThread {
    var contact: Contact?
    var address: String
    var messages: [Message]
    var unreadCount = 0
    var isPinned = false
    var sim = SimSlot.one
}
#endif
