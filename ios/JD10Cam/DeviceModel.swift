import UIKit

/// Marketing name of the device for the NDI® source name ("iPhone 12 Pro", "iPad Pro 11 M4").
/// iOS no longer exposes the user-assigned device name, so the model is used (editable in the app).
enum DeviceModel {
    static var identifier: String {
        var info = utsname()
        uname(&info)
        return withUnsafeBytes(of: &info.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
    }

    static var name: String { names[identifier] ?? "\(UIDevice.current.model) \(identifier)" }

    /// "iPhone 12 Pro" -> "IPHONE-12-PRO" (the machine part of "MACHINE (source)").
    static func machineName(from name: String) -> String {
        name.uppercased().replacingOccurrences(of: "[^A-Z0-9]+", with: "-", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: "-"))
    }

    private static let names: [String: String] = [
        "iPhone13,1": "iPhone 12 mini", "iPhone13,2": "iPhone 12", "iPhone13,3": "iPhone 12 Pro",
        "iPhone13,4": "iPhone 12 Pro Max", "iPhone14,4": "iPhone 13 mini", "iPhone14,5": "iPhone 13",
        "iPhone14,2": "iPhone 13 Pro", "iPhone14,3": "iPhone 13 Pro Max", "iPhone14,6": "iPhone SE 3",
        "iPhone14,7": "iPhone 14", "iPhone14,8": "iPhone 14 Plus", "iPhone15,2": "iPhone 14 Pro",
        "iPhone15,3": "iPhone 14 Pro Max", "iPhone15,4": "iPhone 15", "iPhone15,5": "iPhone 15 Plus",
        "iPhone16,1": "iPhone 15 Pro", "iPhone16,2": "iPhone 15 Pro Max", "iPhone17,3": "iPhone 16",
        "iPhone17,4": "iPhone 16 Plus", "iPhone17,1": "iPhone 16 Pro", "iPhone17,2": "iPhone 16 Pro Max",
        "iPhone17,5": "iPhone 16e", "iPhone18,3": "iPhone 17", "iPhone18,1": "iPhone 17 Pro",
        "iPhone18,2": "iPhone 17 Pro Max", "iPhone18,4": "iPhone Air",
        "iPad16,3": "iPad Pro 11 M4", "iPad16,4": "iPad Pro 11 M4", "iPad16,5": "iPad Pro 13 M4",
        "iPad16,6": "iPad Pro 13 M4", "iPad14,8": "iPad Air 11 M2", "iPad14,9": "iPad Air 11 M2",
        "iPad14,10": "iPad Air 13 M2", "iPad14,11": "iPad Air 13 M2", "iPad13,18": "iPad 10",
        "iPad13,19": "iPad 10", "iPad16,1": "iPad mini A17 Pro", "iPad16,2": "iPad mini A17 Pro",
    ]
}
