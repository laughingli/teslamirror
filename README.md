# TeslaCast - 特斯拉车机手机投屏

将 Android 手机屏幕或单个应用投屏到特斯拉车机内置浏览器，支持远程触控。

## 功能特性

- **全屏投屏**：将手机整个屏幕实时投屏到特斯拉浏览器
- **单应用投屏**：选择特定应用进行投屏（打开应用后投屏该应用界面）
- **多分辨率**：支持 480p / 720p / 1080p 三档画质
- **VPN 旁路**：通过本地 VPN 将虚拟 IP `100.99.9.9` 的流量 NAT 到本地服务器，绕过特斯拉浏览器对局域网 IP 的访问限制
- **低延迟播放**：浏览器端使用 WebCodecs API 硬件解码 H.264，Canvas 渲染
- **远程触控**：开启无障碍服务后，可在车机屏幕上触摸操作手机
- **本地直连**：手机开热点，车机连热点，所有数据不经过外部服务器

个人入门困惑点：
1.Tesla车机浏览器拒绝访问问题
最开始困扰的地方大概一个多月 由于Tesla浏览器拒绝局域网网络范围 使用vps后修改
解决方法 在http://duckdns.rog增加自己的域名 端口绑定为8443 可以在源码中搜索laughinglee关键字进行替换自己的域名
2.投屏显示后手机常亮
增加了手机自定义降低屏幕亮度操作 再次点击手机屏幕会回复原始亮度 
3.浏览器显示卡滞无响应 使用者无感知
增加了监测 同时分辨率和帧率可以设置成常显 方便在导航时能及时感知图像是否刷新
4.横竖屏（是否全屏）无自适应
增加横竖屏自适应监测 无需手动点击自适应调节画幅


## 使用方法

### 准备工作

1. 在手机上安装 TeslaCast APK（`app/build/outputs/apk/debug/app-debug.apk`）
2. 打开手机热点，让特斯拉车机连接到该热点
3. （可选）如需远程触控，在系统设置 → 无障碍中开启 TeslaCast 服务

### 开始投屏

1. 打开 TeslaCast 应用
2. 阅读并同意风险提示（仅限停车时使用）
3. 选择投屏模式（全屏 / 单应用）和分辨率
4. （可选）开启 VPN 旁路和远程触控
5. 点击"开始投屏"，授予屏幕录制权限
6. 在特斯拉浏览器中打开显示的地址
   - 开启 VPN 模式：`http://100.99.9.9:8080`
   - 直连模式：`http://<手机IP>:9999`

## 技术架构

```
┌──────────────────────────────────────────────┐
│ Android 手机                                  │
│                                               │
│  ┌──────────┐   H.264 NAL    ┌─────────────┐ │
│  │MediaProj │───────────────▶│ WebServer   │ │
│  │+MediaCodec│  (Annex B)    │ (NanoWSD)   │ │
│  └──────────┘               │ :9999       │ │
│                              └──────┬──────┘ │
│                                     │WebSocket│
│  ┌──────────┐  TCP NAT     ┌───────▼──────┐ │
│  │ VpnSvc   │◀────────────│ TUN 100.99.9.9│ │
│  │ TUN→127.0.0.1         │ :8080         │ │
│  └──────────┘              └──────────────┘ │
│                                     ▲         │
└─────────────────────────────────────┼─────────┘
                                      │ WiFi热点
                                      │ HTTP/WS
                               ┌──────┴──────┐
                               │ 特斯拉浏览器 │
                               │ WebCodecs   │
                               │ Canvas 渲染 │
                               │ 触摸回传    │
                               └─────────────┘
```

### 核心组件

| 文件 | 说明 |
|------|------|
| `ScreenCaptureService.kt` | 屏幕捕获 + MediaCodec H.264 硬编码（Baseline Profile, Annex B 输出） |
| `WebServerService.kt` | NanoHTTPD/NanoWSD 嵌入式 HTTP+WebSocket 服务器，内嵌 HTML/JS 播放器 |
| `LocalVpnService.kt` | VpnService 实现 TUN 接口，TCP 状态机做 NAT 转发 100.99.9.9:8080 → 127.0.0.1:9999 |
| `RemoteControlAccessibilityService.kt` | 无障碍服务，将浏览器触摸事件 dispatchGesture 回注到手机 |
| `MainActivity.kt` | 主界面，风险提示、分辨率/模式选择、权限请求、URL 展示 |

