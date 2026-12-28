// Private, per-connection helper. Only stdout carries audio. Never fall back to system capture.
import AppKit
import CoreAudio
import Security

enum CaptureFailure: Int32, Error {
    case unsupported = 2, noTarget, audio, wrongInput
}

// A single serial IO queue owns the converter. Keep phase and one sample across callbacks.
struct PhonePCM {
    private let rate: Int
    private var next = 0
    private var previous: Float?

    init(format: AudioStreamBasicDescription) throws {
        guard format.mFormatID == kAudioFormatLinearPCM,
              format.mFormatFlags & kAudioFormatFlagIsFloat != 0,
              format.mFormatFlags & kAudioFormatFlagIsBigEndian == 0,
              format.mChannelsPerFrame == 1, format.mBitsPerChannel == 32, format.mBytesPerFrame == 4,
              (8000...192000).contains(format.mSampleRate), format.mSampleRate.rounded() == format.mSampleRate
        else { throw CaptureFailure.audio }
        rate = Int(format.mSampleRate)
    }

    mutating func convert(_ buffer: AudioBuffer, into output: inout [Int16]) -> Int? {
        let frames = Int(buffer.mDataByteSize) / 4
        guard buffer.mNumberChannels == 1, buffer.mDataByteSize % 4 == 0,
              frames * 48000 <= output.count * rate else { return nil }
        let data = buffer.mData?.assumingMemoryBound(to: Float.self)
        var count = 0
        for i in 0..<frames {
            let raw = data?[i] ?? 0
            let sample = raw.isFinite ? min(1, max(-1, raw)) : 0
            let last = previous ?? sample
            while next < 48000 {
                let value = rate == 48000 ? sample : last + (sample - last) * (Float(next) / 48000)
                output[count] = Int16(clamping: Int((value * 32768).rounded())).littleEndian
                count += 1
                next += rate
            }
            previous = sample
            next -= 48000
        }
        return count
    }
}

private enum HAL {
    static let system = AudioObjectID(kAudioObjectSystemObject)

    static func address(_ selector: AudioObjectPropertySelector) -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: selector, mScope: kAudioObjectPropertyScopeGlobal, mElement: 0)
    }

    static func read<T>(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector, _ value: inout T) -> Bool {
        var property = address(selector)
        return withUnsafeMutableBytes(of: &value) { bytes in
            var size = UInt32(bytes.count)
            return AudioObjectGetPropertyData(object, &property, 0, nil, &size, bytes.baseAddress!) == noErr
                && size == bytes.count
        }
    }

    static func string(_ object: AudioObjectID, _ selector: AudioObjectPropertySelector) -> String? {
        var raw: Unmanaged<CFString>?
        guard read(object, selector, &raw) else { return nil }
        return raw?.takeRetainedValue() as String?
    }

    static func checkInput() throws {
        var input: AudioDeviceID = 0
        guard read(system, kAudioHardwarePropertyDefaultInputDevice, &input), input != 0,
              string(input, kAudioDevicePropertyDeviceUID) == "io.github.kisara115522.SkydiveMobile.Mic"
        else { throw CaptureFailure.wrongInput }
    }

    static func processes() throws -> [AudioObjectID] {
        var property = address(kAudioHardwarePropertyProcessObjectList), size: UInt32 = 0
        guard AudioObjectGetPropertyDataSize(system, &property, 0, nil, &size) == noErr else {
            throw CaptureFailure.audio
        }
        guard size.isMultiple(of: 4) else { throw CaptureFailure.audio }
        guard size > 0 else { return [] }
        var list = [AudioObjectID](repeating: 0, count: Int(size) / 4)
        guard AudioObjectGetPropertyData(system, &property, 0, nil, &size, &list) == noErr else {
            throw CaptureFailure.audio
        }
        return Array(list.prefix(Int(size) / 4))
    }
}

struct CodexTarget {
    static let identifier = "com.openai.codex"
    let pid: pid_t
    let bundle: URL

    // Validate the running code, not just a bundle identifier supplied by a process.
    private static func signedBundle(pid: pid_t, identifier: String) -> URL? {
        let attrs = [kSecGuestAttributePid as String: pid] as CFDictionary
        let policy = "anchor apple generic and certificate leaf[subject.OU] = \"2DC432GLL2\" and identifier \"\(identifier)\""
        var code: SecCode?, requirement: SecRequirement?, file: SecStaticCode?, path: CFURL?
        guard pid > 0, SecCodeCopyGuestWithAttributes(nil, attrs, [], &code) == errSecSuccess, let code,
              SecRequirementCreateWithString(policy as CFString, [], &requirement) == errSecSuccess, let requirement,
              SecCodeCheckValidity(code, [], requirement) == errSecSuccess,
              SecCodeCopyStaticCode(code, [], &file) == errSecSuccess, let file,
              SecCodeCopyPath(file, [], &path) == errSecSuccess, let path else { return nil }
        return (path as URL).resolvingSymlinksInPath()
    }

