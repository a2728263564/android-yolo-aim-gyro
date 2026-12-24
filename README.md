# android-yolo-aim · 陀螺仪专版（v4.0）

大肥鱼 1.02.95「AI 吸附瞄准」的 **Root 方案** 完整移植，只保留**陀螺仪**这一条执行通道。
识别 → 锁定 → 轨迹预测 → 陀螺仪角度注入，全程不产生任何触摸事件。

> ▶ **在线演示 Demo（App 主页界面）**：[https://a2728263564.github.io/android-yolo-aim-gyro/](https://a2728263564.github.io/android-yolo-aim-gyro/)
> 源码：`docs/index.html`（单文件，离线可打开）

- 包名 `com.dafeiyu`（与大肥鱼 native 引擎的 QNN 缓存路径 `/data/data/com.dafeiyu/cache/qnn` 对齐）
- namespace `com.dafeiyu`，versionName 4.0 / versionCode 5
- 目标机型：arm64-v8a，Root（Magisk / KernelSU 均可，su 授权即可）

---

## 1. 全链路（大肥鱼原版单循环采集 + 120Hz 控制线程）

```
[推理循环 infer-loop]  大肥鱼 InferenceManager.startInferLoop 原版（单线程、Process.setThreadPriority(8)）：
        │  MediaProjection + createVirtualDisplay("AimbotCapture", W, H, density, flags=16, surface, null, null)
        │  ImageReader.newInstance(W, H, RGBA_8888, maxImages=2)，不挂 OnImageAvailableListener
        │  循环：acquireLatestImage() → detect() → close()；取不到帧 Thread.yield()
        │  上一帧推理完才取下一帧，ImageReader 自然给 VirtualDisplay 反压，不会 60FPS 空转合成拖垮 GPU
        │  空帧自愈：3 秒没取到画面 → rebuildCapture() 重建 VirtualDisplay + ImageReader
        │  cachedRangePx 裁剪：只把中心 2*captureRange 的捕获区送 libaimbot.so JniCallBack.detect()
        │          (offsetX, offsetY, regionW, regionH, fullW, fullH, rowStride, pixelStride)
        │          QNN HTP / LiteRT GPU / TFLite CPU；返回 [cls,score,x1,y1,x2,y2]×N（相对 region 归一化）
        │          → 直接按 captureW/captureH 还原（native 已含 ROI 偏移）→ 大碗三角洲 7 类解析
        │          → KalmanTracker（常速度卡尔曼 + IoU + 速度外推）
        │          → AimEngine.pick()（范围圈 + 优先类别 + 丢失容忍 + 锁框评分）
        │          → 推送 HUD 检测框
        ▼
[控制线程 control]  固定 8ms（120Hz，对齐 120Hz 陀螺仪采样）：两次推理之间按提前量速度外推目标位置
        │          → AimEngine.aimY()（cy + h*(0.5 - boxAimRatio - aimOffsetYRatio)）
        │          → AimEngine.step()（像素误差 → 角度增量：degPerPx×gain，限速/单步/死区/平滑/反转/轴映射）
        ▼
GyroController.pulse()   写 /data/local/tmp/.gyro_aim.bin（mmap 4096B，整字 intBits，seq 递增）
        │
        ▼
libgyro_shim.so（libroot_daemon.so 在点「开始锁敌」时注入目标进程 / system_server）
        │
        ▼
游戏读到的传感器角度被改写 → 视角转向
```

**为什么改回大肥鱼单循环**：之前「采集线程 60FPS 拉帧 + 推理线程后台跑」会把 3200×2136 RGBA 全分辨率画面按 60FPS 持续合成（约 1.6GB/s 内存带宽、4 张 27MB 缓冲），GPU/内存被吃满，游戏直接卡成幻灯片。
大肥鱼原版就是单线程循环：`acquireLatestImage() → detect() → close()`，`maxImages=2`，上一帧推理完才取下一帧，VirtualDisplay 被自然反压到推理帧率，线程优先级 8 也不抢游戏渲染线程。
120Hz 控制线程用最新目标 + 提前量速度外推持续写陀螺仪脉冲（每个 120Hz 传感器事件都有新脉冲），所以转向不会一顿一顿。
HUD 顶部显示 `CAP xx FPS`（推理循环拉帧率，与大肥鱼一致 = 推理节拍）、`INF xx FPS / xx ms`（推理）和 `LAT xxms`（端到端延迟）。

**采集方案 = 大肥鱼 1.02.95 原版**：反编译 `FloatService.setupImageReader` 与 `loadConfigToService` 后的精确参数——
`ImageReader(fullW, fullH, RGBA_8888, maxImages=2)`、`createVirtualDisplay(..., flags=16, surface, null, null)`、
`cachedRangePx = captureRange.coerceIn(50, 800)`，推理只吃中心 `2×cachedRangePx` 的裁剪区。
旋转/空帧重建走 `InferenceManager.restartCapture` 原版：`Thread.sleep(200)` → 关旧 ImageReader → 新建 reader →
`captureVirtualDisplay.resize(w, h, density)` + `setSurface(新 reader.surface)` 复用同一个 VirtualDisplay。

本工程把**锁敌范围圈 `range`（默认 1600，上限 1600）**与**送检截取半径 `captureRange`（默认 240 → 480×480 ROI）**拆开：
之前把 `range=1600` 直接当 ROI，等于每帧送 3200×2136 全屏 27MB 给 native 缩放，推理塌到 168ms / 6 FPS。
现在 `range` 保持 1600 的大圈，`captureRange` 默认 400，送检像素量降到约 1/7，推理速度直接回升；
想更快就把「截取范围 CACHED RANGE」往 180~240 调，想看更宽就往 400~800 调。

**坐标换算**：反编译 `InferenceManager.startInferLoop` 确认 `JniCallBack.detect` 返回的归一化坐标
已按 `screenWidth/screenHeight`（即 `captureW/captureH`）算好并包含 ROI 偏移，直接用 `raw × captureW/captureH`
还原即可；不能再加 `offsetX/offsetY` 或乘 `regionW/regionH`，否则 ROI 一收窄框就整体偏位。

**HUD 默认全关（大肥鱼口径）**：悬浮窗绘制属于同一块屏幕，会被 MediaProjection 采进画面反过来干扰模型，
造成检测框一闪一闪。所以「范围圈 / 检测框 / 中心准星」默认全关，需要调试时再单独打开。

**唯一的执行通道就是陀螺仪。** 没有 PID 拖动、没有贝塞尔曲线、没有 DOWN/MOVE/UP、没有扳机触点、没有手指分区。
陀螺仪没就绪时 **什么都不做**（不再有"没就绪就回退 PID"的降级路径），并在 HUD 屏幕中央标红原因。

---

## 2. 目录

```
app/src/main/java/com/dafeiyu/
├─ MainActivity.kt       主界面（陀螺仪专版，无任何触摸注入相关 UI）
├─ CaptureService.kt     录屏 → 推理 → 跟踪 → 选目标 → 陀螺仪脉冲 + HUD 服务
├─ BootInit.kt           Root 初始化 7 步状态机（只做静态自检，不注入）
├─ BootProgressView.kt   大肥鱼风格的初始化加载条
├─ GlowButton.kt         中央发光按钮（锁定态 / 运行态 / 待机态）
├─ AimConfig.kt          运行配置（陀螺仪专版键表，load 时清掉旧触摸键）
├─ AimEngine.kt          选目标 + 瞄准点 + 角度增量（陀螺仪引擎）
├─ GyroController.kt     大肥鱼 GyroController 逐字节对应：GYRO_* 注入 + shm 读写
├─ RootBridge.kt         root daemon 桥（只保留陀螺仪命令）
├─ KalmanTracker.kt      常速度卡尔曼轨迹
├─ DeltaClasses.kt       大碗三角洲 7 类定义与配色
├─ Detection.kt / HudView.kt / ProjectionHolder.kt / Ui.kt
├─ GyroPanel.kt          专属版陀螺仪悬浮窗（大肥鱼悬浮窗改造：可拖动/收起，参数与主页双向同步）
app/src/main/java/com/yolotouchhelp/aimbot/inference/JniCallBack.kt   native 推理桥（符号不可改名）
app/src/main/jniLibs/arm64-v8a/   libaimbot.so / libroot_daemon.so / libgyro_shim.so / QNN 全套 / tflite
app/src/main/assets/              Dawan_0121_v11s_320_float32.tflite / _256_float32.tflite
tools/preflight.py                构建前静态自检（纯 Python，无需 JDK/SDK）
```

已删除（原触摸方案的完整实现）：`TriggerController.kt`、`AutoTuner.kt`、`BezierMover.kt`、`AreaSettingsView.kt`。

---

## 3. 初始化：7 步静态自检（不注入）

| # | 步骤 | 真实做的事 | 失败表现 |
|---|---|---|---|
| 1 | 配置与模型清单 | `AimConfig.load()`，确认 assets 里的模型名 | 显示模型名 / 失败 |
| 2 | Native 模型引擎 | 解包模型到 `cacheDir/models`，`JniCallBack.initModel()` 真实 init | `libaimbot.so 初始化失败` |
| 3 | QNN / LiteRT 后端 | `JniCallBack.getBackend()` 读真实后端名 | `加载失败` |
| 4 | su 权限 | `su -c id` 是否返回 `uid=0` | 未授权 |
| 5 | ROOT daemon READY | 交互式 su + `exec libroot_daemon.so`，等 `READY` | 超时 / su 被拒 |
| 6 | 采集 ImageReader | 按真实屏幕分辨率试建 `ImageReader(RGBA_8888, 2)` | 创建失败 |
| 7 | 陀螺仪 shim 自检 | `libgyro_shim.so` 是否存在 + daemon 是否认 `GYRO_INIT` + shm magic | `缺少 shim` / `daemon 不支持` |

第 7 步**只做静态检查，不注入**。`GYRO_SEPOLICY` + `GYRO_INJECT_PROC|SYSTEM` 放到点「开始锁敌」之后的
`CaptureService.startProjection()` 里执行 —— 那时游戏进程已经起来，注入才有意义。

注入失败不阻塞启动流程：服务照常跑识别与 HUD，但 HUD 屏幕中央会三行标红
（`陀螺仪未就绪` / 具体原因 / `检查 目标包名 / hook 模式 / libgyro_shim.so`），并且不会产生任何转向。

`AimEngine.ensureGyro()` 每 2s 重试一次 `gyro.init()`，所以"游戏先启动再点开始锁敌"或者"后开游戏"都能自动补上注入。

---

## 4. 界面

**状态卡（4 行，点按有反馈）**
- Root 注入：初始化进度 / 已连接 `[root]` + 锁定类别数 + 陀螺仪状态 / 失败标红（点按重跑）
- 录屏推理：FPS + 本帧目标数（黑帧标注）
- 悬浮窗 HUD：已授权 / 未授权（点按跳系统授权页）
- 模型：大碗三角洲 320/256 + 真实后端 + 本帧目标数（点按看错误详情）

**初始化卡**：加载条 + 7 行自检（每行 `n/7 名称 · 状态 详情`）+ 「重新初始化」按钮。
全部通过前主按钮锁定为灰蓝「初始化未通过 / TAP TO REINIT ROOT」，点击不会进入锁敌。

**陀螺仪瞄准 · 唯一执行通道**
| 控件 | 键 | 范围 | 作用 |
|---|---|---|---|
| 陀螺仪注入总开关 | `gyroEnabled` | 开/关 | 关闭后无执行通道 |
| 增益 | `gyroGain` | 0.20–2.00 | 误差→角度整体倍率 |
| 角度换算 | `gyroDegPerPx` | 0.05–1.00 °/px | 每像素误差对应多少度 |
| 死区 | `gyroDeadbandDeg` | 0.00–0.50 ° | 小于该角度不输出 |
| 最大角速度 | `gyroMaxDegPerSec` | 200–3600 °/s | 限速（按 dt 折算到每帧） |
| 单步上限 | `gyroMaxStepDeg` | 0.5–10 ° | 单帧最大角度，防瞬移 |
| 平滑 | `gyroSmooth` | 0.00–0.90 | 一阶低通 |
| 注入目标 | `gyroHookMode` | 目标进程 / system_server | 下发 `GYRO_INJECT_PROC` 或 `GYRO_INJECT_SYSTEM` |
| 目标包名 | `gyroTargetPackage` | 文本框 + 保存 | 默认 `com.tencent.tmgp.dfm`（三角洲） |
| YAW / PITCH 轴 | `gyroYawAxis` / `gyroPitchAxis` | 自动 / X / Y / Z | 写 shm 120/124 |
| YAW / PITCH 反向 | `gyroInvertYaw` / `gyroInvertPitch` | 开关 | 方向反了开这个 |
| 陀螺仪压枪 | `gyroRecoilEnabled` | 开关 | 锁定收敛后按帧持续抬枪（走陀螺仪，不碰触摸） |
| 陀螺仪压枪 | `gyroRecoilEnabled` | 开/关 | 大肥鱼 `recoilEnabled`，锁定后持续抬枪 |
| 压枪强度 | `recoilStrength` | 0.00–8.00 x | 大肥鱼 `recoilStrength`，默认 2.5x |
| 压枪角度 | `gyroRecoilDegPerUnit` | 0.00–0.30 °/帧 | 大肥鱼默认 0.05°；每帧抬枪 = 强度 × 角度 × dt/16 |

**识别与锁定**：置信度 / 锁敌范围 / 框内瞄准 / 纵向偏移 / 预测倍率 / 锁框阈值 / 中心权重 / 丢失容忍 / 收敛阈值 / 死区保持帧
**Kalman 追踪**：轨迹预测开关 + 框平滑 + 匹配 IoU + 最大漏检帧
**Kalman 对齐（逐项对接大肥鱼 `KalmanObjectTracker`）**：
- 状态 `state[4] = [cx, cy, vx, vy]`（px、px/s），协方差 `covariance[4] = [px, py, pvx, pvy]`（对角近似，无交叉项）；
  新轨迹 `state=[cx,cy,0,0]`、协方差清零（大肥鱼构造器默认值）。
- 预测：`dt=(now−lastUpdateMs)/1000` 夹在 `[0,0.2]`；`cx+=vx·dt`；`cov[0]+=cov[2]·dt²+q`、`cov[1]+=cov[3]·dt²+q`、`cov[2]+=q`、`cov[3]+=q`。
- 匹配：**逐个检测**在「同类别、未占用、IoU ≥ `matchIouThreshold`」的轨迹里找最优，
  `score = 0.75·IoU + 0.25·centerScore`，`centerScore = max(0, 1 − dist/(2·max(检测宽,高)+1))`。
  （旧实现不看类别、只按 IoU 贪心 → 头/身框串轨、每帧多出一批新轨迹，满屏乱框。）
- 更新：`gain=cov/(cov+r)` 修正位置；`vx = vx·0.55 + ((state[0]新−state[0]旧)/dt)·0.45`（dt 夹 `[0.001,0.2]`）；
  `cov[0] *= (1−gainX)`、`cov[1] *= (1−gainY)`；宽高 `w = w·(1−boxSmooth)+检测宽·boxSmooth`；
  **匹配帧 box = 检测框原样**（原版 `setBox(RectF(rect))`）。
- 未匹配轨迹：`missed++`、box 用 state±w/2,h/2 重建（漏检外推）、`score *= 0.85`；
  清理 `missed > maxMissed` 或宽高 ≤ 0；未匹配检测新建轨迹。
- 输出 `Detection` 带 `trackId` + `missed`；**选目标跳过 `missed > 0` 的外推框**（对齐大肥鱼 `selectTarget`），
  漏检帧走丢失容忍沿用上一帧目标；HUD 只画 `missed == 0` 的真实检测框（外推框不画到屏幕上）；
  关闭轨迹预测时每帧 `reset()`（对齐 `kalmanTracker.reset()`）。
- 默认值对齐大肥鱼构造器：`boxSmooth 0.6`、`matchIouThreshold 0.2`、`maxMissed 5`、`processNoise 70`、`measureNoise 110`。
**提前量**：Kalman 只输出滤波位置；`AimEngine.updatePredictionState` 按目标轨迹做逐帧平滑速度
（同 trackId 同类别：`predVel = predVel·0.65 + 帧位移·0.35`；换目标清零；Kalman 速度≈0 时用 `state[2]/60`），
120Hz 控制线程按「距上次推理时间 / 推理间隔」折算帧数 × `aimPredictionMultiplier` 外推，
预测点限制在框外扩 1 个框宽/高内（对齐大肥鱼 `applyPrediction`）。
**模型与推理后端**：320 / 256 二选（切换即时重载、UI 当场刷新）+ 强制 CPU + CPU 线程数

**极速模式（默认开，`fastMode` · 余量调度重写版）**：把不在「采集 → 推理 → 陀螺仪」主链上的可选工作
（采集缩略图、状态栏 HUD 刷新、检测框构造）统一交给 `HeadroomScheduler`，按推理还剩多少时间预算决定节拍：
`余量 h = clamp((40ms − EMA(detectMs)) / 40ms, 0, 1)`，可选工作频率 = `2Hz + 13Hz × h`
（h=0 时 2Hz 兜底、h=0.5 时约 8.5Hz、h=1 时 15Hz）；缩略图按 3 倍成本计算周期（约 200ms~1.5s）。
推理慢时可选工作自动让路，推理快时立刻恢复刷新。另外在没有任何几何要画（识别框/范围圈都关）时，
`publishHud` 直接不构造 `HudBox/RectF`，只按余量节拍触发状态栏重绘；打开识别框/范围圈时仍逐帧发布。
关掉极速模式恢复完整调试节拍：缩略图固定 250ms、状态栏每帧刷新。

| 之前/可能占用的功能 | 处理 | 位置 |
|---|---|---|
| 降采集分辨率 1/2、1/3 | 已删（改大肥鱼全分辨率 + ROI） | `AimConfig` / `CaptureService` |
| 中心二次推理 `centerRefine` | 已删 | `AimConfig` / `CaptureService` |
| 缩略图抽样 + Bitmap | 仅「显示采集框」打开时抽样；极速模式按推理余量 200ms~1.5s 自适应，非极速固定 250ms；关闭时不读 buffer | `CaptureService.samplePreview` |
| HUD 框列表每帧构造 `RectF/HudBox` | 极速模式且无几何显示时不构造（状态栏/图例读 `classCounts`）；几何可见时照常发布 | `CaptureService.publishHud` |
| 纯状态栏 HUD 重绘 | 极速模式按推理余量 2~15Hz 自适应 | `HeadroomScheduler.allowStatus` |
| `gyro.stats()` 每 8ms 读 shm 拼串 | 降频到 500ms | `CaptureService.controlTick` |
| `setConfidence` 每次推理调 JNI | 只在变化时调用 | `CaptureService.inferFrame` |
| HUD 悬浮窗同步 | 控制线程 300ms 调一次 `syncHud()` | `CaptureService.controlTick` |
| HUD 绘制（范围圈/框/准星） | 默认全关，单独开关 | `MainActivity`「HUD 显示」 |
| 采集缩略框 | 单独开关 + 一键关闭按钮 | `MainActivity`「HUD 显示」 |
| 触摸 PID / 贝塞尔 / 扳机 / 自动调参 / 分区 | 已删 | — |

**推理提速（目标 15+ FPS）**：
1. `useCpuInference=false` 时默认走 QNN HTP；若首次回退 CPU，`ensureModel` 自动重载一次给 HTP 第二次机会。
   CPU 线程数默认 4（界面可选 2/4/6/8，实测 4 通常快于 8）；切换强制 CPU / 线程数 / 模型尺寸任一变化都会触发 native 重载（组合键 `lastModelKey`）。
2. `autoSpeed` 默认开：`AdaptiveRoi` 以 40ms（≈25 FPS）为延迟预算，用非对称 EMA 跟踪 `detectMs`
   （变慢 α=0.5 立刻跟上、变快 α=0.15 缓慢回落），按平方根比例 `r' = r·sqrt(40/EMA)` 直接解出目标半径
   （送检像素量 ∝ r²，一次调整就落到预算附近；单步限幅缩 ≤28% / 涨 ≤10%），滞回死区 [0.70T, 1.25T] 不动，
   单帧 >120ms 熔断立即缩一档，连续 5 帧低于 0.70T 才回升；半径按 8px 量化、范围 40~captureRange。
   HUD 状态行显示 `AUTO ROI xxx (ema xxms)`。
   进一步降 `detectMs` 可在「模型与后端」切 256 模型（送检像素再降 36%）或调 CPU 线程数，均即时重载、不碰强制 CPU 闪退路径。

**陀螺仪压枪（对齐大肥鱼 `executeAimingGyro`）**：反编译确认大肥鱼压枪 = `recoilStrength × gyroRecoilDegPerUnit`
按帧叠加到 `pulse.pitch`，并跟随 `gyroInvertPitch` / `gyroPitchAxis` 反转；默认 `gyroRecoilDegPerUnit=0.05°`，
配合 `recoilStrength` 倍率放大（默认 2.5x → 0.125°/帧 ≈ 7.5°/s）。压枪在死区与低通之后直接加到 pitch，
不被 `gyroDeadbandDeg` 或 `gyroSmooth` 吃掉；锁定期间持续生效，无目标时清脉冲。

**甩枪加速（默认开，`flickBoost` / `flickBoostMax`）**：玩家手动快速转视角时目标在屏幕上的像素误差骤增，
按误差 120→500px 分段把 `gyroDegPerPx × gain`、`gyroMaxDegPerSec`、`gyroMaxStepDeg` 同步放大（上限 2.5x，可 1~4x 调），
同时把 `gyroSmooth` 除以倍率压低低通滞后；小误差时保持原稳参数不抖。配合 `lockBoxThreshold 0.40`、
`kalmanIouThreshold 0.20`、`kalmanMaxMissed 5`、`targetLostTolerance 12` 与外推上限 400ms，
快速转视角时不会掉锁、不会追着旧位置落后。

**防闪框**：1) HUD 绘制默认全关，不污染采集画面；2) 漏检一帧且目标仍在容忍期内保留上一帧 HUD 框；
3) Kalman 匹配阈值默认 0.20、最大漏检 5 帧、目标容忍 12 帧，配合 `lockedTrackId` + `lockedBoxScore`
锁住同一目标，不随单帧波动跳框。
**专属版陀螺仪悬浮窗（大肥鱼悬浮窗改造）**：主界面「陀螺仪悬浮窗 · 专属版」开关打开（需悬浮窗权限），
悬浮在屏幕左上，按住标题栏可拖动，「收起」折叠、「×」关闭。只保留陀螺仪链路参数——
注入总开关 / 增益 / 角度换算 / 死区 / 最大角速度 / 单步 / 平滑 / 甩枪加速 / 甩枪倍率 / YAW·PITCH 反向 / 压枪三件套，
外加置信度 / 锁敌范围 / 截取范围 / 预测倍率 / 锁框阈值 / 丢失容忍、Kalman（轨迹预测 / 框平滑 / 匹配 IoU / 最大漏检）、HUD 显示开关。
改动写回 `AimConfig` 并保存，陀螺仪参数同步 `injectCommandLine` / `setAxes` 进 shm；
主页与悬浮窗通过 `AimConfig.addListener` / `notifyChanged` 双向同步（`syncing` 期间不回写，避免互相触发）。
**HUD 显示**：范围圈 / 检测框 / 中心准星
**锁敌类别**：7 类色块 chips，点按开关；默认 body / head / range_body / range_head
**三角洲预设**：一键写入整套陀螺仪起点参数并刷新界面

