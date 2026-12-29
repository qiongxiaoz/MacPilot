import CoreGraphics
import Foundation

/// Only captures generated events in memory. Never posts system input.
@main
struct DesktopPointerTest {
    @MainActor static func main() async throws {
        let bounds=CGRect(x:-1440,y:-120,width:1440,height:900)
        precondition(DesktopPointer.point(in:bounds,x:0,y:0)==CGPoint(x:-1440,y:-120))
        precondition(DesktopPointer.point(in:bounds,x:1,y:1)==CGPoint(x:-1,y:779))
        precondition(DesktopPointer.point(in:bounds,x:0.5,y:0.5)==CGPoint(x:-720,y:330))
        precondition(DesktopPointer.point(in:bounds,x:.nan,y:0.5)==nil)
        precondition(DesktopPointer.point(in:bounds,x:0.5,y:1.01)==nil)
        precondition(DesktopPointer.point(in:.zero,x:0,y:0)==nil)
        for invalid in [0, 0.26, -0.26, .nan, .infinity] as [Double] {
            precondition(DesktopPointer.scrollPixels(dy:invalid,height:900)==nil)
        }
        precondition(DesktopPointer.scrollPixels(dy:0.1,height:900)==90)
        precondition(DesktopPointer.scrollPixels(dy:-0.25,height:4096)==(-512))

        var events=[CGEvent]()
        let pointer=DesktopPointer {events.append($0)}
        let a=CGPoint(x:75.125,y:200.5), b=CGPoint(x:101.25,y:208.75), c=CGPoint(x:122,y:235)
        func send(_ action:DesktopPointer.Action,_ point:CGPoint) {
            precondition(pointer.send(action,at:point))
        }
        send(.move,a)
        send(.click,b)
        precondition(events.map(\.type)==[.mouseMoved,.leftMouseDown,.leftMouseUp])
        precondition(events.map(\.location)==[a,b,b])
        events=[]
        for delta:Int32 in [-45,60] {
            precondition(pointer.send(.scroll,at:b,scrollPixels:delta))
            let wheel=events.last!
            precondition(wheel.type == .scrollWheel && wheel.location == b && wheel.flags.isEmpty)
            precondition(wheel.getIntegerValueField(.scrollWheelEventPointDeltaAxis1)==Int64(delta))
            precondition(wheel.getIntegerValueField(.scrollWheelEventPointDeltaAxis2)==0)
        }
        precondition(!pointer.send(.scroll,at:b,scrollPixels:513) && events.count==2)
        events=[]
        send(.down,a)
        precondition(!pointer.send(.scroll,at:b,scrollPixels:25))
        send(.down,b)
        send(.move,b)
        send(.click,b)
        send(.drag,a) // stationary heartbeat
        precondition(pointer.dragging && events.count==1)
        send(.drag,b)
        send(.up,c)
        precondition(events.map(\.type)==[.leftMouseDown,.leftMouseDragged,.leftMouseDragged,.leftMouseUp])
        precondition(events.map(\.location)==[a,b,c,c])
        precondition(!pointer.dragging)
        events=[]
        send(.down,a)
        send(.drag,b)
        send(.cancel,c)
        pointer.cancel()
        send(.up,c)
        precondition(events.map(\.type)==[.leftMouseDown,.leftMouseDragged,.leftMouseUp])
        precondition(events.last?.location==b)
        events=[]
        send(.down,c)
        try await Task.sleep(nanoseconds:750_000_000)
        send(.drag,a)
        send(.up,a)
        precondition(!pointer.dragging)
        precondition(events.map(\.type)==[.leftMouseDown,.leftMouseUp])
        precondition(events.last?.location==c)
        print("PASS pointer bounds, click, drag, cancel, watchdog and stale packets. No events posted.")
    }
}
