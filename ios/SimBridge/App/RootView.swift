import SwiftUI

/// Onboarding until the first pairing, then the app.
struct RootView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.horizontalSizeClass) private var sizeClass

    var body: some View {
        ZStack {
            if model.showsOnboarding {
                OnboardingFlow { model.finishOnboarding() }
                    .transition(.opacity)
            } else {
                MainTabView()
                    .transition(.opacity)
            }
        }
        .overlay(alignment: .top) {
            // Beside another call, that call's screen has it.
            if let ringing = model.ringingInApp, model.waitingCall == nil { InAppCallBanner(call: ringing) }
        }
        .fullScreenCover(isPresented: Binding { model.activeCall != nil && !model.isCallHidden } set: { if !$0 { model.isCallHidden = true } }) {
            InCallView()
        }
        .environment(\.isWide, sizeClass == .regular)
        .onContinueUserActivity(StartCall.activityType) { model.callFromRecents($0) }
        .onOpenURL { model.open($0) }
        .sheet(item: Binding { model.dialQuestion } set: { model.dialQuestion = $0 }) { DialQuestionView($0).softEdges() }
        .alert(
            Text("Call"), isPresented: Binding { model.callProblem != nil } set: { if !$0 { model.callProblem = nil } },
            presenting: model.callProblem
        ) { _ in
            Button("OK", role: .cancel) {}
        } message: { Text($0.message) }
        .alert(
            Text("Not deleted"), isPresented: Binding { model.deleteProblem != nil } set: { if !$0 { model.deleteProblem = nil } },
            presenting: model.deleteProblem
        ) { _ in
            Button("OK", role: .cancel) {}
        } message: { $0.text }
    }
}

struct MainTabView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide

    var body: some View {
        @Bindable var model = model
        TabView(selection: $model.selectedTab) {
            Tab(value: AppTab.messages) {
                MessagesView().tint(Palette.accent)
            } label: {
                TabLabel(title: "Messages", systemImage: "message")
            }
            .badge(model.unreadCount)
            Tab(value: AppTab.calls) {
                CallsView().tint(Palette.accent)
            } label: {
                TabLabel(title: "Calls", systemImage: "phone")
            }
            .badge(model.missedCallCount)
            Tab(value: AppTab.contacts) {
                ContactsView().tint(Palette.accent)
            } label: {
                TabLabel(title: "Contacts", systemImage: "person.crop.circle")
            }
            // Where an iPhone's Phone app has it: the tab beside the last.
            Tab(value: AppTab.keypad) {
                KeypadView().tint(Palette.accent)
            } label: {
                TabLabel(title: "Keypad", systemImage: "circle.grid.3x3.fill")
            }
            Tab(value: AppTab.settings) {
                SettingsView().tint(Palette.accent)
            } label: {
                TabLabel(title: "Settings", systemImage: "gearshape")
            }
            .badge(model.files.waiting.count)
        }
        .tabViewStyle(.sidebarAdaptable)
        .tint(isWide ? Palette.sidebarChoice : Palette.accent)
        .tabBarMinimizeBehavior(.never)
        .modifier(AccessoryModifier(isShown: showsAccessory))
        .safeAreaBar(edge: .top, spacing: 0) { if model.activeCall != nil, model.isCallHidden { ReturnToCallBar() } }
        .findsInLists(model)
        .sheet(isPresented: $model.isShowingConnection) {
            ConnectionSheet().softEdges()
        }
        .onAppear(perform: applyLaunchOptions)
    }

    /// Only while something needs attention; the toolbar glyph shows the healthy state.
    /// Settings has the full status card, and a conversation its own notice.
    private var showsAccessory: Bool {
        model.ringing != nil || (model.needsConnectionNotice && isRootWithoutCard)
    }

    private var isRootWithoutCard: Bool {
        switch model.selectedTab {
        case .settings: false
        case .messages: model.messagesPath.isEmpty
        default: true
        }
    }

    private func applyLaunchOptions() {
        #if DEBUG
        let options = LaunchOptions.current
        // The sample link has no session that would ask.
        if options.isAirplane { Task { await model.controls.ask() } }
        if options.isSample { Task { await model.rows.ask() } }
        switch options.screen {
        case .conversation, .sendLater:
            Task {
                while model.isLoading { try? await Task.sleep(for: .milliseconds(50)) }
                // The index of the sample set, whatever the order of the list.
                let sample = MockData.forCurrentLanguage().threads
                guard sample.indices.contains(options.threadIndex) else { return }
                if let thread = model.threads.first(where: { $0.address == sample[options.threadIndex].address }) { model.showThread(thread.id) }
            }
        case .group:
            Task {
                while model.isLoading { try? await Task.sleep(for: .milliseconds(50)) }
                if let thread = model.threads.first(where: \.isGroup) { model.showThread(thread.id) }
            }
        case .calls:
            model.selectedTab = .calls
            if options.showsDetail, let call = model.calls.first(where: { $0.count > 1 }) ?? model.calls.first { model.callsPath = [call.id] }
        case .dialer, .dialerMatches, .serviceCode: model.selectedTab = .keypad
        case .dialLink: model.ask(.link, [model.contacts.first?.primaryNumber ?? "+16465550188"])
        case .dialText: model.ask(.text, ["+1 646 555 0188", "+49 30 901820", "0912 555 0132"])
        case .inCall, .inCallKeypad, .inCallAway, .inCallTwo, .inCallWaiting, .inCallHeadset: model.startPreviewCall()
        case .contacts, .newContact: model.selectedTab = .contacts
        case .contact:
            model.selectedTab = .contacts
            if let contact = model.contacts.first(where: { $0.phones.count > 1 && !model.recentCalls(for: $0).isEmpty }) { model.contactsPath = [contact.id] }
        case .settings, .controls, .notifications, .sharing, .files, .blocked, .mirror, .privacy, .backup, .bothPhones, .scheduled, .rejectTexts, .ring, .checkup, .soundTest, .report: model.selectedTab = .settings
        case .connection: model.isShowingConnection = true
        default: break
        }
        #endif
    }
}