    static func running() throws -> CodexTarget {
        let apps = NSRunningApplication.runningApplications(withBundleIdentifier: identifier)
        guard apps.count == 1, let app = apps.first,
              let bundle = signedBundle(pid: app.processIdentifier, identifier: identifier),
              bundle == app.bundleURL?.resolvingSymlinksInPath() else { throw CaptureFailure.noTarget }
        return CodexTarget(pid: app.processIdentifier, bundle: bundle)
    }

    // Chromium runs its audio, GPU and network services under the same signed helper.
    func allowsHelper(_ path: URL) -> Bool {
        path.path.hasPrefix(bundle.appendingPathComponent("Contents/Frameworks").path + "/")
            && ["Codex (Service).app", "Codex (Aperitif).app", "Codex Helper.app"].contains(path.lastPathComponent)
    }

    static func isAudioService(_ bytes: UnsafeRawBufferPointer) -> Bool {
        // KERN_PROCARGS2 = argc, executable path, padding, argv. Stop before the environment.
        guard bytes.count > 4 else { return false }
        let argc = Int(bytes.loadUnaligned(as: Int32.self))
        guard argc > 0, let end = bytes.dropFirst(4).firstIndex(of: 0) else { return false }
        var args = bytes[end...].drop(while: { $0 == 0 })
        var utility = false, audio = false
        for _ in 0..<argc {
            guard let terminator = args.firstIndex(of: 0) else { return false }
            let arg = args[..<terminator]
            if arg.elementsEqual("--type=utility".utf8) { utility = true }
            if arg.elementsEqual("--utility-sub-type=audio.mojom.AudioService".utf8) { audio = true }
            args = args[(terminator + 1)...]
        }
        return utility && audio
    }

    private static func audioService(pid: pid_t) -> Bool {
        var query: [Int32] = [CTL_KERN, KERN_PROCARGS2, pid]
        var size = 0
        guard sysctl(&query, 3, nil, &size, nil, 0) == 0, (1...1048576).contains(size) else { return false }
        return withUnsafeTemporaryAllocation(of: UInt8.self, capacity: size) { buffer in
            guard sysctl(&query, 3, buffer.baseAddress, &size, nil, 0) == 0 else { return false }
            return isAudioService(UnsafeRawBufferPointer(rebasing: UnsafeRawBufferPointer(buffer).prefix(size)))
        }
    }

    // Only revalidate signatures when the HAL process list changes.
    func selection(from processes: [AudioObjectID]) throws -> [AudioObjectID] {
        let selected = processes.filter { id in
            var process: pid_t = 0
            guard id != 0, HAL.read(id, kAudioProcessPropertyPID, &process) else { return false }
            if process == pid { return true }
            let identifier = "com.openai.codex.helper"
            guard HAL.string(id, kAudioProcessPropertyBundleID) == identifier,
                  let helper = Self.signedBundle(pid: process, identifier: identifier) else { return false }
            return allowsHelper(helper) && Self.audioService(pid: process)
        }
        guard !selected.isEmpty, kill(pid, 0) == 0 else { throw CaptureFailure.noTarget }
        return selected
    }

    @available(macOS 14.2, *)
    static func tap(_ selected: [AudioObjectID]) throws -> CATapDescription {
        guard !selected.isEmpty, !selected.contains(0) else { throw CaptureFailure.noTarget }
        let tap = CATapDescription(monoMixdownOfProcesses: selected)
        tap.name = "MacPilot Codex"
        tap.isPrivate = true
        tap.muteBehavior = .mutedWhenTapped
        if #available(macOS 26, *) { tap.isProcessRestoreEnabled = false }
        guard !tap.isExclusive, tap.processes == selected else { throw CaptureFailure.audio }
        return tap
    }
}

// A full or closed pipe must never block Core Audio (including during shutdown).
final class AudioPipe {
    let queue = DispatchQueue(label: "MacPilot.CodexAudio")
    let stop = DispatchSemaphore(value: 0)
    private let fd: Int32
    private var pcm: PhonePCM
    private var buffer = [Int16](repeating: 0, count: 16384)
    private var active = false
    private var closed = false
    private(set) var failure: CaptureFailure?

    init(format: AudioStreamBasicDescription, fd: Int32 = STDOUT_FILENO) throws {
        self.fd = fd
        pcm = try PhonePCM(format: format)
        let flags = fcntl(fd, F_GETFL)
        guard flags != -1, fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0 else { throw CaptureFailure.audio }
    }

    func ready() throws {
        guard !closed else { return }
        guard write(fd, "READY\n", 6) == 6 else { throw CaptureFailure.audio }
        active = true
    }

    func finish(_ reason: CaptureFailure? = nil) {
        guard !closed else { return }
        closed = true
        active = false
        failure = reason
        stop.signal()
    }

