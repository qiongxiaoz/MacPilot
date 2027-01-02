<p align="center">
  <a href="#产品演示"><picture><source media="(max-width: 700px)" srcset="assets/readme/hero-zh-mobile.webp"><img src="assets/readme/hero-zh.webp" width="100%" alt="Skydive Mobile · 在 Android 上掌控 Mac 桌面，滑动操控，自由对话。"></picture></a>
</p>

<p align="center">
  <a href="README.md">English</a> · <strong>简体中文</strong> &nbsp; <a href="RELEASE_NOTES.zh-CN.md"><img src="assets/readme/release.svg" height="22" alt="版本 v0.4.5"></a> <a href="LICENSE"><img src="assets/readme/license.svg" height="22" alt="MIT 开源许可"></a><br>
  <a href="#产品演示">演示</a> &nbsp;·&nbsp; <a href="GETTING_STARTED.md">教程</a> &nbsp;·&nbsp; <a href="#让你的agent安装">Agent&nbsp;安装</a> &nbsp;·&nbsp; <a href="#从源码构建">源码</a>
</p>

<p align="center">
  <strong>Skydive Mobile</strong> 是为 OpenAI <a href="https://learn.chatgpt.com/docs/features/skydive">Skydive</a> 独立开发的开源 Android 应用，支持远程操控 Mac 桌面与语音对话。
</p>

## 获取应用

