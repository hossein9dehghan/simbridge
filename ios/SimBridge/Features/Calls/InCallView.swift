import SwiftUI

/// The call of this iPhone, laid out as iOS lays out a call: the name on top, round buttons, red to end. Always dark.
/// Of two calls the one that talks; the other one is a line above it.
struct InCallView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    @State private var showsKeypad = LaunchOptions.current.screen == .inCallKeypad
    @State private var dialedTones = ""
    @State private var window = CGSize(width: 402, height: 780)

    /// In a wide window the call is a panel in the middle, as large as on a large iPhone.
    private var size: CGSize { isWide ? CGSize(width: min(window.width, 440), height: min(window.height, 820)) : window }
    private var button: CGFloat { min(max(min(size.width * 0.195, size.height * 0.105), 60), 84) }

    var body: some View {
        ZStack {
            if let call = model.activeCall {
                CallBackground(contact: call.contact)
                if isWide {
                    content(call).frame(width: size.width, height: size.height)
                    hideButton
                        .padding(Spacing.l)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                } else {
                    content(call)
                }
            }
        }
        .escape { model.isCallHidden = true }
        .foregroundStyle(.white)
        .tint(.white)
        .environment(\.colorScheme, .dark)
        .preferredColorScheme(.dark)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .onGeometryChange(for: CGSize.self) { $0.size } action: { window = $0 }
        .modifier(EarSensor(isOn: model.activeCall?.isAtEar == true))
    }

    private func content(_ call: ActiveCall) -> some View {
        VStack(spacing: 0) {
            if !isWide {
                HStack {
                    hideButton
                    Spacer()
                }
                .padding(.top, Spacing.s)
            }
            if let held = model.heldCall { HeldCallRow(call: held) }
            if let waiting = model.waitingCall { WaitingCallCard(call: waiting) }
            if showsKeypad, !call.isOnPhone {
                tones(call)
            } else {
                header(call).padding(.top, model.heldCall == nil ? Spacing.m : Spacing.s)
            }
            Spacer(minLength: Spacing.m)
            if call.isOnPhone { away(call) } else if showsKeypad { keypad(call) } else { controls(call) }
            Spacer(minLength: 0).frame(height: 36)
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, Spacing.xl)
    }

    private var hideButton: some View {
        Button { model.isCallHidden = true } label: {
            Image(systemName: "chevron.down").font(.system(size: 18, weight: .semibold)).frame(width: 32, height: 32)
        }
        .buttonStyle(.glass)
        .buttonBorderShape(.circle)
        .accessibilityLabel(Text("Hide Call Screen"))
        .besideWindowButtons()
    }

    // MARK: Who and how

    private func header(_ call: ActiveCall) -> some View {
        VStack(spacing: Spacing.s) {
            HStack(spacing: Spacing.s) {
                if let sim = call.sim {
                    SimBadge(slot: sim, tint: .white.opacity(0.75), knockout: Color(hex: 0x3A3A3A))
                    Text(verbatim: model.sim(sim)?.carrier ?? "")
                }
                status(call)
            }
            .font(.title3)
            .foregroundStyle(.white.opacity(0.75))
            .lineLimit(1)
            .minimumScaleFactor(0.7)
            name(call).font(.system(.largeTitle, weight: .regular))
            sound(call)
        }
        .multilineTextAlignment(.center)
        .motion(value: call.audio)
    }

    /// Where the sound is, and what to do without it.
    private func sound(_ call: ActiveCall) -> some View {
        VStack(spacing: Spacing.s) {
            if call.isLinkLost {
                Text("Connection lost. The call may go on, on the Android phone.")
            } else if call.isOnPhone, call.isElsewhere {
                Label("On your other device", systemImage: "ipad.and.iphone").accessibilityIdentifier("onOtherDevice")
            } else if call.isOnPhone {
                Label("On the Android phone", systemImage: "smartphone").accessibilityIdentifier("onPhone")
                Text("Speak and listen on the Android phone.")
            } else {
                if let output = call.outputs.current, call.audio.isActive { SoundOutputLabel(output: output).accessibilityIdentifier("output") }
                if call.isMuted { Text("Muted") }
                if let route = call.soundRoute {
                    Label { call.wayText(route) } icon: { Image(systemName: route.symbol) }
                        .accessibilityLabel(Text("Sound over \(Text(route.title))"))
                        .accessibilityIdentifier("sound.\(route == .wifi ? "wifi" : "bluetooth")")
                }
                if let problem = soundProblem(call) {
                    Text("Speak and listen on the Android phone.")
                    Text(verbatim: problem.adviceText).font(.footnote).accessibilityIdentifier("soundProblem")
                } else if call.audio != .active(isHeard: true) {
                    Text(call.audioText)
                }
            }
            if call.isMicrophoneDenied, call.audio.isActive, let settings = URL(string: UIApplication.openSettingsURLString) {
                Link("Open Settings", destination: settings).fontWeight(.semibold).underline()
            }
        }
        .font(.subheadline)
        .foregroundStyle(.white.opacity(0.75))
        .frame(maxWidth: 320)
        .fixedSize(horizontal: false, vertical: true)
        .padding(.top, Spacing.xs)
    }

    /// The phone said why, before anything was tried here. What fails on this iPhone has its own words.
    private func soundProblem(_ call: ActiveCall) -> SoundProblem? {
        switch call.audio {
        case .none, .connecting, .unavailable(.refused), .unavailable(.bluetooth): model.soundProblem
        case .active, .unavailable: nil
        }
    }

    private func name(_ call: ActiveCall) -> some View {
        Group {
            if call.contact == nil, !call.number.isEmpty {
                PhoneNumberText(number: call.number)
            } else {
                Text(verbatim: call.displayName).lineLimit(2)
            }
        }
        .minimumScaleFactor(0.6)
        .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private func status(_ call: ActiveCall) -> some View {
        if call.phase == .held {
            Text("On hold")
        } else if let connectedAt = call.connectedAt {
            Text(connectedAt, style: .timer).monospacedDigit()
        } else {
            Text("Calling…")
        }
    }

    // MARK: Buttons

    private func controls(_ call: ActiveCall) -> some View {
        GlassGroup(spacing: 0) { VStack(spacing: holds(call) ? Spacing.l : Spacing.xxl) {
            row {
                audio(call).disabled(!call.audio.isActive)
                CallControl(title: "Mute", systemImage: "mic.slash.fill", size: button, isOn: call.isMuted) { model.setMuted(!call.isMuted) }
                    .disabled(call.connectedAt == nil)
                CallControl(title: "Keypad", systemImage: "circle.grid.3x3.fill", size: button) { withMotion(Motion.snappy) { showsKeypad = true } }
                    .disabled(call.connectedAt == nil)
            }
            if holds(call) {
                // On a small iPhone a call that waits needs the room; it is answered or declined first.
                if model.waitingCall == nil || size.height > 740 {
                    row {
                        hold(call)
                        message(call)
                        android(call)
                    }
                }
                end(call, title: "End")
            } else {
                row {
                    message(call)
                    end(call, title: "End")
                    android(call)
                }
            }
        } }
        // Otherwise the words shrink before the empty space does.
        .fixedSize(horizontal: false, vertical: true)
    }

    /// The phone knows holding; whether it can is another matter.
    private func holds(_ call: ActiveCall) -> Bool { call.hold != .unknown || model.heldCall != nil }

    @ViewBuilder private func hold(_ call: ActiveCall) -> some View {
        if model.heldCall != nil {
            CallControl(title: "Swap", systemImage: "arrow.triangle.swap", size: button) { model.swapCalls() }
                .disabled(!model.canSwapCalls)
                .accessibilityLabel(Text("Swap calls"))
                .accessibilityIdentifier("swap")
        } else {
            let isHeld = call.phase == .held
            // Without full call control a touch says what is missing.
            CallControl(title: "Hold", systemImage: "pause.fill", size: button, isOn: isHeld) { model.setHeld(!isHeld) }
                .disabled(!call.canHold && call.hold != .notAvailable)
                .opacity(call.hold == .notAvailable ? 0.4 : 1)
                .accessibilityIdentifier("hold")
        }
    }

    private func message(_ call: ActiveCall) -> some View {
        CallControl(title: "Message", systemImage: "message.fill", size: button) {
            model.isCallHidden = true
            model.showThread(withNumber: call.number)
        }
        .disabled(call.number.isEmpty)
    }

    private func android(_ call: ActiveCall) -> some View {
        CallControl(title: "Android", systemImage: "smartphone", size: button) { model.giveToPhone() }
            .disabled(call.isMoving || call.connectedAt == nil)
            .accessibilityLabel(Text("Continue on the Android phone"))
            .accessibilityIdentifier("giveToPhone")
    }

    /// As in Apple's Phone app: a switch for the speaker, and a menu once there is something else. Without an earpiece there is nothing to switch.
    @ViewBuilder private func audio(_ call: ActiveCall) -> some View {
        if call.outputs.hasAccessory || !ThisDevice.hasEarpiece {
            // The face stands behind it: a menu makes one glass of all of its label.
            CallControlFace(title: "Audio", systemImage: call.outputs.current?.symbol ?? "speaker.wave.3.fill", size: button, isOn: call.isSpeaker && ThisDevice.hasEarpiece)
                .accessibilityHidden(true)
                .overlay { audioMenu(call) }
        } else {
            CallControl(title: "Speaker", systemImage: "speaker.wave.3.fill", size: button, isOn: call.isSpeaker) { model.setSpeaker(!call.isSpeaker) }
        }
    }

    private func audioMenu(_ call: ActiveCall) -> some View {
        Menu {
            Picker(selection: Binding { call.outputs.current } set: { if let output = $0 { model.select(output) } }) {
                ForEach(call.outputs.all) { output in SoundOutputLabel(output: output).tag(SoundOutput?.some(output)) }
            } label: {
                Text("Audio")
            }
            .pickerStyle(.inline)
        } label: {
            Color.clear.contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("Audio"))
        .accessibilityValue(call.outputs.current.map { SoundOutputLabel.name($0) } ?? Text(verbatim: ""))
        .accessibilityIdentifier("audioMenu")
    }

    /// The call goes on, on the Android phone.
    private func away(_ call: ActiveCall) -> some View {
        row {
            CallControl(title: "Continue Here", systemImage: ThisDevice.symbol, size: button) { model.takeHere(call.id) }
                .disabled(!call.canTake)
                .accessibilityIdentifier("takeHere")
            end(call, title: "End")
            message(call)
        }
    }

    private func row(@ViewBuilder _ buttons: () -> some View) -> some View {
        HStack(alignment: .top, spacing: button * 0.26) { buttons() }
    }

    private func end(_ call: ActiveCall, title: LocalizedStringKey?) -> some View {
        Button { model.endCall(call.id) } label: {
            VStack(spacing: Spacing.s) {
                Image(systemName: "phone.down.fill")
                    .font(.system(size: button * 0.44))
                    .frame(width: button, height: button)
                    .glassSurface(in: Circle(), tint: Palette.dangerFill, interactive: true)
                if let title { Text(title).font(.subheadline) }
            }
            .frame(width: button * 1.2)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("End call"))
    }

    // MARK: Keypad

    private func tones(_ call: ActiveCall) -> some View {
        VStack(spacing: Spacing.xs) {
            Text(verbatim: dialedTones.isEmpty ? " " : BidiText.isolatedLTR(dialedTones))
                .font(.system(size: 36))
                .lineLimit(1)
                .truncationMode(.head)
                .accessibilityIdentifier("tones")
            HStack(spacing: Spacing.s) {
                Text(verbatim: call.displayName).lineLimit(1)
                status(call)
            }
            .font(.subheadline)
            .foregroundStyle(.white.opacity(0.75))
        }
    }

    private func keypad(_ call: ActiveCall) -> some View {
        let layout = KeypadLayout(size, taken: 190)
        return VStack(spacing: layout.row) {
            KeypadGrid(layout: layout, fill: nil, tint: .white, press: { key in
                Haptics.play(.selection)
                dialedTones.append(key)
                model.playTone(String(key))
            })
            HStack(spacing: layout.column) {
                Color.clear.frame(width: layout.key, height: layout.key)
                end(call, title: nil).frame(width: layout.key)
                Button("Hide") { withMotion(Motion.snappy) { showsKeypad = false } }
                    .font(.body)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
                    .frame(width: layout.key, height: layout.key)
            }
        }
    }
}

