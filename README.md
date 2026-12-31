# ThinkHome-esp32 · 智家控制

不刷网关、不改硬件：用 ESP32-S3 旁听 ThinkHome（P8S / P9S / P8pro）3030 网关总线，把灯光、窗帘、空调、地暖、新风、背景音乐、电锁、电表接入本地网页、原生安卓 App 与巴法云 / 米家小爱语音。

## 功能一览

- **ESP32 网桥固件** `thinkhome_esp32_all_devices.ino`（`FW_VER 20261231s`）+ 内置网页 `web_page.h`：
  - 自动发现并自动添加新网关（开放 3030 或发 UDP 1011 广播），手动移除后写入忽略表，可恢复自动发现
  - 设备改名 / 分房间、场景录制（20 秒）、墙面开关绑定（简易 / 高级）、总线模块与终端管理
  - OTA 升级、配网热点 `ThinkHome-Setup`、WiFi / 巴法云 UID 配置、电表清零与恢复
  - 巴法云 MQTT（`bemfa.com:9501`），订阅裸主题与 `/set`，状态发布到 `/up`
- **原生安卓 App**（Java + 系统控件，无 WebView）`android_app/`：
  - 底部四标签：首页（类型磁贴一键关灯、显示/隐藏离线、常用 10 个自定义、按使用频率排序）、房间、场景 + 开关绑定、设置
  - 最新版安装包 `智家控制-v10.0.apk`（不写死内网地址，首次启动自动扫描局域网网桥；历史版本 v1.0 ～ v9.0 仅保留在本地，不随公开仓库发布）
- **操作手册**：`智家控制操作手册.docx` / `智家控制操作手册.md`（第五章为巴法云与米家设置手册），配图见 `手册配图/`

## 目录结构

| 路径 | 说明 |
| --- | --- |
| `thinkhome_esp32_all_devices.ino`、`web_page.h` | 最新 ESP32 固件与内置网页源码 |
| `sketch/thinkhome_esp32_all_devices/` | 可直接编译的 Arduino 工程目录 |
| `android_app/` | 原生安卓 Gradle 工程（`com.thinkhome.panel`） |
| `智家控制-v10.0.apk` | 最新脱敏安卓安装包（可直接覆盖安装） |
| `智家控制操作手册.docx` / `.md` | 完整操作手册（含巴法云设置） |
| `thinkhome_*.py`、`thinkhome_proto/` | 协议抓包、面板绑定、HA 检查、巴法云桥接等工具与原型 |
| `inspect/` | 网页渲染与静态检查脚本 |
| `bindable_switches.md` / `.csv` | 可绑定开关清单 |

## 快速上手

1. ESP32 上电后连接 `2.4GHz` WiFi，默认地址 `http://192.168.x.x`；连不上时自动开热点 `ThinkHome-Setup`（`http://192.168.4.1`）。
2. 等待约 15 秒，后台自动扫描并添加网关；也可到设置页手动扫描。
3. 巴法云：注册账号 → 复制私钥 UID → 在控制台创建与网桥设备主题同名的 MQTT 主题 → 把 UID 填入网桥“WiFi / 巴法云”保存并重启 → 米家「我的 → 其他平台设备」绑定巴法。
4. 手机安装 `智家控制-v10.0.apk`，连同一局域网首次打开会自动扫描网桥；若未找到，到「设置 → 网桥地址」填写或点「扫描局域网」。

详细步骤与排错见《智家控制操作手册》第五章。

## 编译命令

ESP32 固件（arduino-cli）：

```bash
arduino-cli compile \
  --fqbn esp32:esp32:esp32s3:CDCOnBoot=cdc,USBMode=hwcdc,UploadMode=default \
  --build-path sketch/build \
  sketch/thinkhome_esp32_all_devices
```

安卓 App（JDK 17 + Android SDK 34）：

```bash
cd android_app
./gradlew --offline --no-daemon assembleDebug
```

## 安全说明

- `ha_token.txt` 含私人令牌，已加入 `.gitignore`，**不会上传到仓库**；请勿提交任何 UID、Token、WiFi 密码等敏感信息。
- 巴法云为公网通道，建议只接入照明、窗帘等低风险回路，不要把总闸、安防等关键回路接入语音控制。
