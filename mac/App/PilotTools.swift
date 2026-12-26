import AppKit
import AudioToolbox
import CoreAudio

/// Dispatch only after HostModel authorizes the operation on a live paired session.
@MainActor
final class PilotTools {
    typealias Reply = @MainActor ([String: Any]) -> Void
    typealias Runner = @Sendable (Command) throws -> String
    private let runner: Runner
    private let clipboard: NSPasteboard.Name
    private var applications: [String: NSRunningApplication] = [:]
    private var shortcuts: [String: UUID] = [:]

    init(clipboard: NSPasteboard.Name = .general, runner: @escaping Runner = { try $0.execute() }) {
        self.clipboard = clipboard
        self.runner = runner
    }

    func perform(action: String, value: String, reply: @escaping Reply) {
        switch action {
        case "processes":
            Task {
                do {
                    let samples = try await Task.detached(priority: .utility) { [runner] in
                        try ProcessSample.parse(runner(.processes), uid: getuid())
                    }.value
                    guard !samples.isEmpty else { reply(["error": "processes"]); return }
                    reply(["processes": processList(samples)])
                } catch { reply(["error": "processes"]) }
            }
        case "quit":
            // Retain the original application object. Never target a recycled PID.
            guard let app = applications.removeValue(forKey: value),
                  Self.canQuit(app), NSWorkspace.shared.runningApplications.contains(app),
                  app.terminate() else { reply(["error": "quit"]); return }
            reply(["ok": true]) // Request delivered. An app may still ask the user to save.
        case "readClip", "writeClip":
            Task {
                let result = await Task.detached(priority: .userInitiated) { [clipboard] in
                    Self.transferText(action: action, value: value, name: clipboard)
                }.value
                switch result {
                case .success(let text): reply(action == "readClip" ? ["text": text] : ["ok": true])
                case .failure(let error): reply(["error": error.rawValue])
                }
            }
        case "mute", "unmute", "volume":
            Task {
                let ok = await Task.detached(priority: .userInitiated) {
                    Self.setOutput(action: action, value: value)
                }.value
                if ok { reply(["ok": true]) } else { reply(["error": "volume"]) }
            }
        case "shortcuts", "shortcut":
            let target = shortcuts[value]
            guard action == "shortcuts" || target != nil else { reply(["error": "shortcut"]); return }
            Task {
                do {
                    let items = try await Task.detached(priority: .utility) { [runner] in
                        try Self.parseShortcuts(runner(.list))
                    }.value
                    if action == "shortcuts" {
                        shortcuts.removeAll()
                        let rows: [[String: String]] = items.map { item in
                            let key = UUID().uuidString
                            shortcuts[key] = item.id
                            return ["id": key, "name": item.name]
                        }
                        reply(["shortcuts": rows])
                    } else if let target, items.contains(where: { $0.id == target }) {
                        // Recheck the folder immediately before execution. Never run a supplied name.
                        _ = try await Task.detached(priority: .userInitiated) { [runner] in
                            try runner(.run(target))
                        }.value
                        reply(["ok": true])
                    } else { reply(["error": "shortcut"]) }
                } catch ToolFailure.timeout { reply(["error": "timeout"]) }
                catch { reply(["error": action]) }
            }
        default: reply(["error": "invalid"])
        }
    }

    private static func canQuit(_ app: NSRunningApplication) -> Bool {
        guard let bundle = app.bundleIdentifier else { return false }
        return app.activationPolicy == .regular && !app.isTerminated && app.isFinishedLaunching
            && app.processIdentifier != getpid() && bundle != Bundle.main.bundleIdentifier
            && bundle != "com.apple.finder"
    }

    private func processList(_ samples: [ProcessSample]) -> [[String: Any]] {
        var gui = [pid_t: NSRunningApplication]()
        for app in NSWorkspace.shared.runningApplications where app.activationPolicy == .regular {
            gui[app.processIdentifier] = app
        }
        var next = [String: NSRunningApplication]()
        // Keep graphical apps visible even on a heavily loaded workstation.
        let sorted = samples.sorted { lhs, rhs in
            let l = gui[lhs.pid] != nil, r = gui[rhs.pid] != nil
            if l != r { return l }
            return lhs.cpu == rhs.cpu ? lhs.rss > rhs.rss : lhs.cpu > rhs.cpu
        }
        let rows: [[String: Any]] = sorted.prefix(800).map { sample in
            let app = gui[sample.pid]
            var key = UUID().uuidString
            if let app, Self.canQuit(app) {
                if let old = applications.first(where: { $0.value.isEqual(app) }) { key = old.key }
                next[key] = app
            }
            let name = app?.localizedName ?? sample.name
            return ["id": key, "pid": Int(sample.pid), "name": String(name.prefix(72)),
                    "cpu": sample.cpu, "rss": sample.rss, "canQuit": next[key] != nil]
        }
        applications = next
        return rows
    }

    struct ProcessSample: Sendable {
        let pid: pid_t
        let name: String
        let cpu: Double
        let rss: Int

