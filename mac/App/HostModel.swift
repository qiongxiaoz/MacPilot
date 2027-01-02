import SwiftUI
import ServiceManagement
import ApplicationServices
import LocalAuthentication

@MainActor
final class HostModel: ObservableObject {
    enum Phase {case stopped, starting, waiting, connected, stopping}
    @Published var phase: Phase = .stopped
    @Published var error = ""
    @Published var note = ""
    @Published var guideArticle:GuideTopic?
    @Published var actionFailed=false
    @Published var pairLink = ""
    @Published var expires = Date.distantPast
    @Published var devices = [String]()
    @Published var active = ""
    @Published var speaking = false
    @Published private(set) var duplexActive = false
    @Published var streaming = false
    @Published var readyForScreen = false
    @Published var access = false
    @Published var hasMic = false
    @Published var usingMic = false
    @Published var login = false
    @Published var currentScreen = "main" {didSet { defaults.set(currentScreen,forKey:"screen") }}
    @Published var width=1920 {didSet { defaults.set(width,forKey:"width") }}
    @Published var mode="meter" {didSet {
        defaults.set(mode,forKey:"mode")
        if mode != "mobile" { allowDuplex=false }
    }}
    @Published var network="tailnet" {
        didSet {
            defaults.set(network,forKey:"network")
            if oldValue != network {clearNetworkIssue()}
        }
    }
    @Published private(set) var lanInterfaces = [LANInterface]()
    @Published var lanSelection = "" {
        didSet {
            defaults.set(lanSelection, forKey:"lanInterface")
            if oldValue != lanSelection && network == "lan" && !started { error = "" }
        }
    }
    @Published var directIP="" {
        didSet {
            defaults.set(directIP,forKey:"headscaleIP")
            if oldValue != directIP && networkAction=="address" {clearNetworkIssue()}
        }
    }
    @Published private(set) var p2pEnabled=false
    @Published private(set) var p2pOrigin=""
    @Published private(set) var p2p=DirectSettings()
    @Published private(set) var p2pGrants:DirectGrants?
    @Published private var loginVerification:(id:UUID,context:LAContext)?
    var verifyingLogin:Bool {loginVerification != nil}
    @Published var boundAddress=""
    @Published var networkAction=""
    var hasNetworkIssue:Bool {!networkAction.isEmpty && !error.isEmpty}
    func clearNetworkIssue() {
        if !networkAction.isEmpty {networkAction="";error=""}
    }
    @Published var launchSky=false {didSet { defaults.set(launchSky,forKey:"launchSky") }}
    @Published var switchMic=false {didSet { defaults.set(switchMic,forKey:"switchMic") }}
    @Published var allowActions=true {didSet { defaults.set(allowActions,forKey:"allowActions") }}
    private let pilot = MacPilot()
    private let tools = PilotTools()
    @Published private(set) var controlConnected = false
    @Published var toolsOnly = false {didSet {
        defaults.set(toolsOnly, forKey:"toolsOnly")
        if toolsOnly { allowDuplex=false }
    }}
    // Never persist permission to redirect the desktop app's audio.
    @Published var allowDuplex = false {didSet { if online { syncDuplex() } }}
    @Published var allowClipboard = false {didSet { defaults.set(allowClipboard, forKey:"allowClipboard") }}
    @Published var allowProcesses = false {didSet { defaults.set(allowProcesses, forKey:"allowProcesses") }}
    @Published var allowShortcuts = false {didSet { defaults.set(allowShortcuts, forKey:"allowShortcuts") }}
    @Published var allowCodex = false {
        didSet {
            if !allowCodex { projectGrants=CodexProjects() }
            if online { syncCodex() }
        }
    }
    @Published private var projectGrants=CodexProjects()
    var codexProjects:[String] {projectGrants.paths}
    @Published var allowFiles = false {
        didSet {
            defaults.set(allowFiles, forKey:"allowFiles")
            if online { send(allowFiles ? "files-on" : "files-off") }
        }
    }
    @Published var allowPilot=false {didSet { defaults.set(allowPilot,forKey:"allowPilot") }}
    @Published var allowClicks=false {
        didSet {
            if !allowClicks {pointer.cancel();allowRemoteKeyboard=false}
            defaults.set(allowClicks,forKey:"allowClicks")
            if online && !toolsOnly { send(allowClicks ? "clicks-on":"clicks-off") }
        }
    }
    @Published var allowRemoteKeyboard=false {
        didSet {
            defaults.set(allowRemoteKeyboard,forKey:"allowRemoteKeyboard")
            syncText()
        }
    }
    private var textEnabled:Bool {allowClicks && allowRemoteKeyboard}
    private func syncText() {
        clearDesktopText()
        if online && !toolsOnly {send(textEnabled ? "text-on":"text-off")}
    }
    private var desktopText:DesktopText?
    private var textTarget:(token:String, device:String, until:TimeInterval, live:Bool)?
    private var textClick:(point:CGPoint, time:TimeInterval, window:DesktopText.Window?)?
    private func clearDesktopText(keepTap:Bool = false) {
        desktopText?.clear()
        desktopText=nil
        textTarget=nil
        if !keepTap { textClick=nil }
    }

