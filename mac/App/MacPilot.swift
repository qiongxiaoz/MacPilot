import AppKit
import IOKit.ps

/// Only opaque identifiers issued by this instance can be opened by the phone.
@MainActor
final class MacPilot {
    private struct Entry {
        let id: String
        let url: URL
        let bundleID: String
        let name: String
    }

    private var installed = [URL: Entry]()
    private var catalog = [String: Entry]()
    private var scanned = Date.distantPast
    private var previousCPU: (total: UInt64, idle: UInt64)?
    private let workspace = NSWorkspace.shared

    private func scan() {
        guard Date().timeIntervalSince(scanned) > 30 else { return }
        let files = FileManager.default
        var found = [URL: Entry]()
        let roots = ["/Applications", "/System/Applications", NSHomeDirectory() + "/Applications"]
        for root in roots {
            let base = URL(fileURLWithPath: root, isDirectory: true)
            for folder in [base, base.appendingPathComponent("Utilities")] {
                let urls = try? files.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.isSymbolicLinkKey],
                                                          options: [.skipsHiddenFiles])
                for url in urls ?? [] where url.pathExtension.lowercased() == "app" {
                    guard (try? url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink) == false,
                          let bundle = Bundle(url: url), let key = bundle.bundleIdentifier,
                          bundle.object(forInfoDictionaryKey: "CFBundlePackageType") as? String == "APPL",
                          (bundle.object(forInfoDictionaryKey: "LSBackgroundOnly") as? Bool) != true
                    else { continue }
                    let name = files.displayName(atPath: url.path)
                    let label = name.hasSuffix(".app") ? String(name.dropLast(4)) : name
                    let path = url.standardizedFileURL
                    let id = installed[path].flatMap { $0.bundleID == key ? $0.id : nil } ?? UUID().uuidString
                    found[path] = Entry(id: id, url: path, bundleID: key, name: label)
                }
            }
        }
        installed = found
        scanned = Date()
    }

    private func applications() -> [[String: Any]] {
        scan()
        var next = [String: Entry]()
        var running = Set<String>()
        var items = [[String: Any]]()
        func add(_ item: Entry, live: Bool, active: Bool) {
            guard items.count < 800, !running.contains(item.bundleID) else { return }
            running.insert(item.bundleID)
            next[item.id] = item
            items.append(["id": item.id, "name": String(item.name.prefix(72)),
                          "running": live, "active": active])
        }
        for app in workspace.runningApplications where app.activationPolicy == .regular && !app.isTerminated {
            guard let url = app.bundleURL?.standardizedFileURL, let key = app.bundleIdentifier,
                  let label = app.localizedName else { continue }
            let id = installed[url]?.id ?? catalog.values.first(where: { $0.url == url })?.id ?? UUID().uuidString
            add(Entry(id: id, url: url, bundleID: key, name: label), live: true, active: app.isActive)
        }
        for item in installed.values { add(item, live: false, active: false) }
        catalog = next
        return items
    }

    func open(_ id: String, completion: @escaping @MainActor (Bool) -> Void) {
        guard let item = catalog[id] else { completion(false); return }
        if let app = workspace.runningApplications.first(where: {
            $0.bundleIdentifier == item.bundleID && $0.bundleURL?.standardizedFileURL == item.url && !$0.isTerminated && $0.activationPolicy == .regular
        }) {
            completion(app.isActive || app.activate(options: [.activateAllWindows]))
            return
        }
        // Never relaunch an arbitrary bundle seen only in the running list.
        guard installed[item.url]?.bundleID == item.bundleID,
              item.url.resolvingSymlinksInPath().path == item.url.path,
              Bundle(url: item.url)?.bundleIdentifier == item.bundleID else { completion(false); return }
        let config = NSWorkspace.OpenConfiguration()
        config.activates = true
        config.createsNewApplicationInstance = false
        workspace.openApplication(at: item.url, configuration: config) { app, error in
            let success = app != nil && error == nil
            Task { @MainActor in completion(success) }
        }
    }

    private func cpu() -> Int {
        var stats = host_cpu_load_info()
        var length = mach_msg_type_number_t(MemoryLayout.size(ofValue: stats) / MemoryLayout<integer_t>.size)
        let host = mach_host_self()
        defer { mach_port_deallocate(mach_task_self_, host) }
        let result = withUnsafeMutablePointer(to: &stats) { ptr in
            ptr.withMemoryRebound(to: integer_t.self, capacity: Int(length)) {
                host_statistics(host, HOST_CPU_LOAD_INFO, $0, &length)
            }
        }
        guard result == KERN_SUCCESS else { return -1 }
        let t = stats.cpu_ticks
        let total = UInt64(t.0) + UInt64(t.1) + UInt64(t.2) + UInt64(t.3)
        let idle = UInt64(t.2)
        defer { previousCPU = (total, idle) }
        guard let before = previousCPU, total > before.total, idle >= before.idle else { return -1 }
        return max(0, 100 - Int((idle - before.idle) * 100 / (total - before.total)))
    }

    private func memory() -> Int {
        var stats = vm_statistics64()
        var length = mach_msg_type_number_t(MemoryLayout.size(ofValue: stats) / MemoryLayout<integer_t>.size)
        let host = mach_host_self()
        defer { mach_port_deallocate(mach_task_self_, host) }
        let result = withUnsafeMutablePointer(to: &stats) { ptr in
            ptr.withMemoryRebound(to: integer_t.self, capacity: Int(length)) {
                host_statistics64(host, HOST_VM_INFO64, $0, &length)
            }
        }
        guard result == KERN_SUCCESS else { return -1 }
        let pages = Int64(stats.active_count) + Int64(stats.wire_count) + Int64(stats.compressor_page_count)
        return min(100, Int(100 * pages * Int64(vm_kernel_page_size) / Int64(ProcessInfo.processInfo.physicalMemory)))
    }

    private func battery() -> Int {
        guard let info = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
              let list = IOPSCopyPowerSourcesList(info)?.takeRetainedValue() as? [CFTypeRef] else { return -1 }
        for source in list {
            guard let values = IOPSGetPowerSourceDescription(info, source)?.takeUnretainedValue() as? [String: Any],
                  values[kIOPSTypeKey] as? String == kIOPSInternalBatteryType,
                  let now = values[kIOPSCurrentCapacityKey] as? Int,
                  let max = values[kIOPSMaxCapacityKey] as? Int, max > 0 else { continue }
            return 100 * now / max
        }
        return -1
    }

    func snapshot() -> [String: Any] {
        let disk = try? URL(fileURLWithPath: NSHomeDirectory()).resourceValues(
            forKeys: [.volumeTotalCapacityKey, .volumeAvailableCapacityKey])
        let total = disk?.volumeTotalCapacity ?? 0
        let available = disk?.volumeAvailableCapacity ?? -1
        let used = total > 0 && available >= 0 ? 100 - available * 100 / total : -1
        return ["apps": applications(), "cpu": cpu(), "memory": memory(), "disk": used,
                "battery": battery(), "host": Host.current().localizedName ?? "Mac"]
    }
}
