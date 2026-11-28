# CarWithin 安卓接收端

接收 CarWithin（iPhone 上跑的 CarPlay 容器）推出来的画面和声音，**带音画同步**。

和 iOS 版接收端同一套协议，但解码与同步链路是原生 Android 实现：

| 环节 | 做法 |
| --- | --- |
| 传输 | OkHttp WebSocket，`ws://<iPhone IP>:9888/stream` |
| 视频 | MediaCodec 异步解码 → Surface 直接输出（H.264 / H.265） |
| 音频 | AudioTrack 流式 PCM16 |
| 同步 | **音频做主时钟**，视频按音频实际出声时刻排期渲染 |
| 触控 | Compose 多点触控 → 归一化坐标回传，CarPlay 自己处理捏合/旋转 |

## 音画同步是怎么做的

不是「两个都尽快播」，那样音频缓冲一深，口型就错开了。这里的做法：

1. CarWithin 给每个音频包和视频帧都打了**同一个**服务端时钟戳（到达时间 µs）。
2. 音频写进 AudioTrack 之后，用 `AudioTrack.getTimestamp()` 拿到「第 N 帧在第 T 纳秒被播出去」，
   再按帧号反查这一帧对应的服务端时间戳 —— 于是得到一条 **服务端时间 → 本地实际出声时刻** 的映射。
3. 视频解码出来后不进「立即显示」，而是调用
   `releaseOutputBuffer(index, renderTimestampNanos)`，把这一帧压到同一条映射算出来的时刻才提交显示。
   同一时间戳的声音和画面就落在同一瞬间。
4. 映射每 250ms 用新的音频锚点校准一次：偏差 <80ms 时四分之一速度慢追（画面不抖），
   超过就直接对齐。没有伴音时退化成 ping/pong 估算的网络时钟。

播放页「统计」里能看到当前用的是 **音频主时钟** 还是 **网络时钟**，以及音频缓冲深度和迟到帧数。

## 协议要点

```
ws://<ip>:9888/stream

→ {"type":"ready","decoder":"webcodecs","viewer":"<uuid>","audioClock":true}
→ {"type":"display","w":1080,"h":2400,"dpr":2.75,"hz":120,"h265":false,...}
→ {"type":"ping","t0":<本地单调 µs>}
→ {"type":"keyframe","reason":"..."}
→ {"type":"touches","points":[{"id":0,"x":0.5,"y":0.5}]}
→ {"type":"audio","enabled":true}

← {"type":"hello"|"status"|"pong", ...}
← {"type":"format","codec":"avc1.640028","description":"<base64 avcC/hvcC>", ...}
← 二进制：1 字节 tag(0 依赖帧 / 1 关键帧 / 3 音频) + 8 字节大端 µs + 数据
```

视频数据是 4 字节长度前缀的 NAL，进 MediaCodec 前转成 Annex-B；
H.264 拆成 csd-0=SPS、csd-1=PPS，H.265 直接把整条 hvcC 放进 csd-0。

## 构建

### 本地构建（这台机器已经装好）

Android 需要三样东西：JDK、Gradle、Android SDK。本机原本只有 JDK 21，
所以把另外两样装进了工作区里的 `.toolchain/`（**不动系统环境变量**）：

```
.toolchain/
├─ android-sdk/            cmdline-tools + platforms/android-34 + build-tools/34.0.0
└─ gradle-8.7/            Gradle 发行版（从腾讯镜像下的，services.gradle.org 这边不通）
```

一条命令出包：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-local.ps1
```

脚本会自动做这几件事：找到 `.toolchain/android-sdk` → 写 `local.properties` →
用 `.toolchain/gradle-8.7/bin/gradle.bat` 跑 `:app:assembleDebug` → 打印 APK 路径。
加 `-Release` 出 release 包。首次构建约 4 分钟（下依赖），之后增量 10 秒左右。

产物：`app/build/outputs/apk/debug/app-debug.apk`（debug 证书签名，可直接安装）。

> 网络说明：`services.gradle.org` 与 `repo1.maven.org` 在这台机器上不通，
> 所以 Gradle 走腾讯镜像下载；构建时的依赖仍然从 `dl.google.com` 和
> `repo.maven.apache.org` 取，这两个通。

### 云端构建

仓库也配了 GitHub Actions，推代码即在 ubuntu runner 上出同样的 debug APK：

```bash
gh run download <run-id> -n app-debug-apk -D build-out
```

## 说明

- 只用 CarWithin 的公开输出协议，不含它的任何代码。
- 局域网内没有鉴权，能连上地址的设备都能看和点，和浏览器接收页一致。
