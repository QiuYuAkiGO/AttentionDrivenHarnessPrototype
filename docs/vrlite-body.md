# VRlite 身体控制原型

在 Harness 仓库根目录运行。一次指令规划一段 1–6 秒的动作，默认只生成本地回放。只有显式传入 `--body-actor` 和独立的 `--identity-dir` 才会以新身份入房。连续会话、实时打断、道具操作和 Alpha 自动调度尚未接入这条路径。

## 快速体验

已构建好 JAR 和 ARDY 环境时，可以直接回放一份明确给定的动作计划。该路径无需语言模型或房间，仍会执行 ARDY 推理。

```powershell
java -jar target/attention-harness.jar vrlite --body-plan tools/ardy/wave.json
```

使用自然语言时，默认连接本机 Ollama 的 `127.0.0.1:11434`，模型为 `qwen3:4b-instruct`。可用 `--model` 指定已安装且支持工具调用的模型。若服务未运行，先在一个终端执行 `ollama serve`。在另一终端中运行下面的命令。

```powershell
java -jar target/attention-harness.jar vrlite --body "站在原地，抬起右手左右挥两次，同时点头打招呼，最后放下右手，共三秒。"
java -jar target/attention-harness.jar vrlite --body "用四秒向前走一米，身体向右转三十度，同时抬起左手指向左前方，最后保持。"
```

每次生成独立的 `runs/body-…` 目录，亦可用 `--out 新目录`。打开输出中的 **preview.html** 即可离线播放、拖动视角、慢放和跳转到目标时间点。计划和模型推理都在入房前完成，冷启动时间不计入动作时长。

| 文件 | 内容 |
| --- | --- |
| plan.json | 经过校验的 `ardy_motion` 参数。可修改后用 `--body-plan` 重新生成 |
| motion.json | SOMA 30 个关节的位置、父索引、相对根轨迹、头和双手的局部位置及 XYZW 四元数 |
| preview.html | 全身动作与跟踪器可视化，已内嵌本次数据 |
| ardy.log | 本机推理设备和依赖错误 |
| report.json | 规划器、帧数、回放路径和可选的房间回执 |

云端调用沿用 [配置样例](../config.example.properties) 的 `ATTENTION_EXEC_*` 和密钥来源。只有显式使用 `--provider cloud` 才向该端点发送指令和工具说明。模型看不到邀请码、身份档案、房间聊天或网络帧。

```powershell
java -jar target/attention-harness.jar vrlite --body "原地向左看，再点头" --provider cloud --config attention.local.properties
```

## 从源码搭建

示例面向 PowerShell 7、JDK 21、Python 3.10 或 3.11。请将 `-Python` 指向本机解释器。首次安装需要联网获取 Python 依赖、ARDY 源码和约 769 MB 模型权重。默认使用 PyTorch 2.7.1 的 CUDA 12.8 包，可通过 `-TorchIndex` 更换适合本机的 PyTorch 源。模型和专用环境放在 Git 忽略的 `.vrlite` 下。

```powershell
$env:JAVA_HOME = Split-Path (Split-Path (Get-Command java).Source)
.\mvnw.cmd "-Dtest=VrliteTest,VrliteBodyTest" package
.\tools\ardy\setup-runtime.ps1 -Python (py -3.10 -c "import sys; print(sys.executable)")
.\.vrlite\venv\Scripts\python.exe -B tools/ardy/test_motion.py
```