        static func parse(_ output: String, uid: uid_t) -> [Self] {
            output.split(whereSeparator: \.isNewline).compactMap { line in
                let fields = line.split(maxSplits: 4, whereSeparator: \.isWhitespace)
                guard fields.count == 5, let pid = pid_t(fields[0]), pid > 0,
                      uid_t(fields[1]) == uid, let cpu = Double(fields[2]), cpu.isFinite, cpu >= 0,
                      let kb = Int(fields[3]), kb >= 0, kb <= Int.max / 1024 else { return nil }
                let name = fields[4].trimmingCharacters(in: .whitespaces)
                return Self(pid: pid, name: name, cpu: cpu, rss: kb * 1024)
            }
        }
    }

    private enum ToolFailure: String, Error { case noText, size, clipboard, timeout, command }

    nonisolated private static func transferText(action: String, value: String, name: NSPasteboard.Name)
        -> Result<String, ToolFailure> {
        let board = NSPasteboard(name: name)
        if action == "readClip" {
            guard let text = board.string(forType: .string), !text.isEmpty else { return .failure(.noText) }
            return text.utf8.count <= 16_384 ? .success(text) : .failure(.size)
        }
        guard !value.isEmpty else { return .failure(.noText) }
        guard value.utf8.count <= 16_384 else { return .failure(.size) }
        board.clearContents()
        return board.setString(value, forType: .string) ? .success(value) : .failure(.clipboard)
    }

    nonisolated private static func setOutput(action: String, value: String) -> Bool {
        var address = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var device = AudioObjectID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout.size(ofValue: device))
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address,
                                         0, nil, &size, &device) == noErr, device != kAudioObjectUnknown
        else { return false }
        address.mScope = kAudioDevicePropertyScopeOutput
        if action == "volume" {
            guard let percent = Int(value), (0...100).contains(percent) else { return false }
            address.mSelector = kAudioHardwareServiceDeviceProperty_VirtualMainVolume
            var scalar = Float32(percent) / 100
            return AudioObjectSetPropertyData(device, &address, 0, nil, UInt32(MemoryLayout<Float32>.size),
                                              &scalar) == noErr
        }
        address.mSelector = kAudioDevicePropertyMute
        var muted: UInt32 = action == "mute" ? 1 : 0
        return AudioObjectSetPropertyData(device, &address, 0, nil, UInt32(MemoryLayout<UInt32>.size),
                                          &muted) == noErr
    }

    nonisolated static func parseShortcuts(_ output: String) throws -> [(id: UUID, name: String)] {
        // shortcuts list --show-identifiers prints one "Name (UUID)" per line.
        try output.split(whereSeparator: \.isNewline).prefix(256).map { line in
            guard line.last == ")", let bracket = line.lastIndex(of: "("),
                  let id = UUID(uuidString: String(line[line.index(after: bracket)...].dropLast()))
            else { throw ToolFailure.command }
            let name = line[..<bracket].trimmingCharacters(in: .whitespaces)
            guard !name.isEmpty else { throw ToolFailure.command }
            return (id, String(name.prefix(128)))
        }
    }

    enum Command: Sendable {
        case processes, list, run(UUID)

        func execute() throws -> String {
            let process = Process()
            let timeout: Double
            let pipe = Pipe()
            process.standardOutput = pipe
            switch self {
            case .processes:
                process.executableURL = URL(fileURLWithPath: "/bin/ps")
                process.arguments = ["-x", "-U", String(getuid()), "-o", "pid=,uid=,pcpu=,rss=,ucomm="]
                process.environment = ["LC_ALL": "C"]
                timeout = 4
            case .list:
                process.executableURL = URL(fileURLWithPath: "/usr/bin/shortcuts")
                process.arguments = ["list", "--folder-name", "MacPilot", "--show-identifiers"]
                timeout = 4
            case .run(let id):
                process.executableURL = URL(fileURLWithPath: "/usr/bin/shortcuts")
                process.arguments = ["run", id.uuidString]
                process.standardOutput = FileHandle.nullDevice
                timeout = 19
            }
            process.standardInput = FileHandle.nullDevice
            process.standardError = FileHandle.nullDevice
            try process.run()
            let deadline = DispatchTime.now() + timeout
            let stop = DispatchWorkItem { if process.isRunning { process.terminate() } }
            DispatchQueue.global().asyncAfter(deadline: deadline, execute: stop)
            defer { stop.cancel() }
            var data = Data()
            if process.standardOutput is Pipe {
                while let chunk = try pipe.fileHandleForReading.read(upToCount: 16_384), !chunk.isEmpty {
                    guard data.count + chunk.count <= 1_048_576 else {
                        if process.isRunning { process.terminate() }
                        throw ToolFailure.command
                    }
                    data.append(chunk)
                }
            }
            process.waitUntilExit()
            if DispatchTime.now() >= deadline { throw ToolFailure.timeout }
            guard process.terminationStatus == 0 else { throw ToolFailure.command }
            return String(decoding: data, as: UTF8.self)
        }
    }
}
