# MacPilot P2P Lab 0.7

这是一个独立的 Android 调试应用和 Mac 命令行程序。默认只测模拟负载。显式开启实时桌面后，手机可查看 Mac 主屏、控制鼠标并与 Mac 直接通话。实验不读取正式应用的设备密钥或会话记录。不要用本工具测到的网络往返时间代替画面或通话的端到端延迟。

## 准备

在仓库根目录使用 Python 3.12 或 3.13、JDK 25、Android SDK 37 和安装调试包所需的 adb。手机装好 0.7 后，公网信令模式可以拔线，关闭 USB 调试。构建使用项目已有的 Gradle wrapper。只连接一台 USB 手机，先确认你希望安装独立调试包。

```sh
uv sync --frozen --group mac
android/gradlew -p p2p-lab/android assembleDebug
adb -d install -r -t p2p-lab/android/build/outputs/apk/debug/MacPilotP2PLab-debug.apk
cd p2p-lab
../.venv/bin/python -m unittest discover -s tests
mkdir -p android/build/target-check
javac -d android/build/target-check -sourcepath android/src/main/java tests/TcpTargetTest.java tests/TcpOpenTest.java tests/MediaTest.java tests/PairingTest.java tests/TrustedDeviceTest.java
java -cp android/build/target-check lab.macpilot.TcpTargetTest
java -cp android/build/target-check lab.macpilot.TcpOpenTest
java -cp android/build/target-check lab.macpilot.MediaTest
java -cp android/build/target-check lab.macpilot.PairingTest
java -cp android/build/target-check lab.macpilot.TrustedDeviceTest
```

本机网络测试需要至少一个活动的物理网卡和本机 UDP、回环监听权限。Mac 使用项目锁定的 aiortc 1.18 和 aioice 0.15.1。由于仅使用 SCTP 时 PeerConnection 的统计报告不含候选对，网卡筛选和选路检查用到了该版本的 ICE 实现接口，升级时需重跑实机测试。

## 0.7 配对一次，按需连接

两端均使用 0.7。当前每个独立信令实例和每个 Lab 客户端支持一对设备。已保存的配对不随通话、主机进程或信令进程结束而失效。每次进入桌面都要在手机点「连接 Mac」。0.6 的二维码仅对当时的会话有效，第一次升级需要重新扫码一次。模拟测速与被动 TCP 监听实验仍走下文的 USB 对照流程。

### 准备信令和 Mac 主机

在 `p2p-lab` 目录操作。首次创建独立的私有目录和目录服务凭据。只执行一次创建命令。再次启动沿用同一文件，勿重新生成。

```sh
data="$HOME/Library/Application Support/MacPilot P2P Lab"
mkdir -m 700 "$data"
../.venv/bin/python -m signaling.directory --credentials "$data/directory.auth" --init
```

在独立终端运行信令。只有信令使用的凭据需要在信令机和 Mac 间预先通过可信渠道配置，权限 0600。不要把 Mac 上的 `paired.device` 复制给信令机。信令进程仅依赖 Python 和 aiohttp，绑定回环地址。终端可按 Ctrl+C 停止。

```sh
data="$HOME/Library/Application Support/MacPilot P2P Lab"
../.venv/bin/python -m signaling.directory --credentials "$data/directory.auth"
```

