import Foundation

@main struct LANInterfaceTest {
    static func main() {
        let dual = LANInterface.choices([
            "en0": ["192.168.1.8", "169.254.1.1", "172.32.0.1", "invalid"],
            "en7": ["172.31.4.7"], "utun3": ["10.1.2.3"], "en9": ["100.80.1.2"]
        ], names: ["en0": "Wi-Fi"])
        precondition(dual.count == 2 && dual.first?.label == "Wi-Fi")
        precondition(LANInterface.resolve("", in: dual) == nil)
        precondition(LANInterface.resolve("en0", in: dual)?.address == "192.168.1.8")
        precondition(LANInterface.resolve("en0", in: [dual[1]]) == nil)
        let renew = LANInterface.choices(["en0": ["10.20.0.8"]], names: [:])
        precondition(LANInterface.resolve("en0", in: renew)?.address == "10.20.0.8")
        precondition(LANInterface.resolve("", in: renew) == renew.first)
        let aliases = LANInterface.choices(["en0": ["172.16.1.2", "10.0.0.1"]], names: [:])
        precondition(aliases.count == 2 && aliases[0].id != aliases[1].id)
        precondition(LANInterface.resolve("en0", in: aliases) == nil)
        precondition(LANInterface.resolve("", in: []) == nil)
        print("PASS LAN selection, device loss, DHCP, aliases and private IPv4 filtering")
    }
}
