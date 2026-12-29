import AppKit
import ApplicationServices
import Security

/// One confirmed insertion into the focused editor. The host owns
/// permission, device, request expiry and cancellation on session changes.
@MainActor
final class DesktopText {
    struct Scope {
        let codex: Bool
        let otherApps: Bool

        func permits(_ bundle: String) -> Bool {
            switch bundle.lowercased() {
            case "com.openai.codex": return codex
            case "", "com.apple.terminal", "com.googlecode.iterm2", "com.mitchellh.ghostty",
                 "dev.warp.warp-stable", "net.kovidgoyal.kitty", "org.alacritty",
                 "co.zeit.hyper", "com.github.wez.wezterm", "com.apple.loginwindow",
                 "com.apple.securityagent", "com.apple.passwords": return false
            default: return otherApps
            }
        }
    }

    struct Focus: Equatable {
        let display: CGDirectDisplayID
        let pid: pid_t
        let window: AXUIElement
        let field: AXUIElement
        let caret: CFIndex

        func sameEditor(as other: Self) -> Bool {
            pid == other.pid && display == other.display &&
                CFEqual(window, other.window) && CFEqual(field, other.field)
        }

        static func == (lhs: Self, rhs: Self) -> Bool {
            lhs.caret == rhs.caret && lhs.sameEditor(as: rhs)
        }
    }

    private var saved: Focus?
    private let resolve: (CGDirectDisplayID, CGPoint?) -> Focus?
    private var confirmation: Task<Void, Never>?
    private let write: (Focus, String) -> Bool

    init(resolve: @escaping (CGDirectDisplayID, CGPoint?) -> Focus?,
         write: @escaping (Focus, String) -> Bool) {
        self.resolve = resolve
        self.write = write
    }

    convenience init(scope: Scope) {
        self.init(resolve: { Self.focused(on: $0, at: $1, scope: scope) },
                  write: { Self.postText($0, $1, scope: scope) })
    }

    private static func postText(_ target: Focus, _ text: String, scope: Scope) -> Bool {
        // Address the original control directly. Never fall back to global keys
        // or the clipboard if an application ignores an accessibility edit.
        if NSRunningApplication(processIdentifier: target.pid)?.bundleIdentifier != "com.openai.codex" {
            guard scope.otherApps, focused(on: target.display, at: nil, scope: scope) == target else { return false }
            return AXUIElementSetAttributeValue(target.field, kAXSelectedTextAttribute as CFString,
                                                text as CFString) == .success
        }
        // Codex can accept AXSelectedText without changing the editor. Deliver
        // one Unicode payload to the verified process, with no physical shortcut.
        guard let source = CGEventSource(stateID: .privateState),
              let down = CGEvent(keyboardEventSource: source, virtualKey: 0xffff, keyDown: true),
              let up = CGEvent(keyboardEventSource: source, virtualKey: 0xffff, keyDown: false) else { return false }
        let units = Array(text.utf16)
        for event in [down, up] {
            event.flags = []
            event.keyboardSetUnicodeString(stringLength: units.count, unicodeString: units)
        }
        guard focused(on: target.display, at: nil, scope: scope) == target else { return false }
        down.postToPid(target.pid)
        up.postToPid(target.pid)
        return true
    }

    func remember(on display: CGDirectDisplayID, at point: CGPoint? = nil) -> Bool {
        clear()
        saved = resolve(display, point)
        return saved != nil
    }

    func clear() {
        saved = nil
        confirmation?.cancel()
        confirmation = nil
    }

    func insert(_ text: String, on display: CGDirectDisplayID, reply: @escaping (Bool) -> Void) {
        let previous = saved
        clear()
        guard let previous, previous.display == display, Self.valid(text),
              let current = resolve(display, nil), current == previous,
              write(current, text) else { reply(false); return }

        // AX offsets count UTF-16 units. Poll only metadata while Chromium
        // updates its accessibility tree. Never replay an unconfirmed edit.
        let advance = text.utf16.count
        confirmation = Task { [weak self] in
            for delay in [40, 80, 160, 240] {
                try? await Task.sleep(for: .milliseconds(delay))
                guard !Task.isCancelled, let after = self?.resolve(display, nil),
                      after.sameEditor(as: previous) else { break }
                if after.caret != previous.caret {
                    reply(after.caret - previous.caret == advance)
                    return
                }
            }
            reply(false)
        }
    }

    static func valid(_ text: String) -> Bool {
        let scalars = text.unicodeScalars
        return text.utf8.count <= 1024 && scalars.count <= 256 &&
            scalars.contains { !$0.properties.isWhitespace } && !scalars.contains {
                // AppKit reserves this range for arrows, function keys and editing commands.
                if (0xf700...0xf8ff).contains($0.value) { return true }
                switch $0.properties.generalCategory {
                case .control, .lineSeparator, .paragraphSeparator: return true
                default: return false
                }
            }
    }

