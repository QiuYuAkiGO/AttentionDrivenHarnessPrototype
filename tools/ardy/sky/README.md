# VRlite 天空岛 · Kimi 拿放实验

这是本机 VRlite「雾蓝庄园」的离线 Godot 试玩工程。地图、Kimi、物品、容器、支撑面和物理检查来自同一个 VRlite 检出目录。实验使用单独的 `VRlite/SkyIsland/ARDYLab` 存档，不向原工程、原存档或在线房间写入结果。

## 手动试玩

在工作区双击 `.vrlite/sky-b/Play.cmd`。首次进入二楼实验台，之后从试玩存档继续。用 WASD 移动，鼠标环视。F5 切换视角，I 查看附近物品，N 打开楼层图，Esc 可以保存并退出。

| 操作 | 用法 |
| --- | --- |
| 精确点选 | 按住鼠标中键，移动光标对准物品，点左键拿起。把光标移到空平面，再点左键放下。松开中键恢复视角控制。 |
| 准星操作 | 让物品位于画面中心，左键拿起，再对准空平面点左键。 |
| 摆放 | 滚轮或 R 旋转，T 翻转，X 将未放下的物品放回原处。Ctrl+Z 撤销，Ctrl+Y 重做。 |

两种操作共用地图原有的拿放检查。挡在前面的其他物品要先移开，收纳空间要先打开。空间不够或边缘悬空时物品仍在手里。按地图的 `item` 分类确定范围，固定设施、座位、床和建筑表面保持原本用途。一个组合模型可含多件视觉小物，例如成套茶具。

## Neon 自主实验

实验通过本机已登录的 Antigravity CLI 调用 Neon，会使用该账号的模型配额。每次启动一个独立的天空岛副本。MCP 首先返回 Kimi 双眼中点相机拍到的图片。Neon 决定目标和英文动作描述，按需加一个身体终点和一个腕部终点。ARDY 本地编码文本，并接续最多 60 帧身体历史。Godot 用原生 joint_drive 接收每个 30 Hz 骨骼采样，根节点通过碰撞移动，头部带动相机。

- `grab` 对上一张图点选物品。只有所选手掌靠近该物品的碰撞体到 13.5 厘米以内，且当时视线仍可达，才尝试原生拿起。持握期间物体随手掌平移并保留接触位置偏移。
- `release` 由同一只手显式松开。可在上一张图点选平面，在动作中检查物品底部是否接近。也可填 `point=[]`，只在末帧检查物品正下方。两种方式的容差都是 20 厘米，并须通过原生支撑、距离、遮挡和占用检查。不会搜索别处替代落点。
- 常规观察与动作只回传一张第一人称 PNG。场景内部编号、碰撞距离和持握状态仅供事后核查。最终判断由 Neon 单独提交。成功执行一段动作并不保证实现了目标。

持握使用碰撞容差与物体跟随，手指没有力反馈或独立的抓握求解。腕部约束是生成条件，实际手位会受 ARDY 输出、角色骨长和碰撞影响。玩家鼠标操作沿用原作交互距离。智能体还有上述手掌检查。

## 复现

从工作区根目录使用 PowerShell。需要本机 Godot 4.6.2、带天空岛的 VRlite 工作树和已装好的 ARDY 环境。构建脚本检查上游代码片段是否兼容，仅改动副本。手动试玩与物品检查无需启动模型。

```powershell
$py = ".\.vrlite\venv\Scripts\python.exe"
$sky = ".\tools\ardy\sky"
$godot = (Get-Command Godot.exe).Source
& $py "$sky/prepare.py" I:/GameDev/vrlite --godot $godot
& $py "$sky/check_items.py" --godot $godot --out "runs/sky-check-$([guid]::NewGuid())"
& $py "$sky/test_sky.py"
```

物品测试调用地图自带的可达性遍历，寻找站位，对每件物品分别模拟准星点击和偏离准星的光标点击。每次实际放到空地再撤销，核对位置、朝向、所属空间和支撑物。它检查玩家输入路径，不能当作 Neon 逐件独立完成的次数。

已安装本地 LLM2Vec 权重后，将 `$agy`、`$ffmpeg` 设为本机可执行文件路径。加 `--salon` 可从客厅茶几出发。

```powershell
$run = "runs/neon-sky-$([guid]::NewGuid())"
& $py "$sky/run_sky.py" --godot $godot --agy $agy --out $run
& $py "$sky/video.py" $run --ffmpeg $ffmpeg
& $py "$sky/sky_review.py" $run
```

`review.html` 对照逐步图片、Neon 的目标、观察和场景记录。`first-person.mp4` 依次编码实际动作帧，省去模型等待时间。每步的 `call.json`、`motion.json`、`conditioning.json`、`features.npz`、`eyes.png` 和 `world.json` 分别保留原始请求、动作、条件、历史数据、回图与场景记录。`audit.json` 核查图像哈希、调用顺序、历史连续性、实际骨骼帧数与拿放结果。
