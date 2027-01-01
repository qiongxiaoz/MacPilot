import Foundation

/// The host owns the grants. Only a new host snapshot can change a phone's status.
struct DirectGrants {
    let devices:Set<String>
    let remaining:Int
    let failed:Bool
    let loginGranted:Set<String>
    private let loginKeys:[String:String]

    struct LoginChange:Equatable {
        let id:String
        fileprivate let fingerprint:String?
        var grant:Bool {fingerprint != nil}
    }

    private static func validHex(_ value:String,length:Int) -> Bool {
        value.utf8.count == length && value.allSatisfy { "0123456789abcdef".contains($0) }
    }

    init?(_ message:[String:Any]) {
        guard let ids=message["devices"] as? [String],
              ids.allSatisfy({Self.validHex($0,length:16)}),
              let remaining=message["remaining"] as? Int, remaining>=0 else {return nil}
        self.devices=Set(ids)
        self.remaining=remaining
        self.failed=message["failed"] as? Bool ?? false
        let grants=message["loginGranted"] as? [String]
        self.loginGranted=Set(grants ?? []).intersection(devices)
        let keys=message["loginKeys"] as? [String:String] ?? [:]
        self.loginKeys=grants == nil ? [:] : keys.filter { Self.validHex($0.value,length:64) }
    }

    func command(for id:String,grant:Bool,paired:[String],enabled:Bool,locked:Bool) -> String? {
        guard !locked, Self.validHex(id,length:16), paired.filter({$0 == id}).count == 1,
              grant != devices.contains(id) else {return nil}
        if grant && (!enabled || remaining==0) {return nil}
        return (grant ? "p2p-grant " : "p2p-revoke ")+id
    }

    func loginChange(for id:String,paired:[String],enabled:Bool,locked:Bool) -> LoginChange? {
        guard !locked, devices.contains(id), paired.filter({$0 == id}).count == 1 else {return nil}
        if loginGranted.contains(id) {return LoginChange(id:id,fingerprint:nil)}
        guard enabled, let fingerprint=loginKeys[id] else {return nil}
        return LoginChange(id:id,fingerprint:fingerprint)
    }

    func loginCommand(_ change:LoginChange,authenticated:Bool,paired:[String],enabled:Bool,locked:Bool) -> String? {
        guard change == loginChange(for:change.id,paired:paired,enabled:enabled,locked:locked) else {return nil}
        guard let fingerprint=change.fingerprint else {return "login-revoke "+change.id}
        guard authenticated else {return nil}
        return "login-grant "+change.id+" "+fingerprint
    }
}

struct DirectSettings {
    enum State:String {
        case off, missingCredential, waiting, online, connected, error
    }
    enum Route:String {
        case lan, v6, v4, tcp, simultaneous="tcp-so", publicTCP="public-tcp"
        var label:String {
            switch self {
            case .lan:return "LAN"
            case .v6:return "IPv6 · UDP"
            case .v4:return "IPv4 · UDP"
            case .tcp, .publicTCP:return "TCP"
            case .simultaneous:return "TCP SO"
            }
        }
    }
    let address:String
    private(set) var state:State
    private(set) var route:Route?
    private(set) var stats:String?
    var command:String {#"{"p2p":"\#(address)"}"#}

    private static let credentialFile = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent("Library/Application Support/MacPilot/Direct/directory.auth")

    init(enabled:Bool=false, address:String="", credential:URL=credentialFile) {
        // Only check file metadata here. The transport reads and verifies the secret.
        guard enabled else {self.address="";state = .off;return}
        guard let origin=Self.origin(address) else {self.address="";state = .error;return}
        guard let info=try? FileManager.default.attributesOfItem(atPath:credential.path),
              info[.type] as? FileAttributeType == .typeRegular,
              (info[.ownerAccountID] as? NSNumber)?.uint32Value == geteuid(),
              let mode=info[.posixPermissions] as? Int, mode == 0o600 || mode == 0o400,
              let bytes=info[.size] as? Int, bytes > 0 else {
            self.address=""
            state = .missingCredential
            return
        }
        self.address=origin
        state = .waiting
    }

    mutating func update(_ status:String, route:String?, stats:String?=nil) {
        guard !address.isEmpty, let next=State(rawValue:status), next != .missingCredential else {return}
        state=next
        self.route=next == .connected ? route.flatMap(Route.init(rawValue:)) : nil
        let format = #"^[0-9.]+s · RTT [0-9]+±[0-9]+ms · (?:probe loss )?[0-9]+% · ↑[0-9.]+ ↓[0-9.]+ Mbps$"#
        if next == .connected, let stats, stats.utf8.count <= 110,
           stats.range(of:format,options:.regularExpression) != nil {
            self.stats=stats
        } else {self.stats=nil}
    }

    // Keep the same bare HTTPS origin on both devices. Never persist an invitation,
    // URL credentials, a path, or query parameters as a discovery address.
    static func origin(_ input:String) -> String? {
        let value = input.trimmingCharacters(in:.whitespacesAndNewlines)
        guard value.utf8.count <= 260, value.utf8.allSatisfy({$0 < 128}) else {return nil}
        let normalized=value.lowercased()
        let pattern = #"^https://(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$"#
        return normalized.range(of:pattern, options:.regularExpression) == nil ? nil : normalized
    }
}
