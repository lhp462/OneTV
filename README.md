<div align="center">

<img src="docs/banner.svg" alt="OneTV Banner" width="100%" />

<br /><br />

[![Release](https://img.shields.io/github/v/release/lhp462/OneTV?style=flat-square&color=F59E0B&label=Latest%20Release)](https://github.com/lhp462/OneTV/releases/latest)
[![Platform](https://img.shields.io/badge/Android%20TV-8.0%2B%20(API%2026%2B)-3DDC84?style=flat-square&logo=android&logoColor=white)](#多设备与芯片兼容)
[![Engine](https://img.shields.io/badge/Engine-Media3%20%2B%20GLES%203.0%203D--LUT-2563EB?style=flat-square)](#自适配杜比视界与-hdr-引擎)
[![Native](https://img.shields.io/badge/Native-Rust%20SIMD%20%2F%20NEON-F97316?style=flat-square&logo=rust&logoColor=white)](#rust-原生性能加速)
[![Build](https://img.shields.io/github/actions/workflow/status/lhp462/OneTV/release.yml?style=flat-square&label=Release%20CI)](https://github.com/lhp462/OneTV/actions)

<p>
  <strong>把电视盒子变成真正的私人影院</strong><br />
  受 Apple tvOS 启发的极简暗黑毛玻璃大屏设计，内置自适配 4K 杜比视界引擎与 Rust 原生加速核心，<br />
  让入门级电视盒子也能零泛绿、满帧、音画同步地畅享 4K 60fps 杜比视界与无损全景声原盘。
</p>

[立即下载安装](#-快速安装) · [界面预览](#-界面预览) · [核心特性](#-核心特性) · [实机压测](#-实机高压力压测) · [遥控器指南](#-遥控器快捷操作) · [更新日志](CHANGELOG.md)

</div>

---

## 🎬 界面预览

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/player-dovi-p5.jpg" alt="4K 杜比视界 Profile 5 实时重塑播放" width="100%" />
      <sub><strong>4K 杜比视界 Profile 5 硬解 + GPU 3D-LUT 实时重塑</strong>（含诊断面板：0 丢帧、零泛绿）</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/detail-cinema.jpg" alt="沉浸式电影详情页" width="100%" />
      <sub><strong>沉浸式全屏海报详情页</strong>（自动识别 4K / HDR10 / DoVi / TrueHD 7.1 规格徽章与演职员表）</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/settings-dovi.jpg" alt="杜比视界与色彩设置" width="100%" />
      <sub><strong>双栏毛玻璃设置中心</strong>（6 种杜比色彩模式 · 4 种动态色调映射曲线 · 暗部曝光均衡）</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/settings-update.jpg" alt="GitHub Release 在线更新" width="100%" />
      <sub><strong>开机自动检查更新 & 设置页一键升级</strong>（直连 GitHub Release，支持日志预览与校验安装）</sub>
    </td>
  </tr>
</table>

---

## ✨ 核心特性

### 1. 自适配杜比视界与 HDR 引擎
绝大多数非认证电视盒子（或普通 SDR / HDR10 电视）在播放 4K 杜比视界时，常常出现**画面泛绿发紫、黑屏、强制软解卡成幻灯片**的问题。OneTV 会在播片瞬间结合**电视 EDID 显示能力 + 芯片硬解能力 + 杜比授权状态**，自动选择最优零偏色管线：

```mermaid
flowchart LR
    A["4K HEVC / 杜比视界片源"] --> B{"自动探测片源规格 & 盒子/电视能力"}
    B -->|"DoVi P5 (无杜比认证盒)"| C["Rust SIMD 剥离外壳与 RPU<br/>VPU 硬解 + GLES 3.0 32³ 3D-LUT 色彩重塑"]
    B -->|"DoVi P7 原盘 (支持 P8 盒子)"| D["实时剥离 EL 增强层<br/>无损转换为 Profile 8.1 点亮杜比视界"]
    B -->|"DoVi P7/P8 (非杜比电视)"| E["剥离 RPU/EL 增强层<br/>HDR10 硬件直通（0% GPU 占用）"]
    B -->|"HDR10 / HLG / SDR"| F["零拷贝 VPU 硬解直通<br/>支持一键切换 GPU 动态色调映射"]
    C --> G["精确 VSync 帧定时输出<br/>BT.2390 / Hable / Mobius / Reinhard"]
    D --> G
    E --> G
    F --> G
```

- **杜比视界 Profile 5 零泛绿硬解**：在解复用层实时解析 CM v2.9 / v4.0 动态 RPU 元数据（支持 1D 分段多项式与 3D MMR 重塑曲线），通过 OpenGL ES 3.0 零拷贝采样 10-bit `IPTPQc2` 像素并烘焙至 `32×32×32` 10-bit `RGB10_A2` 3D LUT，输出自然肤色与高光不过曝的通透画面。
- **严格事件驱动 + 精确 VSync 帧定时**：仅在解码帧真正到达时触发渲染，结合 `eglPresentationTimeANDROID` 精确对齐 2:3 Pulldown 与 60Hz 刷新节拍，并内置积压自动追帧保护，彻底杜绝 24fps 电影抖动与音画漂移。

### 2. Rust 原生性能加速
底层热点路径全部下沉至统一 Rust 原生引擎，同时支持 `arm64-v8a`（含 Android 15/16 16KB 页对齐）与 `armeabi-v7a` 双架构，几乎零 JVM 堆内存开销：
- **HEVC 码流 SIMD 过滤与 RPU 解析**：利用 `memchr` SIMD 与 DirectByteBuffer 原地处理高码率 4K 码流，无需反复拷贝。
- **全格式音频解码与电视防静音下混**：内置 FFmpeg 解码 **TrueHD / Dolby Atmos / DTS-HD MA / E-AC3 / AC3 / FLAC**，默认「PCM 2.0 电视通用模式」经 Rust NEON 执行 ITU-R BS.775 人声清晰混音与 7-tap 线性相位半带 FIR 抗混叠降采样（96kHz / 192kHz → 48kHz），彻底告别外接电视无声与破音；接功放/回音壁时支持一键开启源码直通。
- **20,992 汉字离堆拼音秒搜**：支持中文拼音首字母（如 `WBSYS` 找《我不是药神》）、多音字（如 `CQSL` 找《重庆森林》）与英文首字母（如 `LOTR`），30,000+ 片库毫秒级响应且不占 Java 堆。

### 3. 全能媒体库与电视大屏交互
- **多源聚合海报墙**：支持同时添加多台 **Emby / Jellyfin** 服务器，自动聚合首页精选、继续观看（智能按剧集去重）、接下来播放与各媒体库；同时支持 **WebDAV / Alist / SMB** 局域网共享与本地 SMB 流式代理 + **TMDB** 并行中文刮削。
- **手机扫码免输入快配 & 空投字幕**：内置局域网 Web 配置台，微信/浏览器扫码即可用手机添加服务器、推送测试直链或空投 `.srt` / `.ass` 字幕（自动识别 GB18030 / GBK / UTF-16 转码 UTF-8 防乱码）。
- **丝滑追剧体验**：剧集详情页自带顶部「当前在看」状态栏、当前集金框高亮与「定位当前集」一键直达，退出播放 0ms 乐观同步进度，支持每剧独立跳过片头片尾与自动连播下一集。
- **界面显示**　进入“设置 → 界面显示”可选择较大字号、紧凑海报和动态背景。低配置电视盒子可开启流畅模式，简化边缘渐隐和加载动画。
- **开机静默检测与一键在线更新**：每次启动后台自动检查 GitHub Release 新版本，有更新时在顶部「设置」标签点亮琥珀色提醒圆点，进入「设置 → 应用更新」即可查看更新说明并一键下载校验安装。

---

## 📊 实机高压力压测

以下数据全部采集自真实客厅入门级电视盒子（**Amlogic S905X3 · Mali-G31 · 2GB RAM · 1080p60 SDR 电视**），包含连续快进/回退跳转及多部 4K 影片连续切换：

| 实测片源 | 分辨率 / 帧率 / 动态范围 | 音轨规格 | 渲染管线 | 实测帧率 & 帧间隔 | GPU 负载 | 音频同步 (`AudioFlinger`) |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **比利·林恩的中场战事** | `3840×2080 @ 60fps` · HDR10 · 22.9 Mbps | TrueHD 7.1 | 硬件直通 | **`59.94 FPS`** (`16.7ms` 稳锁 · 0 丢帧) | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |
| **双子杀手** | `3840×2080 @ 60fps` · DoVi P8 · 26.5 Mbps | TrueHD 7.1 | 剥离 RPU 硬解直通 | **`59.94 FPS`** (`16.7ms` 稳锁) | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |
| **我不是药神** | `3840×2072 @ 24fps` · **DoVi P5** · 17.1 Mbps | DD+ 5.1 | **GLES 3.0 3D-LUT** | **`24.01 FPS`** (`33.6 / 49.8ms` · 0 丢帧) | `666MHz / 26–38%` | 48kHz PCM 2.0 · **0 underrun** |
| **阿凡达：水之道** | `3840×2080 @ 24fps` · HDR10 · 19.0 Mbps | TrueHD 7.1 | 硬件直通 | **`23.98 FPS`** (`33.4 / 50.0ms` · 0 丢帧) | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |
| **剑来 · S2E26** | `3840×1608 @ 25fps` · SDR HEVC | AAC / EAC3 | 硬件直通 | **`25.09 FPS`** (`33.4 / 50.0ms` · 0 丢帧) | `285MHz / 0%` | 48kHz PCM 2.0 · **0 underrun** |

> 针对 2GB/3GB 小内存电视盒子内置了按内存自适应的视频缓冲硬上限（40–80 MB）、图片显存硬封顶（36 MB）以及播片期自动暂停后台目录索引，连续播放多部 4K 60fps 大码率影片后整机总内存（PSS）稳定在 **227–261 MB**，彻底杜绝高码率 GC 卡顿与 OOM 闪退。

---

## 🎮 遥控器快捷操作

| 遥控器按键 | 观影画面默认状态 | 暂停 / 菜单状态 |
| :--- | :--- | :--- |
| **短按 确定 / OK** | 立即暂停 / 恢复播放 | 确认选中项 |
| **长按 确定 / OK** | **瞬时 2.0x 倍速快看**，松开即刻恢复原速 | — |
| **左 / 右 方向键** | 三段加速预览进度拖动（10s / 20s / 45s），**停顿 2 秒自动跳转 / 按确定键立即跳转 / 返回取消** | 拖动进度条（同样支持 2 秒自动 / 确定立即跳转） |
| **下 / 上 方向键** | 下键呼出控制栏；上键跳过片头 / 立即播下一集 / 呼出控制栏 | 切换焦点行 |
| **返回键** | 首次弹出退出提示，2.5 秒内再按退出播放 | **暂停态按返回进入 0% 遮挡纯净画面**（隐藏图标与字幕） |
| **菜单键 / 信息键** | 依次切换简洁诊断、详细诊断、关闭。详细诊断可查看取源、地址解析和请求到首帧耗时 | 同左 |
| **频道± / 上下曲** | 剧集一键切换上一集 / 下一集 | 同左 |

---

## 📺 多设备与芯片兼容

- **系统要求**：Android TV / Android 8.0 (API 26) 及以上，原生支持 64 位（`arm64-v8a`）与 32 位（`armeabi-v7a`）系统。
- **主流盒子与电视芯片**：
  - **Amlogic**：S905X2 / S905X3 / S905X4 / S922X / S928X（自动识别无杜比授权白牌盒 eFuse，拦截伪杜比硬解黑屏）
  - **Rockchip**：RK3528 / RK3566 / RK3568 / RK3588
  - **MediaTek / 智能电视内置系统**：小米电视、雷鸟、海信、TCL、索尼等（自动避开部分电视音频硬解无声问题）
  - **其他设备**：NVIDIA Shield TV、Chromecast with Google TV、Fire TV、Allwinner、HiSilicon、Realtek 等

---

## 📦 快速安装

### 方式一：直接下载正式版 APK（推荐）

前往 [**GitHub Releases**](https://github.com/lhp462/OneTV/releases/latest) 下载最新 `OneTV-v2.4.8-release.apk`：

- **U 盘安装**：将 APK 拷贝至 U 盘，插入电视或盒子用文件管理器直接安装。
- **ADB 局域网安装**：
  ```bash
  adb connect <电视盒子局域网IP>:5555
  adb install -r OneTV-v2.4.8-release.apk
  ```
- 在可信的同一局域网内，打开电视端扫码窗口，可录入 Emby / Jellyfin / WebDAV 或投送直链；SMB 在电视的媒体源页配置。在播放页的字幕菜单扫码可向当前影片添加字幕。二维码有效期 5 分钟，关闭窗口或将应用退至后台会立即撤销配对。配对凭证不替代网络加密，请勿将端口转发到公网。

### 方式二：从源码编译

> 仓库已内嵌双架构预编译原生库，普通构建**只需 JDK 17 与 Android SDK**，无需额外配置 Rust 环境。

```bash
git clone https://github.com/lhp462/OneTV.git
cd OneTV

# 本地开发，不需要发布密钥
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

制作覆盖升级包时配置 `ONETV_KEYSTORE_PATH`、`ONETV_KEYSTORE_PASSWORD`、`ONETV_KEY_ALIAS`、`ONETV_KEY_PASSWORD` 后运行 `:app:assembleRelease`。发布证书必须与仓库的 `release-cert.sha256` 一致；缺少历史密钥时不要使用 debug 密钥替代。CI 从 `ONETV_KEYSTORE_BASE64` Secret 读取密钥并复核最终 APK。

**TV 验收**：仅用遥控器验证窄屏和双栏布局的分类、返回和焦点恢复；连续播放两集并检查第二集的续播点。对同一片源分别测试内置扬声器、蓝牙与 HDMI，暂停时切换输出应保持暂停。在 SDR/HDR 设备上检查画面和诊断面板；记录首帧、播放中缓冲次数和丢帧。“请求到首帧”包含获取片源和地址解析时间，“首帧 / 播放中缓冲”中的首帧从播放器收到片源开始计时；缓冲次数包含拖动进度引发的缓冲。测试慢字幕时，分别记录未选轨和选轨后的表现。

如需二次开发并重新编译 Rust 原生加速库（需提前安装 Rustup、`aarch64-linux-android`、`armv7-linux-androideabi` 目标与 Android NDK r27+）：

```powershell
cd rust_core && cargo test && cd ..
powershell -ExecutionPolicy Bypass -File scripts\build_rust_android.ps1
```

---

## 📄 更多文档与反馈

- 完整版本演进记录请查看 [**CHANGELOG.md**](CHANGELOG.md)
- 如在特定机型、固件或片源上遇到播放异常，欢迎在播放界面连续按两次 **菜单键** 打开详细诊断，截屏后前往 [**Issues**](https://github.com/lhp462/OneTV/issues) 反馈。
