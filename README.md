<h1 align="center">LifeLog · 行程记录</h1>

<p align="center">
  <b>把一整天录下来、串起来、写成日报。</b><br>
  手表录音 + 双端定位 → 本地转发写 → 声纹分清「我/他人」→ 自动生成一份有真实时间轴的个人活动日报。
</p>

<p align="center">
  <a href="../../releases"><img alt="release" src="https://img.shields.io/badge/release-watch%204.16%20%C2%B7%20phone%202.23-6366F1?style=flat-square"></a>
  <img alt="macOS" src="https://img.shields.io/badge/macOS-12%2B-000000?style=flat-square&logo=apple&logoColor=white">
  <img alt="python" src="https://img.shields.io/badge/Python-3.11%2B-3776AB?style=flat-square&logo=python&logoColor=white">
  <img alt="android" src="https://img.shields.io/badge/Android-11%2B%20(watch%20%2F%20phone)-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="local first" src="https://img.shields.io/badge/local--first-no%20cloud-22D3EE?style=flat-square">
  <img alt="license" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square">
</p>

<p align="center">
  <img src="docs/hero.svg" alt="LifeLog 行程记录" width="100%">
</p>

---

## 这是什么

**行程记录（LifeLog）** 是一套自托管的个人生活记录系统：

- ⌚ **手表端**：全天候分段录音 + GPS 定位，开机自动进入待命；连上 Wi-Fi 就能把录音传回家里的电脑，不依赖 ADB 或云端
- 📱 **手机端**：内嵌一套同样的接收服务和控制台，手表用蓝牙也能传；还能全天补充定位，解决「进了楼里、地铁里手表 GPS 没信号」的盲区
- 💻 **Mac 端**：局域网 HTTP 接收服务，本地 Whisper 转写、CAM++ 声纹标注（我 / 他人 A / B）、逆向地理编码、声音事件标签，拼出「每日活动证据包」
- 📊 **活动日报**：证据包里是带真实钟点的每一句话、每一段声音、每一个位置点；再由 AI（WorkBuddy 或任何能读 Markdown 的模型）整理成一篇「今天做了什么」的自然语言日报
- 🎛️ **录音工作台**：把某一天的所有录音拼成一条连续时间轴，波形、文字、时间对齐，可整段回放
- 🖥️ **原生体验**：macOS 菜单栏状态图标 + 深色/浅色网页控制台 + launchd 常驻，装好之后平时完全不用管它

> 所有音频、位置、转写、日报都只存在你自己的设备上。没有账号、没有订阅、没有第三方云服务。

## ✨ 亮点

| | |
| :--- | :--- |
| 🎙️ **全天候、不中断** | 手表前台服务分段录音（`rec_yyyyMMdd_HHmmss.m4a`，32kbps 语音码率，省电省空间），断电/重启后自动回到待命；每 2~2.5 秒轮询一次远程指令，手机/网页点一下就能开始或停止 |
| 🔁 **双通道传输** | Wi-Fi 直连 Mac（HTTP `/upload`）＋ 蓝牙 RFCOMM 直连手机（4 字节长度 + JSON 头 + 二进制负载的自定义帧协议）；无论有没有 Wi-Fi，录到的内容都能回家 |
| 🧭 **双端定位互补** | 手表 GPS 提供户外轨迹；手机 App 可在手表录音时补充定位，也可开启「全天记录位置」一直低频记点，室内自动回落到 Wi-Fi / 基站定位；Mac 端合并去重、自动补中文地址 |
| 🗣️ **本地转写 + 声纹** | faster-whisper 本地转写（免费、离线）；CAM++ 192 维声纹聚类区分「我 / 他人 A / B」，可随时点「这句是我说的」修正 |
| 🏷️ **声音场景理解** | CED 声音事件标签（10 秒一窗），例如地铁报站、水龙头、推拉门、键盘声，再与位置、转写互相印证 |
| 🧩 **停录原因分析** | 证据包会自动解释「为什么中间没录上」：手动停止、电量耗尽、远程指令、手表重启…… 而不是只留一个空档 |
| 📅 **日报自动化** | 录音传完安静 2.5 分钟后自动整理证据包；网页/手机「活动日报」页直接展示生成好的日报与原始证据包，待生成时一键唤起 AI 写 |
| 🎨 **统一界面** | 手表 App、手机 App、网页控制台都是同一套 SwiftUI 风格设计语言（胶囊按钮、语义色、深浅色自适应、圆屏适配） |
| 🔐 **隐私优先** | DeepSeek Key 只从本地 `.deepseek_key` 读取，不写日志、不下发页面；仓库天然排除所有数据、模型、密钥、日志 |

