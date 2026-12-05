import SwiftUI

/// Makes the Android phone heard, to find it.
struct RingPhoneView: View {
    @Environment(AppModel.self) private var model

    private var ringer: PhoneRinger { model.ringer }

    var body: some View {
        List {
            Section {
                VStack(spacing: Spacing.l) {
                    Image(systemName: ringer.isRinging ? "bell.and.waves.left.and.right.fill" : "bell.fill")
                        .font(.system(size: 64))
                        .symbolEffect(.wiggle, isActive: ringer.isRinging && !LaunchOptions.current.isStill)
                        .foregroundStyle(Palette.textPrimary)
                        .frame(height: 90)
                        .accessibilityHidden(true)
                    if ringer.isRinging {
                        Text("Ringing").font(.title2.weight(.semibold))
                        if let endsAt = ringer.endsAt {
                            Text(timerInterval: Date.now...max(endsAt, .now), countsDown: true).monospacedDigit().foregroundStyle(Palette.textSecondary)
                        }
                    }
                    Button {
                        Haptics.play(.tap)
                        Task { if ringer.isRinging { await ringer.stop() } else { await ringer.start() } }
                    } label: {
                        Text(ringer.isRinging ? "Stop" : "Ring").font(.headline).foregroundStyle(Palette.onBrand).frame(minWidth: 160, minHeight: 28)
                    }
                    .buttonStyle(.borderedProminent)
                    .buttonBorderShape(.capsule)
                    .controlSize(.large)
                    .disabled(!model.connection.isUsable || ringer.isAsking)
                    .accessibilityIdentifier("ring")
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, Spacing.l)
            } footer: {
                VStack(alignment: .leading, spacing: Spacing.s) {
                    Text("The Android phone rings at full volume for up to a minute, also when it is silent. Touching it stops the sound.")
                    if let words { Text(words).foregroundStyle(isTrouble ? Palette.danger : Palette.textPrimary) }
                    if ringer.mayBeSilent, ringer.isRinging { Text("It may not be heard: “Do not disturb” or the volume of the phone may keep it silent.").foregroundStyle(Palette.warning) }
                }
            }
        }
        .navigationTitle("Ring Android Phone")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { ringer.opened() }
        .onDisappear { ringer.closed() }
    }

    private var isTrouble: Bool { ringer.problem != nil || ringer.ended == .failed }

    private var words: LocalizedStringKey? {
        switch ringer.problem {
        case .needsUpdate: return "The \(AppBrand.displayName) app on your Android phone can’t ring yet. Update it there."
        case .busy: return "Not now: a call is going on, or it was too often. Try again later."
        case .notConnected: return "The Android phone is not connected, so it can’t ring."
        case .noAnswer: return "The Android phone did not answer. It may ring."
        case .some: return "It didn’t work."
        case nil: break
        }
        return switch ringer.ended {
        case .onPhone: "Somebody has it in the hand: it was stopped on the phone."
        case .timeUp: "It stopped after its time. Ring again if you have not found it."
        case .call: "It stopped because of a call."
        case .failed: "The sound did not start."
        case .here, nil: nil
        }
    }
}
