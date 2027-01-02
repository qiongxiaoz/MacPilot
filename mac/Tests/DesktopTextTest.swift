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
        let codexOnly = DesktopText.Scope.codexOnly
        let general = DesktopText.Scope.general
        precondition(codexOnly.permits("com.openai.codex") && general.permits("com.openai.codex"))
        precondition(!codexOnly.permits("com.apple.TextEdit"))
        precondition(general.permits("com.apple.TextEdit"))
        precondition(general.permits("com.tencent.xinWeChat") && !codexOnly.permits("com.tencent.xinWeChat"))
        for blocked in ["", "com.apple.Terminal", "com.googlecode.iterm2",
                        "com.mitchellh.ghostty", "com.apple.loginwindow", "com.apple.SecurityAgent",
                        "com.apple.Passwords"] {
            precondition(!general.permits(blocked) && !codexOnly.permits(blocked))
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
        // An editor can be writable without implementing replacement via AXSelectedText.
        let ordinary = DesktopText.delivery(codex: false) { $0 == kAXValueAttribute }
        precondition(ordinary == .unicode)
        precondition(DesktopText.delivery(codex: false) { _ in true } == .selection)
        precondition(DesktopText.delivery(codex: false) { _ in false } == nil)
        precondition(DesktopText.delivery(codex: false) { $0 == kAXSelectedTextAttribute ? nil : true } == nil)
        precondition(DesktopText.delivery(codex: true) { $0 == kAXValueAttribute } == nil)
        precondition(DesktopText.delivery(codex: true) { _ in true } == .unicode)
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
        // A known control that fails verification (including a password
        // field or a selection) must never be treated as a custom canvas.
        precondition(!DesktopText.opaqueContainer(role: kAXTextFieldRole, subrole: kAXSecureTextFieldSubrole))
        precondition(!DesktopText.opaqueContainer(role: kAXTextAreaRole, subrole: nil))
        precondition(!DesktopText.opaqueContainer(role: kAXButtonRole, subrole: nil))
        precondition(!DesktopText.opaqueContainer(role: kAXGroupRole, subrole: kAXSecureTextFieldSubrole))
        precondition(DesktopText.opaqueContainer(role: kAXGroupRole, subrole: nil))
        precondition(DesktopText.opaqueContainer(role: kAXWindowRole, subrole: kAXStandardWindowSubrole))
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
        // A visual hint alone can never start typing. A deliberate manual
        // request is still tied to the window that received the pointer tap.
        let tapped = DesktopText.Window(display: 3, pid: 42, id: 8, frame: display)
        var frontWindow = tapped
        var opaque = true
        var typed = [DesktopText.Key]()
        let manual = DesktopText(resolve: { _, _ in
            .init(window: window, focus: nil, opaque: opaque)
        }, write: { _, _ in preconditionFailure() },
           front: { _, _ in frontWindow },
           post: { pid, key in
               precondition(pid == 42)
               typed.append(key)
               return true
           })
        precondition(!manual.beginLive(tapped, at: inside, manual: false))
        precondition(manual.beginLive(tapped, at: inside, manual: true) && manual.windowOnly)
        manual.press(.text("你好"), on: 3) { precondition($0) }
        manual.press(.text(" "), on: 3) { precondition($0) }
        manual.press(.backspace, on: 3) { precondition($0) }
        frontWindow = .init(display: 3, pid: 42, id: 9, frame: display)
        manual.press(.text("wrong"), on: 3) { precondition(!$0) }
        frontWindow = tapped
        manual.press(.text("stale"), on: 3) { precondition(!$0) }
        precondition(manual.beginLive(tapped, at: inside, manual: true))
        opaque = false
        manual.press(.text("protected"), on: 3) { precondition(!$0) }
        precondition(!manual.beginLive(tapped, at: inside, manual: true))
        precondition(typed == [.text("你好"), .text(" "), .backspace])
        var currentCaret = 5
        var ignore = false
        var keyCount = 0
        let direct = DesktopText(resolve: { id, _ in
            .init(window: window, focus: .init(display: id, pid: 42, window: window,
                                               field: field, caret: currentCaret))
        }, write: { _, _ in preconditionFailure() }, front: { _, _ in tapped }, post: { _, key in
            keyCount += 1
            if !ignore {
                if case let .text(value) = key { currentCaret += value.utf16.count }
                else { currentCaret -= 1 }
            }
            return true
        })
        func apply(_ key: DesktopText.Key) async -> Bool {
            await withCheckedContinuation { done in direct.press(key, on: 3) { done.resume(returning: $0) } }
        }
        precondition(direct.beginLive(tapped, at: inside, manual: false) && !direct.windowOnly)
        let composed = await apply(.text("🙂中文"))
        let erase = await apply(.backspace)
        precondition(composed && erase && keyCount == 2 && currentCaret == 8)
        currentCaret = 0
        let moved = await apply(.text("other"))
        precondition(!moved && keyCount == 2)
        precondition(direct.beginLive(tapped, at: inside, manual: true))
        ignore = true
        let ignored = await apply(.text("ignored"))
        let replay = await apply(.text("late"))
        precondition(!ignored && !replay && keyCount == 3)
        precondition(direct.beginLive(tapped, at: inside, manual: true))
        let forbidden = await apply(.text("oops\n"))
        precondition(!forbidden && keyCount == 3)
        // Some applications report AXFocused on the tapped field but do not
        // return it from the application's AXFocusedUIElement lookup.
        var pointWrites = 0
        var pointField = field
        let hitEditor = DesktopText(resolve: { id, point in
            guard point == inside else { return nil }
            let focus = DesktopText.Focus(display: id, pid: 42, window: window, field: pointField,
                                          caret: 13 + pointWrites, delivery: .unicode)
            return .init(window: window, focus: focus)
        }, write: { target, value in
            precondition(target.field == field && value == "字")
            pointWrites += 1
            return true
        })
        precondition(hitEditor.remember(on: 3, at: inside))
        let pointResult = await withCheckedContinuation { done in
            hitEditor.insert("字", on: 3) { done.resume(returning: $0) }
        }
        precondition(pointResult && pointWrites == 1)
        precondition(hitEditor.remember(on: 3, at: inside))
        pointField = other
        hitEditor.insert("字", on: 3) { precondition(!$0) }
        precondition(pointWrites == 1)
        // A posted click may reach the editor just after the phone's focus probe.
        func delayedFocus(window nextWindow: AXUIElement, cancel: Bool = false, expired: Bool = false) async -> Bool {
            var ready = false
            let resolved = DesktopText.Focus(display: 3, pid: 42, window: nextWindow, field: field,
                                             caret: 13, delivery: .unicode)
            let editor = DesktopText(resolve: { id, point in
                precondition(id == 3 && point == inside)
                defer { ready = true }
                return .init(window: ready ? nextWindow : window, focus: ready ? resolved : nil)
            }, write: { _, _ in preconditionFailure("Focus probes may not type") })
            defer { editor.clear() }
            return await withCheckedContinuation { done in
                let deadline = ProcessInfo.processInfo.systemUptime + (expired ? -1 : 0.8)
                editor.rememberTap(on: 3, at: inside, until: deadline) {
                    done.resume(returning: $0)
                }
                if cancel { editor.clear() }
            }
        }
        let settled = await delayedFocus(window: window)
        let switched = await delayedFocus(window: other)
        let cancelled = await delayedFocus(window: window, cancel: true)
        let expired = await delayedFocus(window: window, expired: true)
        precondition(settled && !switched && !cancelled && !expired)

        var compatible = original
        compatible.delivery = .unicode
        var delivered = false
        let unicodeEditor = DesktopText(resolve: { _, _ in
            let position = delivered ? 15 : 13
            let focus = DesktopText.Focus(display: 3, pid: 42, window: window, field: field,
                                          caret: position, delivery: .unicode)
            return .init(window: window, focus: focus)
        }, write: { focus, text in
            precondition(!delivered && focus == compatible && text == "草稿")
            delivered = true
            return true
        })
        precondition(unicodeEditor.remember(on: 3, at: inside))
        let confirmed = await withCheckedContinuation { done in
            unicodeEditor.insert("草稿", on: 3) { done.resume(returning: $0) }
        }
        precondition(confirmed && delivered)
        unicodeEditor.insert("草稿", on: 3) { precondition(!$0) }
        var current: DesktopText.Focus? = original
        var writes = [String]()
        let target = DesktopText(resolve: { id, point in
            precondition(id == 3 && (point == nil || point == inside))
            return current.map { .init(window: $0.window, focus: $0) }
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
            .init(display: 3, pid: 42, window: window, field: field, caret: 14),
            .init(display: 3, pid: 42, window: window, field: field, caret: 13, delivery: .unicode)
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
