import SwiftUI
import CoreImage.CIFilterBuiltins
import ServiceManagement

private let mint=Color(red:0.51,green:0.95,blue:0.78)
private let coral=Color(red:1,green:0.64,blue:0.55)
private let card=Color.white.opacity(0.055)
private let secondary=Color(red:0.66,green:0.72,blue:0.74)

struct ActionStyle:ButtonStyle {
    var primary=false
    var destructive=false
    @Environment(\.isEnabled) var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size:14,weight:.semibold)).frame(maxWidth:.infinity)
            .frame(height:41).foregroundStyle(primary ? Color.black : destructive ? coral : Color.white)
            .background(primary ? mint : destructive ? coral.opacity(0.13) : Color.white.opacity(0.09),
                        in: RoundedRectangle(cornerRadius:12))
            .opacity(!enabled ? 0.42 : configuration.isPressed ? 0.65 : 1)
    }
}

struct Dashboard:View {
    @ObservedObject var model: HostModel
    @State private var page:Int
    @AppStorage("setupStep") private var setupStep=0
    @State private var revoke:String?
    @State private var directChange:(id:String,grant:Bool)?
    @State private var loginChange:DirectGrants.LoginChange?
    @State private var copied=false
    @State private var confirmStop=false
    @State private var confirmInput=false
    @State private var codexProjectError:String?
    init(model:HostModel, page:Int?=nil) {
        self.model=model
        let defaults=UserDefaults.standard
        let first=defaults.object(forKey:"resume")==nil && !defaults.bool(forKey:"setupSeen")
        _page=State(initialValue:page ?? PermissionReturn.pending()?.page ?? (first || defaults.bool(forKey:"setupOpen") ? 4:0))
    }
    private var status:String {
        switch model.phase {
        case .stopped:return tr("未启动")
        case .starting:return tr("正在启动")
        case .waiting:return model.locked ? tr("Mac 已锁定"):tr("等待手机连接")
        case .connected:
            if model.duplexActive { return tr("正在转发 Codex 声音") }
            return model.speaking ? tr("正在接收语音") : model.controlConnected ? tr("工具已连接") :model.streaming ? tr("正在共享屏幕"):tr("正在连接")
        case .stopping:return tr("正在停止")
        }
    }

