#if DEBUG
import Foundation
import SimBridgeProtocol

/// The settings of the sample phone. They change when they are asked to; a restart changes nothing.
final class SampleControls {
    nonisolated init() {}

    private var values: [SBControlItem.Control: Int32] = [
        .airplaneMode: 0, .mobileData: 1, .dataSim: 1, .dataRoaming: 0, .wifi: 1, .doNotDisturb: 0, .soundMode: 2, .ringVolume: 9, .flashlight: 1,
        .batterySaver: 0, .location: 1, .screen: 1, .media: 1, .networkMode1: 5, .networkMode2: 4,
    ]

    /// As `-SBControls` and `-SBAirplane` say.
    func answer(_ request: SBControlRequest, look: String?, isAirplane: Bool) -> SBControlState {
        var state = SBControlState()
        state.allowed = look != "off"
        guard state.allowed else { return state }
        if isAirplane, values[.airplaneMode] == 0, request.action == .get { values[.airplaneMode] = 1 }
        if request.action == .set, values[request.control] != nil, request.control != .media { values[request.control] = request.value }
        let own: Set<SBControlItem.Control> = [.flashlight, .media, .ringVolume, .soundMode]
        state.items = PhoneControls.Control.allCases.map { control in
            var item = SBControlItem()
            item.control = control.message
            item.known = values[control.message] != nil
            item.value = values[control.message] ?? 0
            item.most = control == .ringVolume ? 15 : 0
            if control == .networkMode1 || control == .networkMode2 { item.options = [5, 4, 3, 2] }
            if look == "helper", !own.contains(control.message) { item.reason = .needsHelper }
            return item
        }
        return state
    }
}
#endif
