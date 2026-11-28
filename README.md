# OneTV

**专为 Android TV 电视盒子与大屏电视打造的极简影院级媒体中心与自适配 4K 杜比视界播放器**

[![Platform](https://img.shields.io/badge/Platform-Android%20TV%208.0%2B-3DDC84?style=flat-square)](#多芯片电视盒子兼容矩阵)
[![Engine](https://img.shields.io/badge/Player-Media3%201.9%20%2B%20FFmpeg-2563EB?style=flat-square)](#核心架构与特性)
[![Native](https://img.shields.io/badge/Native-Rust%20SIMD%20%2F%20RPU%20%2F%20FIR-F97316?style=flat-square)](#rust-原生加速引擎-rust_core)
[![Release](https://img.shields.io/badge/Release-v2.3.0-F59E0B?style=flat-square)](https://github.com/lhp462/OneTV/releases)

OneTV 采用受 Apple tvOS 启发的克制暗黑毛玻璃海报墙设计，原生支持 **Emby / Jellyfin 多服聚合、WebDAV / Alist / SMB 局域网直连、TMDB 自动中文刮削、手机扫码远程快配与空投字幕**；并内置自研 **Adaptive Dolby Vision 引擎** 与 **Rust 原生加速核心**，彻底解决各类 Android TV 盒子（含无杜比授权的 Amlogic / Rockchip / Allwinner / MediaTek 等芯片）播放 **4K HEVC 杜比视界 Profile 5 / Profile 7 / Profile 8** 时的画面泛绿、发紫、软解掉帧、无声及音画不同步问题。

---

## 核心架构与特性

### 1. 自适配杜比视界与 HDR 渲染管线 (`com.onetv.core.player.dv`)
- **全自动硬件与 EDID 能力探测**：启动及热插拔 HDMI 时实时检测电视 `Display.HdrCapabilities`（DV / HDR10 / HLG / 峰值亮度）、硬件 `MediaCodecList`、Amlogic 杜比 eFuse 授权状态及 HDMI 音频直通编码集，自动匹配最佳零偏色管线。
- **无杜比授权盒子流畅硬解 4K Profile 5（零泛绿、零偏紫）**：
  - 在 Media3 `Extractor` 层通过 Rust SIMD 实时剥离 `dvcC`/`dvvC` 外壳与 `NAL 62` RPU，将底层码流交由电视盒子 VPU 芯片满帧硬解；
  - 基于 `dolby_vision` 实时解析 CM v2.9 / v4.0 动态 RPU 元数据（1D 分段多项式 + 3D MMR 重塑、非线性/线性矩阵、Level 1 动态亮度）；
  - 通过 **OpenGL ES 3.0** `GL_EXT_YUV_target` 零拷贝采样原始 10-bit `IPTPQc2` 像素（自动兼容无扩展 GPU 的 OES 逆向回退），将完整色彩管线烘焙至适配 Mali L2 缓存的 **`32×32×32` 10-bit `RGB10_A2` 3D LUT**，按电视能力自动输出 **HDR10 (`BT.2020 PQ`)** 或 **高精度 SDR (`BT.709`)**，内置 BT.2390 / Hable / Mobius / Reinhard 四种动态色调映射曲线。
- **蓝光原盘 Profile 7 → Profile 8.1 实时无损转换**：支持在仅认证 DV P8 的盒子上剥离 `NAL 63` EL 增强层并实时重写 RPU（Mode 2）与配置记录为 P8.1 直通点亮杜比视界。
- **精确 VSync 帧定时与零空转渲染**：严格基于 `SurfaceTexture.onFrameAvailable()` 事件驱动 + `EGLExt.eglPresentationTimeANDROID` 对齐 ExoPlayer 3:2 Pulldown 节拍，结合积压自动追帧保护，保证 4K 24fps / 60fps 与倍速播放下画面顺滑、严格音画同步。

### 2. Rust 原生加速引擎 (`rust_core` → `libonetv_dovi.so`)
统一打包 `arm64-v8a`（启用 16KB ELF 页对齐适配 Android 15/16+）与 `armeabi-v7a` 双架构原生库，零 JVM 堆拷贝加速三大热点路径：
1. **HEVC NAL SIMD 过滤与 RPU 解析**：`memchr` SIMD 扫描 Annex-B / HVCC 码流，DirectByteBuffer 原地过滤，零 GC 压力。
2. **多声道 PCM 下混与抗混叠降采样**：内置 Jellyfin FFmpeg 全格式音频解码（TrueHD / Atmos / DTS-HD / EAC3 / AC3 / FLAC），在 `PCM 2.0` 电视兼容模式下通过 Rust NEON 执行 ITU-R BS.775 人声清晰 5.1/7.1 下混与 7-tap 线性相位半带 FIR 抗混叠降采样（96kHz / 192kHz → 48kHz），彻底解决电视静音与破音。
3. **20,992 汉字离堆拼音首字母秒搜引擎**：支持中文拼音首字母（如 `WBSYS` 找《我不是药神》）、多音字（如 `CQSL` 找《重庆森林》）与英文首字母（如 `LOTR` / `DH`），30,000+ 片库毫秒级检索且不占 JVM 堆。

### 3. 全能媒体库与电视大屏交互
- **多源聚合海报墙**：支持同时挂载多台 **Emby / Jellyfin** 服务器，自动聚合首页精选、继续观看（自动按剧集去重不重复刷屏）、接下来播放与各媒体库；支持 **WebDAV / Alist / SMB** 局域网共享与本地内置 SMB HTTP Range 流式代理 + **TMDB** 并行刮削。
- **手机扫码远程快配与字幕空投**：内置 Ktor 局域网 Web 配置台，手机扫码免遥控器输入服务器账号、推送测试流或空投 `.srt`/`.ass` 字幕（自动识别 GB18030 / GBK / UTF-16 转码 UTF-8 防乱码）。
- **剧集详情与追剧体验**：顶部「当前在看」状态条、当前集高亮金框、集号优先防截断、「定位当前集」一键直达、退播 0ms 乐观同步进度，以及每剧独立片头/片尾跳过设置与自动连播下一集。
- **开机自动检查 GitHub Release 更新**：每次启动静默检测最新正式版，发现新版本在「设置」标签显示琥珀色红点提示；支持在「设置 → 应用更新」查看更新日志并一键下载安装（内置安装包完整性校验与 `FileProvider` 系统升级拉起）。

---

## 遥控器快捷操作指南

| 遥控器按键 | 播放画面默认态 | 暂停态 / 菜单态 |
| :--- | :--- | :--- |
| **短按 确定 / OK** | 立即暂停 / 继续播放 | 确认当前焦点按钮 |
| **长按 确定 / OK** | **瞬时 2.0x 倍速快看**，松开即刻恢复原速 | — |
| **左 / 右 方向键** | 三段加速防抖拖动进度条（10s / 20s / 45s），松手自动隐藏 | 切换焦点 / 微调进度 |
| **下 / 上 方向键** | 下键呼出影院控制栏；上键跳过片头 / 立即播下一集 / 呼出控制栏 | 切换行焦点 |
| **返回键** | 首次呼出退出确认，2.5 秒内再按退出 | **暂停时按返回键进入零遮挡纯净截屏观影态**（隐藏暂停图标与字幕） |
| **菜单键 / 信息键** | 开关实时解码诊断面板（色彩管线、编解码器、RPU、帧率、丢帧、网速） | 同左 |
| **频道± / 上下曲** | 剧集一键切换上一集 / 下一集 | 同左 |

---

## 实机高压力压测表现（Amlogic S905X3 · Mali-G31 · 2GB RAM · 1080p60 SDR 电视）

| 实测片源 | 分辨率 / 编码 / 音轨 | 渲染管线 | 实测帧率 & 帧间隔 | GPU 负载 | 音频同步 (`AudioFlinger`) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **比利·林恩的中场战事**（快进压测） | `3840×2080 @ 60fps` · HDR10 · TrueHD 7.1 · 22.9 Mbps | 硬件直通 | **`59.94 FPS`**（`16.7 / 16.7 / 16.7ms`，0 丢帧） | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |
| **双子杀手**（快进压测） | `3840×2080 @ 60fps` · DoVi P8 · TrueHD 7.1 · 26.5 Mbps | 剥离 RPU 硬解直通 | **`59.94 FPS`**（`16.7ms` 稳态） | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |
| **我不是药神**（快进+回退压测） | `3840×2072 @ 24fps` · **DoVi P5** · DD+ 5.1 · 17.1 Mbps | **GLES30 3D-LUT** | **`24.01 FPS`**（`33.6 / 49.8ms` 精确 2:3 节拍，**0 丢帧**） | **`666MHz / 26–38%`** | 48kHz PCM 2.0 · **0 underrun** |
| **阿凡达：水之道** | `3840×2080 @ 24fps` · HDR10 · TrueHD 7.1 · 19.0 Mbps | 硬件直通 | **`23.98 FPS`**（`33.4 / 50.0ms`，0 丢帧） | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |
| **剑来 · S2E26** | `3840×1608 @ 25fps` · SDR HEVC | 硬件直通 | **`25.09 FPS`**（`33.4 / 50.0ms`，0 丢帧） | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |

> 内存控制：针对 2GB/3GB 电视盒子启用按内存自适应的视频缓冲硬上限（40MB/56MB/80MB）、Coil GPU 显存缓存硬上限（36MB）以及播放期自动挂起后台目录索引，连续播放多部 4K 60fps 片源后整机总 PSS 稳定在 **227–261 MB**。

---

## 多芯片电视盒子兼容矩阵

- **Amlogic**：S905X2 / S905X3 / S905X4 / S922X / S928X（含外贸白牌盒与 Google 认证盒，自动识别杜比 eFuse 防伪硬解黑屏）
- **Rockchip**：RK3528 / RK3566 / RK3568 / RK3588（自动适配硬件编解码器与 PlaceholderSurface）
- **MediaTek / 小米电视 / 索尼 / 雷鸟 / 海信等智能电视**：自动规避厂商音频硬解静音问题，FFmpeg + Rust PCM 2.0 兜底
- **Allwinner / HiSilicon / Realtek / NVIDIA Shield / Chromecast with Google TV / Fire TV / Apple 风格大屏设备**
- **最低系统要求**：Android 8.0 (API 26)+，同时提供 `arm64-v8a`（64 位，支持 16KB 页大小）与 `armeabi-v7a`（32 位）原生支持

---

## 工程目录结构

```text
OneTV/
├── app/
│   ├── build.gradle.kts                  # Android 应用模块（Compose + Media3 + R8 混淆）
│   ├── proguard-rules.pro                # Media3 / FFmpeg / Ktor / Rust JNI 混淆保护规则
│   └── src/
│       ├── main/
│       │   ├── java/com/onetv/
│       │   │   ├── OneTvApp.kt           # 共享 OkHttp 连接池、Coil 显存封顶、崩溃诊断页
│       │   │   ├── MainActivity.kt       # 沉浸式 TV 入口、全局快捷键与弹窗路由
│       │   │   ├── core/player/          # ExoPlayer 控制器、Rust 下混处理器、字幕转码
│       │   │   ├── core/player/dv/       # 自适配杜比视界引擎、GLES30 3D-LUT、JNI 桥接
│       │   │   ├── core/portal/          # 局域网扫码配置与字幕空投 Web 服务
│       │   │   ├── core/search/          # 2 万汉字离堆拼音首字母搜索引擎
│       │   │   ├── data/                 # Emby/Jellyfin、WebDAV/SMB/TMDB、原子存储
│       │   │   └── ui/                   # Compose TV 海报墙、剧集详情、播放器 OSD
│       │   ├── jniLibs/                  # 预编译双架构 libonetv_dovi.so
│       │   └── res/                      # Leanback ONE 矢量横幅、图标与主题
│       └── test/java/com/onetv/          # 23 项 Kotlin 单元测试（DoVi/音频/多芯片/去重）
├── rust_core/                            # 统一 Rust 原生加速核心（dovi / audio / pinyin）
└── scripts/
    └── build_rust_android.ps1            # 一键 NDK 交叉编译双架构 libonetv_dovi.so
```

---

## 编译与安装

### 直接下载安装（推荐）
前往 [GitHub Releases](https://github.com/lhp462/OneTV/releases) 下载最新 `OneTV-v2.3.0-release.apk`，通过 U 盘或 ADB 安装到电视盒子：

```powershell
adb connect <电视盒子局域网IP>:5555
adb install -r OneTV-v2.3.0-release.apk
```

### 从源码自行编译

**环境要求**：JDK 17、Android SDK（API 36）；仓库已内嵌预编译好的双架构 `libonetv_dovi.so`，普通开发无需安装 Rust 即可直接编译 APK。

```powershell
git clone https://github.com/lhp462/OneTV.git
cd OneTV

# 运行单元测试并构建 Release APK
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

如需修改并重新交叉编译 Rust 原生库（需安装 Rustup + `aarch64-linux-android` / `armv7-linux-androideabi` 目标与 Android NDK r27+）：

```powershell
cd rust_core
cargo test
cd ..
powershell -ExecutionPolicy Bypass -File scripts\build_rust_android.ps1
```
