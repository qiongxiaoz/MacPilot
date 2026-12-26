import Foundation
import SystemConfiguration

/// Keep the selected adapter across DHCP changes. Never fall back to another adapter.
struct LANInterface: Identifiable, Equatable {
    let id: String
    let label: String
    let address: String

    static func choices(_ addresses: [String: Set<String>], names: [String: String]) -> [Self] {
        addresses.keys.sorted().flatMap { device -> [Self] in
            guard device.hasPrefix("en"), let all = addresses[device] else { return [] }
            let valid = all.filter { text in
                var ip = in_addr()
                guard inet_pton(AF_INET, text, &ip) == 1 else { return false }
                let n = UInt32(bigEndian: ip.s_addr)
                return n >> 24 == 10 || n >> 20 == 0xac1 || n >> 16 == 0xc0a8
            }
            return valid.sorted().map { ip in
                // Multiple IP aliases on one interface require an explicit address.
                Self(id: valid.count == 1 ? device : device + "@" + ip,
                     label: names[device] ?? device, address: ip)
            }
        }
    }

    static func current() -> [Self] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let head else { return [] }
        defer { freeifaddrs(head) }
        var addresses = [String: Set<String>]()
        var cursor: UnsafeMutablePointer<ifaddrs>? = head
        while let item = cursor?.pointee {
            cursor = item.ifa_next
            guard let addr = item.ifa_addr, Int32(addr.pointee.sa_family) == AF_INET,
                  item.ifa_flags & UInt32(IFF_UP) != 0 else { continue }
            let device = String(cString: item.ifa_name)
            var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard getnameinfo(addr, socklen_t(addr.pointee.sa_len), &buf, socklen_t(buf.count),
                              nil, 0, NI_NUMERICHOST) == 0 else { continue }
            addresses[device, default: []].insert(String(cString: buf))
        }
        var names = [String: String]()
        for adapter in SCNetworkInterfaceCopyAll() as? [SCNetworkInterface] ?? [] {
            guard let device = SCNetworkInterfaceGetBSDName(adapter) as String? else { continue }
            names[device] = SCNetworkInterfaceGetLocalizedDisplayName(adapter) as String?
        }
        return choices(addresses, names: names)
    }

    static func resolve(_ selection: String, in available: [Self]) -> Self? {
        if selection.isEmpty { return available.count == 1 ? available.first : nil }
        return available.first { $0.id == selection }
    }
}