为回环端口配置一个固定的 HTTPS 域名，使用有效证书和 443 端口。只代理 `/v2/`，转发 POST、Authorization 和 JSON，等待时间大于 6 秒。避免记录请求头和正文。短期联测可以单独运行 `cloudflared tunnel --no-autoupdate --url http://127.0.0.1:8796`。[Quick Tunnel](https://developers.cloudflare.com/tunnel/get-started/quick-tunnels/) 给出临时域名，停止后不保证保留地址。

启动 Mac 桌面主机。替换为本次的 HTTPS 域名，末尾不带路径或斜杠。根据实际物理 Wi-Fi 网卡调整接口名。此命令使用下文三家 STUN，采屏等权限见下节。

```sh
data="$HOME/Library/Application Support/MacPilot P2P Lab"
../.venv/bin/python -m mac.lab --live --interface en0 --tcp-so \
  --signal https://signal.example.org --credentials "$data/directory.auth"
```

### 首次连接和后续使用

1. 首次连接需要两端能看到同一个二维码，Mac 保持解锁。拔掉 USB。5G 测试请关闭手机 Wi-Fi 和手机 VPN。在独立 Lab 扫描 Mac 屏幕上的码，确认域名后点「连接 Mac」。二维码窗口最长保留 5 分钟。不要截图、转发或重复使用。
2. 下次在安卓打开 Lab，进入「已配对的 Mac」。可点「刷新状态」或直接点「连接 Mac」。只查询在线状态不会采屏。扫码、角色凭据和连接密钥都独立于正式版。每次会话的操控和麦克风默认关闭，必须单独开启。
3. 点「结束」停止桌面，Mac 回到待机。丢失直连时，前台的手机最多自动重试 3 次，每轮重新发现、交换地址和选路。Mac 锁屏或配对被撤销时停止共享。无人值守使用也需要 Mac 可用、已解锁且主机进程在运行。信令在线仅说明可发起协商，不能保证 NAT 能打通。
4. 若只换 HTTPS 域名，Mac 改用新地址启动，手机点「更改信令地址」，手工填写同一个可信地址。保持原有目录凭据和设备记录，无需重新配对。临时入口关闭后无法再连接，长期免改地址需要固定域名。
5. 「忘记这台 Mac」只删除本机记录。丢失手机时，从 Mac 本地撤销，运行中的主机会停止。重新配对时两端分别清除旧记录，再重新启动主机。若目录凭据也需轮换，请同步更新两端服务配置及配对。

```sh
../.venv/bin/python -m mac.trust --credentials "$HOME/Library/Application Support/MacPilot P2P Lab/directory.auth" --forget
```

### 信令和信任

- 参照 [Syncthing 的设备发现流程](https://docs.syncthing.net/specs/globaldisco-v3.html) 将上线和查询分开，结合 [WebRTC 的信令流程](https://webrtc.org/getting-started/peer-connections) 在用户确认后才交换候选。Lab 仅给持有该实例手机角色凭据的一方返回当前挑战，不提供可遍历的设备目录。Mac 在线租约 20 秒，手机加入后隐藏该轮，协商限时 45 秒。主机每次重新待机生成新挑战。
- Mac 和手机分别持有不同的信令角色凭据。请求签名绑定操作、轮次和内容，时钟误差最多 120 秒。服务端限制消息体、阶段、角色和请求重放。每轮只收一次加入、提议和应答，相同内容可带新签名重试。没有媒体、通用消息、文件或 TURN 转发接口。
- 二维码提供一次性配对密钥，首次请求用它认证双方的临时 P-256 公钥。两端通过 [ECDH](https://cryptography.io/en/latest/hazmat/primitives/asymmetric/ec/) 与 [HKDF-SHA256](https://www.rfc-editor.org/rfc/rfc5869.html) 派生设备密钥。配对成功后不保存二维码。Android 用 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 内的 AES 密钥加密本地记录，Mac 使用私有目录内的 0600 文件。信令入口仍能看到网络地址、请求时间、操作、轮次和密文长度。
- 设备密钥只在两端使用。连接信息经 AES-GCM 封装，绑定方向和本轮挑战。终端验证允许的候选类型、网络和应答。手机在 Wi-Fi 下才尝试局域网 UDP，公网可走 IPv6 UDP、IPv4 UDP 和显式配置的 TCP 同时打开。通过探测后才选路，失败不会启用中继。已建立的业务路径独立运行，断线后需再次访问在线信令服务。
- 两个独立文件分别保存信令身份与设备密钥。若首次保存时突然断电或磁盘错误导致一端未保存，请在两端分别撤销后重配。Mac 撤销会使运行中的主机退出，手机忘记只移除本机密钥。

### 0.7 拔线 5G 验收

手机开启 5G，关闭 Wi-Fi 和手机 VPN，Mac 使用 Wi-Fi。两次均由手机发起，首次扫码后两端各自保存了配对。手机退出 Lab，停掉 Mac 主机后重开手机应用，已配对的 Mac 显示离线。信令进程和 Mac 主机重启后，手机刷新状态直接连接。第二次未显示二维码，手机操控和两端语音正常。两次点「结束」均收到停止消息，主机回到待机。

| 阶段 | 选中路径 | Mac 选路耗时 | 心跳 RTT | 画面回执 | 语音回执 |
| --- | --- | ---: | ---: | ---: | ---: |
| 首次确认配对 | IPv6 UDP | 2.92 秒 | 28 ms | 84 ms | 未开启 |
| 两端重开后免扫码 | IPv6 UDP | 2.72 秒 | 34 ms | 94 ms | 96 ms |

两次选路均成功。计时自 Mac 通过请求验证后开始。心跳和回执数据按约 2 秒的统计窗口取中位数，两轮各有 12 和 8 个窗口，相邻心跳 RTT 中位数的绝对差中位数均为 2 ms。单窗口未返回的心跳占比最高为 4.8%，其中可能有在途回复。只有一个有效语音窗口。回执包含回传时间，本轮未单独测单向端到端延迟、媒体丢包或双向吞吐上限。

两轮 Mac 的 IPv4 UDP 映射在两个 STUN 节点上均相同，手机的映射不同。双方均取得 TCP 映射，但 TCP 同时打开超时，IPv4 UDP 探测未收到应答。结果仅代表本次网络。首次临时域名在 Mac 应用内解析失败，更换临时入口后两次均使用同一域名，未做真机换域名测试。测后已关闭临时入口，保留配对。

### 后续接入正式版 MacPilot

0.7 只在 Lab 运行。正式版集成时沿用 [Mac 的设备认证与撤销](../pairing.py) 和 [Android 的设备身份](../android/app/src/main/java/io/github/kisara115522/diverelay/Pairing.java)。不要导入实验密钥、替换原有已配对设备或清除其语音历史。

1. 将发现、地址协商和选路放在正式连接流程的前段。局域网入口保持可用，信令不可用时仍可使用原有局域网连接。直连成功后继续执行正式版的设备身份和会话校验。
2. [Host.socket 与 SocketSession](../relay.py) 和 [Android Link](../android/app/src/main/java/io/github/kisara115522/diverelay/Link.java) 使用 WebSocket、控制消息和视频帧头。Lab 的 Live / Viewer 使用不同的分包格式。适配传输时保留正式版的锁屏、权限、会话撤销与并发限制，不把在线状态当作操控授权。
3. 对照同一 Wi-Fi、5G 和切网验证正式版协议，分别回归触控、文字输入、语音、Codex、文件与设备撤销。监测拥塞后的画质恢复和优质路径稳定回切。正式版使用自己已有的入口，用户无需启动 Lab 或复制实验配置。

### 0.6 真实 5G 验收记录

Mac 使用家庭 Wi-Fi，安卓使用 5G，拔掉 USB。两次扫码和一次断线重连均选择公网 IPv6 UDP，3 次选路均成功。Mac 的 IPv4 UDP 映射在两个 STUN 节点上相同，手机映射不同。双方均取得 TCP 映射，本轮 TCP 同时打开超时，IPv4 UDP 在探测窗口内也未收到应答。

| 阶段 | Mac 选路耗时 | 心跳往返 | 画面回执 | 语音回执 |
| --- | ---: | ---: | ---: | ---: |
| 首次扫码 | 2.80 秒 | 32 ms | 92 ms | 88 ms |
| 主动断开实验链路后自动恢复 | 2.82 秒 | 32 ms | 90 ms | 91 ms |
| 重新扫码复测退出 | 2.78 秒 | 30 ms | 88 ms | 未开语音 |

选路耗时从 Mac 验证手机请求后算起，包含地址收集与交换，不含扫码、断线检测和退避等待。回执列按约 2 秒窗口的中位数再次取中位数。67 个窗口中，心跳往返中位数相邻差的中位数为 2 ms，单窗口最高往返中位数 321 ms，最高未返回比例 23.8%。未返回计数包含在途心跳，无法据此推算媒体丢包率。首轮画面宽度从 1280 降至 640，再恢复到 1280。语音有 17 个有效窗口。此次未测端到端单向延迟或独立吞吐上限。

重连后关闭信令服务及临时公网入口，画面继续更新，手机操控和双向语音再次确认可用。第一次测试结束时只观测到停止语音，实验主机手动停止。另起一轮单测「结束」，Mac 收到停止消息并正常退出。样本只代表本次网络。

## 实时桌面和双向语音（含 USB 对照）

两端使用 0.7。Mac 需要已安装的 `/Applications/MacPilot.app/Contents/Helpers/capture`，只运行其中的采屏助手，不启动或升级正式主机。请先关闭敏感窗口。Mac 启动程序需要屏幕录制权限，操控和语音分别使用辅助功能和麦克风权限。按需打开，手机测试期间保持前台。

在 `p2p-lab` 目录执行以下命令。仅在已授权查询下文三家公网 STUN 时使用，按实际网卡名替换 `en0`。USB 调试负责启动、确认和每次重连的信令，不转发画面、语音和鼠标事件。

```sh
../.venv/bin/python -m mac.lab --live --interface en0 --tcp-so
```

1. 连接 USB 后启动上述命令，3 分钟内在手机点「连接 Mac」。本轮由 Mac 并行探测符合条件的局域网 UDP、IPv6 UDP、IPv4 UDP 和 TCP 同时打开。无公网监听，无中继。仅在已配对直连路径收到手机的观看请求后启动采屏。只测试同子网可以用 `--live --interface en0 --stun ''`。
2. 画面出现后，点「操控」开启轻点和单指滚动。黑边不接受输入。点「退出操控」恢复只看。此版本仅支持主屏，不含文字输入、文件或桌面切换快捷键。
3. 点「双向语音」并允许手机麦克风。Mac 使用当前默认输入输出，选择实体设备，不使用 Skydive 或 BlackHole 虚拟麦克风。两端靠得近时建议一端戴耳机，避免啸叫。手机会尝试开启设备提供的回声消除。点「停止语音」关闭通话。语音直接在双方之间传递，不接入 Codex 或语音识别。
4. 点「结束」或退出手机前台停止共享。Mac 锁屏会停止采集。网络断开时，前台测试程序会请求新的信令，最多自动重试 3 次。保留 USB，重连后需手动重新开启语音和操控。若持续离线、切入 VPN 或 USB 被拔掉，恢复网络后请从 Mac 重新启动。
5. 桌面采用 H.264，单帧分块上限 12 KiB。语音采用单声道 16 kHz PCM，每包 20 ms，过期丢弃。每 2 秒根据心跳、缺失应答和发送积压调整画质，宽度在 1280、960、640 间切换，连续 8 个稳定窗口后逐级恢复。重连时重新选路，已连通时不会主动更换传输协议。
6. 控制台只报告状态和计数，不录制音视频。检查 `rendered`、`mac_played`、`phone_played` 是否递增。非静音块计数只能反映有信号。画面确认时间包含编码后传输、渲染和回执，声音确认时间包含到手机播放队列的传输及回执。它们无法替代实测屏幕到屏幕或麦克风到扬声器的单向延迟。实时模式一直使用移动流量，测完及时结束。

## 模拟测速

在 p2p-lab 下运行。手机解锁并保持测试页在前台。每轮由 Mac 启动测试应用，直接点击图标会进入扫码页。不要开启 USB 网络共享或手机 VPN。Android 应用在 VPN 为默认网络或切网时终止本轮。

```sh
# 同一局域网，完全不请求公网 STUN
../.venv/bin/python -m mac.lab --stun '' --seconds 2 --mbps 1

# 关手机 Wi-Fi，确认蜂窝网络。默认并行询问 Google 与 Cloudflare 公共 STUN
../.venv/bin/python -m mac.lab --seconds 2 --mbps 1

# 已配套的两端。已允许 TCP STUN 时，尝试 IPv4 TCP 同时打开和 UDP，均不启动 TCP 监听
../.venv/bin/python -m mac.lab --interface en0 --tcp-so --seconds 2 --mbps 2

# 仅当允许本轮 Mac 在 Wi-Fi 公网地址上短时监听时使用
../.venv/bin/python -m mac.lab --interface en0 --public-tcp --seconds 2 --mbps 2

# 自有 STUN 或更换获准的 STUN 节点
../.venv/bin/python -m mac.lab --stun stun:stun.example.org:3478
```

## TCP 同时打开

仅 `--tcp-so` 启用。请将 `en0` 替换为实际物理 Wi-Fi 网卡。0.5 保留 0.3 主动连接已监听地址的方式，两个选项独立。仅使用同时打开时，双方均不调用 TCP listen，不修改系统路由、防火墙或网关。

1. Mac 从指定网卡发起 TCP Binding。手机从当前非 VPN 网络发起同类查询。使用 [Stuntman 公共 STUN](https://www.stunprotocol.org/) 的 `stunserver2025.stunprotocol.org:3478/tcp`。节点可见客户端出口地址和端口，仅接收 Binding 查询。UDP STUN 单独运行。
2. 双方检查响应类型、长度、事务和 IPv4 映射。保留查询连接，再将用于直连的套接字绑定到相同的本地地址和端口。任一侧失败会跳过该候选，保留已有路径。Mac 无可用映射时手机不发起 TCP 查询。
3. 每轮通过认证 USB 信令交换一对映射。只向本轮对端的单个公网 IPv4 地址和端口发起连接。手机写完应答后短暂等待，Mac 收到应答后开始并行探测。TCP 建连限时 6 秒。双方都是 TCP 主动端，Mac 负责 TLS 服务端握手，手机校验证书，Mac 校验一次性口令。
4. 仅通过身份校验和回声测试的 `tcp-so` 路径可以参与选路和接管。端口复用只保证本地端口相同。映射对不同目的地址可能改变，入站策略或系统 TCP 实现也可能阻止同时打开。单个 TCP STUN 节点不能判定具体的 NAT 类型。参见 [RFC 5128](https://www.rfc-editor.org/rfc/rfc5128.html) 和 [RFC 6544](https://www.rfc-editor.org/rfc/rfc6544.html)。

诊断时先看两端 TCP SO 是否都显示 `mapped`，再区分 `connect`、`tls`、`auth` 和 `echo` 阶段。仅 `DELIVERED` 代表完成双向测速。UDP NAT 标签描述的是 UDP 诊断端口。

## 多路径与降级

- **UDP 地址映射。** 可重复指定 `--stun`，最多四个节点。Mac 在每个 IPv4 ICE 套接字上并发查询。手机用当前网络的一只独立 UDP 套接字比较，结果仅代表诊断端口。两端只比较来源和事务匹配的 IPv4 Binding 应答。same / changed 指不同目的端点观察到相同 / 不同的映射。insufficient 指有效样本不足，no-response 指无有效回复，disabled 指未探测。这些观察不能推断入站过滤规则，不能证明一定能穿透。
- **并行选路。** 独立的局域网 UDP、全球 IPv6 UDP、公网 IPv4 UDP 与可选的 TCP 路径并发验证。无候选就跳过。每条路径探测五次，第一条可用后至多再等 350 毫秒比较。评分取 RTT 中位数加相邻差均值，加 250 毫秒乘以缺失比例。离最低分不超过 15 毫秒时按上述顺序优先。阈值是实验初值。
- **模拟负载降级。** 探测丢失、延迟或波动过大时降低起始目标。下行每 750 毫秒检查回声积压、持续高延迟和发送队列，必要时减半，最低 1 Mbps。上行沿用降级后的速率。路径失效后从可用备选重新开始双向测量。一次只加载一条路径，不跨路径拼接结果。当前仅做单轮内的降级，切换手机网络后需重新启动一轮，尚无持续会话自动回切。
- **公网 TCP 监听。** 仅显式传入 `--public-tcp --interface en0` 时开启，按实际物理 Wi-Fi 网卡名替换。每轮最多使用一个直接分配给 Mac 的全球单播地址，有 IPv6 时优先选择，否则使用公网 IPv4。只绑定该地址的一个随机端口，成功认证后立即停止监听，最长监听 30 秒，退出时清理。与 `--tcp`、`--routed-wifi` 及局域网模式 `--stun ''` 互斥。公网地址只表示具备候选条件，入站策略仍可能阻止连接。
- **身份校验。** 手机通过已认证的 USB 信令取得本轮数值地址、端口、证书和一次性口令，在启动时的 [Android Network](https://developer.android.com/reference/android/net/Network#getSocketFactory()) 上主动连接。TLS 1.3 校验证书和主机名，Mac 校验口令。连接角色借鉴 [RFC 6544](https://www.rfc-editor.org/rfc/rfc6544.html#section-4)，本实验直接使用 TLS 套接字，未实现完整 ICE-TCP 或路由器端口映射。
- **降级边界。** `public-tcp no-public-address` 表示网卡没有可用公网地址，未监听，UDP 仍可尝试。STUN 返回的 UDP 映射不能用作 TCP 入口。只有通过回声探测的备选路径才可接手。UDP 失败且 TCP 已就绪时，从 TCP 重新开始双向测量，按该路径质量选择负载。全部失败则终止本轮并提示重试，不经中继。
- **局域网 TCP 对照。** 仅在允许临时监听时传入 `--tcp`。默认只在与手机 wlan0 同子网的 Mac 私网地址临时监听随机端口。安卓验证本轮证书和主机名，Mac 校验一次性口令，连接后停止接收其他客户端。TCP 走 TLS 1.3。此选项不开放公网监听。移动网络不具备同网条件时跳过。可以用 `--stun '' --tcp --interface en0` 对照 Wi-Fi 的 UDP 和 TCP。网卡名称以本机为准。仅在该局域网对照命令上加 `--simulate-udp-loss`，可在 UDP 探测成功后人为终止该路径，观察 TCP 接管。不修改系统防火墙，结果不代表真实网络出现了故障。
- **同一 Wi-Fi 跨子网。** 若已确认两台设备连在同一 Wi-Fi，但被分到不同私网子网，可用 `--stun '' --interface en0 --tcp --routed-wifi`。请按实际情况替换 Mac 的物理 Wi-Fi 网卡名。此模式仅测试局域网 IPv4。手机必须有 wlan0 私网地址，跨子网时先从 wlan0 定向 ping 这台 Mac 的私网地址，无应答就停止。此检查只能验证可达性，无法证明两端属于同一 Wi-Fi。

可选 `--rounds 3` 重建三次独立连接，最多 20 次。仅模拟测速时，每方向负载 1–16 Mbps、1–15 秒，分先后两段。每条尝试路径的双向模拟数据上限约为 Mbps × 秒数 ÷ 4 MB，另计协议开销。多轮/高负载会消耗移动流量。停止可按 Ctrl+C 或在手机上退出。实机 unittest 默认跳过，在确认同一 Wi-Fi 和调试包后可显式运行 `P2P_DEVICE=1 ../.venv/bin/python -m unittest discover -s tests -p test_usb.py`。同一 Wi-Fi 跨子网时可在命令前加 `P2P_ROUTED_WIFI_INTERFACE=en0`，按实际网卡名替换。

默认 Mac 只收集物理 Wi-Fi/以太网地址，数据包仍受系统路由和网络策略影响。若需在 macOS 单独指定已获准的物理接口，可加 `--interface en0`（示例，以本机实际网卡为准）。此选项使用 Darwin 套接字选项，可能改变探测流量的出口。它不改系统路由。程序不保证运营商或系统 VPN 的底层转发路径。

## 边界与结果

- USB 对照模式每轮随机生成一次密钥，经已授权 USB 调试通道交给调试包的私有文件，应用读取后删除。每轮 USB 信令交换一次连接描述，手机把应答原子写入私有文件，Mac 定长读取并验证。使用一次性 HMAC 校验请求和双方含 DTLS 指纹的连接描述。批量信令只交换候选描述、TCP 同时打开的映射或错误枚举、一次性 TCP 配置、测试参数和网络状态枚举。没有媒体或业务转发接口。
- 收到应答后，Mac 先清理本轮临时信令文件，再接受远端描述和测速。USB 模式不创建任何 ADB 端口转发。旧的 `signaling.service` HTTP 接口仍只供协议测试。0.7 公网模式使用 `signaling.directory`。旧版 `signaling.rendezvous` HTTP 接口与当前设备凭据不可混用。桌面、触控、声音、模拟数据、回声和结果确认走 WebRTC DataChannel 或已配对的直连 TLS 套接字。无 TURN 配置，拒绝 relay 候选和已知 Tailscale 地址。USB 会话结束后不复用配对材料。本版没有部署常驻的公网发现服务。
- 公网 STUN 只用于探测地址，对方能看到网络出口。可选自建 coturn 的 [STUN-only 配置样例](stun/stun-only.conf)，未部署。参见 [coturn 官方配置](https://github.com/coturn/coturn/blob/master/examples/etc/turnserver.conf)。只在独立、受限的实验环境使用，按需设置访问控制和限速。
- offers 和 answers 表示两端分别具备的候选路径。获得映射不保证直连。查看 Selected 的协议、地址族和候选类别。host 也可能是公网 IPv6，prflx 表示对端探测发现的地址。
- DELIVERED 要求双向都有实际收包、收到延迟回声且手机确认结果。RTT 在下行负载期间以 100 ms 左右间隔采样，报告中位数、P95、相邻 RTT 绝对差均值。吞吐以实际收到的 1000 字节消息和测量窗口估计，上行窗口含指令/确认往返。UDP 丢失率按无序、零重传的消息截止计数，包含晚到或排队丢弃，不等于原始 IP 丢包率。setup_s 包含 STUN、应用启动和 USB 信令耗时。
- 超时先看具体阶段。USB 信令失败检查 adb 授权、锁屏和调试包。ICE 失败检查两端是否有共同可达的地址族、UDP 能否抵达 STUN，再用同一 Wi-Fi 对照。无可用路径会失败，不回退到服务器中继。
