# MacPilot

**用安卓手机远程操控 Mac。** 你可以打开应用、输入中文、收发文件，也可以和 Mac 上的 Codex 语音对话。远程桌面和文件传输无需 AI 账号。

[0.7.6 测试版](https://github.com/qiongxiaoz/MacPilot/releases/tag/v0.7.6) · Android 10+ · macOS 14+（Apple 芯片） · [English](ENGLISH.md)

**[下载 Mac 安装包（PKG）](https://github.com/qiongxiaoz/MacPilot/releases/download/v0.7.6/MacPilot-0.7.6-macOS-arm64.pkg)** · **[下载安卓安装包（APK）](https://github.com/qiongxiaoz/MacPilot/releases/download/v0.7.6/MacPilot-0.7.6-Android.apk)** · [SHA-256 校验值](https://github.com/qiongxiaoz/MacPilot/releases/download/v0.7.6/SHA256SUMS.txt)

Mac 安装包尚未经过 Apple 公证。安装前请查看[来源验证与升级说明](README.zh-CN.md#获取应用)。

## 第一次连接

<a id="build-from-source"></a>

1. **安装两端应用。** 在 Mac 上打开 PKG，在安卓手机上打开 APK。让两台设备连上同一 Wi-Fi。
2. **在 Mac 上启动主机。** 选择「同一网络」，按提示允许录屏，点「启动主机」→「添加手机」。只用工具和文件时可跳过录屏。
3. **用手机扫码。** 点「扫描配对码」，核对设备后选「连接桌面」或「仅连接工具」。配对后可从手机首页直接重连。

## 连上后能做什么

| 想做的事 | 怎么用 |
| --- | --- |
| [操作桌面](README.zh-CN.md#桌面操控与文字输入) | 在 Mac 上允许鼠标操控和远程键盘输入。手机点「操控」后，单指点按或滚动，轻点输入框打字。 |
| [互传文件](README.zh-CN.md#手机工具与文件收发) | 在手机上打开「文件收发」，就能上传或下载 Mac 上 `MacPilot Share` 文件夹里的文件。 |
| [和 Codex 对话](README.zh-CN.md#codex-语音) | 边看桌面边用手机说话、听回复，或在手机上选择已授权的项目发起通话。需登录 Codex。 |

## 外出时用 5G

先[配置公网直连](DIRECT.md)，在 Mac 上逐台授权手机，再用同一 Wi-Fi 连接一次。外出后点「连接 Mac」即可尝试直连。[锁屏登录](DIRECT.md#公网直连锁屏登录)需另行授权。

画面、声音和文件在配对设备间加密直传。MacPilot 不提供中继，网络不支持直连时请换个网络再试。

[使用指南](README.zh-CN.md) · [连接中断怎么办](README.zh-CN.md#断线与恢复) · [从源码构建](README.zh-CN.md#从源码构建) · [开发测试](README.zh-CN.md#验证)

---

基于 [Skydive Mobile v0.4.5](https://github.com/kisara115522/Skydive-Mobile/tree/2a81232616eda1e65331849b193200f13cd7a58d) 开发，保留 [MIT 许可](LICENSE) 和第三方声明。此仓库从源码快照开始，早期开发记录可查阅[上游提交历史](https://github.com/kisara115522/Skydive-Mobile/commits/2a81232616eda1e65331849b193200f13cd7a58d)。
