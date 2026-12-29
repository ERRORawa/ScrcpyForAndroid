# 任务交接单（HANDOFF）— J 阶段：局域网实时追帧

> **状态：未真机验证。** 最新包 `build/Scrcpy-LAN-latency-debug.apk` 只有离线与模拟结论，未经真机安装测试，不能视为已验证可用，不要当作成品分发。待验证项见本文「当前状态」一节。

## 新阶段目标

- 在 Android 个人 fork 的同网段自动局域网模式中，过载或大幅画面变化时优先显示最新画面，允许丢弃已经过时且尚未送达的普通视频帧，降低延迟增长。
- 保留 CONFIG、关键帧、解码参考链和必要的恢复边界，避免花屏、黑屏、长时间卡住或因请求关键帧形成反复拥塞。
- 生产代码仅在实际直连协商成功时启用新策略；USB、ADB、直连协商失败回退，以及音频、旋转、静止画面、停止、暂停、重连和既有加密/线上封包格式继续有效。
- 不增加用户选项、弹窗或实时界面，不改动用户已有文件；最终保留上一阶段 APK，并产出 `build/Scrcpy-LAN-drop-debug.apk`。

## 本阶段已完成

- 已读取 `build/handoff-I/HANDOFF.md`。上一阶段的 `build/Scrcpy-LAN-debug.apk`、测试结论、已知限制和旧根交接内容均保留。
- 已确认当前工作区包含上一阶段未提交成果，以及用户修改的 `home.jpg` 和 fastlane 截图；本阶段不得覆盖或回退这些文件。
- 新阶段交接文档已落盘；K 负责发送端直连视频追帧，L 负责接收端追帧。两者均由独立会话完成代码修改和隔离验证。
- **L 已完成**：仅修改 `app/src/main/java/org/client/scrcpy/Scrcpy.java`、`control/DirectFramePacer.java` 与对应测试；仅在 `isDirect()` 成功时启用追帧，保留 CONFIG/关键帧和解码同步边界，处理时间戳重启、静止画面、重配、低帧率及恢复保护；加入 `transport` 和视频丢帧/恢复计数日志。控制测试 19/19、E 组合及其余单测 50/50、隔离回环通过；未跑 Gradle，真机风险仍待集成复核。`build/handoff-L` 中的临时 `Log.i` 仅用于 E 测试桩。
- **M 已完成**：交付 `build/Scrcpy-LAN-drop-debug.apk`（12,373,992 字节，SHA-256 `9e40cd4bc8892489b3f44ecd1ac5a64308322694a4acd64402d51845c66187f7`）。复现并修复「大 I 反复触发新 I 造成拥塞」与「静屏恢复首次请求被忽略后不重试」；仅改 `DirectVideoWriter`、`Scrcpy`、`DirectFramePacer` 和两份测试，新增 5 项、未降低断言。Gradle app 47/47、server 15/15，E 组合 62/62，`server/src/lanTest/run.sh` 20/20，K+M 模拟连续三轮 12/12。详见 `build/handoff-M/HANDOFF.md`、`M.diff`、`verify.py`。
- **J 已独立复核**：新包大小与 SHA-256 与 M 报告一致；包内 `assets/scrcpy-server.jar` 与 `build/handoff-M/project` 的 server APK/资源逐字节相同（945,382 字节，SHA-256 `6e70e92253b44df83e2ba5c886366947eac18c8a2097c9f60f11354d07cc3ebc`）；`apksigner --min-sdk-version 21` 确认 v1/v2/v3 通过，默认按 minSdk 24 为 v2/v3，证书 SHA-256 `8b1ab22e…ee53a9`；`zipalign -c 4` 与 `zipalign -c -P 16 4` 通过；`aapt` 显示 1.8.0 (38)、minSdk 24、targetSdk 36、四 ABI，ZIP 共 55 条目；app DEX 含 `DirectFramePacer`/`LAN_DIRECT`/`backlogRecoveries`，server DEX 含 `DirectVideoWriter`。旧包 `build/Scrcpy-LAN-debug.apk` 哈希仍为 `4e6e13ee…c316`，I 的 artifacts 校验通过。
- **K 已完成**：仅直连视频发送路径使用 `DirectVideoWriter`；`MediaPacketWriter` 在释放编解码器后入队，保护 CONFIG、首个 I、EOS、静止画面尾帧及旋转写线程，过载时淘汰未发送的旧依赖链；`Server` 传递真实 `connection.isDirect()`，不改协议、加密、音频或 ADB 回退。server 隔离编译与单测 12/12、MediaCodec 模拟 6/6、新测试重复 5 次 35/35、`server/src/lanTest/run.sh` 20/20 均通过；与 E 旧回环合计 34/34，`git diff --check -- server` 通过。未跑 Gradle、未真机验证；已进入 TCP 的数据无法撤回，极端设备可能需等待自然关键帧。

