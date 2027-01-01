import Foundation

@main struct DirectSettingsTest {
    static func main() throws {
        let origin = "https://signal.example.org"
        precondition(DirectSettings.origin("  HTTPS://Signal.Example.org ") == origin)
        for value in ["", "signal.example.org", "http://signal.example.org", "https://localhost",
                      "https://192.0.2.1", "https://foo-.example.org", "https://a..org",
                      "https://" + String(repeating:"a", count:64) + ".org",
                      "https://key@signal.example.org", origin + "/", origin + ":443",
                      origin + "?token", origin + "#secret", origin + "\nother"] {
            precondition(DirectSettings.origin(value) == nil)
        }
        print("PASS direct HTTPS origin validation")
        let fm=FileManager.default
        let folder=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try fm.createDirectory(at:folder, withIntermediateDirectories:false)
        defer {try? fm.removeItem(at:folder)}
        let credential=folder.appendingPathComponent("directory.auth")
        func config(_ enabled:Bool, _ value:String=origin) -> DirectSettings {
            DirectSettings(enabled:enabled, address:value, credential:credential)
        }
        let stop = #"{"p2p":""}"#
        precondition(config(false).command == stop)
        precondition(config(true).command == stop && config(true).state == .missingCredential)
        precondition(fm.createFile(atPath:credential.path, contents:Data("fixture".utf8),
                                   attributes:[.posixPermissions:0o600]))
        let ready=config(true)
        precondition(ready.command == #"{"p2p":"https://signal.example.org"}"# && ready.state == .waiting)
        precondition(config(false).command == stop && config(false).state == .off)
        precondition(config(true, origin+"?token").command == stop)
        try fm.setAttributes([.posixPermissions:0o644], ofItemAtPath:credential.path)
        precondition(config(true).command == stop)
        try fm.setAttributes([.posixPermissions:0o400], ofItemAtPath:credential.path)
        precondition(config(true).command == ready.command)
        let alias=folder.appendingPathComponent("link")
        try fm.createSymbolicLink(at:alias, withDestinationURL:credential)
        precondition(DirectSettings(enabled:true,address:origin,credential:alias).command == stop)
        print("PASS direct opt-in, private credential requirement and independent off command")
        var live=ready
        live.update("online",route:nil)
        precondition(live.state == .online && live.route == nil)
        live.update("connected", route:"v6")
        precondition(live.state == .connected && live.route == .v6)
        let stats="2.8s · RTT 33±4ms · probe loss 0% · ↑3.20 ↓0.40 Mbps"
        live.update("connected", route:"v6",stats:stats)
        precondition(live.stats == stats)
        live.update("connected", route:"v6",stats:"unexpected data")
        precondition(live.stats == nil)
        live.update("connected", route:"unexpected data")
        precondition(live.state == .connected && live.route == nil)
        live.update("error", route:"v6",stats:stats)
        precondition(live.state == .error && live.route == nil && live.stats == nil)
        live.update("waiting",route:nil)
        precondition(live.state == .waiting)
        live.update("off",route:nil)
        precondition(live.state == .off)
        var disabled=config(false)
        disabled.update("online",route:nil)
        precondition(disabled.state == .off)
        var blocked=DirectSettings(enabled:true,address:origin,credential:alias)
        blocked.update("off",route:nil)
        precondition(blocked.state == .missingCredential)
        print("PASS direct status, route allowlist and stale events after disabling")

        let first="aabbccddaabbccdd", second="1122334411223344"
        let phones=[first,second]
        let grants=DirectGrants(["devices":[first],"remaining":8])!
        precondition(grants.devices == [first])
        precondition(grants.command(for:second,grant:true,paired:phones,enabled:true,locked:false)
                     == "p2p-grant "+second)
        precondition(grants.devices == [first]) // Await confirmation from the host.
        let both=DirectGrants(["devices":phones,"remaining":7])!
        precondition(both.command(for:first,grant:false,paired:phones,enabled:false,locked:false)
                     == "p2p-revoke "+first)
        precondition(both.command(for:second,grant:true,paired:phones,enabled:true,locked:false) == nil)
        precondition(grants.command(for:second,grant:false,paired:phones,enabled:true,locked:false) == nil)
        precondition(both.command(for:first,grant:false,paired:[second],enabled:true,locked:false) == nil)
        print("PASS per-phone grants, legacy binding and revocation while internet access is off")
        let full=DirectGrants(["devices":[first],"remaining":0])!
        precondition(full.command(for:second,grant:true,paired:phones,enabled:true,locked:false) == nil)
        precondition(grants.command(for:second,grant:true,paired:phones,enabled:false,locked:false) == nil)
        precondition(grants.command(for:second,grant:true,paired:phones,enabled:true,locked:true) == nil)
        precondition(grants.command(for:second,grant:true,paired:[second,second],enabled:true,locked:false) == nil)
        for invalid in ["","all",second+"\nstop",String(repeating:"a",count:64)] {
            precondition(grants.command(for:invalid,grant:true,paired:[invalid],enabled:true,locked:false) == nil)
            precondition(DirectGrants(["devices":[invalid],"remaining":8]) == nil)
        }
        precondition(DirectGrants(["devices":phones]) == nil)
        precondition(DirectGrants(["devices":phones,"remaining":-1]) == nil)
        print("PASS closed, locked, full, stale and malformed grant controls")
        let denied=DirectGrants(["devices":[first],"remaining":8,"failed":true])!
        precondition(denied.failed && denied.devices == [first])
        precondition(!both.failed)

        let firstKey=String(repeating:"a",count:64)
        precondition(both.loginGranted.isEmpty)
        precondition(both.loginChange(for:first,paired:phones,enabled:true,locked:false) == nil)
        let available=DirectGrants(["devices":phones,"remaining":7,
                                    "loginKeys":[first:firstKey],"loginGranted":[String]()])!
        let request=available.loginChange(for:first,paired:phones,enabled:true,locked:false)!
        precondition(request.id == first && request.grant)
        precondition(available.loginChange(for:second,paired:phones,enabled:true,locked:false) == nil)
        print("PASS lock screen sign-in starts off and requires this phone's own sign-in key")
        func grantCommand(_ current:DirectGrants,authenticated:Bool=true,paired:[String]?=nil,
                          enabled:Bool=true,locked:Bool=false) -> String? {
            current.loginCommand(request,authenticated:authenticated,paired:paired ?? phones,
                                 enabled:enabled,locked:locked)
        }
        precondition(grantCommand(available,authenticated:false) == nil)
        precondition(grantCommand(available) == "login-grant "+first+" "+firstKey)
        precondition(available.loginGranted.isEmpty)
        precondition(grantCommand(available,paired:[second]) == nil)
        precondition(grantCommand(available,paired:[first,first]) == nil)
        precondition(grantCommand(available,enabled:false) == nil)
        precondition(grantCommand(available,locked:true) == nil)
        let changed=DirectGrants(["devices":phones,"remaining":7,
                                  "loginKeys":[first:String(repeating:"b",count:64)],"loginGranted":[String]()])!
        precondition(grantCommand(changed) == nil)
        let removed=DirectGrants(["devices":[second],"remaining":8,
                                  "loginKeys":[first:firstKey],"loginGranted":[String]()])!
        precondition(grantCommand(removed) == nil)
        print("PASS lock screen approval is bound to current pairing, direct grant and verified key")
        let confirmed=DirectGrants(["devices":phones,"remaining":7,
                                    "loginKeys":[first:firstKey],"loginGranted":[first]])!
        precondition(grantCommand(confirmed) == nil)
        let revoke=confirmed.loginChange(for:first,paired:phones,enabled:false,locked:false)!
        precondition(!revoke.grant)
        precondition(confirmed.loginCommand(revoke,authenticated:false,paired:phones,enabled:false,locked:false)
                     == "login-revoke "+first)
        precondition(confirmed.devices == Set(phones))
        precondition(available.loginCommand(revoke,authenticated:true,paired:phones,enabled:true,locked:false) == nil)
        print("PASS independent sign-in revocation without an active public connection")
        for badKey in ["",firstKey+"\nstop",String(repeating:"g",count:64),String(firstKey.dropLast())] {
            let corrupt=DirectGrants(["devices":phones,"remaining":7,
                                      "loginKeys":[first:badKey],"loginGranted":[String]()])!
            precondition(corrupt.loginChange(for:first,paired:phones,enabled:true,locked:false) == nil)
            precondition(corrupt.devices == Set(phones))
        }
        print("PASS malformed sign-in keys cannot issue commands or disrupt existing direct access")
    }
}
