import Foundation

/// Numbers that must be dialled on a phone itself (calls.md). The Android phone knows its network's numbers and refuses
/// them too; this is the part the iPhone can know.
nonisolated enum EmergencyNumbers {
    /// What GSM phones treat as an emergency call everywhere or without a SIM, except 118: a directory service in places.
    /// Why a number cannot be called, or nil. The Android phone checks again.
    static func problem(with number: String) -> CallCenter.Problem? {
        // Codes run in the network (call forwarding, balance); they are not calls. Commas would send tones.
        if number.contains(where: { "*#".contains($0) }) { return .serviceCode }
        if number.contains(where: { ",;".contains($0) || $0.isLetter }) { return .invalidNumber }
        if !(1...20).contains(AddressMatcher.digits(number).count) { return .invalidNumber }
        return contains(number) ? .emergency : nil
    }

    private static let everywhere: Set<String> = ["112", "911", "999", "000", "08", "110", "119"]

    private static let regional: [String: Set<String>] = [
        "IR": ["110", "115", "125"], "GB": ["111"], "NZ": ["111"], "AU": ["106"], "IN": ["100", "101", "102", "108"],
        "FR": ["15", "17", "18", "114"], "IT": ["113", "115", "118"], "ES": ["061", "091", "062"], "CH": ["117", "118", "144"],
        "AT": ["122", "133", "144"], "TR": ["155", "156"], "RU": ["101", "102", "103"], "BR": ["190", "192", "193"],
        "CN": ["120", "122"], "JP": ["118"], "KR": ["113"], "AE": ["998", "997"], "SA": ["997", "998"], "IQ": ["104", "115", "122"],
        "AF": ["102", "119"], "PK": ["15", "115", "1122"], "ZA": ["10111", "10177"], "MX": ["066"], "AR": ["100", "101", "107"],
    ]

    static func contains(_ number: String, region: String? = Locale.current.region?.identifier) -> Bool {
        let text = AddressMatcher.cleaned(number)
        guard !text.contains("*"), !text.contains("#") else { return false }
        let digits = AddressMatcher.digits(text)
        return everywhere.contains(digits) || region.flatMap { regional[$0] }?.contains(digits) == true
    }
}