    func frontAppChanged() {
        if let click=textClick, click.window?.pid == NSWorkspace.shared.frontmostApplication?.processIdentifier {
            return
        }
        clearDesktopText()
    }

    private func handleDesktopText(_ message:[String:Any]) {
        guard let request=message["request"] as? String else {return}
        let hostID = startingID
        func reply(_ success:Bool, live:Bool = false, window:Bool = false, hint:Bool = false) {
            guard startingID == hostID, online else {return}
            var result:[String:Any]=["desktopText":true,"request":request,"ok":success]
            if live { result["live"]=true; result["window"]=window }
            if hint { result["hint"]=true }
            if let data=try? JSONSerialization.data(withJSONObject:result) {
                send(String(decoding:data,as:UTF8.self))
            }
        }
        let now=ProcessInfo.processInfo.systemUptime
        guard textEnabled, online, desktopInputAvailable, !speaking, !duplexActive,
              !pointer.dragging, !active.isEmpty, message["device"] as? String == active,
              let timestamp=message["timestamp"] as? Double,
              (0...0.35).contains(Date().timeIntervalSince1970-timestamp),
              let token=message["token"] as? String, token.utf8.count==32,
              let action=message["action"] as? String else {clearDesktopText();reply(false);return}
        let live=message["live"] as? Bool == true
        if action=="focus" {
            let click=textClick
            let general=message["general"] as? Bool == true
            guard let auto=message["auto"] as? Bool, !live || general else {
                clearDesktopText(); reply(false); return
            }
            clearDesktopText(keepTap:auto)
            let editor=DesktopText(scope:general ? .general : .codexOnly)
            desktopText=editor
            let display=sharedDisplay, device=active
            let finish:(Bool)->Void = { [weak self, weak editor] found in
                guard let self, let editor, self.desktopText === editor else {reply(false);return}
                guard self.online, self.startingID==hostID, self.desktopInputAvailable,
                      self.active==device, self.sharedDisplay==display, !self.pointer.dragging,
                      !self.speaking, !self.duplexActive, self.textEnabled else {
                    self.clearDesktopText()
                    reply(false)
                    return
                }
                if live {
                    guard let click, let window=click.window, window.display==display,
                          ProcessInfo.processInfo.systemUptime-click.time < (auto ? 0.8 : 30) else {
                        reply(false); return
                    }
                    if auto && !found {
                        let hint=message["visual"] as? Bool == true && editor.suggestsKeyboard(window,at:click.point)
                        reply(false,hint:hint)
                        return
                    }
                    guard editor.beginLive(window,at:click.point,manual:!auto) else {reply(false);return}
                } else if !found {reply(false);return}
                self.textTarget=(token,device,now+180,live)
                reply(true,live:live,window:editor.windowOnly)
            }
            if auto {
                guard let click, now-click.time < 0.8 else {reply(false);return}
                editor.rememberTap(on:display, at:click.point, until:click.time+0.8, reply:finish)
            } else {
                finish(!live && editor.remember(on:display))
            }
            return
        }
        guard let desktopText, let target=textTarget, target.token==token, target.live==live,
              target.device==active, now<target.until else {clearDesktopText();reply(false);return}
        textTarget=nil
        textClick=nil
        if !live, action=="insert", let text=message["text"] as? String {
            desktopText.insert(text,on:sharedDisplay) {reply($0)}
            return
        }
        guard live, let next=message["nextToken"] as? String, next.utf8.count==32, next != token else {
            clearDesktopText(); reply(false); return
        }
        let key:DesktopText.Key
        if action=="type", let text=message["text"] as? String {key = .text(text)}
        else if action=="backspace", message["text"] == nil {key = .backspace}
        else {clearDesktopText();reply(false);return}
        desktopText.press(key,on:sharedDisplay) { [weak self, weak desktopText] ok in
            guard let self, let desktopText, self.desktopText === desktopText, self.startingID==hostID,
                  ok, self.active==target.device, self.online, self.desktopInputAvailable, self.textEnabled,
                  !self.speaking, !self.duplexActive, ProcessInfo.processInfo.systemUptime<target.until
                  else {reply(false);return}
            self.textTarget=(next,target.device,target.until,true)
            reply(true)
        }
    }
    @Published var allowSpaces=false {
        didSet {
            defaults.set(allowSpaces,forKey:"allowSpaces")
            syncSpaces()
        }
    }
    private let pointer=DesktopPointer { $0.post(tap:.cghidEventTap) }
    private var voiceBlocksInput = true
    private var desktopInputAvailable:Bool {
        streaming && !toolsOnly && !controlConnected && !locked && !asleep &&
            !voiceBlocksInput && !active.isEmpty && devices.contains(active)
    }
    private var sharedDisplay:CGDirectDisplayID = 0
    @Published var screens = [String:String]()
    private let defaults=UserDefaults.standard
    private var child: Process?
    private var handle: FileHandle?
    private var startingID=UUID()
    private var commandBusy=false
    private var restoreAfterStop=false
    var savedInput:Bool {defaults.string(forKey:"previousInput") != nil}
    private var wasRunning=false
    @Published private(set) var locked=false
    @Published private(set) var sharingDetected=false
    @Published private(set) var checkedSharing=false
    private var asleep=false
    @Published var language=AppLanguage.selection {
        didSet {
            AppLanguage.choose(language)
            languageChanged?()
        }
    }
    var languageChanged:(()->Void)?
    var visiblePage=0 {
        didSet {
            if let request=PermissionReturn.pending(), request.page != visiblePage {PermissionReturn.clear()}
        }
    }
    var awaitingPermission: ((PermissionReturn.Kind)->Void)?
    var statusChanged: ((String)->Void)?
    var onStopped: (() -> Void)?
    var started: Bool {phase != .stopped}
    var online: Bool {phase == .connected || phase == .waiting}
    var isPaired: Bool {!devices.isEmpty}

