# 用户体验优化计划与 BriTune 统一调音模型

## 上传协议

BriVoice 27H0101V1.1 的体验计划与 BriTune 1.2 的协议保持一致（从本版起移除应用内接收地址/Token 高级设置，固定使用默认共享站点）：

- 接收地址：`POST https://residential-bee-d9fchs11027eaa35-1428039459.ap-shanghai.app.tcloudbase.com/api/v1/projects`（与已发布 BriTune 内置地址相同；默认 `OptIn.DEFAULT_ENDPOINT`）。
- Header：`Content-Type: application/json; charset=utf-8`、`X-BriTune-Program: ux-optimization`、`X-BriTune-Version: <version>`、可选 `Authorization: Bearer <token>`。
- Body：`format=britune-training-project`、`schemaVersion=1`、`program=ux-optimization`、`appVersion`、`sampleId` 为随机 UUID、`tracks[].notes` 与 `tracks[].curves`。
- 不上传音频、伴奏、工程文件名、路径、工程名、机器/用户标识；音频轨被跳过。

## 同意与生命周期

- 每个版本首次启动显示同意框；接受或拒绝都记录 `optin.version`/`optin.decision`，同版本重启不再问。
- 接受后仅在明确保存/导出工程或导出 WAV 成功时生成快照并后台 POST；失败样本留在 `files/optin-outbox/<sampleId>.json`，2xx 后才删除。
- `更多 → 设置 → 用户体验优化计划…` 可查看状态、参加、撤回并停止上传、重试待上传。接收地址固定为上述与 BriTune 共用的默认站点，应用内不提供高级地址/Token 设置。
- Android 验收使用 `adb reverse tcp:18790 tcp:18790` + 本机 BriTune Studio 接收站；发布版本固定使用正式服务器，不提供应用内覆盖。

## 调音模型 BRTN 统一

- `.bin` 为小端 float32，头部 `BRTN` + version + inDim/h1/h2/outDim，随后 mu/sd/w1/b1/w2/b2/w3/b3/outScale。
- BriVoice 导入支持 v3（88-256-128-13）与 v4（128-256-128-16）；v4 的 8 个跨音符特征、16 个输出与末端 DYN/VIB/BRE 头与 BriTune 相同。
- `本地模型仓库 → 导入模型文件… / 导出当前模型…`：导出先暂存并用正式加载器重读，再写入 SAF；保留 BRTN 头版本，v4 参考权重字节级一致。
- 自测：`tools/ai_selftest/ModelCompatTest.java`（15/15）、`tools/optin_selftest/OptInSelfTest.java`（24/24）、`tools/optin_selftest/studio_acceptance.py`。