extension CallAudioState {
    var isActive: Bool { if case .active = self { true } else { false } }
}

extension ActiveCall {
    /// What is true about the sound of this iPhone, and what to do without it.
    var audioText: LocalizedStringKey {
        switch audio {
        case .active(isHeard: true): "The sound is on this iPhone."
        case .active(isHeard: false) where isMicrophoneDenied:
            "You hear the call, but nobody hears you here: the microphone is not allowed. Speak on the Android phone."
        case .active(isHeard: false): "You hear the call, but nobody hears you here yet. Open the app to allow the microphone."
        case .connecting: "Connecting the sound…"
        case .none: "Speak and listen on the Android phone."
        case .unavailable(.bluetooth) where !isWifiAllowed: "The sound didn’t come over Bluetooth, and the connection is set to Bluetooth only. Speak and listen on the Android phone."
        case .unavailable(.bluetooth): "The sound didn’t come over Bluetooth. Join the same Wi‑Fi with both phones, or speak and listen on the Android phone."
        case .unavailable(.noConnection): "No sound here without a connection. Speak and listen on the Android phone."
        case .unavailable(.refused): "The Android phone couldn’t send the sound here. Speak and listen on the Android phone."
        case .unavailable(.device): "This iPhone couldn’t start its sound. Speak and listen on the Android phone."
        }
    }
}

