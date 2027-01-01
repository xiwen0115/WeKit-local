# WeKit

WeChat（`com.tencent.mm`）的 LSPosed 模块，基于 libxposed API 102。

> **本项目由 AI 构建。** 全部代码改造、录音功能的实现与调试、文档撰写均在 AI 助手
> （豆包 / Doubao Agent）的参与下完成，人类负责需求定义、真机验证与最终审核。
> 仓库只包含源码与文档，不含编译好的 APK / `.so`。

本仓库是**本地化改造版**：去掉了云端的 DEX 解析依赖，全部解析在本机完成；并在其上实现了
**微信语音/视频通话的双向实时录音**。

- 宿主适配范围：WeChat **8.0.65 – 8.0.81**
- 加载方式：**只支持 LSPosed**（libxposed API 102），不提供 legacy Xposed 入口
- 录音输出：`Download/微信录音/`，文件名 `yyyyMMdd_HHmmss_<好友名>.wav|mp3`

## 通话录音是怎么工作的

| 环节 | 做法 |
| --- | --- |
| 上行（麦克风） | hook `android.media.AudioRecord.read` 的重载，取每次读到的 PCM |
| 下行（对方） | hook `android.media.AudioTrack.write` 的重载，写之前取缓冲里的 PCM |
| 混音 | PCM 经 JNI `pushPcm` 交给 native 混音器，按时间戳推断采样率后对齐、混成单声道 |
| 通话界面识别 | hook `Activity.onCreate/onResume/onDestroy`，用类名里的 `plugin.voip` / `plugin.multitalk` 判定，**不依赖任何具体 Activity 类名** |
| 好友名 | 挂断后从微信自己的 `message` 表里找刚产生的通话记录，取其 `talker` 转成显示名 |
| 界面提示 | 通话界面浮层显示"通话录音中 mm:ss"；结束后 Toast 提示文件保存位置 |

采集点在 Android 框架层，**与微信版本无关**，这也是 8.0.65–8.0.81 全部适用的原因；
微信升级到更高版本时，只要通话仍然走 `AudioRecord`/`AudioTrack`，录音就继续有效。

详见 [VOIP_RECORDING.md](VOIP_RECORDING.md)。

## 构建

需要 JDK 21、Rust 工具链 + Android NDK（含 Rust 的 android target）。

```bash
git submodule update --init --recursive   # libs/common/bsh、libs/common/reflekt
./x build            # debug
./x build --release  # release
```

`./x` 是 `cargo xtask` 的别名。**不要直接用 `./gradlew assemble*`**：Gradle 只打包
`app/src/main/jniLibs/<abi>/` 里已有的 `libwxcache.so`，编译 native 库是 xtask 的职责，
直接跑 Gradle 会静默用旧的 `.so`。

本仓库只发布源码与文档，不附带编译好的 APK / `.so`。

## 目录

- `app/` — 主模块：入口、hook、Compose UI、native Rust 库
- `app/src/main/rust/wekit-native/` — native 混音器（`voip_recorder.rs`）
- `libs/common/` — 子模块：`bsh`（BeanShell 快照）、`reflekt`（反射工具）、注解扫描、Xposed API stub
- `xtask/` — 构建编排
- `docs/`、`AGENTS.md` — 项目约定

## 说明

- 录音只保存在本机，不上传任何服务器；混音过程中的中间文件放在微信自己的缓存目录，
  成片移动到 `Download/微信录音/` 后会删除中间文件。
- 通话录音属于对通信内容的记录。请只在**双方知情并同意**的场景下使用，并遵守所在地法律。
- 本项目仅用于学习 Xposed / Android 框架层 hook 的实现方式，请勿用于其他用途。

## 仓库

- GitHub：<https://github.com/xiwen0115/WeKit-local>
- Gitee：<https://gitee.com/xiwen-love/WeKit-local>
