# Hermes Android

[English](README.md) · 简体中文

这是一个原生 Android 聊天应用（Kotlin + Jetpack Compose），用来连接运行在 Windows 电脑上的 **Hermes Agent**。
它与 Hermes 桌面版使用同一个网关，中间通过电脑上的一个小型 **手机中继（relay）** 转发。
桌面端会话、斜杠命令、审批和提问都能在手机上使用。Hermes 本身没有修改。

```
手机 ──（Tailscale 或同一 Wi-Fi）──> 电脑中继 :8643 ──本机回环──> Hermes 网关
                                      校验密钥、签发              /api/ws、/api/*
                                      网关票据
```

## 环境要求

- **电脑：** Windows 10 或 11，带 PowerShell（系统自带）。
- **手机：** Android 10 或更高（minSdk 29）。
- **网络：** 二选一
  - 两台设备都装 [Tailscale](https://tailscale.com)（任何地方都能连）；或
  - 两台设备在同一个 Wi-Fi / 局域网，或使用 USB 网络共享 / 手机热点（见第 5 步）。
- 可选：USB 数据线和 `adb`，用于让安装程序自动把应用和配对信息推送到手机。

---

## 第 1 步：在 Windows 上安装 Hermes Agent

打开 **PowerShell**，运行官方安装脚本：

```powershell
iex (irm https://hermes-agent.nousresearch.com/install.ps1)
```

然后检查：

```powershell
hermes doctor           # 健康检查（环境、模型提供方、网关）
hermes setup            # 首次设置向导：选择模型/提供方并填入其 API 密钥
hermes chat -q "hello"  # 在终端里第一次对话：应当能收到回复
hermes --version        # 待验证：文档中未确认此参数；若报错可跳过
```





> Hermes 安装在 `%LOCALAPPDATA%\hermes` 下。手机安装程序会在那里查找 Hermes 的虚拟环境
> （`hermes-agent\venv`，或较新版本的 `installs\<id>\environments\<id>\venv`，后者它会自动建立链接）。
> 继续之前，请先解决 `hermes doctor` 报告的问题。

## 第 2 步：网关与 API 密钥

确保网关正在运行：

```powershell
hermes gateway ensure   # 启动或修复网关（安装程序也会调用）
```

中继用 **`API_SERVER_KEY`** 来验证手机，这个值保存在 Hermes 的 `.env` 文件中：

- 文件位置：`%LOCALAPPDATA%\hermes\.env`（默认 profile）。可用 `notepad "$env:LOCALAPPDATA\hermes\.env"` 打开。
- 如果没有，安装程序会**自动生成**，并把同一个密钥写入每个 profile 的 `.env`。被修改的文件会先备份为 `.env.bak-android`。
- 请把它当作密码对待。**不要把它贴到截图、issue 或聊天中。** 安装程序不会打印密钥，只会把它复制到剪贴板。

手机**不需要** OpenAI 兼容的 API 服务器平台（端口 8642）。中继直接与网关通信，所以 `API_SERVER_ENABLED` 保持原样即可。
如果你还想使用那个 API，Hermes 文档中有说明：在 `.env` 中设置 `API_SERVER_ENABLED=true` 并重启网关。

## 第 3 步：安装电脑端套件（中继、托盘、技能）

1. 从最新发布页下载 **`HermesAndroid-PC-<版本>.zip`**：
   <https://github.com/o12r/HermesAndroid/releases/latest>
2. 解压到任意位置。压缩包内有一个 `HermesAndroid-PC` 文件夹。
3. 运行安装程序。双击该文件夹里的 **`install.cmd`**，或在 PowerShell 中运行：

   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File ".\HermesAndroid-PC\install.ps1"
   ```

   `install.cmd` 已经以 `-ExecutionPolicy Bypass` 运行脚本，因此不需要修改系统的执行策略。

**安装程序做了什么**（可重复运行）：

| 序号 | 操作 |
|---|---|
| 1 | 查找 Hermes 及其虚拟环境的 Python。 |
| 2 | 复用或生成 `API_SERVER_KEY`，并写入每个 profile 的 `.env`。 |
| 3 | 把中继复制到 `%LOCALAPPDATA%\hermes\launchers\`，注册计划任务 `Hermes_PhoneRelay`，启动中继并检查 `/health`。 |
| 4 | 查找本地 APK（`-Apk` 或调试构建）用于 adb 安装。手机从 GitHub 获取更新，不经过这台电脑。 |
| 5 | 把技能 `hermes-android` 和 `hermes-agent-screen` 安装到你选择的 profile（弹出选择窗口，或在控制台提问）。 |
| 6 | 安装 **Hermes relay** 托盘程序（通过它自己的计划任务以管理员身份运行），并创建开始菜单和桌面快捷方式。 |
| 7 | 通过一次 UAC 提示安装**虚拟显示器驱动**（SudoVDA），除非已经装好。见下方说明。 |
| 8 | 配对手机：如果通过 USB 连接了手机就走 USB，否则打开一个带两个二维码的页面。 |

参数：`-PairOnly`（只重新配对）、`-NoAdb`（始终显示二维码页面）、`-User N`（配对的安卓用户，默认 0）、`-Profiles default,work` 或 `-AllProfiles`（不再提问）、`-Uninstall`（卸载）。

> **防火墙。** 安装程序会添加一条入站规则 *Hermes phone relay*（TCP 8643，仅限专用网络和域网络）。
> 创建防火墙规则需要管理员权限。没有管理员权限时，安装程序会打印警告并跳过这一步。这样手机通过 Wi-Fi/局域网就连不上中继，
> 直到你手动放行 TCP 8643，或在管理员 PowerShell 中重新运行安装程序。
>
> **虚拟显示器驱动。** 第 7 步会安装一个第三方驱动（SudoVDA，MIT 许可），需要 UAC 确认。
> 安装程序**不会事先询问**，也**没有跳过它的参数**（这是已知的不足）。如果不想要，取消 UAC 提示即可；之后要移除，运行 `install.cmd -Uninstall`。

**验证中继：**

```powershell
curl.exe http://127.0.0.1:8643/health     # 应返回包含 "status": "ok" 的 JSON
```

如果没有响应，查看 `%LOCALAPPDATA%\hermes\launchers\phone-relay.log`，然后重新运行安装程序。
托盘图标（绿 / 黄 / 红，分别表示中继、网关和 Tailscale）会在中继退出时自动重启它。

## 第 4 步：安装手机应用

任选其一：

- **侧载：** 从发布页下载 `HermesAndroid-<版本>-<代码>.apk`（或打开配对页面上的第一个二维码）。
  为你使用的浏览器或文件管理器开启“安装未知应用”，然后安装。
- **USB 上的 adb：** `adb install -r HermesAndroid-<版本>-<代码>.apk`。如果手机已用 USB 连接并授权调试，安装程序会自动完成这一步。

## 第 5 步：配对手机

配对链接的格式是 `hermes://pair?url=…&lan=…&key=…`。扫描二维码或运行安装程序会自动填入地址和密钥。
手动配置：**设置 → 服务器**，输入地址，粘贴密钥。

**地址格式**（端口 **8643**；中继监听所有地址）：

| 网络 | 地址 |
|---|---|
| Tailscale | `http://<tailscale-ip>:8643`，即 `100.x.y.z` 地址（在电脑上运行 `tailscale ip -4`） |
| Tailscale，用名称 | `http://<机器名>.<tailnet>.ts.net:8643`（需要启用 MagicDNS；待验证） |
| 同一 Wi-Fi / 局域网 | `http://<局域网IP>:8643`，即 `10.x`、`172.16–31.x` 或 `192.168.x` 地址 |

- 明文 **http** 目前仅对 Tailscale（`100.64.0.0/10`）和 `*.ts.net` 地址放行。局域网 http 是否可用，**待验证**：应用可能拒绝其他地址。
- **多个地址：** 可以添加多个服务器。应用会同时测试所有地址，并使用最快的一个。
  建议把 Tailscale 放第一，局域网地址放第二，作为 Wi-Fi 备用。
- **USB 网络共享或手机热点：** 电脑会在该连接上获得一个地址。把 `http://<该IP>:8643` 添加为服务器。
  安装程序是从拥有默认路由的网卡上取局域网地址的，所以可能选不到共享网络的地址（请按你的环境验证）。
- **再次显示配对页面：** 托盘 → *显示配对二维码*，或运行 `install.cmd -PairOnly`。

## 第 6 步：第一次对话

1. 打开应用。服务器应显示为已连接。
2. 选择 profile（顶部的标签），点击 **新建对话**。
3. 发送 `hello`。回复会逐字出现，状态行会显示工具调用和思考过程。
4. 在电脑上（桌面版或 TUI）开始的会话也会出现在列表中。

如果应用提示电脑无法连接，请看下面的故障排除。

---

## 功能

- **对话与会话：** 每个 profile 一个会话列表；打开或恢复、重命名、删除、新建对话；流式回复；可点 **停止**。
- **模型与思考强度：** “模型”和“思考”标签可以切换模型和推理强度。电脑端的会话是唯一的数据源。
  `/model` 和 `/think` 效果相同。
- **斜杠命令：** 手机端的 `/new`、`/model`、`/think`、`/retry`、`/stop`、`/profile`、`/sessions`、`/delete confirm`、`/help`。
  其余命令都在 Hermes 上运行，包括你的技能，写作 `/<技能名>`。
- **审批与提问：** Hermes 需要审批时（一次 / 本会话 / 始终 / 拒绝），或者有选项或自由文本的问题时，会弹出对话框，直接在对话框里回答即可。
- **附件：** 图片会缩小为 1600 px 的 JPEG；文本文件不超过 200 KB 时会直接嵌入。
  从存储中附加文件需要 **所有文件访问权限**（Android 设置 → 应用 → Hermes → 权限；菜单名称因 Android 版本而异，待验证）。
- **推送通知（ntfy）：** 应用关闭时，中继会向 [ntfy](https://ntfy.sh) 主题发送一条简短的通用消息（回复、审批、定时任务、子代理），
  由手机端的订阅程序显示出来。
  - **设置主题：** 在应用的 设置 中找到 Push（ntfy）部分（菜单名称待验证），输入主题（字母、数字、`-` 和 `_`，最多 64 个字符），或让应用生成一个随机主题。
    **请使用随机主题：** 知道主题的人都能读到这些通知。
  - 默认服务器是 `https://ntfy.sh`，同一处也可以设置自建的 ntfy 地址。
  - 通知内容不包含聊天或命令的文字。
  - 只有在没有手机连接时中继才会推送（最后一部手机断开后 30 秒）。
- **技能与插件（管理页面）：** 在手机上列出、搜索、安装、启用、停用和删除 Hermes 的技能与插件。
- **电脑文件与电脑状态：** 在手机上浏览和传输电脑文件，并查看电脑资源状态。整机功耗以估算值显示（仅使用可读取的 CPU/DRAM/GPU 计数器），并附 5 分钟曲线。
- **虚拟显示器（可选模块）：** Agent 自己的虚拟屏幕，可以在手机（设置 → 电脑 Agent 屏幕）或托盘中控制。需要第 3 步的驱动。
  安装程序同时会安装 `hermes-agent-screen` 技能。
- **主题与语言：** 跟随系统 / 浅色 / 深色 / 纯黑（AMOLED）；跟随系统 / English / 中文；强调色来自 Material You。
- **自动重连：** 网络恢复或应用切回前台时自动重连。电脑无法连接时会出现红色横幅，并带有重试按钮。

## 更新

- **手机应用：** 启动和切回前台时检查（最多每 6 小时一次），也可以在 **设置 → 检查更新** 中手动检查。
  应用只从 GitHub Releases（`o12r/HermesAndroid`）检查更新。第一次更新时会询问一次是否允许“安装未知应用”。
- **电脑端套件：** 托盘 → **检查更新**。它会下载最新的 `HermesAndroid-PC-*.zip`，并覆盖启动器文件和技能。
  它**不会**自动重启任何东西，也不会改动防火墙规则或驱动。之后，在托盘中选择 *重启中继*（并重启托盘）。
  或者直接用新套件中的 `install.cmd` 运行一次完整更新。
- **热修复：** `hotfix.json`（横幅、最低版本、中继地址覆盖）在启动时读取，无需重新安装。

在手机上重启：电脑页面有网关、中继、托盘的重启按钮，每个都会先确认。重启中继和托盘时连接会断开几秒。

## 故障排除

| 现象 | 检查 / 处理 |
|---|---|
| 手机连不上 | 两台设备上的 Tailscale 都已连接（`tailscale status`）。在电脑上 `curl.exe http://127.0.0.1:8643/health` 有响应。地址正确（`http://`、`:8643`）。局域网方面：已打开 **允许局域网**，且手机与电脑在同一网络。然后检查防火墙（见下一行）。 |
| 电脑上能访问，手机不行 | 防火墙：添加入站 TCP 8643 规则（专用/域网络），或在管理员 PowerShell 中重新运行 `install.cmd`。Tailscale 位于“公用”网络时可能也需要该规则（待验证）。 |
| **401 未授权** | 手机上的密钥与电脑上的 `API_SERVER_KEY` 不一致。重新配对：运行 `install.cmd -PairOnly`，或把 `%LOCALAPPDATA%\hermes\.env` 中的密钥粘贴到设置里。 |
| 更新后中继没有重启 | 旧的中继进程仍在运行。托盘 → *重启中继*，或重新运行 `install.cmd`。查看 `launchers\phone-relay.log`。 |
| 中继在线但网关无响应 | 运行 `hermes gateway ensure`，然后重新运行 `install.cmd`。 |
| `hermes update` 后应用异常 | 手机端协议属于 Hermes 内部实现，可能变化。查看 `phone-relay.log`，然后重新运行 `install.cmd`（这也会重新链接虚拟环境）。 |
| adb 无线安装卡住 | 安装程序只使用 `adb devices` 中状态为 `device` 的 USB 设备。可加 `-NoAdb` 重新运行以显示二维码页面，或直接侧载 APK。 |
| 附件路径错误 | 在手机上为 Hermes 授予 **所有文件访问权限**（见功能部分）。 |
| 推送收不到 | 确认应用中的主题一致。电脑需要能访问 ntfy。把 Hermes 的电池设置改为 **不受限制**（应用会询问；菜单路径因 Android 版本而异，待验证）；过于激进的省电模式会杀掉订阅程序。手机连接时不会推送。 |
| 托盘显示网关为红色 | 运行 `hermes gateway ensure`，或托盘 → *重启网关*。 |

- 手机：电脑页面 > 重启。若显示“重启失败”，请查看托盘以及 `%LOCALAPPDATA%\hermes\launchers` 下的 `phone-relay.log`。

## 卸载

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File ".\HermesAndroid-PC\install.ps1" -Uninstall
# 或双击 install.cmd -Uninstall
```

这会移除中继及其计划任务、托盘、两个技能（所有 profile 中的）、更新目录和虚拟显示器驱动（需要一次 UAC 确认）。
`.env` 文件中的 `API_SERVER_KEY` 行**会保留**；如果不需要，请自行删除。手机应用照常卸载即可。

## 从源码构建

面向开发者。普通用户可以跳过。

```powershell
cd HermesAndroid
.\gradlew.bat assembleDebug --console=plain
# APK：app\build\outputs\apk\debug\app-debug.apk（调试签名）
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

- 需要 **JDK 21**（设置 `JAVA_HOME` 或 `org.gradle.java.home`）以及 **Android SDK**（在 `local.properties` 中设置 `sdk.dir`）。
- 版本号位于 `version.properties`。`scripts/release.py` 会递增版本号、构建并发布
  （`python scripts/release.py --notes "更新内容"`；加 `--github` 可同时创建 GitHub Release）。发布产物为
  `HermesAndroid-<版本>-<代码>.apk` 和 `HermesAndroid-PC-<版本>.zip`。
- 更新包必须与已安装应用使用同一签名密钥。调试构建使用你本机的调试密钥库。

## 许可证

仓库中目前没有许可证文件（发布前请确认）。内置的 SudoVDA 驱动采用 MIT 许可证。