    var body:some View {
        VStack(alignment:.leading,spacing:18) {
            HStack(spacing:9) {
                Image(systemName:"chevron.down.2").font(.system(size:20,weight:.black)).foregroundStyle(mint)
                Text("MacPilot").font(.system(size:20,weight:.bold))
                Spacer()
                Menu {
                    Picker(tr("语言"),selection:$model.language){
                        Text(tr("跟随系统")).tag("system")
                        Text("简体中文").tag("zh")
                        Text("English").tag("en")
                    }
                } label:{
                    Image(systemName:"globe").accessibilityLabel(tr("语言"))
                }.menuStyle(.borderlessButton).fixedSize().help(tr("选择语言"))
                Circle().fill(model.speaking ? coral : model.online ? mint : secondary).frame(width:7,height:7)
                Text(status).foregroundStyle(secondary).font(.system(size:13,weight:.medium))
            }
            if !model.pairLink.isEmpty {
                pairing
            } else if page==4 {
                SetupGuide(model:model,step:$setupStep,leave:{destination in
                    UserDefaults.standard.set(true,forKey:"setupSeen")
                    UserDefaults.standard.set(false,forKey:"setupOpen")
                    page=destination
                },stop:{
                    if model.usingMic && model.savedInput {confirmStop=true} else {model.stop()}
                })
            } else {
                Picker("",selection:$page) {
                    Text(tr("主机")).tag(0)
                    Text(tr("手机")+" · \(model.devices.count)").tag(1)
                    Text(tr("远程登录")).tag(3)
                    Text(tr("设置")).tag(2)
                }.pickerStyle(.segmented).labelsHidden()
                ScrollView(showsIndicators:false) {
                    VStack(alignment:.leading,spacing:15) {
                        if page==0 { home }
                        if page==1 { devices }
                        if page==2 { settings }
                        if page==3 { remoteLogin }
                        if !model.error.isEmpty && !(page==0 && model.hasNetworkIssue) {
                            HStack(alignment:.top) {
                                Image(systemName:"exclamationmark.circle")
                                GuideIssue(model:model,message:model.error)
                                Spacer()
                                Button { model.clearNetworkIssue();model.error="" } label:{Image(systemName:"xmark")}.buttonStyle(.plain)
                            }.foregroundStyle(coral)
                        }
                        if !model.note.isEmpty {
                            GuideFeedback(model:model).font(.callout).foregroundStyle(secondary)
                        }
                    }.frame(maxWidth:.infinity,alignment:.leading)
                }
                HStack(spacing:12) {
                    Label(model.p2p.state == .connected ? tr("公网直连") : model.network=="headscale" ? tr("IP 直连") : model.network=="tailnet" ? tr("Tailscale 私网"):tr("局域网"),systemImage:"lock.shield")
                    Spacer()
                    Button(tr("新手引导")) {
                        model.refresh()
                        UserDefaults.standard.set(true,forKey:"setupOpen")
                        page=4
                    }.buttonStyle(.plain).foregroundStyle(mint)
                    Button(tr("退出应用")) { PermissionReturn.clear(); NSApp.terminate(nil) }.buttonStyle(.plain)
                }.font(.caption).foregroundStyle(secondary)
            }
        }.padding(.horizontal,24).padding(.vertical,22)
        .frame(width:492,height:590)
        .background(Color(red:0.044,green:0.065,blue:0.077))
        .preferredColorScheme(.dark).tint(mint)
        .animation(.easeOut(duration:0.17),value:page)
        .onAppear { model.visiblePage=page }
        .sheet(item:$model.guideArticle) { topic in
            GuideArticle(model:model,topic:topic)
        }
        .onChange(of:page) { _,newPage in model.visiblePage=newPage }
        .onChange(of:model.online) { _,online in if !online {directChange=nil;loginChange=nil} }
        .onChange(of:model.locked) { _,locked in if locked {loginChange=nil} }
        .alert(loginChange?.grant == true ? tr("允许这部手机在锁屏时登录？") : tr("撤销这部手机的锁屏登录？"),
               isPresented:Binding(get:{loginChange != nil},set:{if !$0 {loginChange=nil}}),
               presenting:loginChange) { change in
            Button(change.grant ? tr("在 Mac 上验证") : tr("撤销登录权限"),
                   role:change.grant ? nil : .destructive) {
                model.changeLogin(change)
            }.disabled(model.verifyingLogin || model.loginChange(for:change.id) != change)
            Button(tr("取消"),role:.cancel){}
        } message:{ change in
            Text(change.id.uppercased()+"\n"+(change.grant
                ? tr("请核对手机编号。授权后，这部手机可通过公网直连使用屏幕共享登录。每次仍须验证手机指纹。手机可选择在本机加密保存 Mac 账号和密码。")
                : tr("这部手机的锁屏登录权限将被撤销。公网直连和局域网配对不变。")))
        }
        .alert(directChange?.grant == true ? tr("允许这部手机公网直连？") : tr("撤销这部手机的公网授权？"),
               isPresented:Binding(get:{directChange != nil},set:{if !$0 {directChange=nil}}),
               presenting:directChange) { change in
            Button(change.grant ? tr("授权公网直连") : tr("撤销公网授权"),
                   role:change.grant ? nil : .destructive) {
                if let command=model.directGrantCommand(for:change.id,grant:change.grant) {
                    model.send(command)
                }
            }.disabled(model.directGrantCommand(for:change.id,grant:change.grant) == nil)
            Button(tr("取消"),role:.cancel){}
        } message:{ change in
            Text(change.id.uppercased()+"\n"+(change.grant
                ? tr("请核对手机编号。授权后，用这部手机在同一 Wi-Fi 下重新连接一次，之后即可跨网络直连。")
                : tr("这部手机的公网连接将结束。局域网配对和其他手机的授权不变。")))
        }
        .alert(tr("撤销配对？"),isPresented:Binding(get:{revoke != nil},set:{if !$0 {revoke=nil}}),presenting:revoke) { id in
            Button(tr("撤销"),role:.destructive) {model.send(id=="all" ? "revoke-all":"revoke "+id)}
            Button(tr("取消"),role:.cancel){}
        } message:{ _ in Text(tr("对应手机的串流和新版内置登录授权将结束。外部查看器的会话需在系统屏幕共享中单独关闭。")) }
        .alert(tr("停止主机"),isPresented:$confirmStop) {
            Button(tr("停止并保留手机麦克风")){model.stop()}
            Button(tr("已结束监听，停止并恢复原输入")){model.stop(restoreAudio:true)}
            Button(tr("取消"),role:.cancel){}
        } message:{ Text(tr("恢复原输入可能让正在监听的应用接收环境声音。")) }
        .alert(tr("恢复 Mac 原输入？"),isPresented:$confirmInput) {
            Button(tr("已结束监听，恢复原输入")){model.restoreInput(confirmed:true)}
            Button(tr("取消"),role:.cancel){}
        } message:{Text(tr("请先确认 Skydive 已停止监听。"))}
    }

