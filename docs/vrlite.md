# VRlite 联调

需要语言模型控制头、手和行走时，见 [ARDY 身体控制与可视化回放](vrlite-body.md)。身体 Actor、原版 Actor 和角色桥接分别启动，失败时不会自动切换身份。

使用 JDK 21 在项目根目录执行 `.\mvnw.cmd "-Dtest=VrliteTest,VrliteBodyTest" package`。下面的 PowerShell 示例路径需要换成本机文件。只指定可信的本地可执行文件。

## 无头 Actor（当前可用的 VRlite 侧工具）

已用 [VRlite main 283c9c9](https://github.com/autumnemonic-lab/vrlite/tree/283c9c9f29e4d8a85e307370790ed61cbf403109) 验证。将两个仓库放在同一父目录，用 Go 1.25+ 构建。以下命令从 Harness 根目录执行。

```powershell
$env:CGO_ENABLED = '0'
go -C ..\vrlite\server build -mod=readonly -o bin/vrlite-server.exe ./cmd/vrlite-server
go -C ..\vrlite\tools\ai-agent-demo build -mod=readonly -o bin/vrlite-actor.exe .
.\tools\test-vrlite.ps1
```

脚本启动仅监听 127.0.0.1 的临时房间，验证聊天、位姿和 box-1 抓放，最后关闭服务端。每次测试在被 Git 忽略的 target/vr-test-* 目录生成独立服务端与 Actor 身份，其中含私钥，请勿分享。成功时检查 chat_verified、grab_verified、left 均为 true 且 self_poses 大于零。

若要加入已有的局域网房间，运行下面的命令并在终端输入房主提供的完整邀请码。**即使省略 --chat，Actor 仍会自动发送 hello from Harness 并小幅移动。**

```powershell
java -jar target/attention-harness.jar vrlite --actor ..\vrlite\tools\ai-agent-demo\bin\vrlite-actor.exe --identity-dir "$env:LOCALAPPDATA\VRlite\actor-harness" --chat "hello from Harness"
```

Actor 以 Harness 名称独立登录，占一个席位。为不同 Actor 使用各自的身份目录，避开玩家私钥。示例工具负责移动和约 15 秒后退房。默认庭院可以追加 `--grab box-1` 测试抓放。退出码 0 表示工具断言通过。宿主等待上限为 60 秒，超时后结束进程，不能据此判断动作是否完成。

宿主从标准输入读取邀请码，丢弃子进程日志。Go 示例工具要求用命令行参数接收邀请码，因此本机有权检查进程参数的程序可能看到它。

## 角色 API v1（未发布草案）

需自行提供已配对、无需启动参数、通过 UTF-8 标准输入输出收发单行 JSON-RPC 2.0 的桥接程序。以下文件名是占位符。不要指向游戏端口、Actor 或 MCP 服务。

```powershell
java -jar target/attention-harness.jar vrlite --bridge C:\VRlite\bridge.exe
java -jar target/attention-harness.jar vrlite --bridge C:\VRlite\bridge.exe --grab box-1
java -jar target/attention-harness.jar vrlite --bridge C:\VRlite\bridge.exe --chat "你好"
java -jar target/attention-harness.jar vrlite --bridge C:\VRlite\bridge.exe --status "原动作 ID"
```

每次启动先调用 `api.describe`，要求版本 1、会话和已授权方法列表。默认读取快照。显式写入先取快照，再申请 short 控制权，最后交还控制权。交还控制权不会主动松开道具。抓取沿用草案的 near 接触面，聊天参数暂定为 text。权限、距离和归属由 VRlite 校验。

动作 ID 写到标准错误。每次 RPC 的写入、刷新和等待响应共用 2 秒预算。请求已写完但响应超时，或回执为 `submitted`、`unknown` 时，客户端用原 ID 查询一次。结果仍未确认时检查快照并以非零状态结束。查询命令本身成功只表示收到了回执，动作是否成功看 `status` 字段。

写入超时可能只发出了部分 JSON 行。客户端会放弃该管道并结束桥接子进程，避免向半行数据追加查询、交还控制权或重复动作。此时动作结果未知。重新连接后，只有确认仍为原会话时才用原动作 ID 查询状态。

角色 API 桥接当前覆盖单次命令。该桥接未接入 Alpha 自动决策、持续控制、事件订阅、移动转向或独立松手。真实配对、错误码、参数与权限字段需等客户端发布后联调。