## N 阶段：真机延迟与冻结

- 交付 `build/Scrcpy-LAN-latency-debug.apk`（12,382,184 字节，SHA-256 `27c65ccb7cff5c2f120105afb1e5669ff450726f532269fb9f92167ee158583d`），内嵌 server jar 947,192 字节（SHA-256 `b2b49b4317c61231b3a2ca387e0b395fe92c7c434d0de6894e4f5fef50d1abdc`）。J 独立复核：v1/v2/v3、`zipalign -c 4` 与 `-P 16 4` 通过；旧两个 APK 哈希未变；用户图片未动。
- 真机反馈：切 5GHz 后 2.4GHz 的超高延迟消失；重负载时画面**完全冻结数秒后直接跳到当前画面**（不是播旧帧），触控仍可用；切设置页 4 秒恢复但仍约 2 秒刷新一次，回卡片页延迟 4~8 秒。
- 已复现并修复的真实缺陷：大 I（200/500KB）超出解码输入容量，旧代码反复重配且只提交 1 帧 → 表现为冻结；现按需提升 `KEY_MAX_INPUT_SIZE`（256KiB–4MiB 2 的幂），拒绝则回退原格式，直连 I 导致会话关闭时按 CSD 重配并重试一次，绝不重放 P。
- 已修复的放大机制：8 秒无输出时两端各请求关键帧 27 次 → 现按 300/600/1200/2400ms 退避，各 6 次；排队中/在写/刚发的 I 抑制重复请求；收到 I 即停。
- 缓冲：直连视频发送提示 64→32KiB，接收端原值 >64KiB 时提示 32KiB（仅直连视频）。模拟 4Mbps 超发 20/50% 偏差 189/233ms，降载 416/413ms 回实时；模拟大 I 持续过载降载后最新 I 提交 407/95ms。
- 测试：Gradle app 53/53、server 18/18；lanTest 20/20；E 组合 71/71；K+M 模拟 12/12。
- 遗留：仍需真机日志定性 SDM730G 是否被抢占；`Low(30ms)` 仍为无效偏好。

## 当前状态：未真机验证，不可视为已验证可用

> 截至本文件更新时，`build/Scrcpy-LAN-latency-debug.apk` **没有做过任何真机安装与运行验证**。编解码兼容性、冻结是否消失、延迟是否可接受、恢复是否及时，全部只是模拟与离线测试结论。请勿把本包当作已验证可用的成品分发。

### 已完成（离线/模拟层面）

- 双端单测：app 53/53、server 18/18；`server/src/lanTest/run.sh` 20/20；E 隔离组合 71/71；K+M 双端模拟 12/12。
- 模拟复现并修复：大 I 超出解码输入容量导致只提交 1 帧（冻结）；关键帧请求风暴（27 次 → 6 次）；4 Mbps 超发 20/50% 下偏差 189/233 ms、降载 416/413 ms 回实时；模拟大 I 持续过载降载后最新 I 提交 407/95 ms。
- 产物：v1/v2/v3 验签通过，`zipalign -c 4` 与 `-P 16 4` 通过，内嵌 server jar 与构建副本逐字节一致。

### 未验证 / 待测试清单（必须由真机确认）

1. **是否真的解决冻结**：重负载 App（如哔哩哔哩）、滚动加载封面、整屏变化时，画面是否仍会冻结数秒后跳帧。
2. **延迟量级**：`ptsLagMs` 常态与峰值是否落在可接受范围（目标 ≈250 ms 内），负载切换后能否 ≤1 秒回到实时。
3. **恢复时间**：进入设置页/退出重负载后，恢复是否 ≤1~2 秒，而不是 4~8 秒。
4. **编码器行为定性**：`encFps` 是否在冻结期间归零，以判断 SDM730G 是否被系统抢占（物理上限）；`sentFrames`/`txDrops`/`rxKeys`/`rejected`/`surface` 定位停在哪一段。
5. **解码输入自适应**：真实 AVC/HEVC 大 I 下 `KEY_MAX_INPUT_SIZE` 提升是否被厂商接受，拒绝回退路径是否可用。
6. **关键帧退避**：真实编码器是否响应动态请求；退避是否会拉长恢复；是否仍有请求风暴。
7. **缓冲调整**：32 KiB 提示在真实 Android 上的实际生效值与吞吐代价；是否引入重传卡顿。
8. **画质与花屏**：丢帧/重配后是否出现花屏、黑屏、绿屏、错位，是否始终从 I 恢复。
9. **功能回归**：USB/ADB、直连协商失败回退、音频、旋转、静止画面、暂停、停止、重连、Wi-Fi 锁释放。
10. **长时间稳定性**：连续使用 10 分钟以上是否出现队列增长、内存泄漏、延迟爬升、断流。
11. **`Low(30ms)` 档位**：已确认是无效死配置，未接线；如用户期望其生效需另立需求。
12. **16 KiB 页设备**：调试库仅 4 KiB ELF 对齐，未验证兼容性，不作正式发布。

