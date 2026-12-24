# 环境自举说明（导入即自动装依赖 / 构建环境）

工程自带 gradle wrapper + 依赖仓库镜像，**导入后第一次 Sync 会把缺的东西自己下完**，不需要手动装 Gradle、不需要改 gradle 文件。

## 0. 自动装什么、装到哪

| 东西 | 版本 | 谁装 | 落盘位置 |
| --- | --- | --- | --- |
| Gradle | 8.7 | `gradlew` / wrapper（`gradle/wrapper/gradle-wrapper.properties`） | `~/.gradle/wrapper/dists/gradle-8.7-bin/…` |
| Android Gradle Plugin | 8.1.2 | Gradle 从阿里云镜像拉 | `~/.gradle/caches/modules-2/` |
| Kotlin 插件 | 1.9.22 | 同上 | 同上 |
| 推理引擎 | `jniLibs/arm64-v8a/libaimbot.so`（QNN HTP / LiteRT，随 APK 打包） | 随 APK | `nativeLibraryDir` |
| SDK Platform / Build-Tools | 34 | AGP（`android.builder.sdkDownload=true`） | `$ANDROID_HOME/platforms/android-34`、`build-tools/34.0.0` |

镜像已在 `settings.gradle` 里配好（插件仓库 + 依赖仓库都是阿里云优先、官方源兜底），国内直连不用改。

## 1. 三种导入方式

**Android Studio**
1. File → Open → 选 `android-yolo-aim` 目录
2. 右下角 Gradle Sync 自动跑：先下 Gradle 8.7，再下 AGP/Kotlin
3. 完成后 Build → Build App Bundle(s)/APK(s) → Build APK(s)
4. 产物：`app/build/outputs/apk/debug/app-debug.apk`

**CodeAssist（手机端 IDE）**
1. 把 `android-yolo-aim` 目录导入为 Gradle 工程
2. 等它自己 Sync（走 `settings.gradle` 里的镜像）
3. 构建 → assembleDebug

**命令行**
```bash
cd android-yolo-aim
./gradlew assembleDebug          # Windows: gradlew.bat assembleDebug
# 首次会下一份 Gradle 8.7（约 130 MB），之后走缓存
```

## 2. 唯一需要自己装的两样

IDE 管不到的只有这两个：

1. **JDK 17**（Android Studio 自带 JetBrains Runtime，可直接用；命令行构建则需 `JAVA_HOME` 指向 JDK 17）
2. **Android SDK**（Android Studio 的 SDK Manager 已装；命令行/无 IDE 时用 cmdline-tools），并接受许可：
   ```bash
   yes | sdkmanager --licenses
   ```
   SDK 组件本身不用装：`gradle.properties` 里 `android.builder.sdkDownload=true`，AGP 会自动下 Platform 34 和 Build-Tools 34。

`local.properties` 不用手写（Android Studio / CodeAssist 导入时自动生成）。真要手写就复制 `local.properties.example` 改成 `sdk.dir=<你的 SDK 路径>`。

## 3. 下载慢 / 下不动

Gradle 本体从 `services.gradle.org` 拉，慢的话把 `gradle/wrapper/gradle-wrapper.properties` 的

```
distributionUrl=https\://services.gradle.org/distributions/gradle-8.7-bin.zip
```

改成腾讯镜像（已实测可取）：

```
distributionUrl=https\://mirrors.cloud.tencent.com/gradle/gradle-8.7-bin.zip
```

依赖（AGP / Kotlin）默认已经走阿里云镜像，可在 `settings.gradle` 里把官方源挪到最前面或删掉换别家镜像。

一次 Sync 成功后依赖全在 `~/.gradle/caches`，之后可离线：`./gradlew assembleDebug --offline`。

## 4. 常见报错对照

| 报错 | 原因 | 处理 |
| --- | --- | --- |
| `SDK location not found` | 没有 `local.properties` 且没设 `ANDROID_HOME` | 复制 `local.properties.example` 为 `local.properties` 填 `sdk.dir=`；IDE 里在 SDK Manager 选一下 SDK |
| `Unsupported class file major version` / `invalid source release: 17` | JDK 不是 17 | `JAVA_HOME` 指到 JDK 17；Android Studio 里 Settings → Build Tools → Gradle → Gradle JDK 选 17 |
| `Minimum supported Gradle version is 8.0` | 用了系统里的旧 Gradle | 别用 `gradle` 命令，用 `./gradlew`（wrapper 会下 8.7） |
| `Gradle Download timeout` / 卡在 `Downloading gradle-8.7-bin.zip` | 直连 Gradle 官方慢 | 换第 3 节的腾讯镜像 |
| `A problem was found … android.useAndroidX` | 依赖里混进了 AndroidX | 本工程不依赖 AndroidX，保持 `gradle.properties` 的 `android.useAndroidX=false` |
| `Deprecated Gradle features were used` | 只是警告 | 忽略，不影响出包 |
| 下载完卡 `Running Gradle task 'assembleDebug'` | 在编译，首次 1–3 分钟 | 等；`--info` 可看进度 |

## 5. 版本锁定一览（改版本时三处要一致）

| 位置 | 内容 |
| --- | --- |
| `gradle/wrapper/gradle-wrapper.properties` | `gradle-8.7-bin.zip` |
| `build.gradle` | AGP `8.1.2`、Kotlin `1.9.22` |
| `app/build.gradle` | `compileSdk 34`、`minSdk 26`、`targetSdk 34`、`jvmTarget 17`、`applicationId com.dafeiyu` |

要求：JDK 17 + Gradle ≥ 8.0（AGP 8.1 的硬要求）+ compileSdk 34（AGP 8.1 支持的上限）。

## 6. 陀螺仪专版（v4.0）构建与运行前提

构建侧没有新增依赖：仍然是 AGP 8.1.2 + Kotlin 1.9.22 + compileSdk 34 + JDK 17，
`app/src/main/res` 为空（界面全部代码构建），所以不会出现资源合并报错。
`jniLibs/arm64-v8a/` 必须同时包含 `libaimbot.so`、`libroot_daemon.so`、`libgyro_shim.so` 三个（缺 shim 时初始化第 7 步会直接标红）。

运行前提（缺一条都会在初始化卡或 HUD 上写明原因）：

| 前提 | 检查点 |
| --- | --- |
| Root（su 可用，永久允许） | 初始化第 4 步 `su -c id` 返回 `uid=0` |
| root daemon 能起 | 初始化第 5 步返回 `READY` |
| 悬浮窗权限 | 状态卡「悬浮窗 HUD」行，点按跳系统授权页 |
| 通知权限（Android 13+） | 首次启动自动弹 |
| 目标游戏包名正确 | 默认 `com.tencent.tmgp.dfm`，页面里可改并保存 |
| 游戏未开 FLAG_SECURE | HUD 左上角 `CAPTURE … L n`，`L 0` 即黑帧，需 LSPosed 去标志 |

注入时机：**点「开始锁敌」之后**才执行 `GYRO_SEPOLICY` + `GYRO_INJECT_PROC|SYSTEM`，
初始化 7 步只做静态自检（不注入、不阻塞启动）。注入失败 HUD 中央标红，识别照常但不会转向。
