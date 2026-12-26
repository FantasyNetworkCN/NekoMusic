# VIP 人声与合唱分离 · 可选引擎
目标是在伴奏为零时保留主唱和可辨认的副声部。三轮选择分别对应联合人声分支、同一分支和不做额外频谱衰减的合唱恢复。所有歌曲共用同一条路径，禁止根据歌曲编号选模型。验收使用三段用户听评通过的浮点参考，解码输出逐样本比对，并检查两轨和原混音的差值、静音、短音频、分块交接、异常与缓存隔离。禁止上传录音和模型。

默认继续使用原引擎。通过既有工作脚本选项启用时，复用原来的鉴权、队列、事件协议和按歌曲复用的完成缓存。新旧文件名隔离。服务端只做一次 44.1 kHz 双声道浮点解码，合成时不回混原曲，不做独立归一化。保留输入布局以外的原始母带细节不在本路径保证范围内。

## 启用及回退

1. 部署 backend/src/main/resources/python/harmony_v3 整个目录到服务端私有只读目录。保留入口文件名 harmony_v3.py。只有配置该入口的 JVM 才启用新版。旧脚本和原 MP3 缓存可继续使用。
2. 在独立 Python 3.12 环境准备兼容的 PyTorch CPU、torchaudio、demucs 4.0.1、NumPy、SciPy、SoundFile、PyYAML、einops 及对应网络结构的依赖。实测 audio-separator 0.49.2 和 rotary-embedding-torch 0.6.5，加载时检查这两个版本。服务器需提供 FFmpeg。模型文件不随代码分发，部署方须自行确认权重来源、授权及 VIP 服务使用条件。
3. 在脚本旁的 weights 子目录放入经授权的 Mel-Band Karaoke 权重 mel.ckpt.verified 和 mel.yaml。HTDemucs 权重 955717e8-8726e21a.th 放入运行账户的 torch.hub.get_dir() 下 checkpoints 目录。三份文件的预期 SHA-256 见 models.py 和 harmony_v3.py。缺失或校验失败时拒绝推理。
4. JVM 启动时使用现有参数 -Dneko.separation.worker=/opt/neko/harmony_v3/harmony_v3.py 和 -Dneko.separation.python=/opt/neko/venv/bin/python，按实际路径替换。重启后先在测试实例验证客户端可解码 float WAV、拖动播放和伴奏归零。移除这两个覆盖参数或恢复原值并重启即可回退。版本切换时不删除另一版缓存。
5. 单个常驻进程固定四线程 CPU FP32，忽略旧 FP16 选项。建议先用系统设置将分离工作线程设为 1，按实际内存与吞吐量调整。一次本地连续三段测试峰值约 3.43 GiB，长曲及并行峰值另测。每分钟两轨 WAV 共约 42 MB，含分片约 85 MB，需规划派生文件清理。源文件替换后应清除对应派生文件，尤其是保留修改时间的替换。

## 行为与限制

每次最多 45 秒一块，两侧各取至多 2 秒上下文。相邻估计在交接处淡化半秒。完整 WAV 连续写入，禁止直接拼接文件头。按 Mel 主唱活动跳过静音窗口的辅助计算。辅助轨持续强而主唱很弱时平滑切入全人声估计。整段完全没有主唱信号时可能跳过独立合唱。没有官方独立分轨真值，不能保证消除所有串音。主唱与伴奏估计相加可近似重建解码后的输入，不能证明人声估计等于录音室原轨。

## 验证

在仓库根目录以 PYTHONPATH=backend/src/main/resources/python/harmony_v3 python -m unittest discover -s backend/src/test/python -p test_vip_harmony_v3.py 运行无需模型权重的测试。另运行 MusicSeparationServiceTest 复核旧路径。

本机三段 34 至 40.02 秒短录音经过 Java、FFmpeg、常驻进程及 WAV 落盘后，人声与听评选定参考逐样本一致，重混最大绝对误差不超过 5.97e-8。首次请求约 25 至 29 秒，已完成任务再次请求返回文件路径不到 5 毫秒，不含传输与播放器解码。首次计算比只跑主唱更重。此处仅为本地记录，不推断线上性能。另用合成信号检验跨片拼接，未测试整首商业录音或线上客户端。