### 建议的最小验证步骤（待执行）

1. 覆盖安装 APK，确认日志出现 `transport=LAN_DIRECT`。
2. 保持 5 GHz、1200×540、4 Mbps，依次静屏、滚动封面、进设置页、退出视频、旋转、暂停/恢复、断开重连。
3. 采集连续 `transport=LAN_DIRECT ptsLagMs=` 行（每秒一行），据 `encFps`、`sentFrames`、`txDrops`、`rxBytes`、`rejected/oversize`、`surface`、`waitKey` 判断冻结发生在哪一段。

## 约束

- 所有 Gradle 命令必须带 `--offline -PskipLibadb -x :app:buildLibadb`；不得触发 AOSP 下载。
- 不并发运行重叠的完整 Gradle 打包。K/L 先做各自隔离验证；两者完成后再由 J 安排独立会话 M 做统一集成复核和最终打包。
- 调试库使用仓库备份，ELF 为 4 KiB 对齐；不把 16 KiB 兼容性当作正式发布保证。
- 不改加密和线上封包格式；不得把旧版 APK、用户文件或既有回退路径当作清理对象。
- 会话最多 4 个。K/L 如需续接，写入 `build/handoff-K/HANDOFF.md` 或 `build/handoff-L/HANDOFF.md` 并通知 J；不要自行创建会话。后续通信优先 `queue:false`，不得重复催办。
- 不读取、不引用、不复制用户的 OpenCode 配置文件或任何凭据；它曾触发供应商敏感检测。
- 不再向旧调度会话 `ses_d3f727bb8ffe0qOVjfmmfrf0uS` 或任何旧会话发送消息（旧调度轮次接近上限，再发可能中断）；J 为唯一调度与交付入口。

## 下一步

1. **代码与打包阶段已完成**：K（发送端）、L（接收端）、M（集成修复与打包）均已交付，J 已独立核验产物。
2. 剩余为真机验收（无法由模拟证明）：安装 `build/Scrcpy-LAN-drop-debug.apk` 到主控，同网段直连，观察大幅画面变化/弱网时是否优先最新画面、是否花屏黑屏、恢复是否及时；同时回归 USB/ADB、音频、旋转、静止画面、暂停/停止/重连。
3. 若真机发现新的阻塞，另开独立会话按同样的离线 Gradle、最小修复、全套复跑流程处理，并产出新的 `build/Scrcpy-LAN-drop-*.apk`；旧包继续保留。
4. J 是唯一调度与交付入口，在 J 会话直接向用户交付中文结果。

## 角色与进度索引

- **J（当前会话）**：调度、交接文档、K/L 结果汇总、创建 M、最终验证与交付。
- **K（`ses_d3f2231d4ffe6oBGC0dLDpmc8p`）**：server 直连视频发送端；关注过时普通帧淘汰、关键帧/CONFIG/参考链安全和发送阻塞恢复。
- **L（`ses_d3f2231d3ffemo4ZHllVUSfGjs`）**：app 接收端追帧；关注接收队列、解码顺序、丢帧后的恢复、黑屏/花屏和重连兼容。
- **M（`ses_d3f0f2679ffeTmUeqY4jDUzA1i`，模型 `pirten/gpt-6.3-astra`）**：K/L 完成后统一复核两端协作、运行完整测试、必要时最小修复并打包，结果写入 `build/handoff-M/HANDOFF.md`。
- **详细历史**：本文件下方保留旧阶段记录；`build/handoff-I/HANDOFF.md` 为第一阶段最新验收；后续阶段记录按 `build/handoff-*/HANDOFF.md` 索引。

# 任务交接单（HANDOFF）

## 1. 功能与最终状态

控制端 APP 显示 `WIFI:T:ADB;S:<service>;P:<6-digit-code>;;`，被控设备用 Android 系统「无线调试 → 使用二维码配对设备」扫码。APP 完成配对、连接到被控设备，随后自动执行 `adb tcpip 5555`，改为连接 `<被控端 Wi‑Fi IPv4>:5555`，自动选中该地址、关闭弹窗返回主界面并 Toast 提示，无需再点「设为目标地址」。手动 ADB 命令和 USB 流程保留。

用户已完成真机验收：扫码配对、自动/手动连接、切换 5555、投屏均正常；第二台主控设备安装问题也已解决。当前无已知阻塞项。

## 2. 主要实现