    init() {
        let d=defaults
        if let value=d.string(forKey:"screen"){currentScreen=value}
        if d.integer(forKey:"width")>0 {width=d.integer(forKey:"width")}
        if let value=d.string(forKey:"mode"){mode=value}
        if let value=d.string(forKey:"network"), ["tailnet","headscale","lan"].contains(value) {network=value}
        lanSelection=d.string(forKey:"lanInterface") ?? ""
        directIP=d.string(forKey:"headscaleIP") ?? ""
        p2pOrigin=DirectSettings.origin(d.string(forKey:"p2pOrigin") ?? "") ?? ""
        p2pEnabled=d.bool(forKey:"p2pEnabled") && !p2pOrigin.isEmpty
        syncP2P()
        launchSky=d.bool(forKey:"launchSky")
        switchMic=d.bool(forKey:"switchMic")
        toolsOnly=d.bool(forKey:"toolsOnly")
        allowClipboard=d.bool(forKey:"allowClipboard")
        allowProcesses=d.bool(forKey:"allowProcesses")
        allowShortcuts=d.bool(forKey:"allowShortcuts")
        allowFiles=d.bool(forKey:"allowFiles")
        allowPilot=d.bool(forKey:"allowPilot")
        allowClicks=d.bool(forKey:"allowClicks")
        allowRemoteKeyboard=allowClicks && d.bool(forKey:"allowRemoteKeyboard")
        allowSpaces=d.bool(forKey:"allowSpaces")
        allowActions=d.object(forKey:"allowActions") as? Bool ?? true
        refresh()
    }

    private var canSwitchSpaces:Bool {
        allowSpaces && !toolsOnly && AXIsProcessTrusted() && CGPreflightPostEventAccess()
    }

    private func syncSpaces() {
        if online && !toolsOnly { send(canSwitchSpaces ? "spaces-on" : "spaces-off") }
    }

    func configureP2P(enabled:Bool, origin:String) {
        if enabled {
            guard let address=DirectSettings.origin(origin) else {return}
            p2pOrigin=address
            defaults.set(address,forKey:"p2pOrigin")
        }
        p2pEnabled=enabled
        defaults.set(enabled,forKey:"p2pEnabled")
        syncP2P()
    }

    private func syncP2P() {
        cancelLoginVerification()
        p2p=DirectSettings(enabled:p2pEnabled,address:p2pOrigin)
        if online {send(p2p.command)}
    }