### 关键技术点

- **H.264 编码**：`COLOR_FormatSurface` + `createInputSurface()` 零拷贝，Baseline Profile Level 3.1，每 1 秒一个关键帧
- **浏览器解码**：`VideoDecoder`（`avc3.42E01F` codec string 表示 inline Annex B SPS/PPS）→ `drawImage` 到 Canvas
- **VPN NAT**：自建 IPv4/TCP 状态机，支持 SYN/SYN-ACK/ACK 三次握手、PSH 数据、FIN 优雅关闭、RST 异常处理，手动计算 IP/TCP/ICMP 校验和
- **端口映射**：VPN 虚拟端口 8080 → NAT → 127.0.0.1:9999
- **VPN 豁免**：`addDisallowedApplication(packageName)` 防止 TeslaCast 自身流量进入 VPN 循环；`protect(socket)` 防止代理 socket 被路由回 TUN

## ⚠️ 安全提示与风险声明

参考 [TeslaMirror](https://teslamirror.com/cn) 风险项，本应用在使用时请注意：

1. **仅限停车使用**：严禁在驾驶过程中观看或操作投屏，违反可能导致交通事故并承担法律责任
2. **DRM 保护内容**：Netflix、Disney+、银行类应用等开启了 DRM 保护的内容，投屏后画面为黑色，这是 Android 系统的安全机制，无法绕过
3. **热点流量**：投屏数据通过手机热点传输，请注意流量消耗；车机连接手机热点不会消耗移动数据（数据不经过公网）
4. **隐私安全**：所有投屏数据仅在手机和车机之间通过局域网传输，不上传任何外部服务器
5. **无障碍权限**：远程触控功能需要无障碍权限，该权限仅用于将触摸事件转发到手机屏幕，不会收集任何输入数据
6. **VPN 权限**：VPN 服务仅用于本地流量转发（100.99.9.9 → 127.0.0.1），不会将您的网络流量发送到任何外部服务器
7. **注意续航**：屏幕录制 + 视频编码 + WiFi 热点会显著增加耗电，建议连接车充使用
8. **部分应用限制**：某些应用（如银行、支付类）可能禁止屏幕录制或在录制时显示黑屏

## 构建

### 环境要求

- Android Studio（带 JBR 21）
- Android SDK compileSdk 35
- Gradle 8.9+（由 wrapper 自动下载）
- AGP 8.7.2
- Kotlin 2.0.21

### 构建命令

```bash
# 在项目根目录执行
./gradlew assembleDebug

# 输出 APK 位置
# app/build/outputs/apk/debug/app-debug.apk
```

### 项目结构

```
TeslaCast/
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/teslacast/app/
│       │   ├── TeslaCastApp.kt          # Application，创建通知渠道
│       │   ├── cast/ScreenCaptureService.kt
│       │   ├── server/WebServerService.kt
│       │   ├── vpn/LocalVpnService.kt
│       │   ├── control/RemoteControlAccessibilityService.kt
│       │   ├── ui/MainActivity.kt
│       │   ├── ui/AppListAdapter.kt
│       │   ├── model/CastConfig.kt
│       │   └── util/{NetworkUtil,AppListUtil}.kt
│       └── res/
│           ├── drawable/                # 矢量图标
│           ├── layout/                  # 布局文件
│           ├── values/                  # 颜色/字符串/主题
│           ├── mipmap-anydpi-v26/       # 自适应图标
│           └── xml/                     # 无障碍服务配置
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
└── gradle/wrapper/
```

## 已知限制

1. 音频投屏暂未实现（当前仅视频）
2. 单应用投屏模式实际是先启动应用后全屏投屏，未做到真正的进程级隔离
3. 特斯拉车机浏览器对 WebCodecs API 支持依赖其 Chromium 版本，如不支持会显示"浏览器不支持 WebCodecs"
4. VPN 目前仅处理 TCP 协议（HTTP/WebSocket），ICMP ping 有响应但不做 UDP
5. 预 API 26 设备未提供 PNG 图标资源（仅 adaptive icon for v26+），建议 Android 8.0+ 使用

## 许可证

仅供学习研究使用。请遵守当地交通法规，安全驾驶。