## 🏗️ 架构

```mermaid
flowchart LR
  subgraph DEV["设备"]
    W["⌚ lifelog-watch<br/>录音 · GPS · 待命 · 远程指令"]
    P["📱 lifelog-phone<br/>内嵌 8787 服务 · 蓝牙接收 · 全天定位"]
    B["🖥️ lifelog-menubar<br/>菜单栏状态图标"]
  end
  subgraph MAC["Mac 端（lifelog/，:8787）"]
    S["server.py<br/>HTTP 接收 · 控制台 · API"]
    SU["summ.py<br/>Whisper 转写 · 总结"]
    ST["studio.py<br/>声纹 · 工作台"]
    DD["daydigest.py<br/>每日证据包"]
    AR["autoreport.py<br/>自动整理"]
    GEO["geo.py<br/>逆地理编码"]
    UI["ui.html<br/>控制台"]
  end
  W -- "Wi-Fi  HTTP PUT /upload" --> S
  W -- "蓝牙 RFCOMM" --> P
  P -- "局域网 HTTP（转发/报到）" --> S
  B -- "/api/daemon" --> S
  S --> SU --> ST
  SU --> DD
  DD --> AR
  GEO --> DD
  S --> UI
  AR --> UI
```

**一次完整的流程：**

1. 手表的 `RecService` 开始录音，同时记录 GPS 点；每段录音完成即尝试上传到 Mac（或经蓝牙传给手机）
2. 手表每隔 2~2.5 秒调一次 `POST /api/watch`，顺带取走 `peers`（手机接收端地址）和远程指令（start / stop / sync）
3. Mac 收到 `.m4a` 落盘 `~/Documents/行程记录/audio/`，收到定位写 `loc.jsonl`
4. `autoreport.py` 后台发现新录音，逐段补齐：转写 → 波形 → VAD → 声纹 → 证据包 `reports/<date>.digest.md`
5. 网页或手机打开「活动日报」查看；没有日报时显示证据包，并可让 AI 依据证据包写一篇日报存到 `reports/<date>.md`

## 📦 仓库结构