/// The way back to the call while the app is used during it.
private struct ReturnToCallBar: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide

    var body: some View {
        Button { model.isCallHidden = false } label: {
            HStack(spacing: Spacing.s) {
                Image(systemName: "phone.fill").accessibilityHidden(true)
                Text("Return to Call")
                if let since = model.activeCall?.connectedAt { Text(since, style: .timer).monospacedDigit() }
            }
            .font(.headline)
            .foregroundStyle(.white)
            .frame(maxWidth: isWide ? 360 : .infinity, minHeight: 30)
        }
        .buttonStyle(.glassProminent)
        .buttonBorderShape(.capsule)
        .tint(Palette.callGreen)
        .padding(.horizontal, Spacing.l)
        .padding(.bottom, Spacing.xs)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }
}

/// Line icons: the selection capsule marks the tab, and ink badges stay readable beside them.
private struct TabLabel: View {
    let title: LocalizedStringKey
    let systemImage: String

    var body: some View {
        Label {
            Text(title)
        } icon: {
            Image(systemName: systemImage).environment(\.symbolVariants, .none)
        }
    }
}

/// The connection notice above the tab bar. Switching it off needs iOS 26.1; on 26.0 it
/// stays, and says that the phones are connected. In a wide window, where the tab bar is at the top, it would be as wide as that.
private struct AccessoryModifier: ViewModifier {
    let isShown: Bool
    @Environment(\.isWide) private var isWide

    func body(content: Content) -> some View {
        if isWide {
            content.safeAreaBar(edge: .bottom, spacing: 0) {
                if isShown {
                    RootAccessory()
                        .frame(maxWidth: 480)
                        .frame(height: 52)
                        .glassSurface(in: Capsule(), interactive: true)
                        .padding(.horizontal, Spacing.screen)
                        .padding(.bottom, Spacing.s)
                        .slideTransition()
                }
            }
        } else if #available(iOS 26.1, *) {
            content.tabViewBottomAccessory(isEnabled: isShown) { RootAccessory() }
        } else {
            content.tabViewBottomAccessory { RootAccessory() }
        }
    }
}

private struct RootAccessory: View {
    @Environment(AppModel.self) private var model

    var body: some View { if let ringing = model.ringing { RingingAccessory(call: ringing) } else { ConnectionAccessory() } }
}