/// The contact's picture, out of focus, or gray. Dark enough for white letters, whatever the picture is.
private struct CallBackground: View {
    let contact: Contact?
    @Environment(AppModel.self) private var model
    @State private var photo: UIImage?

    var body: some View {
        LinearGradient(colors: [Color(hex: 0x4A4A4A), Color(hex: 0x1B1B1B)], startPoint: .top, endPoint: .bottom)
            .overlay {
                if let photo = photo ?? contact?.photoKey.flatMap({ model.photos.cached($0) }) {
                    Image(uiImage: photo).resizable().scaledToFill().blur(radius: 60, opaque: true).overlay(.black.opacity(0.45))
                }
            }
            .clipped()
            .ignoresSafeArea()
            .accessibilityHidden(true)
            .task(id: contact?.photoKey) {
                photo = nil
                if let key = contact?.photoKey { photo = await model.photos.image(key) }
            }
    }
}

private struct CallControl: View {
    let title: LocalizedStringKey
    let systemImage: String
    let size: CGFloat
    var isOn = false
    let action: () -> Void

    var body: some View {
        Button {
            Haptics.play(.selection)
            action()
        } label: {
            CallControlFace(title: title, systemImage: systemImage, size: size, isOn: isOn)
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isOn ? .isSelected : [])
    }
}

