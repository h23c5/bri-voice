# BriVoice 模型仓库

## 当前可用：BriTune-Net v3

- 任务：`score-to-curves`（输入乐谱与表情条件，输出调音曲线，不生成音频）。
- 运行时：`brtn-java`，Android 本地 CPU，下载完成后可离线推理。
- 当前发布权重：`britune-v3.bin`，88→256→128→13，230,208 字节。
- `local-model.json` 是 Android 当前的下载入口；任务、运行时、大小、SHA-256 和结构都在清单里。旧 v1/v2 文件留作兼容，不作为默认下载。
- 安装时先在临时文件上核对长度、SHA-256 与实际模型结构；校验失败不替换已安装的基座。基座内容变更或手动选择权重时，原自学习权重另存为 `britune-user-*.bak`，学习样本不动。
- 训练数据的当前边界：模型学习的是合成的调音策略，不是声带音频，也不是整曲生成模型。

## 声带声库与整曲生成是两类能力

- BriStick `.v4stick` 属于物理歌声合成。它由声库管理器导入或训练，不通过 `local-model.json` 下载。
- [Voice Workshop](https://github.com/MithrilMan/voice-workshop) 用录音和重合成结果做同口径比较，按音高、共振峰、声源、噪声和节奏分阶段拟合。适合借鉴到 BriStick 训练验证：先分信号来源，再做独立评价；不要把不同物理量合成一个未经校准的“准确率”。
- [ACE Music V1 Flash 模型目录](https://github.com/ACE-Music/ACE-Music-V1-Flash/blob/main/docs/MODELS.md) 按用途和运行时分类，并区分“可下载”和“可运行”。BriVoice 借鉴这种清单设计；Flash 是整曲音频生成模型，不是 BRTN 权重，未集成、未下载，也不会占用 Android 调音链路。

## 复测建议

训练效果按歌或独立录音分组留出，避免相邻音频帧泄漏；同一验证歌的两段可以作稳定性复测，不能当作两份独立留出。可增加轻微变速/变调和故意过拟合的负对照，分别记录音高误差、共振峰偏差、清浊音能量与起音时序；报告实测，不凭单一切段判断。
## 用户体验优化计划与 BriTune 的互操作

- 与 BriTune 1.2 共用接收站：`https://residential-bee-d9fchs11027eaa35-1428039459.ap-shanghai.app.tcloudbase.com/api/v1/projects`，请求体是 `britune-training-project` schemaVersion 1、program `ux-optimization`、随机 UUID `sampleId`。
- 默认不参加。每个版本首次启动询问；同意后才在用户明确保存/导出工程或成功导出 WAV 后异步上传。只含音轨的音符、歌词、音素与调音曲线，不含音频、伴奏、文件名、路径、工程名或设备标识；网络失败写入应用私有待上传目录并在设置里重试。设置里可随时撤回。
- 调音模型统一为 BRTN 小端 float32 `.bin`：支持 BriTune v3（88→256→128→13）与 v4 lookahead（128→256→128→16）。导入先校验头/形状/有限值再原子替换；导出先写暂存并用同一加载器回读，再交给用户选择的位置。
- 本机 Studio 接收站验收见 `docs/USER_EXPERIENCE_AND_TUNER_MODELS.md`；未向公网接收站发送测试样本。