- `AdbQrCode`、`AdbPairingDialog`、`AdbTerminalDialog`、`MainActivity`：ZXing core 生成二维码；配对成功后的地址直接交给现有目标输入框；手动 `pair` 的临时端口不再被当作投屏端口；关闭弹窗即取消会话。
- `AdbPairingSession`：配对（2 分钟）、连接（15 秒）、切换 5555（20 秒）分阶段执行，各自有超时和可中断线程；配对码仅经 stdin 传递。
- `AdbServiceDiscovery`、`AdbPairingProtocol`：Android NSD + `adb mdns services` 双路径发现；NSD 的发现与解析使用两个不同监听器；从 `adb pair` 的 `guid=` 结果查询 `_adb-tls-connect._tcp`。mDNS 可能先返回 IPv6，因此配对连接后读取被控端 `ip -4 addr show wlan0`（失败时用 `ip -4 route get 8.8.8.8` 的 `src`）取得 IPv4，再连 `IPv4:5555`；回退路径也会把主机替换为 IPv4 并保留临时端口。
- `AdbHelper`、`ExecUtil`：确保 ADB 主机密钥；取消时中断命令等待；不把配对输出、设备列表或终端原始输出写入日志。
- `server/ScreenEncoder`：修复黑屏根因（见第 3 节），编码器候选去重并统一重试。
- `app/build.gradle`：补齐缺失 AOSP 源码时重新下载；原生命令输出进入 Gradle 日志。
- `server/build.gradle`：只有所有请求任务都以 `Release` 结尾时才复制 Release 服务端，避免 `assembleDebug + lintRelease` 混跑时 Debug APK 打入旧服务端。
- `platform-tools-34/platform-tools/adb.cmake`：仅为 `adb_mdns.cpp` 注入 `<functional>`，适配 NDK r27c。
- `FloatService`、`ScrcpyHost` 与多语言资源：修复 Lint 发现的后台线程访问 UI 和缺失翻译；耗时连接保持后台执行。
- `README.md`：补充二维码配对与自动 5555 使用说明。

## 3. 黑屏 / 误报断开的根因

`ScreenEncoder` 给 **编码器** 设置了 `KEY_LOW_LATENCY`（解码器参数）。被控端日志出现 `encoder does not support low-latency` → `[OMX.qcom.video.encoder.avc] configureCodec returning error -22`，服务端在 `configure` 处抛异常退出。修复：移除该参数；先按完整参数配置，失败后对同一编码器改用基础格式，再切换硬件/软件编码器；`configure`、`start`、采集纳入同一重试；旋转时重建编码器。客户端在视频流连续读取失败时主动提示断开，并避免重复弹窗。

## 4. 验证结果

- 被控端直接运行 APK 内 `assets/scrcpy-server.jar`：握手 `1080x2400 / 288x640`，6 秒收到 62 个视频包（1 CONFIG、2 关键帧、59 普通帧），日志 `Video encoder started: OMX.qcom.video.encoder.avc`，无配置错误或线程异常。
- 真机：二维码解码、重开换码、内置 `adb devices`、NSD 本机发现/解析/取消、配对后自动切换 5555、自动选中并返回主界面均通过；用户确认投屏正常。
- 单元测试 15/15 通过；完整 Release Lint 0 错误、100 警告；`git diff --check` 通过。
- 四种 ABI 的 `libadb.so` 已由本地源码构建并打入 Debug APK（`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`）；Release APK 因本地无 `app/scrcpy.jks` 未签名。
- 第二台主控设备此前报「解析软件包失败」：APK 最低版本为 Android 7.0，签名仅 v2。已生成 v1+v2+v3 兼容包解决。兼容包位于被忽略的 `build/` 目录，需要时用 SDK 的 `apksigner` 对 Debug APK 重新签名：
  `apksigner sign --ks ~/.android/debug.keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --min-sdk-version 21 --v1-signing-enabled true --v2-signing-enabled true --out build/<name>-v1v2.apk app/build/outputs/apk/scrcpy/debug/<name>.apk`
- 隐私：排查仅输出匹配结果与错误类别；未保留地址、配对码、二维码内容、设备 GUID 或密钥。

## 5. 后续与约束

1. 正式发布需配置 `app/scrcpy.jks` 或 `SIGNING_*` 环境变量；本地 Release 包不能直接分发。
2. `app/src/main/jniLibs/*/libadb.so` 与 `platform-tools-34/{src,build,host-tools}` 被忽略，由本地或 CI 构建生成。
3. 系统扫码并启动配对服务，APP 只做客户端；不要恢复 APP 侧 PairingServer、相机权限、JourneyApps 或反向扫码。
4. 外网访问走 `http://127.0.0.1:7890`（大小写 HTTP/HTTPS/ALL 代理；Gradle 在线需同时设置 JVM `http(s).proxyHost/Port`）。
5. 打包 Debug 时不要与 Release/Lint 混在同一条 Gradle 命令；`copyServer` 已按「全部 Release 才用 Release」处理，但仍建议分开执行。