```text
lifelog/
├── README.md
├── LICENSE
├── docs/hero.svg
├── 使用说明.txt / *.command                    # 作者 macOS 环境的快捷脚本
├── lifelog/                                    # 🖥️ Mac 端核心服务
│   ├── server.py                               #   HTTP 服务 :8787（接收 / 控制台 / API）
│   ├── summ.py                                 #   转写（faster-whisper）+ 总结（DeepSeek，可选）
│   ├── studio.py                               #   录音工作台：时间轴 + 声纹标注
│   ├── daydigest.py                            #   每日活动证据包
│   ├── autoreport.py                           #   自动整理 + 日报状态机
│   ├── geo.py                                  #   位置 → 中文地址（带共享缓存）
│   ├── dl_model.py                             #   首次下载 Whisper 模型的小脚本
│   ├── android-build.sh                        #   手机/手表 APK 的共用构建脚本
│   ├── requirements.txt
│   ├── phone/version.json                      #   手机端版本号（供 Updater 检查更新）
│   └── ui.html                                 #   由 ui/ 拼装生成的单文件控制台
├── ui/                                         # 🎨 网页控制台源码（拼装成 ui.html）
│   ├── assemble.py                             #   python3 ui/assemble.py
│   ├── page.html · *.css · *.js · watch.svg
├── lifelog-watch/                              # ⌚ 手表 App（v4.16 / 38）
│   ├── AndroidManifest.xml · build.sh · res/
│   └── src/com/zhenan/lifelog/
│       ├── RecService.java                     #   录音 + 定位 + 上传/蓝牙 + 指令轮询的前台服务
│       ├── MainActivity.java                   #   圆屏主界面（录音/同步/状态）
│       ├── LocationActivity.java               #   位置页
│       ├── WatchBluetooth.java · BtWire.java   #   蓝牙 RFCOMM 服务端与极简帧协议
│       ├── BootReceiver.java                   #   开机/更新后自动待命
│       └── Sw.java                             #   SwiftUI 风格样式工具
├── lifelog-phone/                              # 📱 手机 App（v2.23 / 34）
│   ├── AndroidManifest.xml · build.sh · assets/ui.html
│   └── src/com/zhenan/lifelogphone/
│       ├── PhoneServerService.java             #   前台服务：LocalServer + 向 Mac 报到
│       ├── LocalServer.java                    #   手机内嵌 HTTP 服务（接口与 Mac 对齐）
│       ├── BtReceiver.java · BtTransfer.java   #   蓝牙接收手表数据
│       ├── PhoneLoc.java                       #   日常 / 全天两种定位模式
│       ├── Updater.java · ApkProvider.java     #   从 Mac 检查更新并安装新 APK
│       └── MainActivity.java · DayIndex.java · InstallResultReceiver.java · LocalWave.java
└── lifelog-menubar/                            # 🖥️ macOS 菜单栏状态图标（Swift / AppKit）
    ├── Info.plist
    └── src/main.swift
```

## 🚀 快速开始

> 环境：macOS 12+（Intel / Apple Silicon）、Python 3.11+、Android SDK（仅构建 App 时需要）。所有数据默认放在 `~/Documents/行程记录/`，可用环境变量 `LIFELOG_DATA` 重定向。

### 1️⃣ Mac 端服务

```bash
git clone https://github.com/1254455745/lifelog.git
cd lifelog
python3 -m venv lifelog/venv
lifelog/venv/bin/pip install -r lifelog/requirements.txt

# 可选：DeepSeek API Key（仅「生成总结」功能需要；不填也能转写、看工作台、生成证据包）
echo 'sk-你的key' > lifelog/.deepseek_key

lifelog/venv/bin/python lifelog/server.py
# 打开 http://127.0.0.1:8787/
```

- 首次转写时 faster-whisper 会自动下载模型到 `lifelog/models/`（也可先跑 `lifelog/venv/bin/python lifelog/dl_model.py` 下载 `large-v3-turbo`）
- 声纹（CAM++）与声音事件标签（CED）是可选的增强能力，模型放在 `lifelog/models/` 下，缺失时对应步骤会自动跳过
- 想开机常驻：把下面的 LaunchAgent 模板里的路径改成你的仓库路径后加载（作者自用的 `.command` 脚本也走同一套）

```xml
<!-- ~/Library/LaunchAgents/com.zhenan.lifelog-server.plist -->
<key>ProgramArguments</key>
<array>
  <string>/你的路径/lifelog/lifelog/venv/bin/python</string>
  <string>-u</string>
  <string>/你的路径/lifelog/lifelog/server.py</string>
</array>
<key>RunAtLoad</key><true/>
<key>KeepAlive</key><true/>
```

### 2️⃣ 手表 App（Android 智能手表，API 30+）

到 [Releases](../../releases) 下载 `LifelogWatch.apk`，或自己构建：

```bash
cd lifelog-watch
bash build.sh            # 产物：dist/LifelogWatch.apk（依赖 ../lifelog/android-build.sh）
adb install -r dist/LifelogWatch.apk
```

首次打开授予**麦克风、定位、通知**权限。之后：

- 「开始录音」后手表以**前台服务**持续分段录音；点「停止」结束并保存
- 手表连上 Wi-Fi 后自动把录音 / 定位传到你配置的 Mac 地址
- 重启手表后 `BootReceiver` 会把服务拉起来进入**待命**（不录音、不定位），有求必应
- ⚠️ Android 14 起系统限制后台拉起麦克风类型前台服务：安装后**手动打开一次 App**，让服务升级为 `microphone|location` 类型，之后才能远程开始录音

