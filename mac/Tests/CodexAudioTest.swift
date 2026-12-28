import CoreAudio
import Foundation

@main struct CodexAudioTest {
    static func format(_ rate: Double = 48000) -> AudioStreamBasicDescription {
        AudioStreamBasicDescription(mSampleRate: rate, mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsFloat, mBytesPerPacket: 4, mFramesPerPacket: 1,
            mBytesPerFrame: 4, mChannelsPerFrame: 1, mBitsPerChannel: 32, mReserved: 0)
    }

    static func convert(_ samples: [Float], rate: Double, block: Int) throws -> [Int16] {
        var converter = try PhonePCM(format: format(rate))
        var result = [Int16](), scratch = [Int16](repeating: 0, count: 16384)
        samples.withUnsafeBytes { raw in
            for offset in stride(from: 0, to: samples.count, by: block) {
                let end = min(offset + block, samples.count)
                let input = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32((end - offset) * 4),
                    mData: UnsafeMutableRawPointer(mutating: raw.baseAddress!.advanced(by: offset * 4)))
                let count = converter.convert(input, into: &scratch)!
                result.append(contentsOf: scratch.prefix(count))
            }
        }
        return result
    }

    static func checkPCM() throws {
        let samples: [Float] = [-2, -1, -0.5, 0, 0.5, 1, 2, .nan, .infinity]
        let pcm = try convert(samples, rate: 48000, block: 3)
        precondition(pcm == [-32768, -32768, -16384, 0, 16384, 32767, 32767, 0, 0])
        for rate in [44100, 48000, 96000] {
            let tone = (0..<rate).map { Float(sin(Double($0) * 2 * .pi * 440 / Double(rate))) }
            let output = try convert(tone, rate: Double(rate), block: 127)
            let reference = try convert(tone, rate: Double(rate), block: 1024)
            precondition(output.count == 48000 && output == reference)
            let crossings = zip(output, output.dropFirst()).filter { $0 <= 0 && $1 > 0 }
            precondition(crossings.count == 440)
        }
        var stereo = format()
        stereo.mChannelsPerFrame = 2
        precondition((try? PhonePCM(format: stereo)) == nil)
        precondition((try? PhonePCM(format: format(.nan))) == nil)
        var converter = try PhonePCM(format: format())
        var tiny = [Int16](repeating: 1, count: 2)
        let oversized = AudioBuffer(mNumberChannels: 1, mDataByteSize: 12, mData: nil)
        precondition(converter.convert(oversized, into: &tiny) == nil)
    }

    static func checkPipe() throws {
        let pipe = Pipe()
        let output = try AudioPipe(format: format(), fd: pipe.fileHandleForWriting.fileDescriptor)
        var samples: [Float] = [1, -1]
        try samples.withUnsafeMutableBytes { bytes in
            var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 1,
                mDataByteSize: UInt32(bytes.count), mData: bytes.baseAddress))
            output.receive(&list)
            try output.ready()
            output.receive(&list)
            list.mBuffers.mData = nil
            output.receive(&list)
            let expected = Data("READY\n".utf8) + Data([255,127,0,128,0,0,0,0])
            precondition(pipe.fileHandleForReading.availableData == expected)
            // A stalled reader must stop capture rather than block the audio callback.
            list.mBuffers.mDataByteSize = 4096
            for _ in 0..<256 where output.failure == nil { output.receive(&list) }
            precondition(output.failure == .audio && output.stop.wait(timeout: .now()) == .success)
        }
    }

    static func checkStop() throws {
        for eof in [true, false] {
            let control = Pipe(), pipe = Pipe()
            let output = try AudioPipe(format: format(), fd: pipe.fileHandleForWriting.fileDescriptor)
            let watch = output.watchControl(control.fileHandleForReading.fileDescriptor)
            defer { watch.cancel() }
            if eof { try control.fileHandleForWriting.close() }
            else { try control.fileHandleForWriting.write(contentsOf: Data("quit\n".utf8)) }
            precondition(output.stop.wait(timeout: .now() + 1) == .success)
            try output.queue.sync {
                precondition(output.failure == nil)
                try output.ready() // a late device start cannot reopen the pipe
            }
            try pipe.fileHandleForWriting.close()
            precondition(pipe.fileHandleForReading.availableData.isEmpty)
        }
    }

    static func checkScope() throws {
        let target = CodexTarget(pid: 42, bundle: URL(fileURLWithPath: "/Example.app"))
        let child = target.bundle.appendingPathComponent("Contents/Frameworks/Codex (Service).app")
        precondition(target.allowsHelper(child))
        precondition(!target.allowsHelper(URL(fileURLWithPath: "/Another.app/Contents/Frameworks/Codex (Service).app")))
        precondition(!target.allowsHelper(target.bundle.appendingPathComponent("Contents/Frameworks/Codex (GPU).app")))
        let helper = target.bundle.appendingPathComponent("Contents/Frameworks/Codex (Aperitif).app")
        precondition(target.allowsHelper(helper))
        func role(_ count: UInt8, _ args: String) -> Bool {
            var bytes = Data([count, 0, 0, 0])
            bytes.append(contentsOf: "helper\0\0\0helper\0\(args)\0".utf8)
            return bytes.withUnsafeBytes { CodexTarget.isAudioService($0) }
        }
        let service = "--type=utility\0--utility-sub-type=audio.mojom.AudioService"
        precondition(role(3, service) && !role(2, service)) // Ignore text beyond argc.
        precondition(!role(3, service + ".other") && !role(3, "--type=gpu-process\0flag"))
        precondition(!role(4, service)) // truncated
        if #available(macOS 14.2, *) {
            precondition((try? CodexTarget.tap([])) == nil && (try? CodexTarget.tap([0])) == nil)
            let description = try CodexTarget.tap([17, 23])
            precondition(description.processes == [17, 23] && !description.isExclusive)
            precondition(description.isPrivate && description.isMono && description.muteBehavior == .mutedWhenTapped)
            if #available(macOS 26, *) { precondition(!description.isProcessRestoreEnabled) }
        }
    }

    static func main() throws {
        try checkScope()
        try checkPCM()
        try checkPipe()
        try checkStop()
        print("PASS Codex-only tap settings, PCM, framing, backpressure, quit and EOF. No tap started.")
    }
}
