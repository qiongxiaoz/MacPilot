import CoreVideo
import Foundation

@main
struct CaretProbeTest {
    static let request = "0123456789abcdef0123456789abcdef"
    static let start = "caret \(request) 0.5 0.5"

    static func image(x: Int = 501, y: Int = 202, width: Int = 1, height: Int = 17,
                      ink: UInt8 = 30, background: UInt8 = 210) -> CVPixelBuffer {
        var result: CVPixelBuffer?
        precondition(CVPixelBufferCreate(nil, 1000, 420, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                         nil, &result) == kCVReturnSuccess)
        let pixel = result!
        precondition(CVPixelBufferLockBaseAddress(pixel, []) == kCVReturnSuccess)
        defer { CVPixelBufferUnlockBaseAddress(pixel, []) }
        let rows = CVPixelBufferGetBaseAddressOfPlane(pixel, 0)!
        let stride = CVPixelBufferGetBytesPerRowOfPlane(pixel, 0)
        memset(rows, Int32(background), 420 * stride)
        for row in y..<(y + height) {
            memset(rows + row * stride + x, Int32(ink), width)
        }
        return pixel
    }

    static func check(_ test: Bool, _ line: Int = #line) {
        if !test { print("FAILED caret test at line \(line)"); exit(1) }
    }

    static func main() {
        let paper = image(height: 0), cursor = image()
        var probe = CaretProbe()
        probe.command(start, at: 0)
        check(probe.sample(cursor, at: 0) == nil)
        check(probe.sample(paper, at: 400_000_000) == nil)
        let hit = probe.sample(cursor, at: 900_000_000)
        check(hit?.request == request && hit?.x == 501 && hit?.y == 210)
        let header = Data([0, 0, 0, 36, 0, 0, 0, 0, 0, 0, 0, 77, 2])
        check(hit?.record(at: 77) == header + Data(request.utf8) + Data([1, 245, 0, 210]))
        check(probe.sample(paper, at: 1_400_000_000) == nil)
        // Clicking in the middle of an empty line places its caret at the leading edge.
        let leading = image(x: 70, y: 186, width: 2, ink: 205, background: 42)
        let dark = image(height: 0, background: 42)
        probe.command(start, at: 0)
        check(probe.sample(dark, at: 0) == nil)
        check(probe.sample(leading, at: 210_000_000) == nil)
        check(probe.sample(leading, at: 410_000_000) == nil)
        let left = probe.sample(dark, at: 710_000_000)
        check(left?.x == 70 && left?.y == 194)
        // The same caret can vary slightly in luminance after compositing.
        probe.command(start, at: 0)
        check(probe.sample(cursor, at: 0) == nil)
        check(probe.sample(paper, at: 320_000_000) == nil)
        check(probe.sample(image(ink: 34), at: 840_000_000)?.x == 501)
        // A static caret, a one-way edit, changes on another line, an animated
        // button, a horizontal selection and a tall separator are not blinks.
        for candidate in [paper, image(width: 16, height: 16), image(width: 24, height: 1),
                          image(height: 98), image(y: 71), image(x: 721), image(y: 239), image(height: 3)] {
            probe.command(start, at: 0)
            check(probe.sample(paper, at: 0) == nil)
            check(probe.sample(candidate, at: 470_000_000) == nil)
            check(probe.sample(candidate, at: 800_000_000) == nil)
            check(probe.sample(paper, at: 980_000_000) == nil)
        }
        // Short flashes and slow fades must not be interpreted as a typing caret.
        for end: UInt64 in [300_000_000, 1_490_000_000] {
            probe.command(start, at: 0)
            check(probe.sample(cursor, at: 0) == nil)
            check(probe.sample(paper, at: 200_000_000) == nil)
            check(probe.sample(cursor, at: end) == nil)
        }
        for cancel in ["caret-cancel", "caret bad 0.5 0.5", "caret \(request) nan 0.5",
                       "caret \(request) -1 0.5", "caret \(request.uppercased()) 0.5 0.5", start] {
            probe.command(start, at: 0)
            check(probe.sample(cursor, at: 0) == nil)
            check(probe.sample(paper, at: 420_000_000) == nil)
            probe.command(cancel, at: 470_000_000)
            check(probe.sample(cursor, at: 990_000_000) == nil)
        }
        probe.command(start, at: 0)
        check(probe.sample(cursor, at: 0) == nil)
        check(probe.sample(paper, at: 800_000_000) == nil)
        check(probe.sample(cursor, at: 1_550_000_000) == nil)
        print("PASS local caret detection on synthetic NV12 frames")
    }
}