### 3️⃣ 手机 App（Android 手机）

到 [Releases](../../releases) 下载 `LifelogPhone.apk` 安装并打开，授予定位、通知等权限。它会：

- 在 `0.0.0.0:8787` 启动一套与 Mac 端接口一致的服务，提供同样的网页控制台
- 定时向 Mac 报到（`POST /api/phone/announce`），Mac 再把手机地址放进 `/api/watch` 的 `peers` 里告诉手表
- 支持蓝牙 RFCOMM 接收手表上传；「全天记录位置」开关开启后，即使没带手表也会持续低频记点并增量上传
- 网页/手机内点「检查更新」可从 Mac 拉取新版本 APK

> 换到自己的网络时，把 `lifelog-phone/.../Updater.java` 里的 Mac 地址改成你的电脑地址；手表端连接地址在 App 设置里填写。

### 4️⃣ 菜单栏图标（可选）

```bash
swiftc -O lifelog-menubar/src/main.swift -o lifelog-menubar/LifeLogStatus.app/Contents/MacOS/LifeLogStatus
open lifelog-menubar/LifeLogStatus.app
```

波形图标＝服务正常；点一下可看服务状态、打开网页、隐藏图标。

### 5️⃣ 自动日报（可选）

`autoreport.py` 由 `server.py` 在后台线程里拉起，无需单独启动。常用命令：

```bash
lifelog/venv/bin/python lifelog/autoreport.py --status     # 看自动整理状态
lifelog/venv/bin/python lifelog/autoreport.py --pending    # 哪些日期还缺日报（JSON）
lifelog/venv/bin/python lifelog/autoreport.py run 2026-12-25   # 手动补齐某天
lifelog/venv/bin/python lifelog/daydigest.py 2026-12-25        # 单独生成证据包
```

日报正文 `reports/<date>.md` 交给外部 AI 任务写（例如 WorkBuddy 每天 21:30 / 23:00 定时读取证据包后落盘）；写下后会立刻出现在网页和手机的「活动日报」里。

## 🧠 各模块做了什么

### 录音工作台（studio.py）

- 把某天的所有录音拼成一条连续时间轴，**有声音的地方整段连续播放、不跳过**，时间轴带横向滚动条
- 每个片段对齐当天真实钟点；没有文字但有声音的部分仍可回听
- 声纹：CAM++ 提取 192 维 embedding，全天统一聚类；第一次没有「我的声纹」时，如果最大一簇占比 ≥ 60% 就自动认作「我」；标错了可在网页点某句「这是我说的」重录声纹

### 每日证据包（daydigest.py）

- **录音覆盖与停录**：≥2 分钟的空档逐条列出，并自动判断原因（手动停止 / 远程指令 / 电量 / 重启 / 未知）
- **位置轨迹**：手表 GPS + 手机定位合并去重、自动补中文地址（`geo.py`，高德网页接口，失败回落 BigDataCloud，本地缓存）
- **声音标签**：CED 十秒一窗的事件概率 → 可读标签，用于判断「地铁 / 室内 / 水龙头 / 推拉门」等环境
- **转写全文**：带真实钟点的逐句文本，以及「可听声时长 / 有文字时长」对比
- 只摆证据、不做结论；结论交给 AI

### 自动整理（autoreport.py）

- 有新录音就逐段补齐转写 / 波形 / VAD / 声纹缓存（与工作台同一份缓存，不重复计算）
- 录音全部传完并安静 2.5 分钟后生成 / 更新 `reports/<date>.digest.md`
- 维护待写清单：`reports/<date>.md` 不存在或比证据包旧 → 需要写 / 更新日报