    private func networkGuide() {
        setupStep=1
        UserDefaults.standard.set(true,forKey:"setupOpen")
        page=4
    }

    @ViewBuilder private var home:some View {
        if model.hasNetworkIssue {
            NetworkRecovery(model:model,guide:networkGuide)
        } else {
            startPanel
        }
        connectionPanel
    }

    private var startPanel:some View {
        VStack(alignment:.leading,spacing:14) {
            HStack(spacing:16) {
                Image(systemName:model.speaking ? "waveform" : "macbook.and.iphone")
                    .font(.system(size:38,weight:.regular)).foregroundStyle(model.speaking ? coral : mint)
                VStack(alignment:.leading,spacing:6) {
                    Text(model.locked ? tr("已暂停共享") : model.active.isEmpty ? (model.online ? tr("可随时重连"):tr("手机配对")):tr("已连接 · ")+String(model.active.prefix(8)).uppercased())
                        .font(.system(size:20,weight:.semibold))
                    Text(model.locked ? tr("解锁后可恢复连接") : model.toolsOnly || model.controlConnected ? tr("仅传输工具数据，不共享屏幕") : model.online ? tr("仅在手机连接后共享画面") : tr("启动主机后，用手机扫码配对一次。"))
                        .font(.callout).foregroundStyle(secondary)
                }
            }
            Toggle(tr("仅工具和文件 · 无需录屏"), isOn:$model.toolsOnly)
                .toggleStyle(.switch).disabled(model.started)
            if model.toolsOnly {
                Button(tr("选择手机可用的工具")) {page=2}.buttonStyle(.link)
            }
            if !model.readyForScreen && !model.toolsOnly {
                Button(tr("允许屏幕录制")) {model.askScreen()}.buttonStyle(ActionStyle(primary:true))
            } else {
                HStack(spacing:10) {
                    if model.online {
                        if model.active.isEmpty && !model.locked {
                            Button(tr("添加手机")) {copied=false;model.send("pair")}
                                .buttonStyle(ActionStyle(primary:true))
                        }
                        Button(tr("停止主机")) {
                            if model.usingMic && model.savedInput {confirmStop=true} else {model.stop()}
                        }.buttonStyle(ActionStyle(destructive:true))
                    } else {
                        Button(model.started ? status:tr("启动主机")) {model.start()}
                            .buttonStyle(ActionStyle(primary:true)).disabled(model.started)
                    }
                }
            }
        }.padding(17).background(card,in:RoundedRectangle(cornerRadius:18))
    }

