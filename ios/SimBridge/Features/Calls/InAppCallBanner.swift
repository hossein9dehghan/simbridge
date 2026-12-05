import SwiftUI

/// A call that rings here without CallKit, where iPadOS shows the banner of a call.
struct InAppCallBanner: View {
    let call: ActiveCall
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(spacing: Spacing.m) {
            AvatarView(name: call.displayName, kind: call.contact == nil ? .unknown : .person, size: Size.avatarRow, contact: call.contact)
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text("Incoming call").font(.subheadline).foregroundStyle(Palette.textSecondary)
                Group {
                    if call.contact == nil, !call.number.isEmpty { PhoneNumberText(number: call.number) } else { Text(verbatim: call.displayName) }
                }
                .font(.headline)
                .foregroundStyle(Palette.textPrimary)
                .lineLimit(1)
            }
            Spacer(minLength: Spacing.s)
            button("Decline", "phone.down.fill", Palette.dangerFill) { model.endCall(call.id) }
                .accessibilityIdentifier("declineInApp")
            button("Answer", "phone.fill", Palette.callGreen) { model.answerInApp(call.id) }
                .keyboardShortcut(.defaultAction)
                .accessibilityIdentifier("answerInApp")
        }
        .padding(Spacing.m)
        .glassSurface(in: RoundedRectangle.card(Radius.xxl + Spacing.xs))
        .frame(maxWidth: 480)
        .padding(.horizontal, Spacing.screen)
        .padding(.top, Spacing.s)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
        .slideTransition(edge: .top)
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
    }

    private func button(_ title: LocalizedStringKey, _ symbol: String, _ tint: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.title3)
                .foregroundStyle(.white)
                .frame(width: 48, height: 48)
                .background(tint, in: Circle())
        }
        .buttonStyle(PressScaleStyle())
        .accessibilityLabel(Text(title))
    }
}
