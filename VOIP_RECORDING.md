# 通话实时录音

微信语音/视频通话的双向实时录音：本地麦克风与对方的声音各录一轨，通话结束时对齐、混音，
输出一个文件到 `Download/微信录音/`。

## 一、采集路径

早期方案是在微信的 `libvoipMain.so` 上做 AArch64 inline hook（`OpenSLAudioRecorder::ProcessSLCallback`
与 `OpenSLAudioPlayer::ProcessSLCallback`）。实测在 8.0.68 上走不通：

- 该库位于 `/data/data/com.tencent.mm/lib-0/`，通话期间主进程 `/proc/self/maps` **从未映射**它；
- app 的 linker namespace 下 `dlopen` 该绝对路径被拒绝；
- 其余 voip 相关的大库（`libvoipComm`、`libvoipChannel`、`libvoipCodec`、`libaff_biz`、
  `libaudio_common`、`libapp.so`）连 `OpenSLES` / `AudioRecord` 等字符串都被抹掉，静态分析无从下手。

这条旧路径的实现代码（ELF 符号解析、AArch64 跳板、`mprotect` 改页属性、重试线程、watchdog）
已全部删除，`libwxcache.so` 里不再残留 `libvoipMain.so` / `CreateOpenSLAudioDevice` /
`ProcessSLCallback` 等字符串，静态扫描只能看到一套纯混音器。

用探针验证后确认了真正可用的路径：通话音频**确实经过 Java 框架层**。在 26 秒通话里，
`AudioTrack.write` 约 102 KB/s、`AudioRecord.read` 约 96 KB/s，对应 48 kHz 单声道 PCM16，
每块约 1920 B / 20 ms。

因此采集改为 hook 框架类：

| 方向 | 目标 | 时机 |
| --- | --- | --- |
| 上行 | `AudioRecord.read`（3 参重载：`read(buffer, offset, size)`） | `hookAfter`，读完后按返回值取已填充区间 |
| 下行 | `AudioTrack.write`（3 参重载） | `hookBefore`，此时缓冲未被消费 |

三个重载（`ShortArray` / `ByteArray` / `ByteBuffer`）都挂上，块数据经 `VoipRecorder.pushPcm(kind, samples)`
交给 native 混音器。这样做的关键收益是**与微信版本无关**：没有符号解析、没有版本偏移，
只要宿主仍用框架音频类播放通话声音就有效。

## 二、混音与落盘

`app/src/main/rust/wekit-native/src/voip_recorder.rs`：

- 每块 PCM 带单调时间戳写入两个原始文件（`raw_<id>_up.pcm` / `raw_<id>_down.pcm`）。
- 写入线程按时间戳推断采样率（候选 8k / 12k / 16k / 24k / 32k / 48k）。
- 收尾时以两轨的公共时间窗口对齐、混音，输出 24 kHz 单声道 PCM16；`mp3` 格式再编码为 96 kbps。
- 空闲收尾阈值 `SILENCE_TIMEOUT` 为 15 秒：正常通话由 `onDestroy` 主动 `flush()` 立即收尾，
  只有通话界面异常退出时才靠这个超时兜底。阈值不能太短，否则会在好友名查回来之前就把文件命名掉。
- `install()` 只负责“武装会话”：建目录、设配置、起写入线程、置 `INSTALLED = true`，
  不 patch 任何宿主代码，也不起 watchdog。

## 三、文件命名

命名格式 `yyyyMMdd_HHmmss_<好友名>.<ext>`，好友名的获取经历过三次修正：

1. **通话 Intent**：无效。8.0.68 的通话 Activity 启动 Intent 里没有对方 wxid
   （`talker`、`Voip_User`、`username`、`user_name`、`Chat_User` 全部为空），
   文件长期退化成 `voip_<时间>.wav`。
2. **通话界面文本**：也不要指望。抓到的候选文本只有录音浮层自己
   （`call screen texts: [通话录音中 00:00]`），说明 8.x 视频通话界面由 native 渲染，不是 View 树。
3. **消息表**（当前实现）：微信挂断后会在自己的 `message` 表写一条通话记录，
   `talker` 就是这通电话所在的会话。`onDestroy` 后把收尾移到后台线程，
   先按 `createTime` 倒序查最近 10 分钟的消息（每 400 ms 重试，最多 8 次），
   命中通话类型（`50 / 42 / 64`）且非群聊的 `talker` 后，用 `getDisplayName` 转成昵称/备注，
   再 `flush()`。查不到时保留 `voip_<时间>` 的兜底命名，不会把无关会话的名字写进文件名。

`PEER_NAME` 在 native 侧于 finalize 时 `take()`，所以名字只要在 `flush()` 之前设上就生效。

## 四、通话界面与提示

- 通话界面识别：hook `Activity.onCreate/onResume/onDestroy`，用类名包含 `plugin.voip` 或
  `plugin.multitalk` 判定。**不再硬编码** `VideoActivity` / `VoipActivity` / `MultiTalkMainUI`——
  这正是早期浮层完全不显示的原因：那三个类名在 8.0.68 上有一个根本不存在，hook 从未注册成功。
- 浮层：在通话 Activity 的 decorView 上叠加一个半透明圆角 `TextView`（状态栏下 48 dp），
  每秒刷新“通话录音中 mm:ss”。不需要悬浮窗权限，随通话界面一起消失。
  绘制失败只记日志，绝不向 hook 抛异常。
- 结束提示：收尾完成后 Toast 提示文件最终位置（`Download/微信录音/<文件名>`）。

## 五、存储位置

微信 targetSdk 高，`/storage/emulated/0/微信录音` 对它只读（`mkdir` 返回 EPERM），所以：

- 能直接写共享目录时：直接写 `/storage/emulated/0/<设置目录>/`；
- 否则写微信自己的缓存目录 `Android/data/com.tencent.mm/WxCache/voip_staging/`，
  完成后交给 MediaStore 发布到 `Download/<设置目录>/`，再删中间文件（Android 10+）。

设置项（模块内“通话实时录音”对话框）：输出格式（wav/mp3）、目录名、立即保存、已录制文件列表。

## 六、版本与机型适配

| 项目 | 依赖 | 结论 |
| --- | --- | --- |
| 音频采集 | `android.media.AudioRecord` / `AudioTrack` | 与微信版本无关，8.0.65–8.0.81 及以后均适用 |
| 通话界面识别 | 类名含 `plugin.voip` / `plugin.multitalk` | 跨版本稳定，不随具体 Activity 改名失效 |
| 好友名 | `message` 表 `talker` | 依赖微信数据库结构，跨版本稳定 |
| 浮层 | Activity decorView | 与版本无关 |
| 换机 | arm64 + Android 9+ | 需要重新装机（部分 ROM 拦截 `adb install`，改用 `pm install-create/write/commit`）；Android 10 以下直写共享目录，10 及以上走 MediaStore |

已知限制：

- 仅 arm64（native 只有 `arm64-v8a`），32 位老机型不支持。
- 群聊通话（`multitalk`）目前不写入文件名，保留时间戳命名。
- 通话录音只在微信主进程生效，其他子进程不加载。
- `onDisable` 的还原是尽力而为：浮层会随 Activity 一起销毁，已录文件不回滚。
