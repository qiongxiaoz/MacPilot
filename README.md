# MacPilot · Android 和 macOS 0.6.8 测试版

在安卓手机上查看自己的 Mac、打开应用、查进程、传文件，或说一句「打开微信」。这些工具通过配对连接直接工作，无需 AI 账户、订阅或模型额度。需要操作完整桌面时，可单独开启远程桌面和原有的 Skydive 语音通道。

基于 [Skydive Mobile v0.4.5](https://github.com/kisara115522/Skydive-Mobile/tree/2a81232616eda1e65331849b193200f13cd7a58d) 开发，保留 [MIT 许可](LICENSE) 和第三方声明。此仓库从源码快照开始，早期开发记录可查阅[上游提交历史](https://github.com/kisara115522/Skydive-Mobile/commits/2a81232616eda1e65331849b193200f13cd7a58d)。当前是开发测试版，适用于 Android 10+ 和 macOS 14+ 的 Apple Silicon Mac。

## Codex 语音通话（实验）

1. 只读通话需两端 0.6.4 或更高版本，项目开发需两端 0.6.5 或更高版本。项目对话记录、继续上次会话和断线恢复需两端 0.6.6 或更高版本。Mac 上先用 ChatGPT 账号登录 Codex。需要支持实时语音和 WebRTC 的 Codex App Server。通话使用账号额度，麦克风音频会经 Mac 发给 Codex。手机无需 API 密钥。
2. 在 MacPilot 的设置中打开「允许已配对手机发起 Codex 语音通话」，启动主机，保持 Mac 解锁。仅工具模式也可使用。此开关对所有已配对手机生效，每次退出 MacPilot 后关闭。
3. 在已配对的手机首页点「Codex 语音通话」，默认选中「只读通话」。点「开始通话」并授权麦克风。只读通话使用独立的临时会话，不接管桌面已有聊天。建议先戴耳机测试。
4. 「静音」只暂停发送麦克风内容，仍会消耗通话额度。点「挂断」或离开通话页结束。只读通话和旧版项目通话单次最长 30 分钟。Mac 锁屏、关闭开关或撤销配对也会结束通话。

音频由手机通过已配对的连接传给 Mac，再由主机使用 WebRTC 与 Codex 通信。回复沿原路返回。通话不捕获系统扬声器，不调用本地语音模型，不依赖录屏或虚拟麦克风。使用实验接口，升级 Codex 后需重新验证。

### 语音新建 App 或继续开发已有项目

1. 两端升级到 0.6.7 后，在 MacPilot「设置」开启 Codex 通话，在「语音开发」点「添加项目文件夹…」。选择一个已有项目或新建空文件夹，点「授权写入」。重复这一步可逐个添加最多 64 个项目。请选择具体项目目录，避免选择包含多个仓库的上级目录。所有已配对手机都可以选择这些项目。为方便区分，不能同时添加同名文件夹。
2. 在安卓「Codex 语音通话」选「项目开发」→「开始通话」。若有多个项目，在「选择项目」列表中点选一个，再核对文件夹名，点「确认并接通」。只有一个项目时直接进入确认。手机不能输入 Mac 路径。只读通话仍使用空的临时目录。
3. 新项目可以说「请直接创建一个本地可用的倒计时网页，写入 index.html，完成后告诉我如何打开」。接着可以说「请加一个暂停按钮，保留原有功能」。继续已有项目时，明确说出要修改的部分。需要开发任务时，保持通话页在前台，等到任务结束再挂断。
4. 通话页显示 Codex 派发任务的状态，检测到文件变动时显示数量和文件名。统计包括 Codex 报告的补丁，以及任务期间项目顶层普通可见文件的变化。顶层超过 512 项时只统计补丁。子目录中通过命令生成的文件可能未计入，其他程序同时改动的文件也可能被计入。任务结束不代表测试通过。
5. 两端升级到 0.6.6 后，确认接通的项目通话会保存在 Mac 的 Codex 中。打开对应项目，查找「MacPilot · 文件夹名」。同一台已配对的手机再次接通该项目时会尝试继续上次的会话。旧版临时会话无法补录。
6. 手机上点「Codex 语音通话」→「项目开发」→「查看项目对话」，选择并确认要查看的项目。查看记录需要主机在线、语音开关和项目授权，无需打开麦克风。MacPilot 在 Mac 本地按配对手机和项目保存最近 60 条通话文字，每条最多 4000 个字符，不保存录音。撤销手机配对会清除该手机在 MacPilot 的记录，Codex 中的会话会保留。
7. 新版项目通话取消了 MacPilot 的 30 分钟限制。手机留在通话页，短暂断网时会在 60 秒内最多尝试重连 3 次，Mac 会暂时保留原任务。若 Codex 语音中断，主机会尝试恢复声音，恢复失败时仍会等待当前任务结束。长时间断网、退出应用或 Codex 服务中断仍可能结束任务。

**在手机上切换项目**

等当前任务完成后挂断，再点「开始通话」选择另一个项目。切回原项目时会尝试恢复它自己的会话。断线重连只会尝试回到原项目。使用旧版手机时，Mac 端请只授权一个项目。

**撤销项目**

在 Mac 端点对应目录旁的「撤销写入」，其余项目继续可用。关闭语音、退出 MacPilot 或点「撤销全部写入」都会清空授权。重新授权需要在 Mac 上操作。

开发会话使用 Codex 工作区写入沙箱。Codex 可能读取项目内容并将相关上下文发给模型。工具命令的网络访问默认禁用，需额外授权的请求不会自动通过。挂断、离开页面、撤销当前项目写入、关闭语音或锁屏会结束开发通话，并请求中断当前任务。已落盘的改动不会自动回滚。需要下载依赖、签名或发布时，请在 Mac 上核对后单独操作。

### 逐次授权本机升级 MacPilot

**首次启用**　旧版没有升级入口。先退出 MacPilot，把 0.6.8 主机 ZIP 解压后的 `MacPilot.app` 替换到 `/Applications`，再用同签名的 0.6.8 APK 覆盖安装手机端。无须卸载旧版。重新启动 MacPilot 和主机，打开 Codex 语音通话，逐个授权需要的项目，其中包括本仓库根目录。

**以后升级**　此功能只更新已安装的 MacPilot。每次都要指定设备和版本，并在 Mac 本机确认。不会自动更新、对外发布或部署到生产环境，也不会放行通用提权命令。

1. 在本仓库按下方「本地构建」准备同签名、构建号更高的目标版本。Mac 端使用 `HOST_ONLY=1` 的签名构建，保留对应 ZIP 和同目录下的 `host-root/MacPilot.app`。当前用户需要有权写入应用程序目录。Android 使用本项目的 `app-debug.apk`，Mac 需装好 JDK 17 和 `~/Library/Android/sdk` 下的 platform-tools、Build Tools 36.0.0。用 USB 只连接一台已授权调试的目标手机。
2. 手机点「Codex 语音通话 → 项目开发」，选择本仓库并确认接通。点「申请升级 MacPilot…」，选择 Mac、Android 或两端，输入目标版本并点「提交申请」。支持语音工具的新会话也可以直接说「我授权这一次把 MacPilot 的 Mac 和 Android 两端升级到 0.6.9」，版本号按实际构建填写。旧会话没有语音工具时用按钮即可。只读通话没有此入口。
3. 主机会核对设备、应用标识、版本、签名，备份旧版安装包。在 Mac 弹窗中核对设备及版本，90 秒内点「仅允许这一次」并完成系统身份验证。取消、超时或验证失败均不会安装。请保持通话和 Mac 解锁，写入前会再查授权。已提交给系统的安装无法通过挂断撤回。
4. 两端一起升级时先更新 Mac，再更新手机。手机应用更新可能中断通话，请重新打开手机应用核对版本。Mac 需退出并重新打开 MacPilot 才会运行新版。若只确认 Mac 成功，先检查手机实际版本，再决定是否单独申请升级手机。

旧版安装包保存在 `~/Library/Application Support/MacPilot/UpgradeBackups/`，不包含应用数据。升级入口只读取本地构建结果，不接受外部链接、安装路径或命令。语音申请采用 [Codex App Server 动态工具](https://learn.chatgpt.com/docs/app-server#dynamic-tool-calls-experimental)，手机安装使用 [ADB](https://developer.android.com/tools/adb) 和 [apksigner](https://developer.android.com/tools/apksigner)。

## 先用工具连接

1. 左右滑切换桌面需两端都更新到 0.6.3 或以上。只用工具时，Mac 端解压主机 ZIP 后将 MacPilot.app 放入「应用程序」即可。若要把手机音频传给 Skydive，可使用带虚拟麦克风的 PKG。
2. 在 Mac 新手引导选择「仅使用工具和文件，跳过录屏」。已完成引导的用户可在主机停止时勾选「仅工具和文件 · 无需录屏」。手机和 Mac 接同一 Wi-Fi，选择「同一网络」。如果同时接入有线网络，在「局域网网卡」中选择 Wi-Fi。主机会记住网卡，重新启动时读取当前地址。地址变化后请重新扫码。
3. 打开 MacPilot 的「设置 → 手机工具」，按需启用各项功能。第一次试用建议开启「允许已配对手机查看状态、启动和切换应用」与「查看进程与请求退出应用」。各项新权限默认关闭，适用于所有已配对手机。
4. 保持 Mac 解锁，点「启动主机 → 添加手机」。安卓端扫码，选择「仅连接工具」。没有 Google 扫码服务时可用「从相册识别」或粘贴配对链接。配对码一次有效，请勿分享。
5. 在「应用」搜索并点选程序。切到「语音」，点「说一句指令」，看到「正在听」后说「查看正在运行的应用」。也可以输入同样的文字，点「执行文字指令」。断开后，已配对手机首页可直接打开「工具面板」或「文件收发」。

## 可用功能

| 入口 | 用法和范围 |
| --- | --- |
| 应用 | 显示 CPU、内存、磁盘、电量和应用列表，约每 3 秒更新。支持搜索、只看运行中、打开和切换。启动目录包括 /Applications、/System/Applications、~/Applications 及其 Utilities 子目录。首次采样或无内置电池时可能显示横线。 |
| 进程 | 每 4 秒读取当前用户的进程，最多 800 项。可搜索名称或 PID，按 CPU 或常驻内存排序。点支持退出的图形应用再确认，Mac 将请求正常退出。未保存的内容可能仍需在 Mac 确认。 |
| 剪贴板 | 点「读取手机」或「读取 Mac」，可在中间文本框编辑，再点「写入 Mac」或「复制到手机」。仅传纯文本，上限为 16 KiB UTF-8。 |
| 快捷 | 调节支持系统音量控制的输出设备，或切换静音。在 Mac「快捷指令」创建 MacPilot 文件夹，把要运行的指令放入，手机端刷新后点选并确认。适合无需弹窗、短时间完成的操作。若超时，请先在 Mac 查看结果。 |
| 文件收发 | Mac 端点「打开 MacPilot Share 文件夹」，在 ~/MacPilot Share 放入测试文件或子文件夹。手机端点文件下载，或「上传到当前文件夹」。单文件最多 50 MiB，逐个传输，不覆盖同名文件。传输时保持前台，中途取消下载后，手机上可能留有未完成的文件。 |
| 语音 | 按「说一句指令」或输入相同的中文指令。支持「打开微信」「切换到 Chrome」「查看进程」「打开剪贴板」「音量调到百分之三十」「静音」「运行快捷指令 工作模式」等。应用和快捷指令需要唯一匹配。 |

### 语音与远程桌面

「工具面板 → 语音」只识别预设中文指令。从 0.6.2 起随 APK 提供 [Vosk 中文小模型 0.22](https://alphacephei.com/vosk/models)，兼容没有 [Android 系统离线识别服务](https://developer.android.com/reference/android/speech/SpeechRecognizer#isOnDeviceRecognitionAvailable(android.content.Context)) 的手机。首次授权麦克风后再点一次「说一句指令」。模型在手机上解压，约需 66 MiB 可用空间，无需下载语言包。看到「正在听」后再说话，约 12 秒内说完一句。点「取消识别」、切换页面或退到后台会停止本次识别。

工具语音不会保存或上传录音，手机只向已配对的 Mac 发送操作与参数。识别无需互联网，执行操作时仍需连接 Mac。环境噪声、口音和中英文混合的应用名可能影响识别，可改用文字或点击示例。「运行快捷指令」仍需确认。识别器、模型及 JNA 的许可随包附在 [licenses](android/app/src/main/assets/licenses) 中。

若要查看画面，请停止主机、关闭仅工具模式并按引导允许录屏。重新启动后在手机选择「连接 Mac」，通过桌面工具栏的「工具」可打开同一面板。鼠标控制另需辅助功能授权。外出连接沿用上游的 Tailscale 模式，请提前按相应网络模式配对，不要将主机端口开放到公网。

Skydive 语音通道会把手机音频送到 Mac，相关服务可能有自己的订阅和额度要求。自定快捷指令调用的外部服务也由其提供方计费。上游 [图文指南](GETTING_STARTED.md) 适用于桌面和语音设置，部分图片仍使用原项目名称。iOS 保留上游版本。

### 单指切换 Mac 桌面

1. 在 Mac 上准备两个相邻的[桌面空间或全屏应用](https://support.apple.com/zh-cn/guide/mac-help/mh14112/mac)。先确认键盘上的 Control + 左右方向键可以切换。
2. 在 MacPilot「设置」里勾选「允许已配对手机切换桌面和全屏应用」，并在系统中为 MacPilot 授予辅助功能和录屏权限。该开关默认关闭，与鼠标、Skydive 语音权限独立。
3. 手机上点「连接 Mac」，进入桌面画面，退出「操控」并点「全景」。在画面内单指左滑进入右侧空间，右滑进入左侧空间。一次只切换一屏。到达边界时不会循环，在多显示器环境下由 macOS 决定切换哪台显示器上的空间。

放大时单指拖动画面，操控模式下单指移动鼠标。语音传输中、锁屏登录界面和「仅连接工具」模式都不能切换桌面。手机首次全屏时如出现系统手势提示，先关闭提示再滑动。

## 实现说明

- Android 的 Link 和 FileTransfer 共用已有设备密钥与配对校验。/control 只传心跳和工具请求，/stream 才启动媒体，/files 每次只做一个已配对的文件操作。Mac 端的 pilot.py、desktop.py 将请求交给 HostModel、MacPilot 和 PilotTools。主机解锁、手机已配对且相应功能开启时才处理操作。
- 文件选择借助 [Android 系统文档选择器](https://developer.android.com/training/data-storage/shared/documents-files)，只访问用户选中的文档。剪贴板由用户在前台手动读取，避免后台读取受限和意外同步。参见 [Android 剪贴板说明](https://developer.android.com/develop/ui/views/touch-and-input/copy-paste)。
- Mac 端只允许手机选择主机列出的应用和快捷指令。使用 [Apple 快捷指令命令行工具](https://support.apple.com/en-sa/guide/shortcuts-mac/apd455c82f02/mac) 查找和执行，调用前重新核对文件夹成员。需要交互的快捷指令可能要回到 Mac 处理。

## 本地构建

在 macOS 上安装 Xcode、uv、OpenJDK 17、Android SDK 37.0。编译 Mac 应用时使用非云同步目录，避免 Finder 属性影响代码签名。

```sh
export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
(cd android && ./gradlew :app:assembleDebug)
./mac/build.sh
# 或者只打包主机，不附带麦克风驱动
HOST_ONLY=1 ./mac/build.sh
```

首次构建 Android 时，Gradle 下载官方模型并校验 SHA-256。也可以把 [原始 ZIP](https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip) 放在 `android/.gradle/voice/vosk-model-small-cn-0.22.zip`。依赖缓存完成后可使用 `--offline` 构建。

Android 调试包在 android/app/build/outputs/apk/debug/app-debug.apk。Mac 构建脚本会输出 .build 下的安装包或 ZIP 路径。默认使用本地临时签名，不含 Apple 公证。虚拟麦克风与上游共用驱动标识，无须重复安装。不要让两个主机同时占用同一端口。

**保留 Mac 端录屏和辅助功能授权。** 临时签名会随构建变化，系统设置里的开关可能仍然打开，但新版无法使用旧授权。首次改用固定签名时，用本机钥匙串中的签名身份设置环境变量 `APP_SIGN_ID`，构建安装后重新授权一次。后续升级沿用该身份，并指定已安装的应用作为校验基准。

```sh
# 先在本机环境中设置 APP_SIGN_ID。不要将个人签名信息写入仓库。
HOST_ONLY=1 MACPILOT_UPGRADE_FROM=/Applications/MacPilot.app ./mac/build.sh
```

也可单独运行 `./mac/check-upgrade.sh <已安装的.app路径> <待安装的.app路径>`。检查使用旧版的[代码签名指定要求](https://developer.apple.com/documentation/technotes/tn3127-inside-code-signing-requirements)验证新版，不匹配就停止打包。检查不会安装应用或更改系统授权。

## 验证

`./mac/build.sh` 包含 Python、Swift、虚拟麦克风与打包后服务测试。只运行协议测试可用 `uv run --frozen --group mac --python 3.13 python -m unittest discover -s tests`。

以下命令适用于单独的、没有个人配对记录的 Android 模拟器。工具面板测试使用模拟回复。

```sh
(cd android && ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest)
adb -e install -r android/app/build/outputs/apk/debug/app-debug.apk
adb -e install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -e shell am instrument -w -e pilot true io.github.qiongxiaoz.macpilot.test/io.github.kisara115522.diverelay.LoginInstrument
```

将上面的 `-e pilot true` 换成 `-e voiceProject true` 可离线验证项目列表、选择和确认、历史隔离及重连校验。该测试不打开麦克风，也不连接真实项目。

语音回归测试可将上面的 `-e pilot true` 换成 `-e asr true`，检查内置模型、静音、取消和重新打开。附加 `-e fixtures true` 可检查三条合成普通话指令。先把「打开微信」「查看正在运行的应用」「音量调到百分之三十」的 16 kHz 单声道 PCM16 小端裸音频分别放进调试应用的 `cache/wechat.pcm`、`cache/running.pcm` 和 `cache/volume.pcm`。在已授予麦克风权限且输入为静音的专用模拟器上，使用 `-e mic true` 检查录音按钮、取消、切换页面与超时。

测试远程桌面时，在安装了 FFmpeg 的 Mac 上运行 `uv run --frozen --python 3.13 python ios/Tests/fixture.py`。先在专用模拟器关闭首次全屏教程，再执行下列命令。测试使用模拟画面，通过回环连接校验收到的手势方向、顺序和次数，不在 Mac 上发送按键。

```sh
adb -e reverse --no-rebind tcp:18861 tcp:18861
adb -e shell am instrument -w -e player true io.github.qiongxiaoz.macpilot.test/io.github.kisara115522.diverelay.LoginInstrument
adb -e reverse --remove tcp:18861
```

要测试实际配对、断开后重连和文件往返，先在仓库根目录运行 `uv run --frozen --python 3.13 python -m tests.android_tools_loopback`，看到 Ready 后在另一终端执行下面的命令。测试主机仅监听本机回环，使用内存设备库、临时共享目录和模拟的 Mac 状态。测试替代系统文档选择器，验证 524,341 字节跨分块传输后一致。服务最长运行 120 秒，每次首次配对测试需重启服务。

```sh
adb -e reverse --no-rebind tcp:18864 tcp:18864
adb -e shell am instrument -w -e loopback true io.github.qiongxiaoz.macpilot.test/io.github.kisara115522.diverelay.LoginInstrument
adb -e reverse --remove tcp:18864
```

检查输出中对应的 `PASS` 和 `INSTRUMENTATION_CODE: -1`。真机还需验证中文离线识别、系统文件选择器、音频输出设备，以及自己创建的快捷指令。
