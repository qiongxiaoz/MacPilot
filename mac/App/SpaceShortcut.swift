import Carbon.HIToolbox
import CoreGraphics
import Foundation

/// A direction selects one of two Mission Control shortcuts. The phone cannot specify keys.
enum SpaceShortcut: String {
    case left, right

    init?(event: [String:Any], active: String, now: TimeInterval) {
        guard !active.isEmpty, event["device"] as? String == active,
              let sent = event["timestamp"] as? Double, (0...0.35).contains(now - sent),
              let direction = event["direction"] as? String else { return nil }
        self.init(rawValue: direction)
    }

    func send(post: (CGEvent) -> Void) -> Bool {
        let arrow = CGKeyCode(self == .left ? kVK_LeftArrow : kVK_RightArrow)
        guard let down = CGEvent(keyboardEventSource: nil, virtualKey: arrow, keyDown: true),
              let up = CGEvent(keyboardEventSource: nil, virtualKey: arrow, keyDown: false)
              else { return false }
        // Mission Control treats arrow keys as function keys (Control + secondaryFn).
        down.flags = [.maskControl, .maskSecondaryFn]
        up.flags = down.flags
        post(down)
        post(up)
        return true
    }
}
