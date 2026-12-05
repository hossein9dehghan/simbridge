import SwiftUI

/// A picture, or a gray circle with initials (a person, a sender such as "MyBank") or a silhouette (an unknown number).
struct AvatarView: View {
    enum Kind { case person, unknown, service, group }

    let name: String
    var kind: Kind = .person
    var size: CGFloat = Size.avatarRow
    /// The contact whose picture is shown, if it has one.
    var contact: Contact?

    @Environment(AppModel.self) private var model: AppModel?
    @State private var photo: UIImage?

    private var photoKey: String? { contact?.photoKey }
    private var initials: String { kind == .unknown || kind == .group ? "" : Self.initials(for: name) }

    var body: some View {
        Circle()
            .fill(LinearGradient(colors: [Color(hex: 0xA8A8A8), Color(hex: 0x858585)], startPoint: .top, endPoint: .bottom))
            .overlay {
                if initials.isEmpty {
                    Image(systemName: kind == .group ? "person.2.fill" : "person.fill")
                        .resizable()
                        .scaledToFit()
                        .frame(width: size * (kind == .group ? 0.6 : 0.48), height: size * (kind == .group ? 0.6 : 0.48))
                } else {
                    Text(verbatim: initials)
                        .font(.system(size: size * 0.4, weight: .semibold, design: .rounded))
                        .lineLimit(1)
                        .minimumScaleFactor(0.5)
                        .padding(.horizontal, size * 0.1)
                }
            }
            .foregroundStyle(.white)
            .overlay {
                if kind == .person, photoKey != nil, let photo = photo ?? photoKey.flatMap({ model?.photos.cached($0) }) {
                    Image(uiImage: photo).resizable().scaledToFill()
                }
            }
            .frame(width: size, height: size)
            .clipShape(Circle())
            .task(id: photoKey) {
                photo = nil
                if let photoKey { photo = await model?.photos.image(photoKey) }
            }
            .accessibilityHidden(true)
    }

    private static let honorifics: Set<String> = ["dr", "dr.", "mr", "mr.", "mrs", "mrs.", "ms", "ms.", "prof", "prof.", "دکتر", "مهندس", "آقای", "خانم", "استاد"]

    /// "Maya Chen" is MC, "Mom" is Mo. Persian uses the first two letters of the first name
    /// joined ("مر", "ما"): two separate letters read poorly, and one letter is not enough to
    /// tell مریم from مامان. Titles do not count.
    static func initials(for name: String) -> String {
        var words = name.split(whereSeparator: { $0.isWhitespace }).filter { $0.first?.isLetter == true }
        if words.count > 1, let first = words.first, honorifics.contains(first.lowercased()) { words.removeFirst() }
        guard let first = words.first else { return "" }
        if WritingScript.detect(in: name) == .persian { return String(first.filter(\.isLetter).prefix(2)) }
        if words.count == 1 { return first.prefix(1).uppercased() + first.dropFirst().prefix(1).lowercased() }
        return (String(first.prefix(1)) + (words.last?.prefix(1) ?? "")).uppercased()
    }
}

#Preview {
    HStack(spacing: Spacing.m) {
        AvatarView(name: "Maya Chen")
        AvatarView(name: "مریم احمدی")
        AvatarView(name: "+44 7700 900123", kind: .unknown)
        AvatarView(name: "Harbor Bank", kind: .service)
        AvatarView(name: "Daniel Okafor", size: 96)
    }
    .padding()
}