    func directGrantCommand(for id:String,grant:Bool) -> String? {
        guard online else {return nil}
        return p2pGrants?.command(for:id,grant:grant,paired:devices,
                                  enabled:p2pEnabled && !p2p.address.isEmpty,locked:locked)
    }

    var loginGrantMode:Bool {network == "lan" && !toolsOnly}
    private var loginGrantEnabled:Bool {loginGrantMode && p2pEnabled && !p2p.address.isEmpty}

    func loginChange(for id:String) -> DirectGrants.LoginChange? {
        guard online, !asleep else {return nil}
        return p2pGrants?.loginChange(for:id,paired:devices,enabled:loginGrantEnabled,locked:locked)
    }

    private func cancelLoginVerification() {
        guard let pending=loginVerification else {return}
        loginVerification=nil
        pending.context.invalidate()
    }

    func changeLogin(_ change:DirectGrants.LoginChange) {
        guard !verifyingLogin, loginChange(for:change.id) == change else {return}
        let unverified=tr("未通过 Mac 本机验证，锁屏登录授权未更改。")
        if error==unverified {error=""}
        if !change.grant {submitLogin(change,authenticated:false);return}
        let context=LAContext(), id=UUID()
        loginVerification=(id,context)
        let reason=tr("允许以下手机通过公网登录锁定的 Mac")+" · "+change.id.uppercased()
        context.evaluatePolicy(.deviceOwnerAuthentication,localizedReason:reason) { [weak self] ok,_ in
            DispatchQueue.main.async {
                guard let self, self.loginVerification?.id == id else {return}
                self.cancelLoginVerification()
                guard ok else {self.error=unverified;return}
                self.submitLogin(change,authenticated:true)
            }
        }
    }

    private func submitLogin(_ change:DirectGrants.LoginChange,authenticated:Bool) {
        guard online, !asleep, let command=p2pGrants?.loginCommand(
            change,authenticated:authenticated,paired:devices,
            enabled:loginGrantEnabled,locked:locked) else {return}
        send(command)
    }

