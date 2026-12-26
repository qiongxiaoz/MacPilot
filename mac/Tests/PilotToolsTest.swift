import AppKit

@main
struct PilotToolsTest {
    @MainActor static func main() async throws {
        let uid = getuid()
        let sample = """
            220 \(uid) 123.4 1007 A helper
            221 \(uid + 1)  2.0  30 Another account
            222 \(uid) NaN 0 Nonfinite CPU
            223 \(uid) 0.1 9223372036854775807 Overflow
            invalid row
        """
        let rows = PilotTools.ProcessSample.parse(sample, uid: uid)
        precondition(rows.count == 1 && rows[0].cpu == 123.4 && rows[0].rss == 1007 * 1024)
        precondition(rows[0].name == "A helper")

        let uuid = UUID()
        let fixture = "My task (work) (\(uuid.uuidString))\n"
        let items = try PilotTools.parseShortcuts(fixture)
        precondition(items.count == 1 && items[0].id == uuid && items[0].name == "My task (work)")
        precondition((try? PilotTools.parseShortcuts("name (not-uuid)")) == nil)
        let privateBoard = NSPasteboard.withUniqueName()
        defer { privateBoard.releaseGlobally() }
        let pilot = PilotTools(clipboard: privateBoard.name) { command in
            switch command {
            case .list: return fixture
            case .run(let supplied):
                precondition(supplied == uuid)
                return ""
            case .processes: return "2147483647 \(uid) 1.0 8 Fixture only"
            }
        }

        func send(_ action: String, _ value: String = "") async -> [String: Any] {
            await withCheckedContinuation { continuation in
                pilot.perform(action: action, value: value) { continuation.resume(returning: $0) }
            }
        }

        let processes = await send("processes")["processes"] as! [[String: Any]]
        let item = processes[0]
        precondition(item["canQuit"] as? Bool == false && item["rss"] as? Int == 8192)
        let badQuit = await send("quit", item["id"] as! String)
        precondition(badQuit["error"] as? String == "quit")
        let rawID = await send("shortcut", uuid.uuidString)
        precondition(rawID["error"] as? String == "shortcut")
        let shortcuts = await send("shortcuts")["shortcuts"] as! [[String: String]]
        let handle = shortcuts[0]["id"]!
        precondition(UUID(uuidString: handle) != nil && handle != uuid.uuidString)
        let ran = await send("shortcut", handle)
        precondition(ran["ok"] as? Bool == true)
        _ = await send("shortcuts")
        let stale = await send("shortcut", handle)
        precondition(stale["error"] as? String == "shortcut")

        let payload = String(repeating: "😀", count: 4096)
        let wrote = await send("writeClip", payload)
        precondition(wrote["ok"] as? Bool == true)
        let tooLarge = await send("writeClip", payload + "x")
        precondition(tooLarge["error"] as? String == "size")
        let read = await send("readClip")
        precondition(read["text"] as? String == payload)
        privateBoard.clearContents()
        privateBoard.setString(payload + "x", forType: .string)
        let oversize = await send("readClip")
        precondition(oversize["error"] as? String == "size")
        privateBoard.clearContents()
        let blank = await send("readClip")
        precondition(blank["error"] as? String == "noText")
        let invalid = await send("unknown")
        precondition(invalid["error"] as? String == "invalid")
        print("PASS user process filtering, quit guard, shortcut handles and isolated UTF-8 clipboard")
    }
}
