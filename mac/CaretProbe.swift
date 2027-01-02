import CoreVideo
import Foundation

/// A one-shot hint for the phone keyboard. A blink cannot authorize an edit.
struct CaretProbe {
    struct Hit {
        let request: String
        let x, y: Int
    }

    private struct Tap {
        let request: String
        let x, y: Double
        let time: UInt64
    }

    private struct Change {
        let x, y, width, height, delta: Int
        let time: UInt64
    }

    private var tap: Tap?
    private var previous: [UInt8] = []
    private var edge: Change?
    private var sampledAt: UInt64?

    mutating func command(_ line: String, at now: UInt64) {
        self = CaretProbe()
        let parts = line.split(separator: " ")
        guard parts.count == 4, parts[0] == "caret",
              parts[1].utf8.count == 32, parts[1].utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              let x = Double(parts[2]), let y = Double(parts[3]),
              (0...1).contains(x), (0...1).contains(y) else { return }
        tap = Tap(request: String(parts[1]), x: x, y: y, time: now)
    }

    mutating func sample(_ pixel: CVPixelBuffer, at now: UInt64) -> Hit? {
        guard let tap else { return nil }
        guard now >= tap.time, now - tap.time < 1_550_000_000 else {
            self = CaretProbe()
            return nil
        }
        if let sampledAt, now < sampledAt || now - sampledAt < 75_000_000 { return nil }
        sampledAt = now
        guard CVPixelBufferGetPixelFormatType(pixel) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
              CVPixelBufferLockBaseAddress(pixel, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(pixel, .readOnly) }
        let width = CVPixelBufferGetWidthOfPlane(pixel, 0), height = CVPixelBufferGetHeightOfPlane(pixel, 0)
        guard width <= Int(UInt16.max), height <= Int(UInt16.max) else { return nil }
        let stride = CVPixelBufferGetBytesPerRowOfPlane(pixel, 0)
        guard let base = CVPixelBufferGetBaseAddressOfPlane(pixel, 0)?.assumingMemoryBound(to: UInt8.self) else { return nil }
        let x = Int(tap.x * Double(width)), y = Int(tap.y * Double(height))
        // An empty editor places the insertion point at the start of the line.
        let columns = max(0, x - min(width / 2, 1152))..<min(width, x + 48)
        let rows = max(0, y - 40)..<min(height, y + 40)
        let count = columns.count * rows.count
        let first = previous.count != count
        if first { previous = [UInt8](repeating: 0, count: count) }
        var left = width, right = -1, top = height, bottom = -1, delta = 0, i = 0
        var polarity = 0
        for row in rows {
            let pixels = base.advanced(by: row * stride)
            for column in columns {
                let value = pixels[column]
                let d = Int(value) - Int(previous[i])
                previous[i] = value
                i += 1
                if abs(d) >= 24 {
                    left = min(left, column)
                    right = max(right, column)
                    top = min(top, row)
                    bottom = row
                    delta += d
                    polarity += d.signum()
                }
            }
        }
        guard !first, right >= 0 else { return nil }
        let w = right - left + 1, h = bottom - top + 1
        guard (1...5).contains(w), (7...60).contains(h), h >= 3 * w,
              top > rows.lowerBound, bottom + 1 < rows.upperBound,
              abs(polarity) * 4 >= w * h * 3 else {
            edge = nil
            return nil
        }
        let cx = (left + right) / 2, cy = (top + bottom) / 2
        // Two opposite changes at the same location. Modest brightness drift
        // is OK, but a single edit, broad repaint or moving edge resets the pair.
        if let edge, edge.x == cx, edge.y == cy, edge.width == w, edge.height == h,
           abs(delta + edge.delta) <= abs(edge.delta) / 6,
           now >= edge.time, (180_000_000...930_000_000).contains(now - edge.time) {
            self = CaretProbe()
            return Hit(request: tap.request, x: cx, y: cy)
        }
        edge = Change(x: cx, y: cy, width: w, height: h, delta: delta, time: now)
        return nil
    }
}
