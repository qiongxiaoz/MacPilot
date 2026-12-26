import Foundation

@main
struct MacPilotTest {
    @MainActor static func main() throws {
        let pilot = MacPilot()
        let first = pilot.snapshot()
        Thread.sleep(forTimeInterval: 0.25)
        let second = pilot.snapshot()
        for key in ["memory", "disk", "cpu", "battery"] {
            let n = second[key] as! Int
            precondition((0...100).contains(n) || (key == "battery" && n == -1))
        }
        func ids(_ response: [String: Any]) -> Set<String> {
            let apps = response["apps"] as! [[String: Any]]
            precondition(!apps.isEmpty)
            let keys = apps.map { $0["id"] as! String }
            precondition(keys.allSatisfy { UUID(uuidString: $0) != nil })
            precondition(Set(keys).count == keys.count)
            return Set(keys)
        }
        precondition(!ids(first).isDisjoint(with: ids(second)))
        precondition(JSONSerialization.isValidJSONObject(second))
        var rejected = false
        pilot.open("/Applications/Example.app") { rejected = !$0 }
        precondition(rejected)
        print("PASS MacPilot metrics, stable catalog and unknown app rejection")
    }
}
