import AppKit
import ApplicationServices
import Carbon.HIToolbox
import Security

/// One confirmed insertion into the focused editor. The host owns
/// permission, device, request expiry and cancellation on session changes.
@MainActor
final class DesktopText {
    // The single host permission is checked before creating an editor.
    // Legacy phone UIs only ask the user for input in Codex.
    enum Scope {
        case codexOnly, general

        func permits(_ bundle: String) -> Bool {
            switch bundle.lowercased() {
            case "com.openai.codex": return true
            case "", "com.apple.terminal", "com.googlecode.iterm2", "com.mitchellh.ghostty",
                 "dev.warp.warp-stable", "net.kovidgoyal.kitty", "org.alacritty",
                 "co.zeit.hyper", "com.github.wez.wezterm", "com.apple.loginwindow",
                 "com.apple.securityagent", "com.apple.passwords": return false
            default: return self == .general
            }
        }
    }

    enum Delivery { case selection, unicode }

    static func delivery(codex: Bool, writable: (String) -> Bool?) -> Delivery? {
        guard let canReplace = writable(kAXSelectedTextAttribute) else { return nil }
        if canReplace { return codex ? .unicode : .selection }
        // Query only the capability. Never read or replace the entire AXValue.
        guard !codex, writable(kAXValueAttribute) == true else { return nil }
        return .unicode
    }

    struct Focus: Equatable {
        let display: CGDirectDisplayID
        let pid: pid_t
        let window: AXUIElement
        let field: AXUIElement
        let caret: CFIndex
        var delivery: Delivery = .selection
        // The point is a lookup hint, never part of the editor's identity.
        var hitPoint: CGPoint?

        func sameEditor(as other: Self) -> Bool {
            pid == other.pid && display == other.display &&
                CFEqual(window, other.window) && CFEqual(field, other.field)
        }

        static func == (lhs: Self, rhs: Self) -> Bool {
            lhs.caret == rhs.caret && lhs.delivery == rhs.delivery && lhs.sameEditor(as: rhs)
        }
    }

    struct Probe {
        let window: AXUIElement
        let focus: Focus?
        var opaque = false
    }

    struct Window: Equatable {
        let display: CGDirectDisplayID
        let pid: pid_t
        let id: CGWindowID
        let frame: CGRect
    }

    enum Key: Equatable { case text(String), backspace }

    private var saved: Focus?
    private var live: (window: Window, point: CGPoint)?
    var windowOnly: Bool { live != nil && saved == nil }
    private let front: (CGDirectDisplayID, CGPoint) -> Window?
    private let post: (pid_t, Key) -> Bool
    private let resolve: (CGDirectDisplayID, CGPoint?) -> Probe?
    private var pending: Task<Void, Never>?
    private let write: (Focus, String) -> Bool

    init(resolve: @escaping (CGDirectDisplayID, CGPoint?) -> Probe?,
         write: @escaping (Focus, String) -> Bool,
         front: @escaping (CGDirectDisplayID, CGPoint) -> Window? = { _, _ in nil },
         post: @escaping (pid_t, Key) -> Bool = { _, _ in false }) {
        self.resolve = resolve
        self.write = write
        self.front = front
        self.post = post
    }

    convenience init(scope: Scope) {
        self.init(resolve: { Self.focused(on: $0, at: $1, scope: scope) },
                  write: { Self.postText($0, $1, scope: scope) },
                  front: { Self.window(on: $0, at: $1) },
                  post: { Self.sendKey($1, to: $0) })
    }