## 🔌 HTTP 接口一览

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `PUT` | `/upload` | 手表上传录音分段 / 定位数据 |
| `POST` | `/api/watch?after=<id>` | 手表上报状态、轮询远程指令（附带 `peers`） |
| `POST` | `/api/phone/cmd?cmd=start\|stop\|sync` | 网页 / 手机下发指令 |
| `GET` | `/api/phone/state` | 轮询手表 / 服务状态 |
| `POST` | `/api/phone/announce` | 手机接收端报到自己的局域网地址 |
| `GET` | `/api/daemon` | 常驻服务健康状态（菜单栏图标用） |
| `GET` | `/api/day` · `/api/studio` · `/api/wave` · `/api/transcript` | 某天数据 / 工作台 / 波形 / 转写 |
| `GET`·`POST` | `/api/summarize` · `/api/summarize/start` · `/api/summarize/progress` · `/api/summaries` · `/api/summary/full` | 总结相关 |
| `GET` | `/api/reports` · `/api/report` | 活动日报列表 / 正文与证据包 |
| `POST` | `/api/voiceprint/enroll` · `/api/voiceprint/reset` | 声纹重录 / 重置 |
| `GET` | `/api/loclog` · `/api/watch/loc` · `/api/export/list` · `/api/export/loc` | 位置日志与导出 |
| `GET` | `/api/phone/version` · `/phone.apk` | 手机端版本检查与安装包下载 |

手机端 `LocalServer.java` 复刻了同一套接口（并按手机场景扩展了 `/api/export/*`、`/api/phone/inbox` 等）。

## 🔒 隐私与数据

仓库里**只有代码**。以下内容在 `.gitignore` 中被永久排除，不会上传：

- `lifelog/models/`（6GB+ 模型）、`lifelog/venv/`、`__pycache__/`
- `lifelog/.deepseek_key`（API Key 只读本地文件，不写日志、不下发页面）
- `lifelog/phone/*.apk`、`**/build/`、`**/dist/`、`**/keystore.jks`（签名密钥不入库）
- 所有录音、位置、转写、日报、缓存、日志（它们都在 `~/Documents/行程记录/`，本来就不在仓库里）
- 作者的 `wifi-watch/`、`_backups/` 等无关目录

> 注意：Git 历史里同样不会有它们 —— 首次提交前就已排除。

## 🗺️ 版本与更新记录

| 组件 | 版本 | 说明 |
| :--- | :---: | :--- |
| ⌚ 手表 App `com.zhenan.lifelog` | **4.16**（versionCode 38） | 录音 / 定位前台服务、Wi-Fi + 蓝牙双通道、开机待命、远程指令 |
| 📱 手机 App `com.zhenan.lifelogphone` | **2.23**（versionCode 34） | 内嵌 8787 服务、蓝牙接收、全天定位、自更新 |
| 🖥️ 菜单栏 `LifeLogStatus` | 1.0 | Swift / AppKit，波形状态图标 |
| 🎛️ Web 控制台 / Mac 服务 | 持续迭代 | Python 标准库 HTTP 服务，无框架依赖 |

**近期里程碑（2026-12）**

- 活动日报上线：`daydigest.py` 证据包 + `autoreport.py` 自动整理 + 网页「活动日报」标签
- 录音工作台：整段连续播放、时间轴横向滚动条
- 双端定位：手机端「全天记录位置」，Mac 端合并去重，证据包自动补中文地址
- 停录原因：证据包自动说明空档原因（手动停止 / 远程指令 / 电量等）
- 手机端界面与功能同步：活动日报、位置、声纹、导出

## 🧑‍💻 开发笔记（踩过的坑）

- **打包不用 Gradle**：`lifelog/android-build.sh` 直接 `aapt2 + javac + d8 + apksigner`，手表/手机共用；版本号默认值分别写在脚本里
- **Android 14 前台服务**：麦克风类型 FGS 不能在后台启动，所以开机只拉起 `specialUse` 待命，用户打开 App 后再升级类型
- **圆屏 UI**：根容器 `Gravity.CENTER`，宽元素只放屏幕中段
- **手机网页 390px**：底部 6 个标签必须 `repeat(6, …)` 否则第 6 个会错位
- **`geo.py` 缓存**：曾被变量遮蔽和缺 `_load()` 覆盖缓存，已修复；`daydigest` 与 `server` 共用同一缓存和锁

## 📄 License

[MIT](LICENSE) © 2026 zhenan