    private func syncDuplex() {
        if #available(macOS 14.2, *), allowDuplex, mode=="mobile", !toolsOnly {
            send("duplex-on")
        } else {
            send("duplex-off")
        }
    }

    private func syncCodex() {
        send(allowCodex ? "codex-on" : "codex-off")
        if allowCodex { syncCodexProjects() }
    }

    func addCodexProject(_ folder:URL) -> String? {
        guard allowCodex else {return nil}
        switch projectGrants.add(folder) {
        case .invalid: return tr("请选择可读写的项目文件夹。不能选择磁盘根目录或用户主目录。")
        case .duplicate: return tr("已有同名项目。请选择名称不同的文件夹，方便在手机上区分。")
        case .full: return tr("最多可添加 64 个项目。请先撤销一个项目的写入授权。")
        case nil:
            if online { syncCodexProjects() }
            return nil
        }
    }

    func revokeCodexProject(_ path:String) {
        projectGrants.revoke(path)
        if online { syncCodexProjects() }
    }

    func clearCodexProjects() {
        projectGrants=CodexProjects()
        if online { syncCodexProjects() }
    }

    private func syncCodexProjects() {
        let count=codexProjects.count
        do {
            let command=try projectGrants.command()
            if codexProjects.count != count {
                error=tr("请选择可读写的项目文件夹。不能选择磁盘根目录或用户主目录。")
            }
            send(command)
        } catch {
            allowCodex=false
            self.error=tr("主机已断开。")
        }
    }

    func refresh() {
        if !started { lanInterfaces = LANInterface.current() }
        readyForScreen=CGPreflightScreenCaptureAccess()
        access=AXIsProcessTrusted()
        syncSpaces()
        hasMic=AudioDevices.lookup(AudioDevices.micUID) != nil
        usingMic=AudioDevices.current==AudioDevices.micUID
        let state=SMAppService.mainApp.status
        login=state == .enabled || state == .requiresApproval
        var map=[String:String]()
        for s in NSScreen.screens {
            if let id=s.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber {
                map[id.stringValue]=s.localizedName
            }
        }
        screens=map
        checkSharing()
    }

    func checkSharing() {
        Task {
            let available=await Task.detached(priority:.utility) { () -> Bool in
                let p=Process()
                p.executableURL=URL(fileURLWithPath:"/bin/launchctl")
                p.arguments=["print","system/com.apple.screensharing"]
                p.standardOutput=FileHandle.nullDevice
                p.standardError=FileHandle.nullDevice
                do {try p.run();p.waitUntilExit();return p.terminationStatus==0}
                catch {return false}
            }.value
            sharingDetected=available
            checkedSharing=true
        }
    }

    func openFirewallSettings() {
        openSettings("com.apple.Network-Settings.extension?Firewall",path:tr("网络 → 防火墙 → 选项"))
    }

    func openSharingSettings() {
        openSettings("com.apple.Sharing-Settings.extension",path:tr("通用 → 共享"))
    }

    func openSettings(_ pane:String,path:String) {
        guard let url=URL(string:"x-apple.systempreferences:"+pane), NSWorkspace.shared.open(url) else {
            let topic:String
            if pane.contains("Firewall") {topic="firewall"}
            else if pane.contains("Sharing") {topic="sharing"}
            else if pane.contains("Sound") {topic="sound"}
            else if pane.contains("Accessibility") {topic="access"}
            else if pane.contains("LocalNetwork") {topic="local"}
            else {topic="screen"}
            error=tr("打开系统设置，选择")+path
            guideArticle=GuideTopic.issue(error,action:topic)
            return
        }
    }

    func setLogin(_ value:Bool) {
        do {
            if value {try SMAppService.mainApp.register()}
            else {try SMAppService.mainApp.unregister()}
            refresh()
            if SMAppService.mainApp.status == .requiresApproval {
                SMAppService.openSystemSettingsLoginItems()
            }
        } catch {self.error=tr("请先将应用安装到“应用程序”，再到登录项中允许启动。")}
    }

    func startOnLogin() {
        let resume = CommandLine.arguments.contains("--resume")
        guard (login || resume) && defaults.bool(forKey:"resume") && (toolsOnly || readyForScreen) else {return}
        start()
    }
    func suspend(locked lock:Bool?=nil, sleep:Bool?=nil) {
        if let lock {
            locked=lock
            if lock {cancelLoginVerification();pointer.cancel();clearDesktopText();pairLink="";speaking=false;streaming=false}
            send(lock ? "screen-lock":"screen-unlock")
        }
        if let sleep {asleep=sleep}
        if asleep {
            if online || phase == .starting {wasRunning=true;stop(explicit:false)}
        } else { resumeIfNeeded() }
    }
    private func resumeIfNeeded() {
        guard wasRunning && !asleep && !started else{return}
        wasRunning=false
        start()
    }

    func changeInput() {
        guard !toolsOnly else {return}
        guard let old=AudioDevices.current else {error=tr("无法读取当前输入设备。");return}
        if old==AudioDevices.micUID {refresh();return}
        guard hasMic,AudioDevices.select(AudioDevices.micUID) else {error=tr("手机麦克风不可用，请检查驱动。");return}
        defaults.set(old,forKey:"previousInput")
        Task {
            try? await Task.sleep(nanoseconds:300_000_000)
            refresh()
            if started && !usingMic {error=tr("Mac 未切换到手机麦克风，请在系统设置中检查输入。")}
        }
    }

    func restoreInput(confirmed:Bool) {
        guard !started,let old=defaults.string(forKey:"previousInput") else {return}
        guard let current=AudioDevices.current else {error=tr("请检查 Mac 声音输入设备。");return}
        if current==AudioDevices.micUID && (!confirmed || locked || asleep) {
            actionFailed=false
            note=tr("已保留手机麦克风。确认 Skydive 结束监听后，可在设置中恢复原输入。")
            return
        }
        if current==AudioDevices.micUID && !AudioDevices.select(old) {
            error=tr("原输入设备不可用，请手动检查 Mac 声音设置。")
            return
        }
        defaults.removeObject(forKey:"previousInput")
        actionFailed=false
        note=""
        refresh()
    }

    func showSharedFolder() {
        let folder = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("MacPilot Share")
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
                                                    attributes: [.posixPermissions: 0o700])
            NSWorkspace.shared.open(folder)
        } catch {
            self.error = tr("无法打开文件收发目录。")
        }
    }

    func start() {
        guard !started else {return}
        refresh()
        error="";note="";actionFailed=false;networkAction="";boundAddress=""
        guard !asleep else {error=tr("请先唤醒这台 Mac。");return}
        guard toolsOnly || readyForScreen else {error=tr("请先允许屏幕录制，并按系统提示重新打开应用。");return}
        guard toolsOnly || mode != "mobile" || hasMic else {error=tr("未检测到手机麦克风。请确认已安装 Skydive Mobile Mic，或选择仅测音。");return}
        guard toolsOnly || currentScreen=="main" || screens[currentScreen] != nil else {error=tr("所选显示器已断开，请重新选择。");return}
        let process=Process()
        process.executableURL=Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/RelayHost.app/Contents/MacOS/RelayHost")
        let bitrate=width>=3024 ? 32 : width>=2560 ? 22 : width==1280 ? 6 : 12
        sharedDisplay=UInt32(currentScreen) ?? CGMainDisplayID()
        let address=directIP.trimmingCharacters(in:.whitespacesAndNewlines)
        let connection: String
        if network == "lan" {
            guard let adapter = LANInterface.resolve(lanSelection, in: lanInterfaces) else {
                error=tr("请选择手机所在局域网的网卡。若未列出，请检查网络后刷新。")
                return
            }
            connection = "--lan=" + adapter.address
        } else {
            connection=network=="headscale" && !address.isEmpty ? "--headscale="+address : "--"+network
        }
        process.arguments=[connection,"--display",String(sharedDisplay),"--width",String(width),"--mbps",String(bitrate),"--audio",toolsOnly ? "off" : mode] + (toolsOnly ? ["--tools-only"] : [])
        let env=ProcessInfo.processInfo.environment
        process.environment=["HOME":NSHomeDirectory(),"LANG":"en_US.UTF-8","TMPDIR":NSTemporaryDirectory(),
            "PATH":"/usr/bin:/bin:/usr/sbin:/sbin:/usr/local/bin:/opt/homebrew/bin:/Applications/Tailscale.app/Contents/MacOS",
            "USER":env["USER"] ?? NSUserName()]
        let controls=Pipe(), output=Pipe()
        process.standardInput=controls
        process.standardOutput=output
        process.standardError=FileHandle.nullDevice
        let id=UUID()
        startingID=id
        do {try process.run()} catch {self.error=tr("主机启动失败，请重新安装完整应用。");return}
        try? output.fileHandleForWriting.close()
        try? controls.fileHandleForReading.close()
        child=process
        handle=controls.fileHandleForWriting
        phase = .starting
        statusChanged?("starting")
        DispatchQueue.global(qos:.userInitiated).async { [weak self] in
            var pending=Data()
            while true {
                let chunk=output.fileHandleForReading.availableData
                if chunk.isEmpty {break}
                pending.append(chunk)
                while let nl=pending.firstIndex(of:10) {
                    let data=Data(pending[..<nl])
                    pending.removeSubrange(...nl)
                    DispatchQueue.main.async {self?.consume(data,id:id)}
                }
            }
            process.waitUntilExit()
            DispatchQueue.main.async {self?.ended(id)}
        }
        Task {
            try? await Task.sleep(nanoseconds:15_000_000_000)
            guard id==startingID && phase == .starting else{return}
            if network=="lan" {
                self.error=tr("主机启动超时。请检查本地网络权限和 8443 端口。")
            } else {
                self.error="Tailscale 响应超时。请确认 Mac 上的 Tailscale 已连接后重试。"
                self.networkAction="connect"
            }
            stop()
        }
    }

    private func consume(_ data: Data,id:UUID) {
        guard id==startingID, phase != .stopping,
              let m=try? JSONSerialization.jsonObject(with:data) as? [String:Any],
              let event=m["event"] as? String else{return}
        switch event {
        case "ready":
            boundAddress=URL(string:m["endpoint"] as? String ?? "")?.host ?? ""
            phase = .waiting
            if allowDuplex { syncDuplex() }
            if allowCodex { syncCodex() }
            if allowFiles { send("files-on") }
            if allowClicks && !toolsOnly { send("clicks-on") }
            if textEnabled && !toolsOnly { send("text-on") }
            syncSpaces()
            syncP2P()
            defaults.set(true,forKey:"resume")
            locked=m["locked"] as? Bool ?? true
            if !locked && !toolsOnly && mode=="mobile" && switchMic {changeInput()}
            if !locked && !toolsOnly && launchSky {perform("open")}
        case "p2p":
            guard online, let state=m["state"] as? String else {return}
            p2p.update(state,route:m["route"] as? String,stats:m["stats"] as? String)
        case "p2p_grants":
            guard online else {return}
            cancelLoginVerification()
            p2pGrants=DirectGrants(m)
        case "status":
            let wasLocked=locked
            locked=m["locked"] as? Bool ?? true
            if locked {cancelLoginVerification();pairLink=""}
            if wasLocked && !locked && !toolsOnly && mode=="mobile" && switchMic {changeInput()}
            let previousDevice=active
            active=m["active"] as? String ?? ""
            let paired=m["devices"] as? [String] ?? []
            if devices != paired {cancelLoginVerification()}
            devices=paired
            speaking=m["speaking"] as? Bool ?? false
            duplexActive=m["duplexActive"] as? Bool ?? false
            voiceBlocksInput=m["voiceBlocksInput"] as? Bool ?? speaking
            streaming=m["streaming"] as? Bool ?? false
            controlConnected=m["tools"] as? Bool ?? false
            if active != previousDevice || !desktopInputAvailable {pointer.cancel()}
            if active != previousDevice || !desktopInputAvailable || speaking || duplexActive {clearDesktopText()}
            if let problem=m["error"] as? String,!problem.isEmpty {error=tr(problem)}
            else if (streaming || controlConnected) && error.hasPrefix(tr("手机连接超时")) {error=""}
            phase=active.isEmpty ? .waiting : .connected
            if !active.isEmpty {pairLink=""}
            statusChanged?(speaking ? "talk" : active.isEmpty ? "waiting":"connected")
        case "pair":
            guard phase == .waiting && !locked else {return}
            pairLink=m["link"] as? String ?? ""
            expires=Date().addingTimeInterval(300)
        case "expired": pairLink=""
        case "failure":
            error=m["error"] as? String ?? "启动失败。"
            networkAction=m["action"] as? String ?? ""
        case "space":
            clearDesktopText()
            guard allowSpaces, online, desktopInputAvailable, !pointer.dragging,
                  let shortcut=SpaceShortcut(event:m, active:active, now:Date().timeIntervalSince1970)
                  else {return}
            guard canSwitchSpaces, CGDisplayIsActive(sharedDisplay) != 0,
                  shortcut.send(post: { $0.post(tap:.cghidEventTap) }) else {
                refresh()
                error=tr("无法切换桌面，请检查显示器和辅助功能授权。")
                return
            }
        case "desktopText":
            handleDesktopText(m)
        case "pointer":
            clearDesktopText()
            guard !active.isEmpty, m["device"] as? String == active,
                  let name=m["action"] as? String, let action=DesktopPointer.Action(rawValue:name) else {return}
            guard action != .cancel, allowClicks, online, desktopInputAvailable,
                  let sent=m["timestamp"] as? Double,
                  (0...0.35).contains(Date().timeIntervalSince1970-sent),
                  let x=m["x"] as? Double, let y=m["y"] as? Double else {
                pointer.cancel()
                return
            }
            let tap = action == .click && textEnabled && !speaking && !duplexActive
                ? DesktopPointer.point(in:CGDisplayBounds(sharedDisplay),x:x,y:y) : nil
            let window = tap.flatMap {DesktopText.window(on:sharedDisplay,at:$0,receivingTap:true)}
            if !pointer.send(action,on:sharedDisplay,x:x,y:y,dy:m["dy"] as? Double) {
                error=tr("无法操控桌面，请检查显示器和辅助功能授权。")
            } else if let tap {
                textClick=(tap,ProcessInfo.processInfo.systemUptime,window)
            }
        case "pilot":
            guard let request=m["request"] as? String, let device=m["device"] as? String,
                  let sent=m["timestamp"] as? Double, let action=m["action"] as? String else {return}
            func reply(_ payload:[String:Any]) {
                guard id == startingID, online, !locked, !asleep,
                      let data=try? JSONSerialization.data(withJSONObject:["request":request,"pilot":payload])
                      else {return}
                if data.count > 240_000 {
                    send("{\"request\":\"\(request)\",\"pilot\":{\"error\":\"size\"}}")
                    return
                }
                send(String(decoding:data,as:UTF8.self))
            }
            let permitted: Bool
            switch action {
            case "status", "open": permitted = allowPilot
            case "readClip", "writeClip": permitted = allowClipboard
            case "processes", "quit": permitted = allowProcesses
            case "mute", "unmute", "volume", "shortcuts", "shortcut": permitted = allowShortcuts
            default: reply(["error":"invalid"]); return
            }
            guard permitted else {reply(["error":"disabled"]);return}
            guard device == active, !active.isEmpty, (streaming || controlConnected), online, !locked, !asleep,
                  (0...1.5).contains(Date().timeIntervalSince1970-sent)
                  else {reply(["error":"busy"]);return}
            if action == "status" {
                reply(pilot.snapshot())
            } else if action == "open", let key=m["app"] as? String {
                pilot.open(key) { ok in reply(ok ? ["opened":true] : ["error":"open"]) }
            } else {
                tools.perform(action: action, value: m["app"] as? String ?? "", reply: reply)
            }
        case "skydive":
            guard let action=m["action"] as? String,let request=m["request"] as? String else{return}
            perform(action,request:request)
        default: break
        }
    }

    func perform(_ action:String, request:String?=nil) {
        let id=startingID,device=active
        func respond(_ result:(Bool,String)) {
            actionFailed = !result.0
            note=tr(result.1)
            if let request,startingID==id,active==device,
               let bytes=try? JSONSerialization.data(withJSONObject:["request":request,"ok":result.0,"message":result.1]),
               let line=String(data:bytes,encoding:.utf8) {send(line)}
        }
        guard !locked && !asleep else {respond((false,"Mac 已锁定，请先完成系统登录。"));return}
        if request != nil {
            guard allowActions else {respond((false,"请在 Mac 主机「设置」允许手机使用 Skydive 快捷键。"));return}
            guard online,streaming,!active.isEmpty else {respond((false,"等待手机出现 Mac 画面后再试。"));return}
        }
        guard !commandBusy else {respond((false,"正在打开 Skydive，请稍候。"));return}
        if let shortcut=VoiceShortcut(action:action) {
            // Always allow the user to stop even after the input or audio mode changes.
            if shortcut == .listen {
                guard mode=="mobile" else {
                    respond((false,"在 Mac 停止主机，选择「手机麦克风」后再启动主机。"));return
                }
                guard AudioDevices.current==AudioDevices.micUID else {
                    respond((false,"在 Mac 主机点「将 Mac 声音输入切换到手机」。"));return
                }
            }
            respond(Sky.sendVoiceShortcut(shortcut))
            return
        }
        guard action=="open" else {respond((false,"请更新手机和 Mac 上的 Skydive Mobile。"));return}
        commandBusy=true
        Task {
            defer {commandBusy=false}
            if locked || asleep {return}
            if request != nil && (startingID != id || !online || active != device || !allowActions) {return}
            respond(await Sky.launch())
        }
    }

    func send(_ command:String) {
        if command=="revoke-all" || command=="revoke "+active {pointer.cancel();clearDesktopText()}
        guard let handle else{return}
        do {try handle.write(contentsOf: Data((command+"\n").utf8))}
        catch {self.error=tr("主机已断开。")}
    }
    func hideCode() {
        pairLink=""
        send("cancel")
    }
    func stop(explicit:Bool=true,restoreAudio:Bool=false) {
        cancelLoginVerification()
        clearDesktopText()
        pointer.cancel()
        if explicit {defaults.set(false,forKey:"resume");wasRunning=false}
        guard let child,phase != .stopping else {return}
        restoreAfterStop=explicit && restoreAudio && !locked && !asleep
        phase = .stopping
        pairLink=""
        send("stop")
        try? handle?.close()
        handle=nil
        let id=startingID
        Task {
            try? await Task.sleep(nanoseconds:3_000_000_000)
            if id==startingID && child.isRunning {child.terminate()}
        }
    }
    private func ended(_ id:UUID) {
        guard startingID==id else{return}
        clearDesktopText()
        pointer.cancel()
        if phase != .stopping && error.isEmpty { error=tr("主机已退出，请检查连接或重新启动。") }
        try? handle?.close()
        child=nil; handle=nil
        controlConnected=false
        duplexActive=false
        phase = .stopped;active="";streaming=false;speaking=false;pairLink=""
        p2pGrants=nil
        syncP2P()
        statusChanged?("off")
        if !wasRunning {restoreInput(confirmed:restoreAfterStop)}
        restoreAfterStop=false
        if let onStopped {onStopped()} else {resumeIfNeeded()}
    }

    func privacy(_ anchor:String) {
        if anchor=="ScreenCapture" && !readyForScreen {awaitingPermission?(.screen)}
        if anchor=="Accessibility" && !access {awaitingPermission?(.accessibility)}
        if anchor=="LocalNetwork" {awaitingPermission?(.localNetwork)}
        let path=anchor=="LocalNetwork" ? tr("隐私与安全性 → 本地网络") :
            anchor=="Accessibility" ? tr("隐私与安全性 → 辅助功能") : tr("隐私与安全性 → 屏幕与系统音频录制")
        openSettings("com.apple.preference.security?Privacy_"+anchor,path:path)
    }
    func askScreen() {
        guard !readyForScreen else {return}
        awaitingPermission?(.screen)
        if !CGRequestScreenCaptureAccess() {
            openSettings("com.apple.preference.security?Privacy_ScreenCapture",path:tr("隐私与安全性 → 屏幕与系统音频录制"))
        }
        refresh()
    }
}