    // Bind to the front window, not just the process. Never look for a
    // different window behind it, or read a window title or editor content.
    static func window(on display: CGDirectDisplayID, at point: CGPoint, receivingTap: Bool = false) -> Window? {
        guard CGDisplayIsActive(display) != 0, CGDisplayBounds(display).contains(point),
              !IsSecureEventInputEnabled(), let app = NSWorkspace.shared.frontmostApplication,
              app.isActive, let bundle = app.bundleIdentifier, Scope.general.permits(bundle),
              let windows = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements],
                                                       kCGNullWindowID) as? [[String: Any]] else { return nil }
        for row in windows {
            guard row[kCGWindowLayer as String] as? Int == 0,
                  let id = row[kCGWindowNumber as String] as? CGWindowID,
                  let owner = row[kCGWindowOwnerPID as String] as? pid_t,
                  let bounds = row[kCGWindowBounds as String] as? [String: Any],
                  let frame = CGRect(dictionaryRepresentation: bounds as CFDictionary),
                  !frame.isEmpty, (row[kCGWindowAlpha as String] as? Double ?? 1) > 0 else { continue }
            if receivingTap ? frame.contains(point) : owner == app.processIdentifier {
                guard frame.contains(point) else { return nil }
                return Window(display: display, pid: owner, id: id, frame: frame)
            }
            if frame.contains(point) { return nil }
        }
        return nil
    }

    func suggestsKeyboard(_ target: Window, at point: CGPoint) -> Bool {
        resolve(target.display, point)?.opaque == true && front(target.display, point) == target
    }

    func beginLive(_ target: Window, at point: CGPoint, manual: Bool) -> Bool {
        let previous = saved
        clear()
        guard let probe = resolve(target.display, point),
              front(target.display, point) == target else { return false }
        if let focus = probe.focus {
            guard focus.pid == target.pid, focus.display == target.display,
                  previous == nil || previous == focus else { return false }
            saved = focus
        } else if !manual || previous != nil || !probe.opaque { return false }
        live = (target, point)
        return true
    }

    func press(_ key: Key, on display: CGDirectDisplayID, reply: @escaping (Bool) -> Void) {
        if case let .text(value) = key, !Self.valid(value, allowSpace: true) {
            clear(); reply(false); return
        }
        guard pending == nil, let session = live, session.window.display == display,
              let probe = resolve(display, session.point), probe.focus == saved,
              saved != nil || probe.opaque, front(display, session.point) == session.window
            else { clear(); reply(false); return }
        if key == .backspace && saved?.caret == 0 { reply(true); return }
        guard post(session.window.pid, key) else { clear(); reply(false); return }
        // In manual window mode this only acknowledges dispatch. Never
        // manufacture an AX caret or retry an unconfirmed keystroke.
        guard let before = saved else { reply(true); return }
        pending = Task { [weak self] in
            for delay in [15, 35, 70, 140, 230] {
                try? await Task.sleep(for: .milliseconds(delay))
                guard !Task.isCancelled, let self,
                      let after = self.resolve(display, session.point)?.focus,
                      after.sameEditor(as: before), before.delivery == after.delivery else { break }
                if before.caret == after.caret { continue }
                let correct: Bool
                switch key {
                case .text(let text): correct = after.caret - before.caret == text.utf16.count
                case .backspace: correct = after.caret < before.caret
                }
                guard correct else { break }
                self.pending = nil
                self.saved = after
                reply(true)
                return
            }
            if !Task.isCancelled { self?.clear() }
            reply(false)
        }
    }

    private static func sendKey(_ key: Key, to pid: pid_t) -> Bool {
        guard let source = CGEventSource(stateID: .privateState) else { return false }
        let code: CGKeyCode = key == .backspace ? 51 : 0xffff
        guard let down = CGEvent(keyboardEventSource: source, virtualKey: code, keyDown: true),
              let up = CGEvent(keyboardEventSource: source, virtualKey: code, keyDown: false) else { return false }
        down.flags = []; up.flags = []
        if case let .text(text) = key {
            let units = Array(text.utf16)
            down.keyboardSetUnicodeString(stringLength: units.count, unicodeString: units)
            up.keyboardSetUnicodeString(stringLength: units.count, unicodeString: units)
        }
        guard !IsSecureEventInputEnabled(), NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else {
            return false
        }
        down.postToPid(pid)
        up.postToPid(pid)
        return true
    }

    private static func postText(_ target: Focus, _ text: String, scope: Scope) -> Bool {
        // Address the original control directly. Never fall back to global keys
        // or the clipboard if an application ignores an accessibility edit.
        if target.delivery == .selection {
            guard scope == .general, focused(on: target.display, at: target.hitPoint, scope: scope)?.focus == target else { return false }
            return AXUIElementSetAttributeValue(target.field, kAXSelectedTextAttribute as CFString,
                                                text as CFString) == .success
        }
        // Decide before writing. Codex can silently ignore AXSelectedText, and
        // some other editors lack the setter. Never retry an unconfirmed edit.
        guard focused(on: target.display, at: target.hitPoint, scope: scope)?.focus == target else { return false }
        return sendKey(.text(text), to: target.pid)
    }

    func remember(on display: CGDirectDisplayID, at point: CGPoint? = nil) -> Bool {
        clear()
        saved = resolve(display, point)?.focus
        saved?.hitPoint = point
        return saved != nil
    }

    func rememberTap(on display: CGDirectDisplayID, at point: CGPoint, until deadline: TimeInterval,
                     reply: @escaping (Bool) -> Void) {
        clear()
        guard let first = resolve(display, point), ProcessInfo.processInfo.systemUptime < deadline
            else { reply(false); return }
        if let focus = first.focus { saved = focus; saved?.hitPoint = point; reply(true); return }
        // A click and the phone's probe can arrive together. Check the same
        // point again without replaying the click or following a window change.
        pending = Task { [weak self] in
            for delay in [80, 140] {
                try? await Task.sleep(for: .milliseconds(delay))
                guard !Task.isCancelled, ProcessInfo.processInfo.systemUptime < deadline,
                      let next = self?.resolve(display, point), CFEqual(first.window, next.window),
                      ProcessInfo.processInfo.systemUptime < deadline else { break }
                if let focus = next.focus {
                    self?.saved = focus
                    self?.saved?.hitPoint = point
                    reply(true)
                    return
                }
            }
            reply(false)
        }
    }

    func clear() {
        live = nil
        saved = nil
        pending?.cancel()
        pending = nil
    }

    func insert(_ text: String, on display: CGDirectDisplayID, reply: @escaping (Bool) -> Void) {
        let previous = saved
        clear()
        guard let previous, previous.display == display, Self.valid(text),
              resolve(display, previous.hitPoint)?.focus == previous,
              write(previous, text) else { reply(false); return }

        // AX offsets count UTF-16 units. Poll only metadata while Chromium
        // updates its accessibility tree. Never replay an unconfirmed edit.
        let advance = text.utf16.count
        pending = Task { [weak self] in
            for delay in [40, 80, 160, 240] {
                try? await Task.sleep(for: .milliseconds(delay))
                guard !Task.isCancelled, let after = self?.resolve(display, previous.hitPoint)?.focus,
                      after.sameEditor(as: previous) else { break }
                if after.caret != previous.caret {
                    reply(after.caret - previous.caret == advance)
                    return
                }
            }
            reply(false)
        }
    }

    static func valid(_ text: String, allowSpace: Bool = false) -> Bool {
        let scalars = text.unicodeScalars
        return text.utf8.count <= 1024 && scalars.count <= 256 &&
            !text.isEmpty && (allowSpace || scalars.contains { !$0.properties.isWhitespace }) && !scalars.contains {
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

    // A known editor that failed verification is never a window-mode
    // candidate. These roles only describe containers without editor metadata.
    static func opaqueContainer(role: String, subrole: String?) -> Bool {
        guard subrole == nil || subrole == "AXUnknown" ||
                (role == kAXWindowRole && subrole == kAXStandardWindowSubrole) else { return false }
        return [kAXApplicationRole, kAXWindowRole, kAXGroupRole, kAXScrollAreaRole,
                kAXSplitGroupRole, "AXLayoutArea", "AXUnknown"].contains(role)
    }

    private static func metadata(_ element: AXUIElement, _ key: String) -> (AXError, String?) {
        var v: CFTypeRef?
        let status = AXUIElementCopyAttributeValue(element, key as CFString, &v)
        return (status, v as? String)
    }

    private static func missing(_ error: AXError) -> Bool {
        error == .noValue || error == .attributeUnsupported || error == .notImplemented
    }

    private static func focused(on display: CGDirectDisplayID, at point: CGPoint?, scope: Scope) -> Probe? {
        let modifiers: CGEventFlags = [.maskShift, .maskCommand, .maskAlternate, .maskControl, .maskSecondaryFn]
        guard AXIsProcessTrusted(), !IsSecureEventInputEnabled(), CGDisplayIsActive(display) != 0,
              CGEventSource.flagsState(.combinedSessionState).intersection(modifiers).isEmpty,
              let app = NSWorkspace.shared.frontmostApplication, app.isActive,
              let bundle = app.bundleIdentifier, scope.permits(bundle) else { return nil }
        let pid = app.processIdentifier
        let codex = bundle.lowercased() == "com.openai.codex"
        guard !codex || signed(pid) else { return nil }
        let root = AXUIElementCreateApplication(pid)
        func owned(_ element: AXUIElement) -> Bool {
            var owner: pid_t = 0
            return AXUIElementGetPid(element, &owner) == .success && owner == pid &&
                AXUIElementSetMessagingTimeout(element, 0.08) == .success
        }
        guard owned(root) else { return nil }
        let window = element(root, kAXFocusedWindowAttribute)
        if let window, !owned(window) { return nil }
        // A root is a placeholder for detecting an app change while waiting.
        // Only a concrete focused AX window may back an automatic edit.
        let denied = Probe(window: window ?? root, focus: nil)
        func inspect(_ field: AXUIElement) -> Probe {
            var info: CFArray?
            guard let window, owned(field),
                  let path = delivery(codex: codex, writable: { name in
                      var settable = DarwinBoolean(false)
                      switch AXUIElementIsAttributeSettable(field, name as CFString, &settable) {
                      case .success: return settable.boolValue
                      case .attributeUnsupported: return false
                      default: return nil
                      }
                  }),
                  AXUIElementCopyMultipleAttributeValues(field, keys as CFArray, [], &info) == .success,
                  let values = info as? [AnyObject],
                  let position = caret(in: values, window: window, bounds: CGDisplayBounds(display), at: point,
                                       otherApp: !codex), app.isActive, !app.isTerminated,
                  NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return denied }
            return Probe(window: window, focus: Focus(display: display, pid: pid, window: window, field: field,
                                                       caret: position, delivery: path))
        }
        func container(_ item: AXUIElement, _ role: String) -> Bool {
            let (status, subtype) = metadata(item, kAXSubroleAttribute)
            return (missing(status) || (status == .success && subtype != nil)) &&
                opaqueContainer(role: role, subrole: subtype)
        }

        var ref: CFTypeRef?
        let result = AXUIElementCopyAttributeValue(root, kAXFocusedUIElementAttribute as CFString, &ref)
        if result == .success {
            guard let ref, CFGetTypeID(ref) == AXUIElementGetTypeID() else { return denied }
            let item = ref as! AXUIElement
            guard owned(item), let role = metadata(item, kAXRoleAttribute).1 else { return denied }
            if !container(item, role) { return inspect(item) }
        } else if !missing(result) { return denied }

        // Some applications only expose the focused editor by hit-testing.
        // Stay in the same process and follow ancestors only, never nearby
        // fields. A field still has to report focus, writability and its caret.
        guard !codex, scope == .general, let point else { return denied }
        var hit: AXUIElement?
        let status = AXUIElementCopyElementAtPosition(root, Float(point.x), Float(point.y), &hit)
        if status == .success {
            guard var item = hit else { return denied }
            for _ in 0..<5 {
                guard owned(item), let role = metadata(item, kAXRoleAttribute).1 else { return denied }
                if role == kAXTextFieldRole || role == kAXTextAreaRole { return inspect(item) }
                guard container(item, role) else { return denied }
                if role == kAXWindowRole {
                    if let window, !CFEqual(window, item) { return denied }
                    break
                }
                guard let parent = element(item, kAXParentAttribute) else { break }
                item = parent
            }
        } else if !missing(status) { return denied }
        return Probe(window: window ?? root, focus: nil, opaque: true)
    }
}