private struct CallControlFace: View {
    let title: LocalizedStringKey
    let systemImage: String
    let size: CGFloat
    var isOn = false
    @Environment(\.isEnabled) private var isEnabled

    var body: some View {
        VStack(spacing: Spacing.s) {
            Image(systemName: systemImage)
                .font(.system(size: size * 0.4))
                .foregroundStyle(isOn ? .black : .white)
                .frame(width: size, height: size)
                .glassSurface(in: Circle(), tint: isOn ? .white : nil, interactive: isEnabled)
            Text(title)
                .font(.subheadline)
                .lineLimit(1)
                .minimumScaleFactor(0.6)
        }
        .frame(width: size * 1.2)
        .opacity(isEnabled ? 1 : 0.4)
        .contentShape(Rectangle())
    }
}

/// The call that waits on hold. A touch takes it back, and puts the other one there.
private struct HeldCallRow: View {
    let call: ActiveCall
    @Environment(AppModel.self) private var model

    var body: some View {
        Button { model.swapCalls() } label: {
            HStack(spacing: Spacing.s) {
                Image(systemName: "pause.fill").font(.footnote).accessibilityHidden(true)
                CallName(call: call).font(.headline)
                Spacer(minLength: Spacing.s)
                Text("On hold").font(.subheadline).foregroundStyle(.white.opacity(0.75))
            }
            .padding(.horizontal, Spacing.l)
            .frame(minHeight: Size.minTouch)
            .glassSurface(in: Capsule(), interactive: model.canSwapCalls)
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .disabled(!model.canSwapCalls)
        .padding(.top, Spacing.s)
        .accessibilityHint(Text("Swap calls"))
        .accessibilityIdentifier("heldCall")
    }
}

/// CallKit shows the second call too, with the same choices; here they are when its banner is gone.
private struct WaitingCallCard: View {
    let call: ActiveCall
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(spacing: Spacing.m) {
            VStack(spacing: Spacing.xxs) {
                Text("Incoming call").font(.subheadline).foregroundStyle(.white.opacity(0.75))
                CallName(call: call).font(.title3.weight(.semibold))
            }
            HStack(spacing: Spacing.s) {
                choice("Decline", "phone.down.fill", Palette.dangerFill) { model.endCall(call.id) }.accessibilityIdentifier("decline")
                choice("End & Accept", "phone.fill", Palette.callGreen) { model.answerWaiting(holding: false) }.accessibilityIdentifier("endAccept")
                if call.canAnswerHolding {
                    choice("Hold & Accept", "pause.fill", Palette.callGreen) { model.answerWaiting(holding: true) }.accessibilityIdentifier("holdAccept")
                }
            }
        }
        .padding(Spacing.m)
        .frame(maxWidth: .infinity)
        .glassSurface(in: RoundedRectangle(cornerRadius: Radius.xl, style: .continuous))
        .padding(.top, Spacing.s)
    }

