# Yiyun Kanban（亿云看板）

一个运维专用的桌面服务器看板设备：平板横屏常驻显示，App 作为桌面启动器（HOME），
通过局域网轮询后端接口，实时展示服务器、NAS 与网络状态。后端同时负责音乐歌词、
天气、NAS 负载和平板自身状态采集。

## 功能

| 模块 | 说明 |
| --- | --- |
| 主机监控 | CPU 型号与负载、内存容量与占用、磁盘、运行时长、实时上下行速率 |
| NAS 负载 | 通过 NAS 上的只读接口 `nas-metrics.py`（端口 8898）采集 CPU 型号/负载、内存、硬盘、温度、运行时长 |
| 网络出口 | 出口 IP、运营商、归属地；到网关 / 阿里 DNS / 腾讯 DNS / 114 DNS 的 DNS 往返与丢包率 |
| 音乐歌词 | 通过 Windows SMTC（`winsdk`）读取当前播放器曲目与进度，按 QQ 音乐歌词逐行高亮 |
| 天气 | 优先取平板出口 IP 定位，Open-Meteo 拉取实况与今日高低温 |
| 平板状态 | 通过局域网 adb 读取平板 CPU、内存、电量、充电状态、温度 |
| 应用抽屉 | 平板 App 读取已安装应用图标，支持从看板直接启动应用 |
| 首次配置 | 首次安装必须填写服务器与 NAS 的 IP 地址和端口，之后可在“全部应用 → 服务器设置”里修改 |
| 自定义壁纸 | 在“全部应用”里点“添加壁纸”，从系统相册选图；图片保存在 App 私有目录，重启后依然生效 |

## 界面展示

![亿云看板](docs/dashboard.png)

平板横屏常驻显示：左侧音乐歌词，中间服务器与 NAS 负载，右侧网络出口与平板自身状态。

## 架构

```
┌──────────────────────────────┐        HTTP/1s 轮询        ┌─────────────────────┐
│ Android App (com.home.dash)  │ ────────────────────────► │ Flask 后端 (8899)   │
│ 原生 Canvas 绘制 / HOME 桌面 │ ◄──────────────────────── │ server.py           │
└──────────────────────────────┘        JSON (/api/all)     └─────────────────────┘
          │ adb (tcp 5555) 读取平板状态                          │
          └────────────────────────────────────────────────────►│
                                                                 │ psutil / SMTC / Open-Meteo
```

- 平板端：`DashView` 自绘全部 UI，`MainActivity` 每秒拉取 `/api/all`，`Snapshot` 解析 JSON。
- 平板直接轮询 NAS 的只读接口（默认 :8898）展示 NAS 负载，地址来自首次安装向导，不经服务器转发。
- 服务端：Flask 多线程，后台 5 个采集线程（音乐 / 主机+网络 / NAS / 天气 / 平板）写入共享 `STATE`。

## 目录结构

```
tablet-dashboard/
├── server.py                 # Flask 后端与所有采集逻辑
├── tablet_egress.py          # 推送到平板上执行：DoH 查询平板出口 IP（平板 DNS 被拦截时使用）
├── nas-metrics.py            # 部署在 NAS 上：只读负载接口（:8898），由 server.py 轮询
├── nas-metrics.service       # 对应的 systemd 单元（开机自启）
├── static/
│   └── index.html            # Web 版看板页面（内置渐变背景，不含壁纸）
└── android/
    ├── AndroidManifest.xml
    ├── build.ps1             # 无 Gradle：javac + d8 + aapt2 + zipalign + apksigner 一键打包
    ├── dnsfix.py             # 平板本地 DNS 转发：127.0.0.1:5353 → 阿里 DoH（绕过被拦截的 53 端口）
    ├── home_dash.sh          # Magisk service.d 开机脚本：抢先设默认桌面并拉起看板
    └── src/com/home/dash/
        ├── MainActivity.java # 轮询、全屏常驻、应用列表、壁纸选择
        ├── DashView.java     # 看板绘制、手势、应用抽屉、壁纸加载
        └── Snapshot.java     # /api/all 解析模型
```