    private static func signed(_ pid: pid_t) -> Bool {
        let attributes = [kSecGuestAttributePid as String: pid] as CFDictionary
        let policy = "anchor apple generic and certificate leaf[subject.OU] = \"2DC432GLL2\" and identifier \"com.openai.codex\""
        var code: SecCode?, requirement: SecRequirement?
        guard pid > 0, SecCodeCopyGuestWithAttributes(nil, attributes, [], &code) == errSecSuccess, let code,
              SecRequirementCreateWithString(policy as CFString, [], &requirement) == errSecSuccess,
              let requirement else { return false }
        return SecCodeCheckValidity(code, [], requirement) == errSecSuccess
    }

    private static func element(_ source: AXUIElement, _ name: String) -> AXUIElement? {
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(source, name as CFString, &value) == .success,
              let value, CFGetTypeID(value) == AXUIElementGetTypeID() else { return nil }
        return (value as! AXUIElement)
    }

    private static func decode<T>(_ object: AnyObject, _ type: AXValueType, _ output: inout T) -> Bool {
        guard CFGetTypeID(object) == AXValueGetTypeID() else { return false }
        let value = object as! AXValue
        return AXValueGetType(value) == type && withUnsafeMutablePointer(to: &output) {
            AXValueGetValue(value, type, $0)
        }
    }

    // Batch only metadata. Never request the field value or the selected text.
    private static let keys = [kAXRoleAttribute, kAXSubroleAttribute, kAXEnabledAttribute,
                               kAXFocusedAttribute, kAXWindowAttribute, kAXPositionAttribute,
                               kAXSizeAttribute, kAXSelectedTextRangeAttribute]

    static func caret(in values: [AnyObject], window: AXUIElement, bounds: CGRect, at point: CGPoint?,
                      otherApp: Bool = false) -> CFIndex? {
        var subrole = AXError.success, enabled = AXError.success
        var origin = CGPoint.zero, size = CGSize.zero, selection = CFRange()
        // Ordinary Chromium fields report noValue for subrole. AppKit fields
        // report attributeUnsupported. Explicit secure or unknown subroles fail.
        guard values.count == keys.count, let role = values[0] as? String,
              role == kAXTextAreaRole || role == kAXTextFieldRole,
              (decode(values[1], .axError, &subrole) && (subrole == .noValue || (otherApp && subrole == .attributeUnsupported))) ||
                (otherApp && role == kAXTextFieldRole && values[1] as? String == kAXSearchFieldSubrole),
              // A writable native NSTextView may omit AXEnabled. An explicit
              // false or a failed query must still reject the edit.
              values[2] as? Bool == true ||
                (otherApp && role == kAXTextAreaRole && subrole == .attributeUnsupported &&
                 decode(values[2], .axError, &enabled) && enabled == .attributeUnsupported),
              values[3] as? Bool == true,
              CFEqual(values[4], window),
              decode(values[5], .cgPoint, &origin), decode(values[6], .cgSize, &size),
              size.width > 0, size.height > 0,
              decode(values[7], .cfRange, &selection), selection.location >= 0, selection.length == 0
              else { return nil }
        let frame = CGRect(origin: origin, size: size)
        // Allow a little padding around the already focused editor. Never
        // move the click, search for a nearby field or change its selection.
        let hit = frame.insetBy(dx: -6, dy: -6).intersection(bounds)
        guard bounds.contains(frame), point.map(hit.contains) ?? true else { return nil }
        return selection.location
    }

    private static func focused(on display: CGDirectDisplayID, at point: CGPoint?, scope: Scope) -> Focus? {
        let modifiers: CGEventFlags = [.maskShift, .maskCommand, .maskAlternate, .maskControl, .maskSecondaryFn]
        guard AXIsProcessTrusted(), CGDisplayIsActive(display) != 0,
              CGEventSource.flagsState(.combinedSessionState).intersection(modifiers).isEmpty,
              let app = NSWorkspace.shared.frontmostApplication, app.isActive,
              let bundle = app.bundleIdentifier, scope.permits(bundle),
              bundle.lowercased() != "com.openai.codex" || signed(app.processIdentifier) else { return nil }
        let pid = app.processIdentifier
        let root = AXUIElementCreateApplication(pid)
        var owner: pid_t = 0
        var settable = DarwinBoolean(false)
        var info: CFArray?
        // Timeouts are local to each proxy, never applied system-wide.
        guard AXUIElementSetMessagingTimeout(root, 0.08) == .success,
              let window = element(root, kAXFocusedWindowAttribute),
              AXUIElementGetPid(window, &owner) == .success, owner == pid,
              let field = element(root, kAXFocusedUIElementAttribute),
              AXUIElementGetPid(field, &owner) == .success, owner == pid,
              AXUIElementSetMessagingTimeout(field, 0.08) == .success,
              AXUIElementIsAttributeSettable(field, kAXSelectedTextAttribute as CFString, &settable) == .success,
              settable.boolValue,
              AXUIElementCopyMultipleAttributeValues(field, keys as CFArray, [], &info) == .success,
              let values = info as? [AnyObject],
              let position = caret(in: values, window: window, bounds: CGDisplayBounds(display), at: point,
                                   otherApp: bundle.lowercased() != "com.openai.codex"),
              app.isActive, !app.isTerminated, NSWorkspace.shared.frontmostApplication?.processIdentifier == pid,
              CGEventSource.flagsState(.combinedSessionState).intersection(modifiers).isEmpty else { return nil }
        return Focus(display: display, pid: pid, window: window, field: field, caret: position)
    }
}