    @ViewBuilder private var connectionPanel:some View {
        PublicDirectPanel(model:model)
        VStack(alignment:.leading,spacing:12) {
            choice(tr("连接方式")) {
                NetworkPicker(model:model).frame(width:308)
            }
            if model.network=="headscale" {
                DirectAddress(model:model)
            } else if model.network=="lan" {
                LANPicker(model:model)
            }
            if !model.toolsOnly {
                choice(tr("共享屏幕")){
                    Picker("",selection:$model.currentScreen) {
                        Text(tr("主显示器")).tag("main")
                        ForEach(model.screens.keys.sorted(),id:\.self){id in
                            Text(model.screens[id] ?? id).tag(id)
                        }
                    }.labelsHidden().frame(width:255)
                }
                choice(tr("手机声音")){
                    Picker("",selection:$model.mode) {
                        Text(tr("仅测音")).tag("meter")
                        Text(tr("手机麦克风")).tag("mobile")
                        Text(tr("关闭音频")).tag("off")
                    }.labelsHidden().pickerStyle(.segmented).frame(width:255)
                }
            }
        }.disabled(model.started).padding(15).background(card,in:RoundedRectangle(cornerRadius:15))
        if model.network != "tailnet" && model.active.isEmpty {FirewallTip(model:model)}
        if !model.online && !model.hasNetworkIssue {
            Button(action:networkGuide) {
                Label(tr("连接教程"),systemImage:"book")
            }.buttonStyle(.plain).foregroundStyle(mint)
        }
        if !model.toolsOnly && model.mode=="mobile" {
            if !model.hasMic {
                DriverHelp(model:model)
            } else if !model.usingMic {
                Button(tr("将 Mac 声音输入切换到手机")) {model.changeInput()}.buttonStyle(ActionStyle())
            } else {
                Label(tr("当前输入为 Skydive Mobile Mic"),systemImage:"mic.fill").foregroundStyle(mint)
            }
            if #available(macOS 14.2, *) {
                Toggle(tr("允许已配对手机使用双向语音（Codex）"),isOn:$model.allowDuplex)
                    .disabled(!model.hasMic && !model.allowDuplex)
                Text(tr("手机开启后，Codex 桌面端的所有声音（含提示音）转到手机，Mac 暂停播放。请在 Codex 窗口接通和挂断。退出 MacPilot 后授权失效。"))
                    .font(.callout).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
            } else {
                Text(tr("双向语音需要 macOS 14.2 或更高版本。")).foregroundStyle(secondary)
            }
        }
        if !model.toolsOnly {
            HStack {
                Button(tr("打开 Skydive")) {model.perform("open")}.buttonStyle(ActionStyle())
                Button(tr("结束监听")) {model.perform("end")}.buttonStyle(ActionStyle())
            }
        }
        Text(model.toolsOnly ? tr("扫码后选择「仅连接工具」。文件收发可从已配对手机的首页打开。") : model.online ? tr("关闭窗口后主机会在菜单栏待命。手机停止送音不会结束 Skydive 监听。"):
            model.network=="headscale" ? tr("使用 Mac 的 Tailscale IPv4 直连，扫码验证证书。适用于 Tailscale 和 Headscale。") :
            model.network=="tailnet" ? tr("使用 Headscale 或未启用 MagicDNS 时，请选择「IP 直连」。") :
            tr("首次配对时，请将手机和 Mac 连接到同一局域网。"))
            .foregroundStyle(secondary).font(.callout).fixedSize(horizontal:false,vertical:true)
    }

    private func choice<C:View>(_ label:String,@ViewBuilder content:()->C) -> some View {
        HStack{Text(label);Spacer();content()}
    }
    private var pairing:some View {
        VStack(spacing:15) {
            Text(tr("配对新手机")).font(.title2.bold())
            Text(tr("手机打开 MacPilot，点「扫描配对码」。")).foregroundStyle(secondary)
            if let image=Self.qr(model.pairLink) {
                Image(nsImage:image).interpolation(.none).resizable().frame(width:240,height:240)
                    .padding(22).background(.white,in:RoundedRectangle(cornerRadius:18))
            }
            TimelineView(.periodic(from:.now,by:1)){ _ in
                let secs=max(0,Int(model.expires.timeIntervalSinceNow))
                Text(String(format:tr("一次有效  ·  %d:%02d"),secs/60,secs%60)).monospacedDigit().foregroundStyle(mint)
            }
            HStack {
                Button(copied ? tr("已复制"):tr("复制配对链接")) {
                    let board=NSPasteboard.general
                    board.prepareForNewContents(with:.currentHostOnly)
                    board.setString(model.pairLink,forType:.string)
                    let stamp=board.changeCount
                    copied=true
                    DispatchQueue.main.asyncAfter(deadline:.now()+60) {
                        if board.changeCount==stamp {board.clearContents()}
                    }
                }.buttonStyle(ActionStyle())
                Button(tr("取消配对")) {model.hideCode()}.buttonStyle(ActionStyle())
            }
        }.frame(maxWidth:.infinity,maxHeight:.infinity)
    }

    static func qr(_ text:String)->NSImage? {
        let filter=CIFilter.qrCodeGenerator()
        filter.message=Data(text.utf8)
        filter.correctionLevel="M"
        guard let image=filter.outputImage?.transformed(by:CGAffineTransform(scaleX:8,y:8)),
              let cg=CIContext().createCGImage(image,from:image.extent) else{return nil}
        return NSImage(cgImage:cg,size:NSSize(width:cg.width,height:cg.height))
    }

    @ViewBuilder private var devices:some View {
        if model.devices.isEmpty {
            VStack(spacing:18){
                Image(systemName:"iphone").font(.system(size:42)).foregroundStyle(mint)
                Text(model.online ? tr("暂无已配对的手机"):tr("启动主机后查看已配对的手机"))
                Button(model.online ? tr("添加手机"):tr("返回主机")) {
                    if model.online {copied=false;model.send("pair")} else {page=0}
                }.buttonStyle(ActionStyle(primary:true)).frame(width:180).disabled(model.locked)
            }.padding(.top,88).frame(maxWidth:.infinity)
        } else {
            if !model.p2pEnabled {
                HStack {
                    Text(tr("如需跨网络连接，请先开启公网直连。")).foregroundStyle(secondary)
                    Spacer()
                    Button(tr("打开主机")){page=0}
                }
            } else if model.p2pGrants?.remaining == 0 {
                Text(tr("公网授权已满，请先撤销一部手机的公网授权。")).foregroundStyle(coral)
            }
            if model.p2pGrants?.failed == true {
                Text(tr("未能更新手机授权。请检查直连设置后重试。")).foregroundStyle(coral)
            }
            ForEach(model.devices,id:\.self){id in phoneCard(id)}
            Button(tr("添加另一部手机")){copied=false;model.send("pair")}
                .buttonStyle(ActionStyle()).disabled(!model.online || !model.active.isEmpty || model.locked)
            Button(tr("撤销全部配对")){revoke="all"}.buttonStyle(ActionStyle(destructive:true)).disabled(!model.online)
            Text(tr("每部手机单独授权。同一时间只允许一部手机使用远程桌面和语音。")).foregroundStyle(secondary)
        }
    }

    private func phoneCard(_ id:String) -> some View {
        VStack(spacing:10) {
            HStack(spacing:12) {
                Image(systemName:"iphone").font(.title2).foregroundStyle(mint)
                VStack(alignment:.leading,spacing:4) {
                    Text(model.active==id ? tr("正在连接的手机"):tr("已配对手机"))
                    Text(id.uppercased()).font(.system(.caption,design:.monospaced)).foregroundStyle(secondary)
                }
                Spacer()
                Button(tr("撤销配对")){revoke=id}.disabled(!model.online)
            }
            if let grants=model.p2pGrants {
                let allowed=grants.devices.contains(id)
                Divider()
                HStack {
                    Label(allowed ? tr("公网直连已授权") : tr("公网直连未授权"),systemImage:"globe")
                        .foregroundStyle(allowed ? mint : secondary)
                    Spacer()
                    Button(allowed ? tr("撤销公网授权") : tr("授权公网直连")) {
                        directChange=(id,!allowed)
                    }.disabled(model.directGrantCommand(for:id,grant:!allowed) == nil)
                }
                if allowed {
                    let loginAllowed=grants.loginGranted.contains(id)
                    let change=model.loginChange(for:id)
                    HStack {
                        Label(loginAllowed ? tr("锁屏登录已授权") : tr("锁屏登录未授权"),systemImage:"lock.desktopcomputer")
                            .foregroundStyle(loginAllowed ? mint : secondary)
                        Spacer()
                        Button(loginAllowed ? tr("撤销登录权限") : tr("允许锁屏登录")) {
                            loginChange=change
                        }.disabled(model.verifyingLogin || change == nil)
                    }
                    if !loginAllowed && change == nil && model.online && !model.p2p.address.isEmpty && !model.locked {
                        Text(model.loginGrantMode
                            ? tr("请更新安卓端并设置指纹，再用这部手机在同一 Wi-Fi 下重新连接一次。")
                            : tr("请先选择「同一网络」，关闭「仅工具和文件」，再启动主机。"))
                            .font(.callout).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
                    }
                }
            }
        }.padding(14).background(card,in:RoundedRectangle(cornerRadius:13))
    }

    private var remoteLogin: some View {
        VStack(alignment:.leading,spacing:15) {
            Label(tr("锁屏后，从手机登录"),systemImage:"lock.desktopcomputer")
                .font(.title3.bold())
            Text(tr("锁屏时停止画面和语音。只有已配对的手机能检查状态。"))
                .foregroundStyle(secondary)
            VStack(alignment:.leading,spacing:13) {
                Label(model.sharingDetected ? tr("检测到系统屏幕共享服务") : model.checkedSharing ? tr("未检测到系统屏幕共享") : tr("正在检查系统服务"),
                      systemImage:model.sharingDetected ? "checkmark.circle" : "exclamationmark.circle")
                    .foregroundStyle(model.sharingDetected ? mint:coral)
                Text(tr("在「系统设置 → 通用 → 共享」中打开屏幕共享，访问范围选「仅这些用户」，只添加自己的 Mac 账户。无需开启 VNC 密码或 SSH。"))
                    .font(.callout).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
                HStack {
                    Button(tr("打开共享设置")){model.openSharingSettings()}.buttonStyle(ActionStyle(primary:true))
                    Button(tr("重新检查")){model.checkSharing()}.buttonStyle(ActionStyle())
                }
            }.padding(15).background(card,in:RoundedRectangle(cornerRadius:15))
            Text(tr("公网直连")).font(.headline)
            Text(tr("选择「同一网络」，关闭「仅工具和文件」，开启公网直连。在「手机」中授权公网直连。用安卓手机在同一 Wi-Fi 下重新连接一次，再回到该手机的卡片，点「允许锁屏登录」并在 Mac 本机验证。"))
                .font(.callout).fixedSize(horizontal:false,vertical:true)
            Button(tr("管理手机授权")){page=1}.buttonStyle(ActionStyle())
            Text(tr("使用 Tailscale 私网时，两端登录同一账号并选择 Tailscale 域名模式配对。"))
                .font(.callout).fixedSize(horizontal:false,vertical:true)
            Text(tr("验证远程访问")).font(.headline)
            Text(tr("保持 Mac 唤醒并锁屏。在手机点「连接 Mac → 在 App 内登录」，验证指纹后使用已存信息或手动输入 Mac 账号密码。无法唤醒睡眠中的 Mac 或解锁 FileVault。"))
                .font(.callout).fixedSize(horizontal:false,vertical:true)
            Text(tr("仅在可信网络中使用屏幕共享。请关闭手机 Wi-Fi，通过移动网络验证连接。"))
                .foregroundStyle(secondary).font(.caption).fixedSize(horizontal:false,vertical:true)
        }
    }

    @ViewBuilder private var settings:some View {
        VStack(alignment:.leading,spacing:12) {
            Label(tr("手机工具"), systemImage:"square.grid.2x2").font(.headline)
            Toggle(tr("允许已配对手机查看状态、启动和切换应用"),isOn:$model.allowPilot)
            Toggle(tr("查看进程与请求退出应用"),isOn:$model.allowProcesses)
            Toggle(tr("双向传输剪贴板文本"),isOn:$model.allowClipboard)
            Toggle(tr("音量和自定快捷指令"),isOn:$model.allowShortcuts)
            if model.allowShortcuts {
                Text(tr("在「快捷指令」中创建 MacPilot 文件夹，把要从手机执行的指令放进去。"))
                    .font(.caption).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
            }
            Toggle(tr("允许已配对手机发起 Codex 语音通话（实验）"),isOn:$model.allowCodex)
            if model.allowCodex { codexOptions }
            Toggle(tr("文件收发"),isOn:$model.allowFiles)
            if model.allowFiles {
                Button(action:model.showSharedFolder) {
                    Label(tr("打开 MacPilot Share 文件夹"),systemImage:"folder")
                }.buttonStyle(.link)
            }
        }.toggleStyle(.switch).padding(15).background(card,in:RoundedRectangle(cornerRadius:15))
        VStack(alignment:.leading,spacing:14) {
            Toggle(tr("登录时启动"),isOn:Binding(get:{model.login},set:model.setLogin))
            if !model.toolsOnly { streamingOptions }
        }.toggleStyle(.switch).padding(15).background(card,in:RoundedRectangle(cornerRadius:15))
        if !model.toolsOnly {
            streamingPermissions
        } else if model.savedInput {
            Button(tr("恢复原输入")){confirmInput=true}.disabled(model.started)
        }
    }

    private var codexOptions:some View {
        VStack(alignment:.leading,spacing:9) {
            Text(tr("普通通话使用临时只读会话。两种通话都使用此 Mac 的 Codex 账号额度。退出 MacPilot 后关闭语音并清除项目授权。"))
            Label(tr("语音开发"),systemImage:"folder.badge.gearshape")
                .font(.callout.weight(.semibold)).foregroundStyle(.white)
            Text(tr("可逐个添加项目文件夹。所有已配对手机都可从列表中选择项目，让 Codex 修改其中的文件。"))
            Text(tr("正常挂断项目通话后，MacPilot 会在 Codex 中另存文字记录。本机保留近期文字，不保存录音。用同一手机重拨同一项目时，MacPilot 会把最近最多 12 条消息发给 Codex，方便接着聊。"))
            Text(tr("意外断线后，正在执行的任务最多保留 60 秒，等待手机重连。挂断、撤销写入、关闭语音或锁定 Mac 会立即请求结束任务。"))
            ForEach(model.codexProjects,id:\.self) { path in
                HStack(spacing:8) {
                    Text(verbatim:path).font(.system(.caption,design:.monospaced))
                        .foregroundStyle(mint).textSelection(.enabled)
                        .frame(maxWidth:.infinity,alignment:.leading)
                    Button(tr("撤销写入"),role:.destructive) {
                        model.revokeCodexProject(path)
                    }.fixedSize()
                }
            }
            HStack(spacing:12) {
                Button(tr("添加项目文件夹…"),action:chooseCodexProject)
                    .alert(codexProjectError ?? "",isPresented:Binding(
                        get:{codexProjectError != nil},set:{if !$0 {codexProjectError=nil}})) {}
                if model.codexProjects.count > 1 {
                    Button(tr("撤销全部写入"),role:.destructive,action:model.clearCodexProjects)
                }
            }.font(.callout)
        }.font(.caption).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
    }

    private func chooseCodexProject() {
        let panel=NSOpenPanel()
        panel.title=tr("语音开发")
        panel.message=tr("可逐个添加项目文件夹。所有已配对手机都可从列表中选择项目，让 Codex 修改其中的文件。")
        panel.prompt=tr("授权写入")
        panel.canChooseFiles=false
        panel.canChooseDirectories=true
        panel.canCreateDirectories=true
        panel.allowsMultipleSelection=false
        panel.resolvesAliases=true
        if let path=model.codexProjects.last {
            panel.directoryURL=URL(fileURLWithPath:path,isDirectory:true).deletingLastPathComponent()
        }
        guard panel.runModal() == .OK, let url=panel.url else {return}
        codexProjectError=model.addCodexProject(url)
    }

    @ViewBuilder private var streamingOptions:some View {
        Text(tr("登录时启动可在进入 Mac 账户后打开主机。自动切换输入会影响使用系统麦克风的其他应用。两项都可在「设置」关闭。")).font(.callout).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
        Toggle(tr("主机启动时打开 Skydive"),isOn:$model.launchSky)
        Toggle(tr("允许已配对手机打开 Skydive 和发送语音快捷键"),isOn:$model.allowActions)
        Toggle(tr("允许已配对手机操控鼠标（需要辅助功能）"),isOn:$model.allowClicks)
        Toggle(tr("允许已配对手机向 Codex 输入文字"),isOn:$model.allowDesktopText)
            .disabled(!model.allowClicks)
        Toggle(tr("允许已配对手机向其他应用输入文字"),isOn:$model.allowOtherText)
            .disabled(!model.allowClicks)
        if model.allowDesktopText || model.allowOtherText {
            Text(tr("仅向当前可验证的输入框填入单行文字，需手动发送。请勿输入敏感信息。语音期间暂停，退出 MacPilot 后关闭。"))
                .font(.caption).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
        }
        Toggle(tr("允许已配对手机切换桌面和全屏应用"),isOn:$model.allowSpaces)
        if model.allowSpaces {
            Text(tr("在手机全景画面上单指左右滑动。需要辅助功能和 Mac 默认的 Control + 左右方向键。"))
                .font(.caption).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
        }
        Toggle(tr("手机麦克风模式下自动切换 Mac 输入"),isOn:$model.switchMic).disabled(model.started)
        Divider()
        choice(tr("串流宽度")) {
            Picker("",selection:$model.width) {
                Text(tr("1280 · 省流")).tag(1280)
                Text(tr("1920 · 标准")).tag(1920)
                Text(tr("2560 · 高清")).tag(2560)
                Text(tr("3024 · 超清")).tag(3024)
            }.labelsHidden().frame(width:210)
        }.disabled(model.started)
        Text(tr("文字偏小可选 3024 · 超清。网络不稳定时选 1280 · 省流。更改前请先停止主机。"))
            .font(.caption).foregroundStyle(secondary).fixedSize(horizontal:false,vertical:true)
    }

    @ViewBuilder private var streamingPermissions:some View {
        VStack(spacing:13) {
            choice(model.readyForScreen ? tr("屏幕录制已允许"):tr("未允许屏幕录制")) {
                Button(tr("系统设置")){model.privacy("ScreenCapture")}
            }
            choice(model.access ? tr("辅助功能已允许"):tr("辅助功能 · 快捷键和点击需要")) {
                Button(tr("系统设置")){model.privacy("Accessibility")}
            }
            choice(model.hasMic ? tr("已安装 Skydive Mobile Mic"):tr("未检测到手机麦克风")) {
                Button(tr("声音设置")){NSWorkspace.shared.open(URL(string:"x-apple.systempreferences:com.apple.Sound-Settings.extension")!)}
            }
            choice(tr("麦克风与权限")) {
                Button(tr("刷新")){model.refresh()}
                Button(tr("恢复原输入")){confirmInput=true}.disabled(model.started || !model.savedInput)
            }
        }.padding(15).background(card,in:RoundedRectangle(cornerRadius:15))
        Text(tr("更改串流设置前请先停止主机。Mac 需保持唤醒、登录且已解锁。仅使用语音控制时才需要配置 Skydive。"))
            .foregroundStyle(secondary).font(.callout).fixedSize(horizontal:false,vertical:true)
    }
}