所有滑杆 `onStop` 即时落 SharedPreferences；陀螺仪相关滑杆还会把命令行参数
（`injectCommandLine(maxDegPerSec, deadbandDeg, degPerPx, gain)` + `setAxes`）同步进已映射的共享区。

---

## 5. 用法

1. 装 APK，授予 **悬浮窗** + **通知** 权限。
2. 打开 App，等 7 步初始化全部变绿（首次会弹 su 授权，选"永久允许"）。
3. 点一下「三角洲行动 · 推荐起点」套用预设（可选）。
4. 点中央大按钮 → 系统录屏授权 → 进入锁敌：此时才做 `GYRO_SEPOLICY` + shim 注入。
5. 切到游戏。HUD 左上角显示采集缩略图与亮度、右上角 7 类图例、顶部 FPS/后端、第二行陀螺仪状态。
6. 再点一次按钮停止：释放 shim、停止 daemon、清共享区。

---

## 6. 排障

| 现象 | 原因 / 处理 |
|---|---|
| 主按钮灰蓝点不动 | 7 步自检没全过；看初始化卡红色那行，修好后点「重新初始化」 |
| HUD 中央红字「陀螺仪未就绪」 | 注入失败：看第二行原因（`ERR:...`）。检查目标包名是否写对、hook 模式选目标进程还是 system_server、`libgyro_shim.so` 是否在 jniLibs 里 |
| 第二行显示 `hookErr=0 读数=0` | shim 装上了但游戏没在读传感器：确认游戏已在前台、包名正确，或改用 system_server 模式 |
| 有框但不转视角 | 陀螺仪没就绪（红字）或 `gyroEnabled` 关了；两者都不是时先调大 `gyroGain` / `gyroDegPerPx` |
| 方向相反 | 开 `gyroInvertYaw` / `gyroInvertPitch`，或改轴映射 |
| 转头过头/抖动 | 降 `gyroGain`、降 `gyroMaxStepDeg`、升 `gyroSmooth`、升 `gyroDeadbandDeg` |
| 录屏黑帧（`L 0`） | 游戏开了 `FLAG_SECURE`，用 LSPosed 模块去掉该标志 |
| 模型错误 | 提示里会写原因；确认 `assets/Dawan_0121_v11s_320_float32.tflite` 在包里，或切 256 试 |

