# WeKit 三包隐藏面对比

## 一句话结论

三包的差异**几乎不在隐藏层**：我们与 `b22aa570` 是同一代码线，指纹同源，安全性等同；
`WeKite-4.08` 是旧分支（`com.github.wekite`），注入足迹更小但静态辨识度更高。
真正能被打到的暴露点只有三类：**微信进程内 maps/符号**、**微信自己目录里多出来的文件**、**LSPosed 入口契约（不可改）**。

## 定量指纹（自写 DEX string pool + class_defs + ELF dynsym 扫描）

| 指标 | 我们 standard | b22aa570 | WeKite-4.08 |
|---|---|---|---|
| 体积 | 11.99 MB | 12.24 MB | 17.65 MB |
| dex 数 / 类数 | 2 / 13207 | 2 / 13081 | 1 / 7984 |
| R8 混淆率 | 94.7% | 94.8% | 81.9% |
| CJK 明文串 | 1580 | 1575 | 1869 |
| `wekit` 命中 | 2057 | 2201 | 543 |
| `ujhhgtg` 命中 | 1989 | 2132 | 0 |
| `libxposed` / `XposedModule` | 30 / 10 | 17 / 5 | 18 / 5 |
| 打包 so 数（arm64） | 7 | 8（含 zygisk） | 4 |
| ELF 具名导出 / 其中 JNI | 998 / 28 | 994 / 22 | 979 / 9 |

关键单点：`VoipRecorder` `CallRecording` `微信录音` `voip_recordings` 仅我们有（各 1-2 次）；
`LSPosed` 明文仅 4.08 有（2 次）；`libwekit_zygisk.so` 仅 b22aa570 有。

## 暴露面矩阵

（见下方图解）

## 逐项优缺点

**我们 vs b22aa570（同源，差异只在增量）**
- 优：把 `libxposed.api` 打成 `implementation`，独立启动不崩（代价是 `libxposed` 明文 17→30、`XposedModule` 5→10，但注入环境下这些类本来就存在，不算新增特征）
- 劣：多 4 处录音功能字面量（`VoipRecorder` / `CallRecording` / `微信录音` / `voip_recordings`）——仅影响静态扫描，进程内无额外痕迹
- 劣：无 `libwekit_zygisk.so`，Zygisk 注入能力缺失（与隐藏性无关，是功能缺口）
- 同：目录名、mmkv id、so 名、JNI 导出前缀完全一致

**我们 vs WeKite-4.08（不同分支）**
- 优：混淆率 94.7% vs 81.9%，类名更难读；`ujhhgtg` 零残留级差异不存在（我们 1989、它 0）；无 `LSPosed` 明文
- 劣：类数多 65%、so 多 3 个（`libproot*.so`、`libinvoke_tool.so` 打包在包内）、双 dex、体积大 47%
- 劣：apk 根带 `module.prop` / `action.sh` / `customize.sh` / `sepolicy.rule`（Zygisk 元数据），4.08 是纯 APK
- 判断：4.08「轻但更显眼」，我们「重但更混淆」

**共同的硬伤（三个包都有，这才是重点）**
1. `libwekit_native.so` 在微信进程 maps 里可见（名字直接自称 wekit）
2. `libdexkit.so` 同样进 maps（DexKit 是第三方库，特征明显）
3. 微信自己的数据目录里多出 `WeKit` 命名的目录树：`/sdcard/Android/data/com.tencent.mm/WeKit/`、`cache/WeKit/`、`Download/WeKit/`
4. 微信私有目录里有 `files/mmkv/wekit_prefs`
5. JNI 具名导出 `Java_dev_ujhhgtg_wekit_*`（我们 28 个）躺在 so 的 `.dynsym` 里，可直接 `dlsym` 枚举

## 加固方案（按性价比排序）

### P0 —— 真正的检测面，改动小、收益最大

| # | 动作 | 现状 | 涉及文件 | 影响面 |
|---|---|---|---|---|
| 1 | 目录名/日志 tag 中性化 | `BuildConfig.TAG = "WeKit"` 被用作 5 处路径 + 日志 tag | `app/build.gradle.kts:49`、`KnownPaths.kt`、`WeLogger.kt` | 需做旧目录一键迁移，否则配置全丢 |
| 2 | mmkv id 中性化 | `PREFS_NAME = "wekit_prefs"` | `WePrefs.kt:56` | 需迁移 `files/mmkv/wekit_prefs`，否则设置全丢 |
| 3 | native so 改名 | `libwekit_native.so` + `System.loadLibrary("wekit_native")` | `xtask/src/main.rs`、`jniLibs/arm64-v8a/`、`VoipRecorder.kt` 等 loadLibrary 点、`wekit-native/Cargo.toml` | 5-7 处，需重跑 `./x build` 验证 |
| 4 | JNI 导出瘦身 | 28 个 `Java_dev_ujhhgtg_wekit_*` 具名导出 | `wekit-native/src/lib.rs` | 改 RegisterNatives 工作量大；先做 `strip=symbols` + `panic=abort` 可去掉 panic 路径字符串 |

### P1 —— 中等收益，工程量可控

5. `libdexkit.so` 改名或静态进 `libwekit_native.so`（DexKit aar 内部硬编码 `loadLibrary("dexkit")`，需 patch aar 或自行预加载）
6. 功能 `technicalId` / 日志 tag 的明文 CJK（1580 条）——对高频出现在宿主侧的几十条做 Base64 常量 + 运行时解码，不要全量改
7. 确认 `libproot*.so` / `libinvoke_tool.so` 只在模块 App 进程按需加载，不进微信进程（若进，改懒加载）

### P2 —— 架构级，彻底但代价大

8. 模块 dex 加密：LSPosed 入口只留壳类，业务类运行时从加密 blob 解密并 `InMemoryDexClassLoader` 加载 —— 可让 classloader 枚举看不到真实类名
9. 包名重命名（`dev.ujhhgtg.wekit` → 中性）—— 会断开与已装版本、Zygisk 脚本、外部生态的兼容，不建议

## 必须说清的一点

Xposed 注入本身必然留痕：`liblspd.so`、`XposedBridge`、LSPosed 的类在任何被注入进程里都存在，这是框架层，模块改不掉。
所以「完全隐藏」不存在，目标是**把"这个模块是干什么的、叫什么"从指纹里抹掉**，让检测方最多只能判断"有 Xposed"，判断不出"装了 WeKit 及其录音功能"。
按上表 P0 做完，`wekit` 相关命中可从 2057 降到接近 0（仅剩包名与入口类，属框架契约，无法去除）。
