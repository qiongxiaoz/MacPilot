import AppKit
import LocalAuthentication

// This process can consent to one displayed plan. It has no installation capability.
@main struct ConfirmUpgrade {
    @MainActor static func main() {
        guard CommandLine.arguments.count == 2 else { exit(1) }
        let summary = CommandLine.arguments[1]
        guard !summary.isEmpty, summary.utf8.count <= 400,
              summary.split(separator:"\n").count <= 2,
              summary.replacingOccurrences(of:"\n",with:"").range(of:#"\p{C}"#,options:.regularExpression) == nil
        else { exit(1) }
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        // An async command-line main can leave the AppKit event loop as soon
        // as the alert closes, just when macOS starts its authentication UI.
        Task { @MainActor in await request(summary) }
        app.run()
        exit(1)
    }

    @MainActor private static func request(_ summary: String) async {
        let chinese = Locale.preferredLanguages.first?.hasPrefix("zh") == true
        NSApp.activate()
        let alert = NSAlert()
        alert.alertStyle = .warning
        alert.messageText = chinese ? "允许这一次 MacPilot 本地升级？" : "Allow this MacPilot upgrade once?"
        let body = chinese
            ? "签名和旧版安装包备份已核对。升级手机会中断通话。Mac 端需退出并重新打开才会生效。如果你没有发起这次升级，请取消。"
            : "Signatures and app backups were checked. Updating the phone interrupts the call. Reopen MacPilot on the Mac to use its new version. Cancel if you did not request this upgrade."
        alert.informativeText = summary + "\n\n" + body
        alert.addButton(withTitle:chinese ? "取消" : "Cancel")
        alert.addButton(withTitle:chinese ? "仅允许这一次" : "Allow once")
        guard alert.runModal() == .alertSecondButtonReturn else { exit(1) }
        // A paired mouse or a spoken instruction alone must not approve an update.
        let context = LAContext()
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error:nil) else { exit(2) }
        let reason = chinese ? "确认本次 MacPilot 本地升级" : "Confirm this local MacPilot upgrade"
        NSApp.activate()
        do {
            guard try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason:reason)
            else { exit(4) }
        } catch let failure as LAError {
            switch failure.code {
            case .userCancel: exit(1)
            case .appCancel, .systemCancel, .notInteractive: exit(3)
            default: exit(4)
            }
        } catch { exit(4) }
        FileHandle.standardOutput.write(Data("approved\n".utf8))
        exit(0)
    }
}
