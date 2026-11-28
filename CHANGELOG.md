# Changelog

## v2.3.0 (GitHub Release Auto-Update)

### 新特性：开机自动检查更新 & 设置页一键在线升级
- **启动自动静默检测**：每次启动 OneTV 时后台异步请求 GitHub Releases API（`lhp462/OneTV`），自动对比语义化版本号（SemVer）；发现新版本时在顶部导航栏「设置」标签显示琥珀色提醒圆点并弹出轻量通知，绝不阻塞观影。
- **设置页「应用更新」专区**：新增独立「应用更新」菜单项（有更新时进入设置自动定位至此页），支持查看当前版本、最新版本号、安装包大小与完整更新日志，遥控器一键「检查更新 / 立即下载并更新 / 取消下载 / 立即安装」。
- **安全流式下载与系统安装**：支持实时进度条与字节数显示、安装包完整性及同包名校验（防止网络劫持或残缺包）、`FileProvider` + 未知来源权限引导自动拉起 Android TV 安装器，并在每次启动时自动清理历史残留缓存安装包。

---

## v2.2.4 (OneTV Brand Release)

### 品牌与工程升级
- 正式更名为 **OneTV**，完整迁移包名与目录结构（`com.onetv.player` / `d:\one_tv` / `OneTvApp` / `OneTvTheme`）。
- 重绘 Android TV Leanback 桌面 **ONE** 极简影院矢量横幅与界面品牌标识。
- 统一 Rust 原生加速核心为 `libonetv_dovi.so`（`arm64-v8a` 16KB 页对齐 + `armeabi-v7a`），更新全部 JNI 导出符号。

### 4K / 60fps 渲染性能、内存与音画同步专项加固
- **彻底解决 4K 杜比视界 P5 帧率偏低与卡顿**：重构 `AdaptiveDvGlSurfaceView` 为严格 `SurfaceTexture.onFrameAvailable()` 事件驱动渲染，接入 `EGLExt.eglPresentationTimeANDROID` 精确 VSync 定时与 `THREAD_PRIORITY_DISPLAY` 优先级，消除 24fps 片源 60fps 空转重复绘制，实机 Mali-G31 负载从 `846MHz / 72%` 降至 `666MHz / 26–38%`，稳锁 24.01 FPS 标准 2:3 节拍。
- **消除每帧重复烘焙 3D LUT**：`DoviBitstreamParser` 复用未变化的色彩矩阵引用，`bake3dLutIfNeeded` 改为按值比对 + 峰值亮度防抖；3D LUT 升级为适配 Mali L2 缓存的 `32×32×32` 10-bit `RGB10_A2`（128KB）+ `mediump` 半精度着色器路径。
- **高码率 4K 60fps 稳定性与内存腰斩**：按设备内存为 `DefaultLoadControl` 设置硬字节上限（40MB/56MB/80MB）、Coil GPU 显存缓存封顶（36MB）、播放期自动暂停后台 3 万条目录索引、硬件直通跳过冗余 RPU 解析，并增加 GL 渲染积压自动追帧保护；连续播放多部 4K 60fps + TrueHD 7.1 片源总 PSS 从 `487 MB` 降至 `227–261 MB`，全程 **0 音频 underrun**、**0 掉帧**。

### 历史核心功能集成
- Rust 原生加速核心（HEVC SIMD 过滤、CM v2.9/v4.0 RPU + 1D Poly / 3D MMR、NEON 5.1/7.1 下混 + 7-tap 半带 FIR、20,992 汉字离堆拼音首字母秒搜）。
- 播放记录按剧集智能去重、剧集详情页当前集高亮/一键定位与 0ms 乐观进度同步。
- 暂停纯净零遮挡画面（暂停按返回键隐藏全部界面与字幕）、左右快进三段加速防抖自动消失、长按确认键瞬时 2.0x 倍速快看。
- 多芯片电视盒子兼容适配（Amlogic / Rockchip / MediaTek / Allwinner / HiSilicon / Realtek 等）与 R8 混淆体积精简（`12.11 MB`）。