---

## 7. 构建

```bash
# 0) 构建前静态自检（不需要 JDK / Gradle / SDK，纯 Python）
python3 tools/preflight.py

# 1) 需要 Android SDK 34 + JDK 17
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

`tools/preflight.py` 检查的是编译器最容易报错的那几类：package 与目录一致、顶层符号不重复、
跨文件 `Symbol.member` 引用真实存在、import 能找到类、Manifest 组件/权限与代码一致、
assets 模型与 jniLibs 三个 .so 齐全、括号配平、已删除的触摸方案标识符无残留、gradle 关键配置在位。

`app/build.gradle` 中 `androidResources { noCompress 'tflite' }` 必须保留，
否则模型会被压缩，native 直接 mmap 会失败。

---

## 8. 与触摸方案的区别（本次改造清单）

| 项目 | 原方案 | 现在 |
|---|---|---|
| 执行通道 | PID 拖动 / 贝塞尔 / 陀螺仪三选一 | 仅陀螺仪 |
| 触摸命令 | `SET_RESOLUTION` / `START_GETEVENT` / `DOWN` / `MOVE` / `UP` / `KEEP_ALIVE` / `TRIGGER_*` / `SET_*_ZONE` | 全部删除（RootBridge 只剩 `GYRO_INIT` / `GYRO_SEPOLICY` / `GYRO_INJECT_*` / `DESTROY`） |
| 触摸权限 | `VIRTUAL_INPUT_DEVICE` + `INJECT_EVENTS` | 已从 Manifest 移除 |
| 开火触发 | `TriggerController` + 扳机触点 | 删除 |
| 自动调参 | `AutoTuner` | 删除 |
| 手指分区 | `areas` + `AreaSettingsView` + HUD 分区绘制 | 删除 |
| 触摸量程自检 | 扫描 `/dev/input` 取 ABS 量程 | 删除，初始化第 7 步换成陀螺仪 shim 自检 |
| 初始化 | 含触摸探测的 8 步 | 7 步，全静态自检 |
| 陀螺仪注入时机 | 初始化阶段 | 点「开始锁敌」时（`startProjection`），失败在 HUD 标红 |
| 配置键 | 触摸 + 陀螺仪混合 | 陀螺仪键表；`load()` 清掉旧触摸键 |