## 快速开始

### 1. 服务端

```bash
pip install flask psutil winsdk
python server.py
# 监听 0.0.0.0:8899，浏览器打开 http://<服务器IP>:8899/
```

> 音乐歌词依赖 Windows SMTC，仅 Windows 可用；其余模块在 Linux 需替换 `collect_vms`
> 与 `tablet_*`（adb）部分。

### 2. NAS 负载接口

NAS 端只需 Python 3，无需第三方依赖：

```bash
sudo install -m 755 nas-metrics.py /usr/local/sbin/nas-metrics.py
sudo cp nas-metrics.service /etc/systemd/system/
sudo systemctl enable --now nas-metrics
curl http://<NAS IP>:8898/        # 返回 JSON：cpuModel / cpu / mem / disk / load1 / temp ...
```

### 3. 平板 App

```powershell
# 依赖：JDK 17、Android SDK build-tools 33.0.2、platform android-33（路径见 build.ps1 顶部）
powershell -ExecutionPolicy Bypass -File android\build.ps1
adb connect 192.168.2.223:5555
adb install -r android\build\dash.apk
```

首次启动会进入配置页，必须填写服务器 IP/端口（如 `192.168.2.3:8899`）与 NAS IP/端口
（如 `192.168.2.7:8898`），保存后自动进入看板；之后可在“全部应用 → 服务器设置”里修改。

平板需开启「无线调试」，且 `tablet_egress.py` 通过 `su` 执行，要求平板已 root。

## 配置项

| 位置 | 变量 | 说明 |
| --- | --- | --- |
| `server.py` | `PORT` | 后端端口，默认 8899 |
| `server.py` | `ADB` / `ADB_TARGET` | adb 路径与平板地址，默认 `192.168.2.223:5555` |
| `server.py` | `NAS_METRICS_URL` | NAS 负载接口地址，默认 `http://192.168.2.7:8898/` |
| 平板 App | 首次启动向导 | 服务器与 NAS 的 IP / 端口保存在平板本机，可在“全部应用 → 服务器设置”里修改 |

## HTTP 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/` | Web 版看板页面 |
| GET | `/api/all` | 音乐 + 主机 + NAS + 网络 + 平板状态（平板端每秒轮询） |
| GET | `/api/weather` | 天气，支持 `lat`/`lon`/`city` 参数覆盖定位 |
| GET | `/api/cover` | QQ 音乐封面代理（`?u=<y.qq.com 图片地址>`） |
| POST | `/api/tablet` | 平板上报自身状态 |

## 说明与限制

- 前端与 App 均无第三方依赖，平板端不使用 WebView，避免浏览器渲染开销。
- 天气与出口 IP 使用 `ip-api.com`/Open-Meteo 公共接口，离线时保留上一次结果。
- 歌曲的专辑图片和歌词更新可能会慢一点，主要取决于 Tencent 的 QQ 音乐接口限制和对应的网络限制。
- 仓库不附带任何壁纸图片（避免版权问题）：首次安装为深色渐变背景，可在“全部应用 →
  添加壁纸”里从系统相册选择自己的图片，图片保存在 App 私有目录，重启后仍然生效。
- 平板需能直接访问 NAS 的只读接口（默认 8898 端口）；不可达时看板 NAS 区域显示“NAS 未连接”。

## 下次更新的方向（可能）

- 歌词翻译
- Windows 微信接收消息的弹窗显示

## 仓库说明

本仓库由看板设备上的部署代码整理而来，未提交以下内容：

- `server.log` / `server.err.log`（运行日志）
- `__pycache__/`
- `android/build/`（编译产物与 APK）
- `android/debug.keystore`（调试签名密钥）

## 许可证

本项目采用 [MIT License](LICENSE) 开源。