[安装脚本](../tools/ardy/setup-runtime.ps1)固定 [NVIDIA ARDY 源码版本](https://github.com/nv-tlabs/ardy/tree/e706e27acc88070918308a10922b8f7174d0825e) 和 [SOMA 30 FPS 权重版本](https://huggingface.co/nvidia/ARDY-SOMA-RP-30FPS-Horizon60/tree/244215084b22fcd29ab743017330e87411fe168a)，校验源码压缩包及两份 safetensors 权重。源码和权重各自遵循上游的许可。这里只使用推理代码，不编译 MotionCorrection。已装好相同版本环境时可传 `--python EXE`，并用 `CHECKPOINTS_DIR` 指向包含 `ARDY-SOMA-RP-30FPS-Horizon60` 子目录的路径。未提供本地权重时，SDK 会从 Hugging Face 获取。模型文件和 Python 解释器必须来自可信来源。

## VRlite 房间联调

配套 [VRlite 283c9c9](https://github.com/autumnemonic-lab/vrlite/tree/283c9c9f29e4d8a85e307370790ed61cbf403109) 位于相邻的 `..\vrlite`，也可以向 PowerShell 脚本传 `-VrliteRoot`。Go 1.25+ 用于构建。脚本只在 Harness 的 `target` 中组合原有网络和身份代码与新的 [身体 Actor](../tools/ardy/actor/main.go)。原版示例 Actor 的自动聊天和固定移动不会执行。

```powershell
$env:CGO_ENABLED = '0'
go -C ..\vrlite\server build -mod=readonly -o bin/vrlite-server.exe ./cmd/vrlite-server
.\tools\ardy\build-actor.ps1
.\tools\test-vrlite.ps1 -BodyPlan tools/ardy/wave.json
.\tools\test-vrlite.ps1 -BodyText "原地挥右手并点头"
```

测试只启动 127.0.0.1 的临时房间，结束后自动关闭。每次使用 `target/vr-test-*` 下的独立身份，其中含私钥，请勿分享。加入已有房间时，建议先预览并核对计划，再用以下命令，待终端提示后输入房主提供的完整邀请码。

```powershell
java -jar target/attention-harness.jar vrlite --body-plan tools/ardy/wave.json --body-actor target/vrlite-body.exe --identity-dir "$env:LOCALAPPDATA\VRlite\harness-body"
```

身体 Actor 通过标准输入接收邀请码和三点跟踪帧。它从授权快照的出生位置和朝向开始，以 30 Hz 发送近距位姿，若卡顿则跳过旧帧。它检查自身 ID、代次、已发序号、朝向、头和左右手的位置与四元数。回执中 `sent` 是发送帧数，`matched` 是匹配的回传帧数，`root_corrections` 是服务端修正位置的帧数。验收要求发送至少一半计划帧、匹配至少一半已发帧、收到末帧回传并正常退房。网络丢帧或碰撞可能造成差异，回执不保证到达目标。超时、拒绝或回执不足时停止，不会自动重发。

## 可选的 Godot 显示层

使用 Kimi 校服角色时，见 [Kimi LC04 动作测试](kimi-ardy.md)。其中包括从现有动作烘焙骨骼、导出本地模型、收集房间回执和在 Godot 中逐帧查看的步骤。

原版 M1a 的远端显示是胶囊体。已按 VRlite 的 [Actor v1 协议](https://github.com/autumnemonic-lab/vrlite/blob/283c9c9f29e4d8a85e307370790ed61cbf403109/protocol/v1/SPEC.md) 同步根位置、朝向、头和双手。全身关节只保留在本地回放里。

```powershell
.\tools\ardy\prepare-client.ps1
godot --headless --path target/body-client --script res://scripts/tests/check_body.gd --quit-after 3
```

脚本只创建新的客户端副本，重复使用时传入新的 `-Destination`。副本里的 [显示脚本](../tools/ardy/godot/tracked_actor_view.gd) 使用客户端已经插值的跟踪数据，推算手肘，按远近切换三点、仅头部或原有胶囊体。显示网格不参与碰撞。无头检查的成功标志为 `VRlite tracked view OK`。

要在实际游戏中观察，先按照 VRlite 仓库的说明构建 Godot 4.8 客户端和原生扩展，再生成带有 DLL 的客户端副本，使用 `godot --path target/body-client` 启动并加入同一房间。用于联调的 Go 服务端可以独立启动。本机仅运行了显示脚本无头检查，未启动完整联网图形客户端。

## 动作契约与限制

1. Java 通过 [现有工具对话](../src/main/java/dev/attention/AlphaToolDialog.java) 仅开放 [ardy_motion](../src/main/resources/alpha/tools.json)，要求一次返回单个函数调用。参数违规最多允许两次修正，重试期间无房间操作。文件输入与模型输出共用字段、类型、枚举、范围及时间检查。
2. 按 [示例计划](../tools/ardy/wave.json) 填写整数。移动以起始朝向为准，最多 3 米、平均速度不超过 1.5 米/秒。关节的 `right_mm / up_mm / forward_mm` 以该时刻的角色脚下为原点，右、上、前为正。右转和抬头为正角度。同一关节的时间点至少间隔 100 毫秒。手腕和视线保持最后的目标，回正或放手需提供结束目标。脚踝和头部位置是软约束。
3. [Python 推理](../tools/ardy/motion.py) 将计划转成 ARDY 根路径、朝向和稀疏关节约束，使用空文本条件和固定随机种子运行扩散模型。语言语义由前面的工具调用表达，无需另载 LLM2Vec。手臂用两段骨骼逆运动学校正，目标不可达时按臂长限制。视线角度驱动头部旋转。
4. 由 ARDY 的 +Z 正前转换到 VRlite 的 −Z 正前，再去除角色朝向得到跟踪器局部变换。根路径使用经校验的平滑移动目标，生成的髋部抖动不会使角色自行移动。服务端仍决定实际位置。接触、遮挡、手指、道具归属、脚底防滑和场景寻路不在本版求解范围内。

语言模型可能误解方向、次数或时长。网络回执只验证游戏收到的位姿，判断动作是否符合语义请同时查看计划和回放。
