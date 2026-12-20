# Neon 的第一人称验证

这个入口用于验证模型能否根据自己看到的动作结果，继续行动或判断目标是否达成。实验用本机 Antigravity CLI 的 Neon、私有 VRlite 回环房间、ARDY 和 Kimi LC04。每次调用模型都会用到已登录账号的配额，MCP 返回的第一人称图片会进入该模型的上下文。

## 运行

在 Windows 仓库根目录执行。沿用仓库的 ARDY 虚拟环境与权重、已构建的 VRlite 服务器、同级 MistyDigitalBody 的 Blender 5.2.2 和 OptiX 配置。首次构建或 Actor 变更后运行 tools/ardy/build-actor.ps1。把 $Agy 和 $Model 分别指向已登录的 agy.exe 和原始 Kimi-LC04-School.blend。

    $dir = "runs/neon-pov-$([guid]::NewGuid())"
    & .\.vrlite\venv\Scripts\python.exe -B -X utf8 tools/ardy/pov/run.py --agy $Agy --model $Model --out $dir

输出目录必须为新目录。默认最多 10 个短动作，最多 480 秒 CLI 时间。运行程序创建临时的进程级用户目录，借助 Windows 目录联接沿用 CLI 的登录和缓存，在临时目录注册独立 MCP 配置。正常退出后撤去联接及临时目录。CLI 自己仍可保留会话和工具缓存。空工作目录和提示词用于限制上下文，不提供系统级隔离。

## 方案 B

传入 `--mode B` 选择 ARDY 的 LLM2Vec 文本输入和连续姿态。默认 `numeric` 模式保留既有的数值接口。两种模式使用不同的临时 MCP 名称，复用同一套 VRlite 房间、Kimi 骨架映射和相机。

首次运行需约 16.4 GB 本地缓存。text_assets.py 从 NousResearch 的 Llama 3 8B Instruct 分发版本获取基础权重，校验四个权重分片与原始模型的哈希一致，另加载 McGill-NLP 的 MNTP 和 supervised 适配器。模型说明和许可证在缓存内。默认路径为 `%LOCALAPPDATA%\VRlite\ardy-llm2vec`，可设置环境变量 `ARDY_TEXT_DIR`。以下命令从仓库根目录运行。已有缓存时可以跳过下载。

    $python = ".\.vrlite\venv\Scripts\python.exe"
    & $python -B -X utf8 tools/ardy/pov/text_assets.py --download
    & $python -B -X utf8 tools/ardy/pov/check_text.py --out "runs/ardy-text-check-$([guid]::NewGuid())"
    $dir = "runs/neon-pov-b-$([guid]::NewGuid())"
    & $python -B -X utf8 tools/ardy/pov/run.py --mode B --agy $Agy --model $Model --out $dir

check_text.py 在本地固定种子、仅变更动作文本，再验证上一段的 60 帧姿态能否接入新的 45 帧。它不进入 VRlite，也不调用 Neon。实验程序会检查全部权重，缺失或损坏时停止。文本编码在本机运行。

Neon 通过 `ardy_motion` 提交英文动作 `description_en` 和时长。移动终点 `destination` 和腕部终点 `wrist` 各为零或一个，均以毫米为单位。移动相对于动作开始时的身体方向，腕部相对于动作结束时的脚下位置。只有手腕目标时，ARDY 的全局关节约束需要一个地面参考，使用起始的地面位置与身体朝向。两个数组都为空时仅使用文本和已有姿态。B 模式直接使用 ARDY 的生成结果，不插入默认腕部姿势、不使用原数值模式的手臂 IK 或视线覆盖。每次保留最多 60 帧原始 SOMA 姿态张量，按 4 帧一组从末尾截取，传给下一次的 `init_history_sequence`。历史不会重放。它表示 ARDY 的运动历史，未反向拟合 Kimi 蒙皮或服务器的位置修正。

每个动作的 `conditioning.json` 保存编码器名称、原文、文本特征摘要、历史长度和受约束的帧。离线核对会从 `features.npz` 逐项比较前一段生成的姿态和下一段输入的历史。Neon 的工具响应只有 Kimi 眼位图，不含这些记录。

B 模式需用本次的 `tools/ardy/build-actor.ps1` 重新构建一次 Actor。它通过本机 WSS 接收姿态回传，同一时刻只允许一个尚未收到回传的姿态。若房间繁忙，实际播放可以慢于采样帧率。若回传不全，实验中断并保留已有记录，不推断缺失的姿态。旧数值模式的传输选择保持不变。

## 观测与证据

1. Neon 调用 kimi_eyes 看首张图，自己选物体、目标和动作参数。
2. 每次 ardy_motion 提交的 plan 经范围检查直接进入所选模式。数值模式通过 motion.motion 启用腕部 IK 和视线控制。两种模式都没有按物体名称编排的轨迹。抓放取动作末帧，以 VRlite 回传的手部控制器为准。已持有物体时重复抓取只执行身体动作，原始申请和实际请求分别保存在 call.json 和 controller.json。
3. Blender 在内存中逐帧驱动 LC04 骨架，结合服务器回传的位置、朝向和物体状态，从双眼骨骼中点按头部姿态渲染动作末帧。返回值只有 PNG。相机使用本地重建的场地和编号箱，未截取 Godot 窗口。每次观察都是一张静态图。
4. visual_verdict 保存 Neon 的判断和视觉依据。会话结束后生成 review.html 和 audit.json。可独立再次运行以下命令，复核过程不调用模型。

    & .\.vrlite\venv\Scripts\python.exe -B -X utf8 tools/ardy/pov/review.py $dir

页面按相邻调用展示动作前后图片与 Neon 的文字。rpc.jsonl 记录握手、调用顺序及响应 PNG 哈希。离线检查核对原始 plan、ARDY 帧数、逐帧控制器回传、相机眼位、离房记录和源文件哈希。CLI 执行成功只说明会话结束，物体交互结论单独见 verdict.json。

## 已知局限

VRlite 使用 SOMA 控制器判定接触。LC04 骨架沿用通用动作重定向，深蹲时腕骨位置可能与控制器相差很大。持有时画面保留抓取瞬间箱体与可见手腕的偏移，缺少持有物碰撞约束，可能出现手物分离和穿地。复核页将服务端持有状态、腕骨偏差和渲染箱底高度单独列出。看见抓取成功的回执无法证明 Kimi 画面中的手已触碰箱子。
