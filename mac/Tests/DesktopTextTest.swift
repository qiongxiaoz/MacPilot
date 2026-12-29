import ApplicationServices
import Foundation

/// All AX references are inert identity tokens. No window queries or real edits.
@main struct DesktopTextTest {
    @MainActor static func main() async {
        for invalid in ["", " \u{3000}", "a\nb", "x\r", "\t", "abc\0", "a\u{85}", "a\u{7F}",
                        "x\u{2028}y", "z\u{2029}", "\u{f700}", "\u{f728}", String(repeating: "好", count: 257)] {
            precondition(!DesktopText.valid(invalid))
        }
        precondition(DesktopText.valid("请解释一下 👩‍💻"))
        precondition(DesktopText.valid(String(repeating: "😀", count: 256)))
        let codexOnly = DesktopText.Scope(codex: true, otherApps: false)
        let general = DesktopText.Scope(codex: false, otherApps: true)
        precondition(!codexOnly.permits("com.apple.TextEdit"))
        precondition(general.permits("com.apple.TextEdit"))
        for blocked in ["", "com.openai.codex", "com.apple.Terminal", "com.googlecode.iterm2",
                        "com.mitchellh.ghostty", "com.apple.loginwindow"] {
            precondition(!general.permits(blocked))
        }

        let window = AXUIElementCreateApplication(101)
        let field = AXUIElementCreateApplication(102)
        let other = AXUIElementCreateApplication(103)
        var none = AXError.noValue, timeout = AXError.cannotComplete
        var origin = CGPoint(x: -750, y: 420), size = CGSize(width: 640, height: 68)
        var range = CFRange(location: 13, length: 0)
        let display = CGRect(x: -800, y: -80, width: 800, height: 600)
        let inside = CGPoint(x: -720, y: 452)
        let metadata: [AnyObject] = [
            kAXTextAreaRole as NSString, AXValueCreate(.axError, &none)!, kCFBooleanTrue, kCFBooleanTrue,
            window, AXValueCreate(.cgPoint, &origin)!, AXValueCreate(.cgSize, &size)!, AXValueCreate(.cfRange, &range)!
        ]
        func read(_ values: [AnyObject], at point: CGPoint? = nil, otherApp: Bool = false) -> Int? {
            DesktopText.caret(in: values, window: window, bounds: display, at: point, otherApp: otherApp)
        }
        precondition(read(metadata) == 13 && read(metadata, at: inside) == 13)
        var native = metadata
        var absent = AXError.attributeUnsupported
        native[0] = kAXTextFieldRole as NSString
        native[1] = AXValueCreate(.axError, &absent)!
        precondition(read(native, otherApp: true) == 13)
        precondition(read(native, at: CGPoint(x: -753, y: 451), otherApp: true) == 13)
        precondition(read(native, at: CGPoint(x: -762, y: 451), otherApp: true) == nil)
        native[1] = kAXSearchFieldSubrole as NSString
        precondition(read(native) == nil)
        precondition(read(native, otherApp: true) == 13)
        native[1] = kAXSecureTextFieldSubrole as NSString
        precondition(read(native, otherApp: true) == nil)
        var area = metadata
        area[1] = AXValueCreate(.axError, &absent)!
        area[2] = AXValueCreate(.axError, &absent)!
        precondition(read(area) == nil)
        precondition(read(area, otherApp: true) == 13)
        area[2] = kCFBooleanFalse
        precondition(read(area, otherApp: true) == nil)
        precondition(read(metadata, at: CGPoint(x: -100, y: 430)) == nil)
        precondition(read(Array(metadata.dropLast())) == nil)
        func reject(_ index: Int, _ value: AnyObject) {
            var changed = metadata
            changed[index] = value
            precondition(read(changed) == nil)
        }
        reject(0, "AXWebArea" as NSString)
        reject(0, "AXGroup" as NSString)
        reject(1, kAXSecureTextFieldSubrole as NSString)
        reject(1, kAXSearchFieldSubrole as NSString)
        reject(1, AXValueCreate(.axError, &timeout)!)
        reject(2, kCFBooleanFalse)
        reject(3, kCFBooleanFalse)
        reject(4, other)
        origin.x = -610 // partly on another display
        reject(5, AXValueCreate(.cgPoint, &origin)!)
        size.width = 0
        reject(6, AXValueCreate(.cgSize, &size)!)
        range.length = 1
        reject(7, AXValueCreate(.cfRange, &range)!)

        let original = DesktopText.Focus(display: 3, pid: 42, window: window, field: field, caret: 13)
        var current: DesktopText.Focus? = original
        var writes = [String]()
        let target = DesktopText(resolve: { id, point in
            precondition(id == 3 && (point == nil || point == inside))
            return current
        }, write: { focus, text in
            precondition(focus == original)
            writes.append(text)
            return text != "failure"
        })
        func rejected(_ text: String, on display: CGDirectDisplayID = 3) {
            var response: Bool?
            target.insert(text, on: display) { response = $0 }
            precondition(response == false)
        }
        let changes: [DesktopText.Focus?] = [
            nil,
            .init(display: 4, pid: 42, window: window, field: field, caret: 13),
            .init(display: 3, pid: 70, window: window, field: field, caret: 13),
            .init(display: 3, pid: 42, window: other, field: field, caret: 13),
            .init(display: 3, pid: 42, window: window, field: other, caret: 13),
            .init(display: 3, pid: 42, window: window, field: field, caret: 14)
        ]
        for change in changes {
            precondition(target.remember(on: 3, at: inside))
            current = change
            rejected("probe")
            current = original
            rejected("probe")
        }
        precondition(target.remember(on: 3))
        target.clear()
        rejected("probe")
        precondition(target.remember(on: 3))
        rejected("probe", on: 4)
        precondition(target.remember(on: 3))
        rejected("line\n")
        precondition(writes.isEmpty)
        precondition(target.remember(on: 3))
        rejected("failure")
        rejected("retry")

        func verify(_ text: String, after: DesktopText.Focus?, success: Bool, cancel: Bool = false) async {
            current = original
            precondition(target.remember(on: 3))
            let count = writes.count
            let result = await withCheckedContinuation { continuation in
                target.insert(text, on: 3) { continuation.resume(returning: $0) }
                if cancel { target.clear() }
                current = after
            }
            precondition(result == success && writes.count == count + 1)
            rejected("repeat")
        }
        // The editor can acknowledge the request while leaving the draft unchanged.
        await verify("ignored", after: original, success: false)
        let end = DesktopText.Focus(display: 3, pid: 42, window: window, field: field, caret: 17)
        await verify("你好👋", after: end, success: true)
        await verify("partial", after: end, success: false)
        await verify("lost", after: nil, success: false)
        await verify("next", after: .init(display: 3, pid: 42, window: window, field: other, caret: 17), success: false)
        await verify("stop", after: end, success: false, cancel: true)
        print("PASS desktop focus, one-shot writes, UTF-16 caret confirmation, cancellation and silent failures.")
    }
}
