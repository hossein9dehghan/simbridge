import Foundation
import SimBridgeProtocol

/// Debug launch arguments used to open a screen directly for screenshots and UI checks
///. Release builds ignore them.
struct LaunchOptions {
    enum Screen: String {
        case onboarding, howItWorks, permissions, pairing, paired
        case messages, conversation, group, newMessage
        case calls, dialer, dialerMatches, inCall, inCallKeypad, inCallAway, inCallTwo, inCallWaiting, inCallHeadset, dialLink, dialText
        case contacts, contact, newContact, number
        case settings, connection, controls, notifications, sharing, files, blocked, mirror, privacy, backup, bothPhones, scheduled, rejectTexts, ringing, sendLater, ring, checkup, soundTest, report, serviceCode
    }

    var screen: Screen?
    /// Sample content and no link: for screenshots and interface checks.
    var isSample = false
    var isEmpty = false
    /// The sample mode with one conversation of 400 messages.
    var isLong = false
    /// The sample iPhone's contacts are allowed.
    var isBookAsked = false
    var isLoading = false
    var connection: ConnectionState?
    var transport: Transport?
    /// What the sample phone's Wi-Fi suffers from.
    var wifiProblem: WifiProblem?
    var isVPNOn = false
    /// What the sample phone says about call sound.
    var soundProblem: SoundProblem?
    /// `-SBScreen inCall` while the other phone still rings.
    var isDialing = false
    /// Which conversation `-SBScreen conversation` opens (index in the list).
    var threadIndex = 0
    /// What the sample phone lets this iPhone change: "off", "helper" for a helper that does not run, nil for all.
    var controls: String?
    /// The sample phone is in airplane mode.
    var isAirplane = false
    /// `-SBScreen controls` with its question before a restart.
    var isAsking = false
    /// `-SBScreen calls` with one of them open.
    var showsDetail = false
    /// `-SBScreen ringing` without CallKit.
    var ringsInApp = false
    /// Freezes looping and timed effects so screenshots are stable.
    var isStill = false

    #if DEBUG
    /// A pairing code from the environment, for a simulator without a camera. Not in Release builds.
    static let pairingCode = ProcessInfo.processInfo.environment["SB_DEBUG_PAIR_CODE"]

    /// Without CallKit, with the real link: the simulator has no call screen, and its system ends every call.
    /// Incoming calls are answered after three seconds.
    static let isLoopbackCalls = UserDefaults.standard.bool(forKey: "SBLoopbackCalls")

    /// With the former: the real microphone and speaker instead of a tone.
    static let isRealAudio = UserDefaults.standard.bool(forKey: "SBRealAudio")

    /// Unit tests run inside the app; it must not look for a phone meanwhile.
    static let isTesting = ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil
    #endif

    static let current: LaunchOptions = {
        var options = LaunchOptions()
        #if DEBUG
        let defaults = UserDefaults.standard
        options.screen = defaults.string(forKey: "SBScreen").flatMap(Screen.init(rawValue:))
        options.isSample = options.screen != nil || defaults.bool(forKey: "SBSample")
        options.isEmpty = defaults.bool(forKey: "SBEmpty")
        options.isBookAsked = !defaults.bool(forKey: "SBBookOffer")
        options.isLong = defaults.bool(forKey: "SBLong")
        options.isLoading = defaults.bool(forKey: "SBLoading")
        options.isDialing = defaults.bool(forKey: "SBDialing")
        options.threadIndex = defaults.integer(forKey: "SBThread")
        options.isStill = options.screen != nil
        options.connection = switch defaults.string(forKey: "SBConnection") {
        case "connected": .connected
        case "reconnecting": .connecting
        case "disconnected": .disconnected
        case "bluetoothOff": .bluetoothOff
        default: nil
        }
        options.transport = switch defaults.string(forKey: "SBTransport") {
        case "wifi": .wifi
        case "bluetooth": .bluetooth
        default: nil
        }
        options.wifiProblem = switch defaults.string(forKey: "SBWifiProblem") {
        case "notOnWifi": .notOnWifi
        case "notFound": .notFound
        case "unreachable": .unreachable
        case "refused": .refused
        default: nil
        }
        options.isVPNOn = defaults.bool(forKey: "SBVPN")
        options.controls = defaults.string(forKey: "SBControls")
        options.showsDetail = defaults.bool(forKey: "SBDetail")
        options.ringsInApp = defaults.bool(forKey: "SBRingsInApp")
        options.isAirplane = defaults.bool(forKey: "SBAirplane")
        options.isAsking = defaults.bool(forKey: "SBAsking")
        options.soundProblem = defaults.string(forKey: "SBSound").flatMap(SoundProblem.init(rawValue:))
        #endif
        return options
    }()

    var opensOnboarding: Bool {
        switch screen {
        case .onboarding, .howItWorks, .permissions, .pairing, .paired: true
        default: false
        }
    }
}
