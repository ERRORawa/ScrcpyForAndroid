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