下载 Mac 主机（Apple 芯片）与 Android 客户端，或[从源码构建两端应用](#从源码构建)。

<p align="center">
  <a href="https://github.com/kisara115522/Skydive-Mobile/releases/download/v0.4.5/Skydive-Mobile-0.4.5-Mac-arm64.pkg"><picture><source media="(max-width: 700px)" srcset="assets/readme/mac-zh-mobile.webp"><img src="assets/readme/mac-zh.webp" width="48%" alt="下载 Mac 主机 · Apple 芯片 · macOS 14+ · PKG"></picture></a>&nbsp;&nbsp;<a href="https://github.com/kisara115522/Skydive-Mobile/releases/download/v0.4.5/Skydive-Mobile-0.4.5-Android.apk"><picture><source media="(max-width: 700px)" srcset="assets/readme/android-zh-mobile.webp"><img src="assets/readme/android-zh.webp" width="48%" alt="下载 Android 客户端 · Android 10+ · APK"></picture></a>
</p>

<p align="center">
  <a href="RELEASE_NOTES.zh-CN.md#验证下载文件">验证下载文件</a> &nbsp;·&nbsp; iOS&nbsp;<strong>Coming soon</strong>
</p>

## 产品演示

<p align="center">
  <a href="https://raw.githubusercontent.com/kisara115522/Skydive-Mobile/main/assets/demo/skydive-zh.mp4"><picture><source media="(max-width: 700px)" srcset="assets/readme/tour-zh-mobile.webp"><img src="assets/readme/tour-zh.webp" width="100%" alt="操作演示 · 扫码配对、鼠标操控、语音对话、原位重连。点击打开有声视频。"></picture></a>
</p>

<p align="center">
  <a href="https://raw.githubusercontent.com/kisara115522/Skydive-Mobile/main/assets/demo/skydive-zh.mp4"><strong>下载 v0.4.1 原版有声演示</strong></a> &nbsp;·&nbsp; 24 秒 &nbsp;·&nbsp; MP4
</p>

<details>
<summary>在本页观看 v0.4.1 原版演示（静音）</summary>

<p align="center">
  <img src="https://raw.githubusercontent.com/kisara115522/Skydive-Mobile/main/assets/demo/skydive-zh.gif" width="288" alt="Skydive Mobile 配对、横屏、操控、语音和重新连接演示">
</p>

</details>

## 让你的agent安装

将以下提示词发送给可操作这台 Mac 的智能助手。[查看完整安装与检查流程](install/zh.md)

```text
请读取以下指南，在我的 Mac 和 Android 手机上安装并验证 Skydive Mobile。
https://raw.githubusercontent.com/kisara115522/Skydive-Mobile/main/install/zh.md
```

## 首次连接

1. **打开 Mac 主机。** 在「应用程序」中打开 Skydive Mobile，按引导允许屏幕录制。若 macOS 提示退出并重新打开，按提示重开应用。点击菜单栏双箭头可随时打开主机面板。
2. **选择共享屏幕。** 两端接入同一 Wi-Fi，在 Mac 选择「同一网络」和运行 Skydive 的显示器，将手机声音设为「仅测音」，点击「启动主机 → 添加手机」。使用 MacPilot 时，外出可选[公网直连或 Tailscale](GETTING_STARTED.md#在外面使用)。
3. **扫描 Mac 上的配对码。** 在 Android 上点击「扫描配对码」，核对 Mac 地址后点击「连接」。每个配对码限用一次，5 分钟内有效。下次点击「连接 Mac」即可访问。

<p align="center">
  <img src="shared/guide/add.png" width="37%" alt="Mac 主机上的添加手机按钮">
  <img src="shared/guide/pair.png" width="37%" alt="Mac 配对码示例">
  <img src="assets/android.png" width="20%" alt="Android 首页上的扫描配对码按钮">
</p>

两端默认跟随系统语言。点击 Mac 主机面板顶部的地球图标或 Android 首页底部的「语言」，可分别切换简体中文和英文。

[首次安装与权限图解](GETTING_STARTED.md) · [Mac 主机指南](mac/README.zh-CN.md) · [常见问题](GETTING_STARTED.md#常见问题)

## 移动工作空间

- **查看桌面。** 横屏时工具栏自动收起。双击或双指缩放，拖动查看细节，点击「全景」恢复完整画面。
- **桌面操控。** 在 Mac 开启辅助功能和「允许已配对手机操控鼠标」。手机选择「操控」后，在「直触」模式轻点目标即可点击，单指上下滑动滚动所在区域（两端需 0.6.19 或更新版本），长按拖动，双指平移或缩放。点「直触」切换到触控板，点「退出操控」回到观看模式。
- **键盘授权。** 从 Mac 端 0.7.5 起，MacPilot「设置」中的「允许远程键盘输入」对所有已配对手机生效。首次使用默认关闭，重启后保留选择。关闭鼠标操控会同时关闭键盘授权，之后需单独重新开启。
- **直接打字（两端均为 0.7.6）。** 挂断通话并停止语音转发，在「操控」的直触模式点选普通输入框。能验证输入框和光标时手机自动弹出键盘。中文在手机上选词后直接写入 Mac，支持退格。回车只收起键盘，不会发送消息。确认内容后手动发送。3 分钟后或切换窗口时请重新点选。未确认的输入不会自动重发。
- **光标在闪但没弹键盘。** 微信等应用有时不向系统提供控件信息。闪烁光标只用于提示。在「操控」中点中目标，确认光标位于普通输入框，从点击起 30 秒内手动点「远程键盘」。若只能确认当前窗口，同一窗口内焦点改变可能误填或误删。系统标记的密码框和常见独立终端受限，部分自定义控件无法可靠识别。请勿输入敏感内容。
- **旧版兼容。** 任一端为旧版时，仍可先写草稿，点「选位置」指定可验证的输入框，再点「填入」写到原光标处。仅支持 Codex 的旧版手机端仍限 Codex。
- **原位重连。** 网络中断时，安卓手机暂停语音并保留最后一帧。应用在前台自动重连，超过约一秒会显示提示，可随时取消。

## Skydive 语音控制

**语音模式。** 在 Mac 上选择「手机麦克风」，通过手机上的波形按钮切换语音模式。按键语音按住说话、松开静音。实时语音下，选择「开启麦克风」持续传输语音，轻触红色按钮即可静音。语音控件位于桌面画面下方。新连接默认静音。Android 在前台自动重连时，会尝试恢复已开启的实时语音并保留静音状态。

<p align="center">
  <img src="assets/active.png" width="100%" alt="实时语音传输时，麦克风位于完整桌面画面下方">
</p>

安装 Mac 端时保留 **Skydive Mobile Mic** 组件。在竖屏下长按「按住测音」，确认电平随声音变化。停止 Mac 主机，选择「手机麦克风」并重新启动主机。点击「将 Mac 声音输入切换到手机」，确认 Skydive 使用 **Skydive Mobile Mic**，输出保留扬声器或耳机。

为 Skydive Mobile 开启辅助功能权限，在主机设置中打开「允许已配对手机打开 Skydive 和发送语音快捷键」。首次使用前，请核对 Mac 上的快捷键。

| 手机操作 | Mac 端行为 |
| --- | --- |
| Skydive → 开始监听 | 发送一次 <kbd>Option</kbd> + <kbd>空格</kbd> |
| 按住说话 | 按住时传输语音，松开后手机静音 |
| Skydive → 结束监听 | 发送一次 <kbd>Shift</kbd> + <kbd>Command</kbd> + <kbd>.</kbd> |

在 Skydive 面板确认监听已结束后，再恢复原麦克风。[查看语音设置图解](GETTING_STARTED.md#让-skydive-听见你)

**截屏与录屏。** 在 Android 首页底部打开「截屏与录屏」，分别勾选已配对首页、远程桌面和 Mac 登录窗口，点击「保存」。允许截屏的页面在投屏或共享屏幕时也可能显示。公网直连的锁屏登录窗口始终禁止截屏与录屏。

**错误排查。** 选择错误提示中的「查看图文教程」，可直接打开对应的处理步骤和界面截图。关闭教程即可返回应用。Android 网络中断后会自动重连，可点「取消自动重连」退出。

## 远程访问

**外出连接。** 在 MacPilot 使用「同一网络」配对后，可为安卓手机[授权公网直连](DIRECT.md)。使用 Tailscale 或 Headscale 时，可选择 [IP 直连](GETTING_STARTED.md#在外面使用)，无需开启 MagicDNS。

**锁屏登录。** 可选择[公网直连锁屏登录](DIRECT.md#公网直连锁屏登录)或 Tailscale 域名模式。公网直连锁屏登录要求两端均为 MacPilot 0.7.3 或更高版本，需单独授权并在手机上验证指纹。在受信任的网络内为本人账户[配置系统屏幕共享](mac/README.zh-CN.md#锁屏后远程登录)，在手机上选择「在 App 内登录 Mac」。解锁后自动恢复高清画面。观看期间请保持连接，断开或切到后台可能使 Mac 重新锁屏。撤销配对会结束串流和内置登录会话，外部查看器需单独断开。

## 从源码构建

在 Apple 芯片 Mac 上安装 [Xcode](https://developer.apple.com/xcode/) 和 [uv](https://docs.astral.sh/uv/getting-started/installation/)。Android 构建环境使用 JDK 21 与 Android SDK 37.0。

```sh
git clone --branch v0.4.5 https://github.com/kisara115522/Skydive-Mobile.git
cd Skydive-Mobile
./mac/build.sh
(cd android && ./gradlew :app:assembleDebug)
```

Mac 安装包路径显示在构建日志末尾的 `Package` 行。Android 调试包位于 `android/app/build/outputs/apk/debug/app-debug.apk`。调试包与发布包使用不同签名，切换时需重新安装并配对。

## 开源许可

项目自有代码采用 [MIT License](LICENSE)。第三方组件沿用各自的许可，详见[离线登录组件说明](shared/login/README.zh-CN.md)及 Mac 应用内的 ThirdPartyNotices.txt。
