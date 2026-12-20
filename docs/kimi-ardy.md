# Kimi LC04 动作测试

在 Harness 仓库根目录用 PowerShell 7 运行。Kimi 的 Blender 母版、导出的模型与房间回执均留在本机，不需要上传或覆盖 VRChat 角色。

## 看这次测试

已生成的目录是 `runs/kimi-lc04-ardy/`。直接播放 `Kimi-ARDY.mp4`，或者在 Blender 5.2 打开 `Kimi-ARDY.blend`，按空格播放。两段测试在第 91 帧切换镜头和动作，各自从出生位置开始。它们是独立的指令，没有做姿态过渡。

已装好 Godot 且命令名为 `godot` 时，可以双击 `client/Play-Kimi.cmd`。它读取本地的已校验姿态记录，离线运行 VRlite 的显示脚本。

| 操作 | 效果 |
| --- | --- |
| 拖动画面、转动滚轮 | 环绕角色、调整远近 |
| 空格、左右方向键 | 播放或暂停、逐帧检查 |
| 拖动进度条、点击下一段 | 定位到指定帧、切换动作 |
| 点击倍速、按 Home | 循环切换 1、0.5、0.25 倍速，或重置相机 |

| 语言模型指令 | Kimi 骨骼实测 | 本地 QUIC 回执 |
| --- | --- | --- |
| 原地抬右手，左右挥两次，同时点头，再放下 | 第 1–90 帧，右腕最高 1.419 米，头部俯仰最低 −25° | 90/90 |
| 向前走一米，向右转 30°，左手指向左前方 | 第 91–210 帧，平面位移 1.000 米，右转 30°，左腕最高 1.312 米 | 120/120 |

本次用同一批由 Qwen 工具调用和 ARDY 推理生成的 `motion.json`。两次均正常退房，服务器未修正根位置。Godot 4.6.2 对 210 条回传记录逐条解码并匹配到动画，另用 Vulkan 检查两个视角。Blender 重开副本后，检查了 210 帧变形后的网格。鞋底和鞋跟的最低点与地面偏差小于 0.01 毫米，裙面 D202 与腿部 S01 未检测出三角形相交。这个检查没有覆盖头发、手指或其他衣物之间的所有接触。详见交付目录中的 `kinematics.json`、`loopback.log`。

## 复现或替换指令

先完成 [VRlite 身体控制原型](vrlite-body.md) 的本地运行环境、服务端和 Go Actor 构建。已有两份动作时跳过前两条 Java 命令。为每次烘焙指定一个尚不存在的输出目录。

```powershell
java -jar target/attention-harness.jar vrlite --out runs/kimi-wave --body "站在原地，抬起右手左右挥两次，同时点头打招呼，最后放下右手，共三秒。"
java -jar target/attention-harness.jar vrlite --out runs/kimi-point --body "用四秒向前走一米，身体向右转三十度，同时抬起左手指向左前方，最后保持。"
$clips = @('runs/kimi-wave/motion.json', 'runs/kimi-point/motion.json')
$model = 'I:\GameDev\MistyDigitalBody\runs\3d\kimi-zipzippipe-v0.1.0\revisions\free-lc04\Kimi-LC04-School.blend'
$dest = 'runs/kimi-local-01'
.\tools\ardy\bake-kimi.ps1 -Model $model -MotionJson $clips -Gesture right_wave,left_point -OutDir $dest
.\tools\ardy\build-actor.ps1
.\tools\ardy\test-kimi.ps1 -KimiDir $dest -MotionJson $clips -Destination "$dest/client"
& "$dest/client/Play-Kimi.cmd"
```

[烘焙脚本](../tools/ardy/bake-kimi.ps1) 默认使用相邻 MistyDigitalBody 项目中的 Blender 5.2.2，可用 `-Blender` 指定路径。只读母版，另存新的工作文件，在另一个进程中重开并导出 `kimi.glb` 和 `kimi.json`。如需视频，烘焙时追加 `-Render -FFmpeg 路径`，使用项目的 RTX 5090 OptiX 配置。渲染帧保存在新目录中。需要测量接地和服装相交时，单独运行以下命令并指定新的 JSON 文件名。

```powershell
$blender = '..\MistyDigitalBody\.tools\blender-5.2.2-windows-x64\blender.exe'
& $blender --factory-startup --disable-autoexec -b "$dest/Kimi-ARDY.blend" --python-exit-code 1 -P tools/ardy/check_kimi.py -- "$dest/kinematics.json"
```

[联调脚本](../tools/ardy/test-kimi.ps1) 启动临时的 127.0.0.1 房间，使用独立身份发送每个片段，记录已核对的自身姿态。临时身份目录 `target/vr-test-*` 包含私钥，请勿分享。脚本将通过检查的近距姿态另存为每条 62 字节的 `take-*.bin`，其中没有邀请码、身份密钥或聊天记录。脚本成功时显示 `KIMI_OK` 和实际帧数。

## 身体控制的边界

- [骨骼映射](../tools/ardy/kimi.py) 将 VRlite 的毫米坐标映射为 Kimi 的米制坐标，保留肩线、俯仰、根轨迹、腕部目标和肘部弯曲趋势，以 Kimi 自身的骨长解两段关节。站立、平地短步按脚踝速度和抬脚高度识别步序，调整落脚时机、步幅、髋高和裙摆控制骨。暂不适用于跳跃、踢腿、跨越障碍或脚部精确定位。
- ARDY 的 30 个关节没有逐指弯曲数据。`-Gesture` 可为每段指定一个本地手型，取值为 `right_wave`、`left_wave`、`left_point`、`right_point` 或 `none`。省略时保持自然手型。指向、张掌、轻微微笑与眨眼由本地补充，微笑和眨眼只在 Blender 和视频中呈现。Godot 的标准材质与原稿的 Cycles 着色不同。
- [Kimi 显示脚本](../tools/ardy/godot/kimi_actor_view.gd) 只匹配名为 `Harness Body` 的近距三点位姿。按序号和头、双腕位置在本地已烘焙片段中找帧，抵消片中根运动，再应用服务器位置和朝向。无法匹配时退回原有显示。此方法需要双方测试时使用同一份动作和本地资源。相似手部轨迹可能匹配到其他片段，新动作需要重烘焙。
- 本次网络由 Go Actor 完成，Godot 使用服务器回传记录离线复现。完整联网图形客户端还需要项目配套的 Godot 4.8 和原生扩展。VRlite v1 没有传输模型、手指或 268 根骨骼的通道，未修改服务器协议、公共房间或线上角色。