private struct PublicDirectPanel:View {
    @ObservedObject var model:HostModel
    @State private var draft=""

    private var status:String {
        if !model.p2pEnabled {return tr("未开启")}
        if model.p2p.state == .missingCredential {return tr("缺少可用的信令凭据")}
        if !model.online {return tr("等待主机启动")}
        switch model.p2p.state {
        case .off:return tr("未开启")
        case .missingCredential:return tr("缺少可用的信令凭据")
        case .waiting:return tr("等待直连")
        case .online:return tr("可远程发现")
        case .connected:
            return tr("已连接") + (model.p2p.route.map{" · " + $0.label} ?? "")
        case .error:return tr("公网直连暂不可用")
        }
    }

    var body:some View {
        let invalid=DirectSettings.origin(draft) == nil
        let needsSetup=model.p2p.state == .missingCredential
        let failed=model.p2p.state == .error || (model.p2pEnabled && model.p2p.state == .off)
        VStack(alignment:.leading,spacing:9) {
            HStack {
                Label(tr("公网直连"),systemImage:"globe")
                Spacer()
                Text(status).font(.caption).foregroundStyle(needsSetup || failed ? coral : model.p2pEnabled ? mint : secondary)
                Toggle(tr("公网直连"),isOn:Binding(get:{model.p2pEnabled},set:{enabled in
                    model.configureP2P(enabled:enabled,origin:draft)
                    if enabled {draft=model.p2pOrigin}
                })).labelsHidden().toggleStyle(.switch).disabled(!model.p2pEnabled && invalid)
            }
            HStack {
                Text(tr("信令地址")).font(.callout)
                TextField("https://signal.example.org",text:$draft)
                    .textFieldStyle(.roundedBorder).disableAutocorrection(true)
                    .accessibilityLabel(tr("信令地址")).disabled(model.p2pEnabled)
                if needsSetup || failed {
                    Button(tr("重试直连")) {model.configureP2P(enabled:true,origin:model.p2pOrigin)}
                }
            }
            if !model.p2pEnabled && !draft.isEmpty && invalid {
                Text(tr("仅填写 HTTPS 域名，请去掉路径、端口和参数。")).foregroundStyle(coral)
            } else if needsSetup {
                Text(tr("请在 Mac 上配置私有的 directory.auth 凭据文件，再重试直连。")).foregroundStyle(coral)
            } else if failed {
                Text(tr("请检查信令地址和凭据。仍可使用局域网连接。")).foregroundStyle(coral)
            }
            if let stats=model.p2p.stats {
                Text(verbatim:stats).font(.caption).monospacedDigit().foregroundStyle(mint)
            }
            Text(tr("开启后，在「手机」中逐台授权。每部手机需在同一 Wi-Fi 下重新连接一次，同步直连设置。优先使用局域网，外出时自动尝试公网直连，不使用中继。"))
                .foregroundStyle(secondary)
            if model.p2pEnabled {
                Text(tr("关闭公网直连后可修改信令地址。")).foregroundStyle(secondary)
            }
        }.font(.callout).fixedSize(horizontal:false,vertical:true)
            .padding(15).background(card,in:RoundedRectangle(cornerRadius:15))
            .onAppear {draft=model.p2pOrigin}
    }
}
