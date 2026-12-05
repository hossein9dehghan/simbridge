import SimBridgeLink
import SimBridgeProtocol
import SwiftUI

extension ActiveCall {
    /// Where the sound goes, how good that is, and why it moved: what is known, and no more.
    func wayText(_ route: Transport) -> Text {
        guard let way = soundWay, (way.kind == .tcp) == (route == .wifi) else { return Text(route.title) }
        if way.isWeak { return Text("Wi‑Fi and Bluetooth are both weak") }
        if way.isDoubled { return Text("Wi‑Fi and Bluetooth together") }
        let isWifi = route == .wifi
        if way.level <= .weak { return Text(isWifi ? "Wi‑Fi, weak" : "Bluetooth, weak") }
        switch way.reason {
        case .otherWeak, .otherStalled, .bothWeak: return Text(isWifi ? "Moved to Wi‑Fi: Bluetooth weak" : "Moved to Bluetooth: Wi‑Fi weak")
        case .otherLost: return Text(isWifi ? "Moved to Wi‑Fi: Bluetooth lost" : "Moved to Bluetooth: Wi‑Fi lost")
        case .first, .onlyWay, .better:
            if way.level == .strong { return Text(isWifi ? "Wi‑Fi, strong" : "Bluetooth, strong") }
            return Text(isWifi ? "Wi‑Fi, fair" : "Bluetooth, fair")
        }
    }
}