    // Only "quit" or EOF is expected. Fail closed on any other input, even a partial line.
    func watchControl(_ fd: Int32) -> DispatchSourceRead {
        let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        source.setEventHandler { self.finish() }
        source.resume()
        return source
    }

    func receive(_ input: UnsafePointer<AudioBufferList>) {
        guard active else { return }
        guard input.pointee.mNumberBuffers == 1, let count = pcm.convert(input.pointee.mBuffers, into: &buffer),
              buffer.withUnsafeBytes({ write(fd, $0.baseAddress!, count * 2) }) == count * 2 else {
            finish(.audio)
            return
        }
    }
}

@available(macOS 14.2, *)
private enum CodexAudio {
    static func run() throws {
        try HAL.checkInput()
        let app = try CodexTarget.running()
        var processes = try HAL.processes()
        let description = try CodexTarget.tap(app.selection(from: processes))
        var tap: AudioObjectID = 0
        guard AudioHardwareCreateProcessTap(description, &tap) == noErr else { throw CaptureFailure.audio }
        defer { AudioHardwareDestroyProcessTap(tap) }

        // No hardware subdevices. Don't wait for the first audible sound before starting IO.
        let aggregate: [String: Any] = [
            kAudioAggregateDeviceNameKey: "MacPilot Codex",
            kAudioAggregateDeviceUIDKey: UUID().uuidString,
            kAudioAggregateDeviceIsPrivateKey: true,
            kAudioAggregateDeviceTapAutoStartKey: false,
            kAudioAggregateDeviceTapListKey: [[kAudioSubTapUIDKey: description.uuid.uuidString,
                                                kAudioSubTapDriftCompensationKey: true]]
        ]
        var device: AudioDeviceID = 0
        guard AudioHardwareCreateAggregateDevice(aggregate as CFDictionary, &device) == noErr else {
            throw CaptureFailure.audio
        }
        defer { AudioHardwareDestroyAggregateDevice(device) }
        var format = AudioStreamBasicDescription()
        guard HAL.read(tap, kAudioTapPropertyFormat, &format) else { throw CaptureFailure.audio }
        let output = try AudioPipe(format: format)
        let control = output.watchControl(STDIN_FILENO)
        defer { control.cancel() }
        let exitWatch = DispatchSource.makeProcessSource(identifier: app.pid, eventMask: .exit, queue: output.queue)
        exitWatch.setEventHandler { output.finish(.noTarget) }
        exitWatch.resume()
        defer { exitWatch.cancel() }
        var input = HAL.address(kAudioHardwarePropertyDefaultInputDevice)
        let changed: AudioObjectPropertyListenerBlock = { _, _ in output.finish(.wrongInput) }
        guard AudioObjectAddPropertyListenerBlock(HAL.system, &input, output.queue, changed) == noErr else {
            throw CaptureFailure.audio
        }
        defer { AudioObjectRemovePropertyListenerBlock(HAL.system, &input, output.queue, changed) }

        var proc: AudioDeviceIOProcID?
        guard AudioDeviceCreateIOProcIDWithBlock(&proc, device, output.queue, { _, input, _, _, _ in
            output.receive(input)
        }) == noErr, let proc else { throw CaptureFailure.audio }
        defer { AudioDeviceDestroyIOProcID(device, proc) }
        guard AudioDeviceStart(device, proc) == noErr else { throw CaptureFailure.audio }
        defer { AudioDeviceStop(device, proc) }

        // Recheck after the system's first-use permission dialog. Electron may also create
        // its audio service later, when the desktop voice button is pressed.
        var ready = false
        repeat {
            try HAL.checkInput()
            guard kill(app.pid, 0) == 0 else { throw CaptureFailure.noTarget }
            let current = try HAL.processes()
            if !ready || current != processes {
                let selected = try app.selection(from: current)
                if selected != description.processes {
                    description.processes = selected
                    var raw = Unmanaged.passUnretained(description)
                    var address = HAL.address(kAudioTapPropertyDescription)
                    guard AudioObjectSetPropertyData(tap, &address, 0, nil, UInt32(MemoryLayout.size(ofValue: raw)), &raw) == noErr
                    else { throw CaptureFailure.audio }
                }
                processes = current
            }
            if !ready {
                try output.queue.sync { try output.ready() }
                ready = true
            }
        } while output.stop.wait(timeout: .now() + .milliseconds(200)) == .timedOut
        if let failure = output.queue.sync(execute: { output.failure }) { throw failure }
    }
}

#if !CODEX_AUDIO_TESTS
@main struct CodexAudioMain {
    static func main() {
        signal(SIGPIPE, SIG_IGN)
        guard #available(macOS 14.2, *) else { exit(CaptureFailure.unsupported.rawValue) }
        do { try CodexAudio.run() }
        catch let failure as CaptureFailure { exit(failure.rawValue) }
        catch { exit(CaptureFailure.audio.rawValue) }
    }
}
#endif
