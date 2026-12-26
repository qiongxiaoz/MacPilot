import CoreGraphics

@main struct SpaceShortcutTest {
    static func main() {
        func shortcut(_ direction: Any, device: String = "paired", active: String = "paired",
                      timestamp: Any = 100.0) -> SpaceShortcut? {
            SpaceShortcut(event: ["device":device, "direction":direction, "timestamp":timestamp],
                          active:active, now:100.1)
        }
        for (direction,key) in [("left",Int64(123)), ("right",124)] {
            var events=[CGEvent]()
            precondition(shortcut(direction)!.send { events.append($0) })
            precondition(events.map(\.type) == [.keyDown,.keyUp])
            for event in events {
                precondition(event.getIntegerValueField(.keyboardEventKeycode) == key)
                precondition(event.flags == [.maskControl, .maskSecondaryFn])
                precondition(event.getIntegerValueField(.keyboardEventAutorepeat) == 0)
            }
        }
        for invalid in ["", "up", "right ", "LEFT", "123", "cmd+tab"] {
            precondition(shortcut(invalid) == nil)
        }
        precondition(shortcut(123) == nil)
        precondition(shortcut("left",device:"previous") == nil)
        precondition(shortcut("left",device:"",active:"") == nil)
        precondition(shortcut("right",timestamp:99.7) == nil)
        precondition(shortcut("right",timestamp:100.2) == nil)
        precondition(shortcut("right",timestamp:"100.0") == nil)
        precondition(SpaceShortcut(event:[:],active:"paired",now:100.1) == nil)
        print("PASS Spaces arrow events, device matching, freshness and rejected inputs. No events posted.")
    }
}