    private func choice(_ title: LocalizedStringKey, _ symbol: String, _ tint: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: Spacing.xs) {
                Image(systemName: symbol).font(.body.weight(.semibold)).accessibilityHidden(true)
                Text(title).font(.footnote.weight(.semibold)).lineLimit(2).minimumScaleFactor(0.7).multilineTextAlignment(.center)
            }
            .foregroundStyle(.white)
            .frame(maxWidth: .infinity, minHeight: 52)
        }
        .buttonStyle(.borderedProminent)
        .buttonBorderShape(.roundedRectangle(radius: Radius.bubble))
        .tint(tint)
    }
}

private struct CallName: View {
    let call: ActiveCall

    var body: some View {
        if call.contact == nil, !call.number.isEmpty { PhoneNumberText(number: call.number).lineLimit(1) } else { Text(verbatim: call.displayName).lineLimit(1) }
    }
}

/// With what the call is heard.
struct SoundOutputLabel: View {
    let output: SoundOutput

    var body: some View {
        Label { Self.name(output) } icon: { Image(systemName: output.symbol) }
    }

    static func name(_ output: SoundOutput) -> Text {
        switch output.kind {
        case .iPhone: Text("iPhone")
        case .speaker: Text("Speaker")
        case _ where output.name.isEmpty: Text("Headphones")
        default: Text(verbatim: output.name)
        }
    }
}

extension ActiveCall {
    /// Held to the ear: only then the sensor may turn the screen off.
    var isAtEar: Bool { audio.isActive && !isOnPhone && phase != .held && outputs.current?.isAtEar == true }
}

/// The screen is off at the ear, and on with the speaker or an accessory, also when that changes in the middle of the call.
private struct EarSensor: ViewModifier {
    let isOn: Bool

    func body(content: Content) -> some View {
        content
            .onChange(of: isOn, initial: true) { UIDevice.current.isProximityMonitoringEnabled = isOn }
            .onDisappear { UIDevice.current.isProximityMonitoringEnabled = false }
    }
}
