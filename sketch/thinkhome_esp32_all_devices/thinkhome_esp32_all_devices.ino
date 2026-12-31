/*
 * ThinkHome 全品类 <-> 巴法云 ESP32 独立网桥（零硬件改动版）
 * ==================================================================
 * ESP32 不接任何线到智轩主机，只通过 WiFi：
 *
 *   巴法云 App / 小爱 / 小度 <--MQTT 9501--> ESP32 <--WiFi TCP 3030--> P8S/P9S
 *
 * 覆盖 yiios/ha-thinkhome-local 已逆向的全部可控设备品类（5A-A5 协议）：
 *   0x11 灯控/继电器/电锁开关       -> light{N}002     on / off
 *   0x12 调光/双色温/DALI           -> light{N}002     on / off / on#亮度 / on#亮度#色温
 *   0x19 RGBW 彩灯带               -> strip{N}008     on#亮度#rgb / on#亮度#色温
 *   0x21 窗帘/百叶帘               -> curtain{N}009   on / off / pause / on#百分比
 *   0x15/0x14 中央空调/设备风       -> ac{N}005        on#模式#温度#风速#摆风
 *   0x16/0x13 中央地暖/恒温器       -> thermo{N}010    on / off / on#温度
 *   0x17 中央新风                  -> fresh{N}023     on / off / on#风速
 *   0x18 多区影音                  -> speaker{N}025   on / off / on#音量
 *   0x22 传统有线电锁              -> lock{N}006      on(开锁) / off(关锁)
 *   0x31/0x32/0x39/0x91/0x92 传感器/电表/系统 -> sensor{N}004 只读上报
 *   0x61/0x62/0x64 总线面板/K8pro/墙开 -> panel{N}006  on#single/double/long/quad/release
 *   0x41/0x51/0x71 红外/无线遥控按键 -> ir{N}006       on / off
 *
 * P8S 总线自动发现：
 *   登录 -> CMD 0xFE(0x11) 打开发现标志 -> CMD 0x05(0x01) 触发 RS-485 F0 扫线
 *   -> 收到 CMD 0x09 立即回 CMD 0x0A 激活终端 -> CMD 0x07 sub5 读取 hw/ver/phy
 *   -> 收到 CMD 0x90 按 (TID, family, route) 自动注册对应巴法云主题并订阅 /set
 *   每 180 秒重新扫线一次，后挂上的总线面板/墙开/8 路模块无需改代码即可自动发现。
 *
 * 墙开/总线面板按键绑定仍由网关本地执行（或独立工具 thinkhome_panel_bind.py），
 * ESP32 只旁听 CMD 0x90 面板按键事件并同步云端，不改写网关 flash 绑定表。
 *
 * 依赖：Arduino IDE 安装 esp32 开发板包 + PubSubClient 库
 * 安全：公网主题只映射照明等低风险回路，不要接总闸/冰箱/弱电箱。
 */

#include <WiFi.h>
#include <WiFiClient.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <DNSServer.h>
#include <Preferences.h>
#include <PubSubClient.h>
#include <Update.h>
#include <HTTPClient.h>
#include <nvs.h>

#define FW_VER "20261231s"                   // 网页版本：修改后同步 web_page.h 的 PAGE_VER
static const char* FW_BUILD = __DATE__ " " __TIME__;

// ===== 出厂默认配置：仅首次上电使用；之后以网页「设置」里保存的为准（存 NVS） =====
#if __has_include("local_config.h")
#include "local_config.h"     // 本机私有配置（WiFi / 巴法云 UID / 网关 IP），已加入 .gitignore
#else
const char* DEF_WIFI_SSID  = "";   // 留空时连不上 WiFi 会自动开 ThinkHome-Setup 配网热点
const char* DEF_WIFI_PASS  = "";
const char* DEF_BEMFA_UID  = "";   // 在网页「设置 → WiFi / 巴法云」里填写
const char* DEF_GATEWAY_IP = "";   // 留空由自动扫描发现网关
#endif
const char* AP_SSID       = "ThinkHome-Setup";   // 连不上 WiFi 时自动开启的配网热点
// ==============================================================================
const uint16_t GATEWAY_PORT = 3030;
const char* BEMFA_HOST = "bemfa.com";
const uint16_t BEMFA_PORT = 9501;

Preferences  prefs;                        // NVS：配置 + 设备名称
DNSServer    dnsServer;                     // AP 配网时把任意域名指向本机
String       cfgSsid, cfgPass, cfgUid, cfgGw; // 运行时配置
bool         apMode    = false;
unsigned long restartAt = 0;                  // 保存配置后延时重启

#define MAX_DEVS 160
#define RXBUF_SIZE 1024

// 巴法云品类定义：family -> 主题前缀/品类后缀/是否可写/主题序号组
// group 0（0x11/0x12 共享编号），确保客厅 8 路主题与旧版完全一致：light002~light7002
struct CatDef {
  uint8_t family;
  const char* prefix;
  const char* suffix;
  bool writable;
  uint8_t group;
  const char* label;    // 中文设备类型名（下发网页，保证前后端显示一致）
  const char* ctl;      // 控制界面类型：决定网页渲染哪种控件
};
static const CatDef CATS[] = {
  {0x11, "light",   "002", true,  0, "灯控/开关", "switch"  },
  {0x12, "light",   "002", true,  0, "调光",     "dimmer"  },
  {0x19, "strip",   "008", true,  1, "RGBW灯带", "strip"   },
  {0x21, "curtain", "009", true,  2, "窗帘",     "curtain" },
  {0x15, "ac",      "005", true,  3, "中央空调", "ac"      },
  {0x14, "ac",      "005", false, 3, "机械设备风","ro"     },
  {0x16, "thermo",  "010", true,  4, "中央地暖", "floor"   },
  {0x13, "thermo",  "010", false, 4, "恒温器",   "ro"      },
  {0x17, "fresh",   "023", true,  5, "中央新风", "fresh"   },
  {0x18, "speaker", "025", true,  6, "背景音乐", "music"   },
  {0x22, "lock",    "006", true,  7, "有线电锁", "lock"    },
  {0x31, "sensor",  "004", false, 8, "安防",     "ro"      },
  {0x32, "sensor",  "004", false, 8, "环境传感器","ro"     },
  {0x39, "sensor",  "004", false, 8, "用电量/电表","meter"  },
  {0x91, "sensor",  "004", false, 8, "系统终端", "ro"      },
  {0x92, "sensor",  "004", false, 8, "场景编程", "ro"      },
  {0x61, "panel",   "006", false, 9, "总线面板", "panel"   },
  {0x62, "panel",   "006", false, 9, "墙开联动", "panel"   },
  {0x64, "panel",   "006", false, 9, "面板绑定", "panel"   },
  {0x41, "ir",      "006", false, 10,"红外遥控", "panel"   },
  {0x51, "ir",      "006", false, 10,"无线遥控", "panel"   },
  {0x71, "ir",      "006", false, 10,"红外转发", "panel"   }
};
#define CAT_COUNT (sizeof(CATS) / sizeof(CATS[0]))
#define CAT_GROUPS 11
static int catSeq[CAT_GROUPS] = {0}; // 各品类主题序号，从 0 起
// 主题持久化映射：同一 (TID,family,route) 每次重启都复用同一主题，
// 避免多网关上报先后不同导致 light/sensor 主题串位（名称/房间/巴法云主题都靠 topic 绑定）
// 旧版每设备一个 NVS key（d+8hex）占 240+ 条目把 NVS 写满，改用 8 个分片打包字符串（dm0..dm7）
#define DM_SHARDS 8
#define DM_PER_SHARD 32
static String dmShard[DM_SHARDS];
// /api/state 整包缓存（0.8 秒）：有指令下发/状态上报时立即失效，保证页面 2 秒轮询拿到的不是旧状态
static String gStateCache;
static unsigned long gStateCacheMs = 0;
void invalidateStateCache();   // 定义放在 struct Dev 之后，避免 arduino 原型生成把 Dev 原型插到结构体声明之前

struct Dev {
  uint8_t  tid[8];
  uint8_t  family;
  uint8_t  route;
  uint8_t  cat;                      // CATS 索引
  uint8_t  gw;                       // 所属网关索引（多网关路由）
  int      seq;
  char     topic[28];
  uint8_t  power;                    // 0/1
  uint8_t  bri;                      // 0..100；0xFF=未知
  uint16_t cct;                      // 开尔文
  uint8_t  cr, cg, cb;               // RGBW 基色（0..255，亮度按比例缩放）
  uint8_t  lastBri;                  // RGBW 上次非零亮度（关灯后再开用）
  uint8_t  pendR, pendG, pendB;      // 最近一次下发的缩放 RGB（用于识别回包）
  bool     pendRgb;
  uint8_t  mode, fan, tmpC, pos, tilt, vol, gesture, swing;
  uint32_t energyMWh;                 // 0x39 累计用电量，单位 0.001 kWh（度）
  uint32_t powerW10;                  // 0x39 实时功率，单位 0.1 W
  uint16_t volt10, amp100;            // 0x39 电压 0.1V / 电流 0.01A
  bool     active;
  unsigned long lastMs;
};
static Dev devs[MAX_DEVS];
static int devCount = 0;

// P8S RS-485 总线已发现终端（CMD 0x09 / CMD 0x07 sub5）
#define MAX_TERMS 96
#define TERM_OFFLINE_MS 240000          // 超过 4 分钟无任何上报即视为离线
struct Term {
  uint8_t  tid[8];
  uint16_t hw;
  uint8_t  ver[3];
  uint8_t  phy;
  uint8_t  family;                   // 由 hw_type 推断
  uint8_t  gw;                       // 所属网关索引
  bool     known;
  unsigned long lastSeen;            // 最近一次被网关发现/上报的时间
};
static Term terms[MAX_TERMS];
static int termCount = 0;

// 被用户删除的终端（NVS 持久化），防止下次扫线又被网关重新加回来
#define MAX_IGN 24
static uint8_t ignored[MAX_IGN][8];
static int ignCount = 0;

// 房间：名称列表存 NVS key "rooms"（换行分隔），设备归属存 key "r"+topic
#define MAX_ROOMS 16
static String roomList[MAX_ROOMS];
static int roomCount = 0;

// 局域网网关扫描（后台状态机，逐批探测 /24 网段的 3030 端口）
#define GW_SCAN_MAX_FOUND 12
struct GwFound { char ip[16]; uint8_t kind; char cid[17]; }; // kind: 1=3030, 2=80网页, 3=UDP1011广播
static bool  gwScanActive = false;
static bool  gwScanDone   = false;
static int   gwScanIdx    = 0;           // 下一个要探测的 .1..254
static String gwScanPrefix;
static GwFound gwFound[GW_SCAN_MAX_FOUND];
static int   gwFoundCount = 0;
static unsigned long gwScanStartMs = 0;
// 自动扫描添加网关：扫描发现 3030 网关 / 收到 UDP 1011 广播即自动加入网关列表。
// 用户手动移除的网关进忽略表（NVS "gwign"），不会被自动扫描加回；手动添加会清除忽略。
#define GW_AUTOSCAN_PERIOD 300000UL   // 每 5 分钟自动扫一次（仅在有槽位且空闲时）
#define GW_AUTOSCAN_FIRST  15000UL    // 启动 15 秒后开始首次自动扫描
#define MAX_GW_IGN 8
static bool     gwScanAuto = false;        // 本次扫描是否由后台自动触发（批更小、更轻）
static String   gwIgn[MAX_GW_IGN];
static int      gwIgnCount = 0;
static unsigned long gwLastAutoScanMs = 0;
static String   gwAutoMsg = "";            // 最近一次自动添加结果（/api/state gwauto）
WiFiUDP udp1011;   // 1.2.0 UDP 1011 网关广播监听
// 1.2.0 UDP 1011 被动广播：61 16 00 0D 01 | IP[4] | coord_id[8] | 71 17
#define MAX_BEACONS 12
struct Beacon { char ip[16]; uint8_t cid[8]; unsigned long seenMs; };
static Beacon beacons[MAX_BEACONS];
static int beaconCount = 0;

// ===== 多网关：最多 4 台 P8S/P9S 同时接入，各自独立 TCP 3030 会话 =====
#define MAX_GWS 4
struct Gateway {
  String       ip;
  String       name;                 // 用户自定义网关名称（NVS: gwn + IP）
  WiFiClient   client;
  uint8_t      m_rxBuf[RXBUF_SIZE];
  size_t       m_rxLen;
  bool         m_haveCoord;
  uint8_t      m_coordId[8];
  bool         m_loggedIn;
  bool         m_discoveryOpen;
  unsigned long m_lastRxMs, m_lastSweepMs, m_sessionStartMs;
  unsigned long m_lastConnectTryMs;
  uint8_t      m_failCount;             // 连续连接失败次数，用于退避
  uint8_t      m_hbMode;                // 0=0x16 E9, 1=0x06 ebrain, 2=0x16 short
  uint8_t      m_earlyFails;            // 登录后很快掉线次数（触发心跳模式切换）
  uint8_t      m_beats;                 // 本会话心跳计数
  uint8_t      m_reauths;               // 同一 TCP 会话内网关周期性重认证次数
  uint8_t      m_lastBeatCidOk;         // 最近一次心跳 coord_id 匹配
  unsigned long m_loginMs, m_lastBeatMs;
};
static Gateway gws[MAX_GWS];
static int    gwCount = 0;
static int    curGw   = 0;      // 当前正在处理的网关；所有帧函数默认路由到它
#define GW (gws[curGw])
// 兼容原有单网关写法：全局名字自动指向当前网关（成员带 m_ 前缀，避免宏冲突）
#define gwClient       (GW.client)
#define rxBuf          (GW.m_rxBuf)
#define rxLen          (GW.m_rxLen)
#define haveCoord      (GW.m_haveCoord)
#define coordId        (GW.m_coordId)
#define loggedIn       (GW.m_loggedIn)
#define discoveryOpen  (GW.m_discoveryOpen)
#define lastRxMs       (GW.m_lastRxMs)
#define lastSweepMs     (GW.m_lastSweepMs)
#define sessionStartMs (GW.m_sessionStartMs)

WiFiClient   mqttClient;
PubSubClient mqtt(mqttClient);
WebServer    web(80);          // 本地状态页 + 开关控制（局域网内独立可用）
unsigned long lastMqttSyncMs = 0;

#define DISCOVERY_SWEEP_MS  35000   // 每次 F0 扫线窗口
#define DISCOVERY_PERIOD_MS 900000  // 每 15 分钟重扫一次总线（过频重扫会清 RAM 表并抢占开关指令）
void sendCmd0aBind(const uint8_t* tid);
void handleDeviceCommand(int idx, const String& msg);
void publishDevState(int idx, bool force);
void pruneDimmerDevs(const uint8_t* tid);
void loadScenes();
void sceneTick();
void loadGwIgn();
bool autoAddGw(const char* ip);
void gwScanStart();

void dbg(const char* msg) { Serial.println(msg); }
void tidHex(const uint8_t* tid, char* out);   // 前置声明：终端 TID 转 16 进制串

bool hexToBytes(const char* hex, uint8_t* out, size_t n) {
  if (!hex || strlen(hex) < n * 2) return false;
  for (size_t i = 0; i < n; i++) {
    auto v = [](char c) -> int {
      if (c >= '0' && c <= '9') return c - '0';
      if (c >= 'a' && c <= 'f') return c - 'a' + 10;
      if (c >= 'A' && c <= 'F') return c - 'A' + 10;
      return -1;
    };
    int hi = v(hex[i * 2]), lo = v(hex[i * 2 + 1]);
    if (hi < 0 || lo < 0) return false;
    out[i] = (uint8_t)((hi << 4) | lo);
  }
  return true;
}

void printTid(const uint8_t* tid) {
  for (int i = 0; i < 8; i++) Serial.printf("%02X", tid[i]);
}

int catOfFamily(uint8_t family) {
  for (size_t i = 0; i < CAT_COUNT; i++)
    if (CATS[i].family == family) return (int)i;
  return -1;
}

int catGroupOf(int cat) {
  return (cat >= 0 && cat < (int)CAT_COUNT) ? CATS[cat].group : 0;
}

void makeTopic(int cat, int seq, char* out, size_t n) {
  // 第 1 个设备不带序号（light002 / curtain009），之后带序号（light1002 / curtain1009）
  if (seq == 0) snprintf(out, n, "%s%s", CATS[cat].prefix, CATS[cat].suffix);
  else          snprintf(out, n, "%s%d%s", CATS[cat].prefix, seq, CATS[cat].suffix);
}

String devMapHash(const uint8_t* tid, uint8_t family, uint8_t route) {
  uint32_t h = 2166136261u;
  for (int i = 0; i < 8; i++) { h ^= tid[i]; h *= 16777619u; }
  h ^= family; h *= 16777619u;
  h ^= route; h *= 16777619u;
  char b[12]; snprintf(b, sizeof(b), "%08lX", (unsigned long)h);
  return String(b);
}
String devMapKey(const uint8_t* tid, uint8_t family, uint8_t route) {
  return String("d") + devMapHash(tid, family, route);   // 旧版 per-device key（仅迁移时读取并删除）
}
int dmShardOf(const String& hsh) {
  char c[2] = { hsh.charAt(0), hsh.charAt(1) };
  return (int)(strtol(c, nullptr, 16) & (DM_SHARDS - 1));
}
// 分片内容："HASH8:topic;HASH8:topic;..."（每片最多 DM_PER_SHARD 条）
String dmFind(const String& hsh) {
  const String& s = dmShard[dmShardOf(hsh)];
  int p = 0;
  while (p < s.length()) {
    int q = s.indexOf(';', p); if (q < 0) q = s.length();
    int c = s.indexOf(':', p);
    if (c > p && c < q && s.substring(p, c) == hsh) return s.substring(c + 1, q);
    p = q + 1;
  }
  return "";
}
void dmPut(const String& hsh, const String& topic) {
  int k = dmShardOf(hsh);
  String out;
  const String& s = dmShard[k];
  int p = 0, cnt = 0;
  while (p < s.length()) {
    int q = s.indexOf(';', p); if (q < 0) q = s.length();
    int c = s.indexOf(':', p);
    if (!(c > p && c < q && s.substring(p, c) == hsh)) {
      if (out.length()) out += ";";
      out += s.substring(p, q);
      cnt++;
    }
    p = q + 1;
  }
  if (cnt < DM_PER_SHARD) {
    if (out.length()) out += ";";
    out += hsh + ":" + topic;
  }
  dmShard[k] = out;
  prefs.putString(("dm" + String(k)).c_str(), out);
}
void loadDevTopicMap() {
  for (int k = 0; k < DM_SHARDS; k++)
    dmShard[k] = prefs.getString(("dm" + String(k)).c_str(), "");
  // 旧版一次性 key 回收：rsv 曾是全部已用主题的冗余清单（dm 已涵盖）
  if (prefs.isKey("rsv")) prefs.remove("rsv");
}
bool topicUsed(const char* t) {
  for (int i = 0; i < devCount; i++) if (strcmp(devs[i].topic, t) == 0) return true;
  for (int k = 0; k < DM_SHARDS; k++) {
    const String& s = dmShard[k];
    int p = 0;
    while (p < s.length()) {
      int q = s.indexOf(';', p); if (q < 0) q = s.length();
      int c = s.indexOf(':', p);
      if (c > p && c < q && s.substring(c + 1, q) == t) return true;
      p = q + 1;
    }
  }
  return false;
}

bool isEventFamily(uint8_t family) {
  return family == 0x61 || family == 0x62 || family == 0x64 ||
         family == 0x41 || family == 0x51 || family == 0x71;
}

// hw_type -> 协议 family（const.py HW_TYPE_* 与实测 0x0008）
uint8_t familyFromHw(uint16_t hw) {
  switch (hw) {
    case 0x0005: case 0x0007: case 0x0008: case 0x000A:
    case 0x000B: case 0x000C: case 0x001A: case 0x001B:
      return 0x11;  // P8C / P9C / 8 路继电器 / 3 路开关 / 空开
    case 0x0009: case 0x000E: case 0x000F: case 0x0017: case 0x0018:
      return 0x12;  // 调光 / DALI / 双色温 / P4DC
    case 0x000D: return 0x19;  // RGBW 灯带
    case 0x0084: return 0x21;  // P9X-CL 窗帘电机
    case 0x0080: return 0x15;  // P9X-KT 中央空调
    case 0x0081: return 0x16;  // P9X-DN 地暖
    case 0x0082: return 0x17;  // P9X-XF 新风
    case 0x0083: return 0x18;  // P9X-YY 背景音乐
    case 0x0015: return 0x31;  // 安防
    case 0x001D: return 0x32;  // 环境传感器
    case 0x0013: case 0x0016: case 0x0057:
      return 0x61;  // K8pro / 16 键 / 触摸总线面板
    case 0x0038: return 0x91;  // P9S 主机
    default:     return 0x00;
  }
}

// 记录总线终端；返回终端下标，不存在则新建
int findTerm(const uint8_t* tid) {
  for (int i = 0; i < termCount; i++)
    if (memcmp(terms[i].tid, tid, 8) == 0) return i;
  return -1;
}

int findIgnored(const uint8_t* tid) {
  for (int i = 0; i < ignCount; i++)
    if (memcmp(ignored[i], tid, 8) == 0) return i;
  return -1;
}

bool isIgnored(const uint8_t* tid) { return findIgnored(tid) >= 0; }

void saveIgnored() {
  String s;
  for (int i = 0; i < ignCount; i++) {
    char hx[17]; tidHex(ignored[i], hx);
    if (i) s += ",";
    s += hx;
  }
  prefs.putString("ign", s);
}

void loadIgnored() {
  ignCount = 0;
  String s = prefs.getString("ign", "");
  int p = 0;
  while (p < s.length() && ignCount < MAX_IGN) {
    int q = s.indexOf(',', p);
    if (q < 0) q = s.length();
    String one = s.substring(p, q);
    one.trim();
    if (one.length() == 16 && hexToBytes(one.c_str(), ignored[ignCount], 8)) ignCount++;
    p = q + 1;
  }
}

void addIgnored(const uint8_t* tid) {
  if (findIgnored(tid) >= 0 || ignCount >= MAX_IGN) return;
  memcpy(ignored[ignCount++], tid, 8);
  saveIgnored();
}

void removeIgnored(const uint8_t* tid) {
  int i = findIgnored(tid);
  if (i < 0) return;
  for (; i + 1 < ignCount; i++) memcpy(ignored[i], ignored[i + 1], 8);
  ignCount--;
  saveIgnored();
}

// 被用户删除的离线设备（NVS 持久化）：按 (TID,family,route) 忽略，
// 网关重连/上报/重启后都不会再自动注册回来；点「恢复」后移除忽略记录，沿用原主题
#define MAX_IGN_DEV 32
struct IgnDev { uint8_t tid[8]; uint8_t family; uint8_t route; char topic[28]; };
static IgnDev ignDevs[MAX_IGN_DEV];
static int ignDevCount = 0;

int findIgnDev(const uint8_t* tid, uint8_t family, uint8_t route) {
  for (int i = 0; i < ignDevCount; i++)
    if (ignDevs[i].family == family && ignDevs[i].route == route &&
        memcmp(ignDevs[i].tid, tid, 8) == 0) return i;
  return -1;
}
bool isDevIgnored(const uint8_t* tid, uint8_t family, uint8_t route) {
  return findIgnDev(tid, family, route) >= 0;
}
void saveIgnDevs() {
  String s;
  for (int i = 0; i < ignDevCount; i++) {
    char hx[17]; tidHex(ignDevs[i].tid, hx);
    char one[64];
    snprintf(one, sizeof(one), "%s,%02X,%02X,%s", hx,
             ignDevs[i].family, ignDevs[i].route, ignDevs[i].topic);
    if (i) s += ";";
    s += one;
  }
  prefs.putString("devign", s);
}
void loadIgnDevs() {
  ignDevCount = 0;
  String s = prefs.getString("devign", "");
  int p = 0;
  while (p < s.length() && ignDevCount < MAX_IGN_DEV) {
    int q = s.indexOf(';', p); if (q < 0) q = s.length();
    String one = s.substring(p, q);
    int c1 = one.indexOf(',');
    int c2 = (c1 >= 0) ? one.indexOf(',', c1 + 1) : -1;
    int c3 = (c2 >= 0) ? one.indexOf(',', c2 + 1) : -1;
    if (c1 == 16 && c2 > c1 && c3 > c2) {
      IgnDev& d = ignDevs[ignDevCount];
      if (hexToBytes(one.substring(0, 16).c_str(), d.tid, 8)) {
        d.family = (uint8_t)strtol(one.substring(c1 + 1, c2).c_str(), nullptr, 16);
        d.route  = (uint8_t)strtol(one.substring(c2 + 1, c3).c_str(), nullptr, 16);
        String tp = one.substring(c3 + 1); tp.trim();
        strncpy(d.topic, tp.c_str(), sizeof(d.topic) - 1);
        d.topic[sizeof(d.topic) - 1] = 0;
        ignDevCount++;
      }
    }
    p = q + 1;
  }
}
void addIgnDev(const uint8_t* tid, uint8_t family, uint8_t route, const char* topic) {
  if (isDevIgnored(tid, family, route) || ignDevCount >= MAX_IGN_DEV) return;
  IgnDev& d = ignDevs[ignDevCount++];
  memset(&d, 0, sizeof(d));
  memcpy(d.tid, tid, 8);
  d.family = family;
  d.route  = route;
  strncpy(d.topic, topic ? topic : "", sizeof(d.topic) - 1);
  saveIgnDevs();
}
void removeIgnDev(int i) {
  if (i < 0 || i >= ignDevCount) return;
  for (; i + 1 < ignDevCount; i++) ignDevs[i] = ignDevs[i + 1];
  ignDevCount--;
  saveIgnDevs();
}

int noteTerminal(const uint8_t* tid, uint16_t hw = 0,
                 const uint8_t* ver = nullptr, uint8_t phy = 0) {
  if (isIgnored(tid)) return -1;          // 用户已删除的终端不再自动加回
  int i = findTerm(tid);
  if (i < 0) {
    if (termCount >= MAX_TERMS) return -1;
    i = termCount++;
    memset(&terms[i], 0, sizeof(terms[i]));
    memcpy(terms[i].tid, tid, 8);
    terms[i].gw = (uint8_t)curGw;
  }
  Term& t = terms[i];
  if (hw) { t.hw = hw; t.family = familyFromHw(hw); }
  if (ver) memcpy(t.ver, ver, 3);
  if (phy) t.phy = phy;
  t.known = true;
  t.lastSeen = millis();
  return i;
}

bool termOnline(int i) {
  return terms[i].lastSeen > 0 && (millis() - terms[i].lastSeen) < TERM_OFFLINE_MS;
}

// 房间列表 NVS 读写
void saveRooms() {
  String s;
  for (int i = 0; i < roomCount; i++) { if (i) s += "\n"; s += roomList[i]; }
  prefs.putString("rooms", s);
}

void loadRooms() {
  roomCount = 0;
  String s = prefs.getString("rooms", "");
  int p = 0;
  while (p < s.length() && roomCount < MAX_ROOMS) {
    int q = s.indexOf('\n', p);
    if (q < 0) q = s.length();
    String one = s.substring(p, q);
    one.trim();
    bool dup = false;
    for (int i = 0; i < roomCount; i++) if (roomList[i] == one) dup = true;
    if (one.length() && one.length() <= 20 && !dup) roomList[roomCount++] = one;
    p = q + 1;
  }
}

// CMD 0x0A 绑定队列：0x05 扫线会清空网关 RAM 终端表，必须逐台重新激活
#define MAX_BINDQ 48
struct BindQItem { uint8_t tid[8]; uint8_t gw; };
static BindQItem bindQ[MAX_BINDQ];
static int bindQHead = 0, bindQTail = 0;
static unsigned long lastBindMs = 0;
static unsigned long lastUserCmdMs = 0;   // 最近一次用户开关指令时间，用于给控制让出总线

void queueBind(const uint8_t* tid, int gw = -1) {
  if (isIgnored(tid)) return;          // 已删除终端不重新激活
  int gi = (gw < 0) ? curGw : gw;
  int save = curGw; curGw = gi;
  if (findTerm(tid) < 0) noteTerminal(tid);
  curGw = save;
  int next = (bindQTail + 1) % MAX_BINDQ;
  if (next == bindQHead) return;
  for (int i = bindQHead; i != bindQTail; i = (i + 1) % MAX_BINDQ) {
    if (memcmp(bindQ[i].tid, tid, 8) == 0 && bindQ[i].gw == gi) return;  // 去重
  }
  memcpy(bindQ[bindQTail].tid, tid, 8);
  bindQ[bindQTail].gw = (uint8_t)gi;
  bindQTail = next;
}

void queueBindAllTerms(int gi = -1) {
  int g = (gi < 0) ? curGw : gi;
  for (int i = 0; i < termCount; i++)
    if (terms[i].gw == g) queueBind(terms[i].tid, g);
}

void drainBindQueue() {
  if (bindQHead == bindQTail || millis() - lastBindMs < 120) return;
  // 用户开关指令与补发重试优先于终端重绑，避免扫线后 120ms×N 的重绑队列阻塞控制
  if (cmdQLen() > 0 || millis() - lastUserCmdMs < 400) return;
  lastBindMs = millis();
  int gi = bindQ[bindQHead].gw;
  curGw = gi;
  if (!gws[gi].client.connected() || !gws[gi].m_loggedIn) {   // 该网关离线，丢弃
    bindQHead = (bindQHead + 1) % MAX_BINDQ;
    return;
  }
  const uint8_t* tid = bindQ[bindQHead].tid;
  bindQHead = (bindQHead + 1) % MAX_BINDQ;
  sendCmd0aBind(tid);
}

// ============ 控制指令可靠投递：离线暂存补发 + 开关未回报自动重发一次 ============
// 解决「点开关没反应」：网关 TCP 短暂断开或总线扫线窗口内，原实现直接丢帧且网页仍回 ok:1。
#define MAX_CMDQ 16
struct CmdQItem { int idx; char msg[40]; unsigned long at; };
static CmdQItem cmdQ[MAX_CMDQ];
static int cmdQHead = 0, cmdQTail = 0;
struct PendingSwitch { int idx; uint8_t want; unsigned long due; uint8_t tries; bool active; };
static PendingSwitch pendSw = {-1, 0, 0, 0, false};

int cmdQLen() { return (cmdQTail - cmdQHead + MAX_CMDQ) % MAX_CMDQ; }
void queueCmd(int idx, const char* msg) {
  int next = (cmdQTail + 1) % MAX_CMDQ;
  if (next == cmdQHead) return;   // 队列满，丢弃最旧的一条
  cmdQHead = (cmdQHead + 1) % MAX_CMDQ;
  CmdQItem& it = cmdQ[cmdQTail];
  it.idx = idx;
  strncpy(it.msg, msg, sizeof(it.msg) - 1);
  it.msg[sizeof(it.msg) - 1] = 0;
  it.at = millis();
  cmdQTail = next;
  lastUserCmdMs = millis();
}
void invalidateStateCache() { gStateCacheMs = 0; }
bool sendCmdNow(int idx, const char* msg) {
  if (idx < 0 || idx >= devCount) return false;
  curGw = devs[idx].gw;
  if (!gws[curGw].client.connected() || !gws[curGw].m_loggedIn) return false;
  handleDeviceCommand(idx, msg);
  lastUserCmdMs = millis();
  invalidateStateCache();
  return true;
}
void drainCmdQueue() {
  if (cmdQHead == cmdQTail) return;
  CmdQItem& it = cmdQ[cmdQHead];
  if (sendCmdNow(it.idx, it.msg)) {
    cmdQHead = (cmdQHead + 1) % MAX_CMDQ;
  } else if (millis() - it.at > 15000UL) {
    cmdQHead = (cmdQHead + 1) % MAX_CMDQ;   // 离线超过 15 秒放弃，避免陈旧指令突然执行
  }
}
void armSwitchAck(int idx, bool on) {
  if (idx < 0 || idx >= devCount || devs[idx].family != 0x11) return;
  pendSw.idx = idx; pendSw.want = on ? 1 : 0;
  pendSw.due = millis() + 1000;
  pendSw.tries = 0; pendSw.active = true;
}
void checkSwitchAck(int idx, uint8_t power) {
  if (pendSw.active && pendSw.idx == idx && power == pendSw.want) pendSw.active = false;
}
void retrySwitchAck() {
  if (!pendSw.active || millis() < pendSw.due) return;
  if (pendSw.tries >= 2 || pendSw.idx >= devCount) { pendSw.active = false; return; }
  pendSw.tries++;
  pendSw.due = millis() + 1500;
  sendCmdNow(pendSw.idx, pendSw.want ? "on" : "off");
}

// 按 (TID, family, route) 唯一查找；不存在则注册并订阅 /set
int findOrRegisterDev(const uint8_t* tid, uint8_t family, uint8_t route) {
  for (int i = 0; i < devCount; i++) {
    if (devs[i].family == family && devs[i].route == route &&
        memcmp(devs[i].tid, tid, 8) == 0) return i;
  }
  if (isDevIgnored(tid, family, route)) return -1;   // 用户已删除的离线设备不再自动加回
  if (devCount >= MAX_DEVS) return -1;
  int cat = catOfFamily(family);
  if (cat < 0) return -1;
  int idx = devCount++;
  Dev& d = devs[idx];
  memset(&d, 0, sizeof(d));
  memcpy(d.tid, tid, 8);
  d.family = family;
  d.route  = route;
  d.cat    = (uint8_t)cat;
  d.gw     = (uint8_t)curGw;
  // 优先复用持久化主题（同设备跨重启不变）；新设备从 catSeq 取未被占用的 topic
  String hsh = devMapHash(tid, family, route);
  String savedTopic = dmFind(hsh);
  if (!savedTopic.length()) {
    // 旧版 per-device key 迁移：读到值后删除旧 key（回收 NVS 条目），再存入分片
    String oldKey = String("d") + hsh;
    if (prefs.isKey(oldKey.c_str())) {
      savedTopic = prefs.getString(oldKey.c_str(), "");
      prefs.remove(oldKey.c_str());
      if (savedTopic.length()) dmPut(hsh, savedTopic);
    }
  }
  if (savedTopic.length()) {
    strncpy(d.topic, savedTopic.c_str(), sizeof(d.topic) - 1);
    d.topic[sizeof(d.topic) - 1] = 0;
    d.seq = -1;
  } else {
    // 注意：此时 devCount 已自增且 d 就是 devs[idx]；topicUsed 会遍历 devs[0..devCount-1]，
    // 若把候选主题直接写进 d.topic 会和自己相等导致死循环，所以先写临时缓冲再拷贝
    int grp = catGroupOf(cat);
    int seq, tries = 0;
    char cand[28];
    do {
      seq = catSeq[grp]++;
      makeTopic(cat, seq, cand, sizeof(cand));
    } while (topicUsed(cand) && ++tries < 512);
    strncpy(d.topic, cand, sizeof(d.topic) - 1);
    d.topic[sizeof(d.topic) - 1] = 0;
    d.seq = seq;
    dmPut(hsh, String(d.topic));
  }
  d.bri = 0xFF;
  d.active = true;
  d.lastMs = millis();
  noteTerminal(tid);   // 状态上报的终端也纳入总线模块清单
  Serial.print("发现设备 TID=");
  printTid(tid);
  Serial.printf(" fam=0x%02X route=%d -> %s\n", family, route, d.topic);
  if (mqtt.connected() && CATS[cat].writable) {
    mqtt.subscribe((String(d.topic) + "/set").c_str(), 0);
    mqtt.subscribe(d.topic, 0);
  }
  return idx;
}

// ==================== 5A-A5 帧构造与解析 ====================
uint8_t checksum5a(uint8_t cmd, const uint8_t* data, size_t dlen) {
  uint32_t s = cmd;
  for (size_t i = 0; i < dlen; i++) s += data[i];
  return (uint8_t)((0xFF - (s & 0xFF)) & 0xFF);
}

// 5A A5 | SEQ | LEN | CMD | DATA | CK | 5B B5
size_t buildFrame(uint8_t* out, uint8_t cmd, const uint8_t* data, size_t dlen) {
  size_t o = 0;
  out[o++] = 0x5A;
  out[o++] = 0xA5;
  out[o++] = 0x00;
  out[o++] = (uint8_t)(1 + dlen);
  out[o++] = cmd;
  if (dlen && data) memcpy(out + o, data, dlen);
  o += dlen;
  out[o++] = checksum5a(cmd, data, dlen);
  out[o++] = 0x5B;
  out[o++] = 0xB5;
  return o;
}

void sendFrame(uint8_t cmd, const uint8_t* data, size_t dlen) {
  if (!gwClient.connected()) return;
  uint8_t frame[96];
  size_t n = buildFrame(frame, cmd, data, dlen);
  if (n <= sizeof(frame)) gwClient.write(frame, n);
}

void sendAuthChallenge() {
  const uint8_t data[6] = {0x01, 0x02, 0x03, 0x04, 0x05, 0x06};
  sendFrame(0x02, data, 6);
}

void sendDiscovery(bool enable) {
  if (!haveCoord) return;
  uint8_t data[12] = {0};
  memcpy(data, coordId, 8);
  data[11] = enable ? 0x11 : 0x10;
  sendFrame(0xFE, data, 12);
  discoveryOpen = enable;
}

// CMD 0x05 登录 ACK，DATA=0x01；同时清零 RAM 表并触发约 30s RS-485 F0 扫线
void sendLoginOk() {
  const uint8_t data[1] = {0x01};
  sendFrame(0x05, data, 1);
}

// CMD 0x0A 绑定/激活终端：DATA = TID[8] | 00 00 | 01（等价 protocol.build_cmd0a_bind）
void sendCmd0aBind(const uint8_t* tid) {
  uint8_t data[11] = {0};
  memcpy(data, tid, 8);
  data[10] = 0x01;
  sendFrame(0x0A, data, 11);
}

void startDiscoverySweep() {
  if (!haveCoord) return;
  sendDiscovery(true);   // *0x200001C6 = 1
  sendLoginOk();         // 清零 RAM 表 + 启动 RS-485 F0 扫线
  delay(120);
  sendDiscovery(true);   // 幂等强化，防止 0x05 复位标志
  queueBindAllTerms();   // 扫线后重新激活所有已知终端
  discoveryOpen = true;
  lastSweepMs = millis();
  Serial.printf("总线扫线开始，已重新入队 %d 台已知终端\n", termCount);
}

// 心跳应答自适应（1.2.1/1.2.2）：
//   0 = 常规 CMD 0x16 + 0xE9
//   1 = ebrain CMD 0x06 空数据（校验和 F9，如 5A A5 00 01 06 F9 5B B5）
//   2 = 短 CMD 0x16（0xE9 即校验和，如 5A A5 00 01 16 E9 5B B5）
void sendHeartbeatAck() {
  uint8_t mode = GW.m_hbMode;
  uint8_t frame[12]; size_t n;
  if (mode == 1) {
    n = buildFrame(frame, 0x06, nullptr, 0);
  } else if (mode == 2) {
    n = buildFrame(frame, 0x16, nullptr, 0);
  } else {
    const uint8_t data[1] = {0xE9};
    n = buildFrame(frame, 0x16, data, 1);
  }
  if (n <= sizeof(frame)) gwClient.write(frame, n);
}
String hbKey(const uint8_t* cid) {
  char hx[17]; tidHex(cid, hx);
  String k = "hb" + String(hx).substring(0, 12);  // Preferences key <= 15 字符
  return k;
}
void saveHbMode(int gi) {
  if (!gws[gi].m_haveCoord) return;
  char v[2] = { (char)('0' + gws[gi].m_hbMode), 0 };
  prefs.putString(hbKey(gws[gi].m_coordId).c_str(), v);
}
uint8_t loadHbMode(const uint8_t* cid) {
  String v = prefs.getString(hbKey(cid).c_str(), "0");
  uint8_t m = (uint8_t)(v.length() ? v[0] - '0' : 0);
  return (m <= 2) ? m : 0;
}
// 登录后心跳停滞导致掉线（P9S 典型 ~113s 超时）：按 常规16 -> 短16 -> 06 轮换心跳应答
void noteEarlyDisconnect(int gi) {
  Gateway& g = gws[gi];
  if (!g.m_loginMs || !g.m_haveCoord) return;
  unsigned long sess = millis() - g.m_loginMs;
  unsigned long quiet = millis() - g.m_lastBeatMs;
  bool early = (sess < 180000UL && g.m_beats >= 1 && g.m_beats <= 5 && quiet < 90000UL);
  g.m_loginMs = 0; g.m_beats = 0;
  if (!early) { g.m_earlyFails = 0; return; }
  if (++g.m_earlyFails < 1) return;   // 首次心跳停滞掉线即切换模式，避免长时间间歇失灵
  g.m_earlyFails = 0;
  uint8_t old = g.m_hbMode;
  static const uint8_t NEXT_HB[3] = {2, 1, 0};   // 0常规16 -> 2短16 -> 1的06 -> 0
  g.m_hbMode = NEXT_HB[old % 3];
  saveHbMode(gi);   // 按 coord_id 持久化，避免每次重启重新试错
  Serial.printf("网关#%d 心跳应答自适应 mode %u -> %u (已保存)\n",
                gi + 1, (unsigned)old, (unsigned)g.m_hbMode);
}

// 通用 CMD 0x10（等价 protocol.build_cmd10_payload）
// data = 00 | TID[8] | 00 00 00 00 | sel | fam | retain[2] | route | payload[]
void sendCmd10(const uint8_t* tid, uint8_t sel, uint8_t fam, uint8_t route,
               const uint8_t* payload, size_t plen) {
  uint8_t data[40];
  size_t base = 18;
  if (base + plen > sizeof(data)) return;
  memset(data, 0, base);
  memcpy(data + 1, tid, 8);
  data[13] = sel;
  data[14] = fam;
  data[17] = route;
  if (plen && payload) memcpy(data + base, payload, plen);
  sendFrame(0x10, data, base + plen);
}

// 常用 4 字节 payload 简写（等价 build_cmd10_raw）
void sendRaw10(const uint8_t* tid, uint8_t fam, uint8_t route,
               uint8_t d18, uint8_t d19, uint8_t d20, uint8_t d21) {
  const uint8_t p[4] = {d18, d19, d20, d21};
  sendCmd10(tid, 0x10, fam, route, p, 4);
}

// ---------- 各品类指令 ----------
void cmdSwitch(const Dev& d, bool on) {
  sendRaw10(d.tid, 0x11, d.route, 0, 0, 0xF0, on ? 0xFF : 0x00);
}
bool isP4dcDev(const uint8_t* tid) {
  int ti = findTerm(tid);
  return (ti >= 0 && terms[ti].hw == 0x0018);   // HW_TYPE_P4DC
}
void cmdDimmer(const Dev& d, uint8_t bri) {
  // 1.2.0/1.2.1 实测：P4DC(0x0018) 关灯必须发 0x00；其它调光关灯用 0xFF
  uint8_t val = (bri == 0) ? (isP4dcDev(d.tid) ? 0x00 : 0xFF) : bri;
  sendRaw10(d.tid, 0x12, d.route, 0, 0, 0x00, val);
}
void cmdDimmerCct(const Dev& d, uint16_t kelvin) {
  uint8_t p[5] = {0, 0, 0xA4, (uint8_t)(kelvin >> 8), (uint8_t)(kelvin & 0xFF)};
  sendCmd10(d.tid, 0x10, 0x12, d.route, p, 5);
}
void cmdRgbwRgb(const Dev& d, uint8_t r, uint8_t g, uint8_t b) {
  sendRaw10(d.tid, 0x19, d.route, 0x00, r, g, b);
}
void cmdRgbwBri(const Dev& d, uint8_t bri) {
  sendRaw10(d.tid, 0x19, d.route, 0x03, 0, 0, bri);
}
void cmdRgbwCct(const Dev& d, uint16_t kelvin) {
  sendRaw10(d.tid, 0x19, d.route, 0x02, 0, (uint8_t)(kelvin >> 8), (uint8_t)(kelvin & 0xFF));
}
// RGBW 兼容控制：部分彩灯模块（实测 P8pro 下 0x0020 终端）只响应 op=0x00 的 RGB 帧，
// 对 op=0x03 亮度指令完全无回包。统一改用「基色×亮度」缩放后的 RGB 帧来调亮度/开关。
void cmdRgbwApply(int idx, uint8_t bri) {
  Dev& d = devs[idx];
  if (d.cr == 0 && d.cg == 0 && d.cb == 0) { d.cr = d.cg = d.cb = 255; }   // 默认白光
  if (bri > 100) bri = 100;
  uint8_t r = (uint8_t)((uint16_t)d.cr * bri / 100);
  uint8_t g = (uint8_t)((uint16_t)d.cg * bri / 100);
  uint8_t b = (uint8_t)((uint16_t)d.cb * bri / 100);
  sendRaw10(d.tid, 0x19, d.route, 0x00, r, g, b);
  d.pendR = r; d.pendG = g; d.pendB = b; d.pendRgb = true;
  d.bri = bri;
  if (bri > 0) d.lastBri = bri;
  d.power = (r || g || b) ? 1 : 0;
}
bool isCctCapable(const Dev& d) {
  int ti = findTerm(d.tid);
  return (ti >= 0 && terms[ti].hw == 0x0017);   // 仅双色温调光控制器支持 0xA4 色温
}
bool isDimmerHw(uint16_t hw) {
  return hw == 0x0009 || hw == 0x000E || hw == 0x000F || hw == 0x0017 || hw == 0x0018;
}
void cmdCurtain(const Dev& d, uint8_t val) {
  sendRaw10(d.tid, 0x21, d.route, 0, 0, 0x10, val);
}
void cmdCurtainTilt(const Dev& d, uint8_t tilt) {
  sendRaw10(d.tid, 0x21, d.route, 0, 0, 0x20, tilt);
}
void cmdAc(const Dev& d, uint8_t op, uint8_t val) {
  sendRaw10(d.tid, 0x15, d.route, 0, 0, op, val);
}
void cmdFloor(const Dev& d, uint8_t op, uint16_t val) {
  sendRaw10(d.tid, 0x16, d.route, 0, op, (uint8_t)(val >> 8), (uint8_t)(val & 0xFF));
}
void cmdFreshAir(const Dev& d, uint8_t op, uint16_t val) {
  sendRaw10(d.tid, 0x17, d.route, 0, op, (uint8_t)(val >> 8), (uint8_t)(val & 0xFF));
}
void cmdMusic(const Dev& d, uint8_t op, uint8_t val) {
  sendRaw10(d.tid, 0x18, d.route, 0, 0, op, val);
}
void cmdLock(const Dev& d, uint8_t action) {
  // 0=关锁, 1=开锁, 2=紧急开锁, 3=消警
  const uint8_t p[4] = {0, 0, (action == 3 ? 0x40 : 0x10), (action == 3 ? 0x01 : action)};
  sendCmd10(d.tid, 0x10, 0x22, d.route, p, 4);
}

// ============ 总线面板 / 墙开按键绑定（CMD 0x10 sel=0x0F fam=0x61） ============
// 对应 protocol.build_cmd10_panel_key_cmd / build_cmd10_panel_key_bind
#define PANEL_OP_BIND      0x01
#define PANEL_OP_UNBIND    0x02
#define PANEL_TYPE_SWITCH  0x10
#define PANEL_TYPE_HA_EVT  0x30

// 与 protocol.terminal_to_global_ch 一致：终端 hw/phy + 本地通道 -> 网关全局通道 1..254
int globalChFor(const uint8_t* tid, int ch) {
  int ti = findTerm(tid);
  if (ti < 0) return 0;
  uint16_t hw = terms[ti].hw;
  int phy = terms[ti].phy;
  if (!hw || phy < 1 || ch < 1) return 0;
  int g = 0;
  switch (hw) {
    case 0x000B: case 0x0005: if (phy <= 4  && ch <= 8) g = phy * 8 + ch;            break;
    case 0x0009:               if (phy <= 4  && ch <= 4) g = (0x14+phy)*4 + ch - 2;    break;
    case 0x001A: case 0x000A:  if (phy <= 32 && ch == 1) g = 0x1E + phy + 0x44;       break;
    case 0x001B: case 0x000C:  if (phy <= 4  && ch == 1) g = 0x3E + phy + 0x44;       break;
    case 0x000D:               if (phy <= 4  && ch <= 4) g = (0x42+phy)*4 + ch - 0x86;  break;
    case 0x000E:               if (phy <= 4  && ch <= 8) g = (0x46+phy)*8 + ch - 0x1A2; break;
    case 0x0007:               if (phy <= 24 && ch <= 3) g = (0x61+phy)*3 + ch - 0x70; break;
    default: return 0;
  }
  return (g >= 1 && g <= 254) ? g : 0;
}

// DATA(23B) = 00 + TID[8] + 00 00 00 00 + 0F 61 00 00 + op/type/arg1/arg2/key/gesture
void sendPanelKeyCmd(const uint8_t* tid, uint8_t op, uint8_t type,
                     uint8_t arg1, uint8_t arg2, uint8_t key, uint8_t gesture) {
  uint8_t data[23] = {0};
  memcpy(data + 1, tid, 8);
  data[13] = 0x0F; data[14] = 0x61; data[15] = 0x00; data[16] = 0x00;
  data[17] = op;   data[18] = type; data[19] = arg1; data[20] = arg2;
  data[21] = key;  data[22] = gesture;
  sendFrame(0x10, data, 23);
}

// 网关 flash 绑定表回执（CMD 0x90 sub=0x1F fam=0x61）收集
#define MAX_BINDS 40
struct PanelBind {
  uint8_t tid[8];
  uint8_t key, gesture, type, arg1, arg2;
};
static PanelBind binds[MAX_BINDS];
static int bindCount = 0;
static char lastBindMsg[160] = "";
static unsigned long lastBindMsgMs = 0;

// 学习绑定会话（30 秒窗口）：结束时生成成功/失败消息，网页轮询后弹出通知
#define LEARN_WINDOW_MS 30000UL
static bool          lrnActive = false;
static uint8_t       lrnRes = 0;          // 0=无 1=进行中 2=成功 3=失败
static uint32_t      lrnSeq = 0;          // 每次启动/出结果自增，网页据此只弹一次通知
static unsigned long lrnStartMs = 0, lrnEndMs = 0;
static int           lrnGw = 0;
static char          lrnTarget[48] = "";
static char          lrnMsg[160] = "";

const char* gestureCn(uint8_t g) {
  switch (g) {
    case 1: return "单击";
    case 2: return "双击";
    case 3: return "三击";
    case 4: return "四击";
    case 0xF0: return "长按";
    default: return "";
  }
}

void startLearnBind(int gi, const uint8_t* tid, uint8_t ch, const char* name) {
  curGw = gi;
  sendPanelKeyCmd(tid, PANEL_OP_BIND, PANEL_TYPE_SWITCH, ch, 0, 0, 0);
  lrnActive  = true;
  lrnRes     = 1;
  lrnSeq++;
  lrnStartMs = millis();
  lrnEndMs   = lrnStartMs + LEARN_WINDOW_MS;
  lrnGw      = gi;
  snprintf(lrnTarget, sizeof(lrnTarget), "%s", name && name[0] ? name : "目标灯");
  snprintf(lrnMsg, sizeof(lrnMsg),
           "学习绑定进行中：%s（CH%d），请在 30 秒内到现场按一下墙开/面板按键",
           lrnTarget, (int)ch);
  snprintf(lastBindMsg, sizeof(lastBindMsg), "%s", lrnMsg);
  lastBindMsgMs = millis();
  Serial.println(lrnMsg);
}

void failLearnBind(const char* why) {
  lrnActive = false;
  lrnRes    = 3;
  lrnSeq++;
  snprintf(lrnMsg, sizeof(lrnMsg), "%s", why);
  snprintf(lastBindMsg, sizeof(lastBindMsg), "%s", why);
  lastBindMsgMs = millis();
  Serial.println(lrnMsg);
}

void learnTick() {
  if (!lrnActive) return;
  unsigned long now = millis();
  bool gwOk = (lrnGw >= 0 && lrnGw < gwCount &&
               gws[lrnGw].client.connected() && gws[lrnGw].m_loggedIn);
  if (!gwOk && now - lrnStartMs > 3000UL) {
    failLearnBind("绑定失败：网关连接断开，未完成绑定，请检查网关后重试");
    return;
  }
  if ((long)(now - lrnEndMs) >= 0) {
    failLearnBind("绑定失败：30 秒内没有检测到墙开/面板按键，请重试");
  }
}

void notePanelBind(const uint8_t* tid, uint8_t op, uint8_t type,
                   uint8_t arg1, uint8_t arg2, uint8_t key, uint8_t gesture) {
  int found = -1;
  for (int i = 0; i < bindCount; i++)
    if (memcmp(binds[i].tid, tid, 8) == 0 && binds[i].key == key &&
        binds[i].gesture == gesture) { found = i; break; }
  if (op == PANEL_OP_UNBIND) {
    if (found >= 0) { binds[found] = binds[--bindCount]; }
    snprintf(lastBindMsg, sizeof(lastBindMsg), "已解绑 键%d 手势0x%02X", key, gesture);
  } else if (op == PANEL_OP_BIND && key >= 1 && key <= 10) {
    if (found < 0) {
      if (bindCount >= MAX_BINDS) return;
      found = bindCount++;
      memset(&binds[found], 0, sizeof(binds[found]));
      memcpy(binds[found].tid, tid, 8);
    }
    binds[found].key = key; binds[found].gesture = gesture; binds[found].type = type;
    binds[found].arg1 = arg1; binds[found].arg2 = arg2;
    char hx[17]; tidHex(tid, hx);
    if (lrnActive) {          // 30 秒学习窗口内收到绑定回执 -> 绑定成功通知
      lrnActive = false;
      lrnRes = 2;
      lrnSeq++;
      snprintf(lrnMsg, sizeof(lrnMsg),
               "绑定成功：%s 已绑定到面板 %s 键%d（%s），全局通道 %d",
               lrnTarget[0] ? lrnTarget : "目标灯", hx, (int)key,
               gestureCn(gesture), (int)arg1);
      snprintf(lastBindMsg, sizeof(lastBindMsg), "%s", lrnMsg);
    } else {
      snprintf(lastBindMsg, sizeof(lastBindMsg),
               "已绑定 键%d 手势0x%02X(%s) 类型0x%02X 全局通道%d",
               key, gesture, gestureCn(gesture), type, arg1);
    }
  } else return;
  lastBindMsgMs = millis();
  Serial.print("面板绑定回执 TID="); printTid(tid);
  Serial.printf(" -> %s\n", lastBindMsg);
}

// ---------- 巴法云消息 -> ThinkHome 指令 ----------
int splitFields(const String& msg, String out[], int maxN) {
  int n = 0;
  int start = 0;
  while (n < maxN) {
    int p = msg.indexOf('#', start);
    out[n++] = (p < 0) ? msg.substring(start) : msg.substring(start, p);
    if (p < 0) break;
    start = p + 1;
  }
  return n;
}

int parseIntField(const String& s, int defVal) {
  int v = s.toInt();
  return (s.length() > 0 && (isDigit(s[0]) || s[0] == '-')) ? v : defVal;
}

void handleDeviceCommand(int idx, const String& msg) {
  curGw = devs[idx].gw;                 // 多网关：指令发到该设备所属网关
  Dev& d = devs[idx];
  String f[8];
  int n = splitFields(msg, f, 8);
  bool on  = (f[0] == "on");
  bool off = (f[0] == "off");
  bool pause = (f[0] == "pause");
  if (!on && !off && !pause && f[0] != "vol" && f[0] != "set") return;
  Serial.printf("MQTT %s = %s -> gw#%d %s\n", d.topic, msg.c_str(),
                 devs[idx].gw + 1, gws[devs[idx].gw].ip.c_str());
  Serial.print("  CMD0x10 TID="); printTid(d.tid);
  Serial.printf(" fam=0x%02X route=%d\n", d.family, d.route);

  switch (d.family) {
    case 0x11:  // 开关 / 继电器
      if (on || off) {
        cmdSwitch(d, on);
        armSwitchAck(idx, on);   // 1 秒内未收到状态回报则自动补发一次
      }
      break;
    case 0x12:  // 调光 / 双色温（仅 0x0017 支持色温，其它调光模块发 0xA4 会被误当亮度）
      if (off) {
        cmdDimmer(d, 0);
        d.power = 0;
      } else {
        uint8_t bri = (n >= 2 && f[1].length() > 0)
                        ? (uint8_t)constrain(parseIntField(f[1], 100), 0, 100) : 100;
        cmdDimmer(d, bri);
        d.power = 1; d.bri = bri;
        if (n >= 3 && f[2].length() > 0 && isCctCapable(d)) {
          uint16_t cct = (uint16_t)constrain(parseIntField(f[2], 4000), 2000, 7000);
          cmdDimmerCct(d, cct);
          d.cct = cct;
        }
      }
      publishDevState(idx, false);   // 先本地生效（/api/dev 立即可读），后续 0x90 回报再校准
      break;
    case 0x19:  // RGBW 灯带：亮度用 RGB 等比缩放实现（op=0x00），兼容只认 RGB 帧的模块
      if (off) {
        cmdRgbwApply(idx, 0);
      } else if (n >= 3 && f[2].length() > 0) {
        long code = parseIntField(f[2], -1);
        uint8_t bri = (uint8_t)constrain(parseIntField(f[1], 100), 0, 100);
        if (code >= 2000 && code <= 7000) {          // on#亮度#色温(K)：白光谱 + 0x02 色温
          d.cr = d.cg = d.cb = 255;
          cmdRgbwApply(idx, bri);
          cmdRgbwCct(d, (uint16_t)code);
          d.cct = (uint16_t)code;
        } else if (code >= 0 && code <= 0xFFFFFF) {  // on#亮度#RGB十进制
          d.cr = (uint8_t)((code >> 16) & 0xFF);
          d.cg = (uint8_t)((code >> 8) & 0xFF);
          d.cb = (uint8_t)(code & 0xFF);
          cmdRgbwApply(idx, bri);
        }
      } else if (n >= 2 && f[1].length() > 0) {
        cmdRgbwApply(idx, (uint8_t)constrain(parseIntField(f[1], 100), 0, 100));
      } else {
        cmdRgbwApply(idx, d.lastBri ? d.lastBri : 100);
      }
      publishDevState(idx, false);
      break;
    case 0x21:  // 窗帘 / 百叶（网关无 0x90 回包，必须本地先更新位置，否则页面会弹回旧值）
      if (on) {
        if (n >= 2 && f[1].length() > 0) {          // on#百分比
          d.pos = (uint8_t)constrain(parseIntField(f[1], 100), 0, 100);
          cmdCurtain(d, d.pos);
          d.power = 1;
        } else {
          cmdCurtain(d, 0xF2);                      // 全部打开
          d.pos = 0xF2; d.power = 1;
        }
      } else if (off) {
        cmdCurtain(d, 0xF0);                        // 全部关闭
        d.pos = 0xF0; d.power = 0;
      } else if (pause) {
        cmdCurtain(d, 0xF1);                        // 暂停
        d.pos = 0xF1;
      }
      publishDevState(idx, false);
      break;
    case 0x15: { // 中央空调：on/off 开关；on#模式#温度#风速#摆风；set#... 仅调参不改开关
      if (on || off) { cmdAc(d, 0x10, on ? 1 : 0); d.power = on ? 1 : 0; }
      if (off) { publishDevState(idx, false); break; }
      // 固定 5 段状态串中未学到的参数用 0 占位，0 表示“不发送该参数”
      if (n >= 2 && f[1].length() > 0) {
        int v = parseIntField(f[1], 0);
        if (v >= 1 && v <= 6) { cmdAc(d, 0x20, (uint8_t)v); d.mode = (uint8_t)v; }
      }
      if (n >= 3 && f[2].length() > 0) {
        int v = parseIntField(f[2], 0);
        if (v >= 16 && v <= 32) { cmdAc(d, 0x40, (uint8_t)v); d.tmpC = (uint8_t)v; }
      }
      if (n >= 4 && f[3].length() > 0) {
        int v = parseIntField(f[3], 0);
        if (v >= 0 && v <= 5) { cmdAc(d, 0x30, (uint8_t)v); d.fan = (uint8_t)v; }
      }
      if (n >= 5 && f[4].length() > 0) {
        int v = parseIntField(f[4], 0);
        if (v >= 0 && v <= 10) { cmdAc(d, 0x50, (uint8_t)v); d.swing = (uint8_t)v; }
      }
      publishDevState(idx, false);
      break;
    }
    case 0x16:  // 中央地暖（注意：power 0=开, 1=关；温度 val = 摄氏度*10）
      cmdFloor(d, 0x04, on ? 0 : 1);
      if (on && n >= 2 && f[1].length() > 0)
        cmdFloor(d, 0x06, (uint16_t)constrain(parseIntField(f[1], 20) * 10, 50, 350));
      break;
    case 0x17:  // 中央新风
      cmdFreshAir(d, 0x10, on ? 1 : 0);
      if (on && n >= 2 && f[1].length() > 0)
        cmdFreshAir(d, 0x30, (uint16_t)constrain(parseIntField(f[1], 2), 0, 5));
      break;
    case 0x18:  // 背景音乐
      cmdMusic(d, 0x10, on ? 1 : 0);
      if (f[0] == "vol" && n >= 2) cmdMusic(d, 0x30, (uint8_t)constrain(parseIntField(f[1], 0), 0, 100));
      else if (on && n >= 2 && f[1].length() > 0)
        cmdMusic(d, 0x30, (uint8_t)constrain(parseIntField(f[1], 30), 0, 100));
      break;
    case 0x22:  // 有线电锁：on=开锁(1), off=关锁(0)
      cmdLock(d, on ? 1 : 0);
      break;
    default:
      break;
  }
}

// ---------- 状态组装并发布到巴法云裸主题（带变更检测） ----------
static char lastPublished[MAX_DEVS][40];

// 删除某终端的全部设备通道：压缩 devs 与 lastPublished，并取消巴法云订阅
void removeDevsByTid(const uint8_t* tid) {
  int w = 0;
  for (int r = 0; r < devCount; r++) {
    if (memcmp(devs[r].tid, tid, 8) == 0) {
      if (mqtt.connected() && CATS[devs[r].cat].writable) {
        mqtt.unsubscribe((String(devs[r].topic) + "/set").c_str());
        mqtt.unsubscribe(devs[r].topic);
      }
      continue;
    }
    if (w != r) {
      devs[w] = devs[r];
      memcpy(lastPublished[w], lastPublished[r], sizeof(lastPublished[w]));
    }
    w++;
  }
  if (w != devCount) Serial.printf("移除终端对应 %d 个设备通道\n", devCount - w);
  devCount = w;
}

// 按主题删除单个设备（删除离线设备用），并修正命令队列/开关确认里受影响的索引
void removeDevByTopic(const char* topic) {
  for (int r = 0; r < devCount; r++) {
    if (strcmp(devs[r].topic, topic) != 0) continue;
    if (mqtt.connected() && CATS[devs[r].cat].writable) {
      mqtt.unsubscribe((String(devs[r].topic) + "/set").c_str());
      mqtt.unsubscribe(devs[r].topic);
    }
    for (int q = r; q + 1 < devCount; q++) {
      devs[q] = devs[q + 1];
      memcpy(lastPublished[q], lastPublished[q + 1], sizeof(lastPublished[q]));
    }
    devCount--;
    if (pendSw.active) {
      if (pendSw.idx == r) pendSw.active = false;
      else if (pendSw.idx > r) pendSw.idx--;
    }
    for (int q = cmdQHead; q != cmdQTail; q = (q + 1) % MAX_CMDQ) {
      if (cmdQ[q].idx == r) { cmdQ[q].idx = -1; cmdQ[q].at = millis() - 20000UL; }  // 立即作废
      else if (cmdQ[q].idx > r) cmdQ[q].idx--;
    }
    return;
  }
}

// 非调光硬件（如 P8pro 下未知多功能终端 0x0020）冒报的 fam 0x12 通道：终端型号确认后清掉
void pruneDimmerDevs(const uint8_t* tid) {
  int w = 0;
  for (int r = 0; r < devCount; r++) {
    if (devs[r].family == 0x12 && memcmp(devs[r].tid, tid, 8) == 0) continue;
    if (w != r) {
      devs[w] = devs[r];
      memcpy(lastPublished[w], lastPublished[r], sizeof(lastPublished[w]));
    }
    w++;
  }
  if (w != devCount) {
    Serial.printf("移除冒报调光通道 %d 个（非调光终端）\n", devCount - w);
    devCount = w;
  }
}

void publishDevState(int idx, bool force) {
  Dev& d = devs[idx];
  String s;
  switch (d.family) {
    case 0x11:
    case 0x22:
      s = d.power ? "on" : "off";
      break;
    case 0x12:
      if (!d.power) s = "off";
      else if (d.cct >= 2000 && d.cct <= 7000)
        s = "on#" + String(d.bri == 0xFF ? 100 : d.bri) + "#" + String(d.cct);
      else s = "on#" + String(d.bri == 0xFF ? 100 : d.bri);
      break;
    case 0x19: {
      if (!d.power) s = "off";
      else {
        uint32_t rgb = ((uint32_t)d.cr << 16) | ((uint32_t)d.cg << 8) | d.cb;
        s = "on#" + String(d.bri == 0xFF ? 100 : d.bri) + "#" + String(rgb);
      }
      break;
    }
    case 0x21:
      if (d.pos == 0xF1) s = "pause";
      else if (d.pos == 0xF0 || d.pos == 0) s = "off";
      else if (d.pos == 0xF2 || d.pos == 100) s = "on";
      else s = "on#" + String(d.pos);
      break;
    case 0x15: {
      // 固定 5 段 on#模式#温度#风速#摆风，未学到的字段用 0 占位，避免前端解析错位
      char buf[40];
      if (!d.power) s = "off";
      else {
        snprintf(buf, sizeof(buf), "on#%u#%u#%u#%u",
                 (unsigned)d.mode, (unsigned)d.tmpC, (unsigned)d.fan, (unsigned)d.swing);
        s = buf;
      }
      break;
    }
    case 0x16:
      if (!d.power) s = "off";
      else s = d.tmpC ? ("on#" + String(d.tmpC)) : "on";
      break;
    case 0x17:
      if (!d.power) s = "off";
      else s = d.fan ? ("on#" + String(d.fan)) : "on";
      break;
    case 0x18:
      if (!d.power) s = "off";
      else s = (d.vol <= 100) ? ("on#" + String(d.vol)) : "on";
      break;
    case 0x61: {  // 1.2.0 PANEL_GESTURE_SEMANTIC: 1单击 2双击 3三击 4四击 0xF0长按
      static const char* GEST[] = {"", "single", "double", "triple", "quad"};
      const char* g = (d.gesture >= 1 && d.gesture <= 4) ? GEST[d.gesture]
                    : (d.gesture == 0xF0 ? "long" : "press");
      s = String("on#") + g;
      break;
    }
    case 0x62:  // K8pro/墙开联动反馈：on#键值 / off
      if (!d.power) s = "off";
      else s = d.vol ? ("on#" + String(d.vol)) : "on";
      break;
    case 0x39: {  // 用电量固定 4 段：累计电量kWh#实时功率W#电压V#电流A
      char buf[64];
      snprintf(buf, sizeof(buf), "on#%u.%03u#%u.%u#%u.%u#%u.%02u",
               (unsigned)(d.energyMWh / 1000), (unsigned)(d.energyMWh % 1000),
               (unsigned)(d.powerW10 / 10), (unsigned)(d.powerW10 % 10),
               (unsigned)(d.volt10 / 10), (unsigned)(d.volt10 % 10),
               (unsigned)(d.amp100 / 100), (unsigned)(d.amp100 % 100));
      s = buf;
      break;
    }
    default:
      s = d.power ? "on" : "off";   // 只读传感器/遥控器：收到上报即视为在线
      break;
  }
  checkSwitchAck(idx, devs[idx].power);   // 开关状态回报：撤销补发重传
  if (!force && strcmp(lastPublished[idx], s.c_str()) == 0) return;
  strncpy(lastPublished[idx], s.c_str(), sizeof(lastPublished[idx]) - 1);
  lastPublished[idx][sizeof(lastPublished[idx]) - 1] = 0;
  invalidateStateCache();
  Serial.printf("RX -> %s = %s\n", d.topic, s.c_str());
  // 巴法云规范：设备状态上报发布到 <topic>/up，只更新云端数据、不向订阅者推送。
  // 若直接发布到裸主题，状态会被当成控制指令推给其他订阅者（且自己订阅裸主题会收到回声）。
  if (mqtt.connected()) mqtt.publish((String(d.topic) + "/up").c_str(), s.c_str(), false);
}

// CMD 0x90 状态上报通用解析：
// d[0..7]=TID, d[11]=sub, d[12]=family, body=d+13:
//   body[0..1]=retain, body[2]=route, attr=body+3, len(attr)=len-16
// 注意：op 在不同品类中的偏移不同，严格按 protocol.py 各分支取值。
// 注意：len = 帧 LEN 字节 = data_len + 1，故 attr 长度 = len - 17
void handleStatusFrame(const uint8_t* d, size_t len) {
  if (len < 17) return;
  uint8_t sub = d[11], family = d[12];
  // CMD 0x90 sub=0x1F 为面板绑定/LED/显示回执，不是设备状态
  if (sub == 0x1F) {
    // 面板绑定 / 解绑 / 学习回执：body[1]=0x00(KEY)，
    // body[2..7]=op/type/arg1/arg2/key_num/gesture（对应 protocol.py L2275）
    if (family == 0x61 && len >= 22 && d[13] == 0x00 && d[14] == 0x00) {
      notePanelBind(d, d[15], d[16], d[17], d[18], d[19], d[20]);
    } else if (family == 0x61 || family == 0x62 || family == 0x64) {
      Serial.print("面板配置回执 TID=");
      printTid(d);
      Serial.printf(" fam=0x%02X\n", family);
    }
    return;
  }
  if (sub != 0x11 && sub != 0x21 && sub != 0x81) {
    if (sub == 0x01 || sub == 0x91 || sub == 0x10 || sub == 0x20)
      Serial.printf("网关#%d 0x90 未处理 sub=0x%02X fam=0x%02X len=%u\n",
                    curGw + 1, sub, family, (unsigned)len);
    return;
  }
  // 0x91 系统设置 / 0x92 场景编程是配置与只读查询回执，不是可展示的设备状态；
  // 0x39 电表仅接受合法计量上报（下方 case 0x39 严格过滤告警/配置帧）。
  if (family == 0x91 || family == 0x92) return;
  if (catOfFamily(family) < 0) return;
  // 调光只接受已知调光硬件：P8pro 的未知多功能终端(0x0020)也会冒报 fam 0x12（route 2/4），
  // 会把 4 路 P4DC 调光显示成 6 路
  if (family == 0x12) {
    int ti = findTerm(d);
    if (ti >= 0 && terms[ti].hw != 0 && !isDimmerHw(terms[ti].hw)) return;
  }
  const uint8_t* body = d + 13;
  // 面板按键事件（0x61/0x62/0x41/0x51）与电表（retain 高 4 位可为扩展宽度）不要求 retain=0
  if (!isEventFamily(family) && family != 0x39 && (body[0] != 0x00 || body[1] != 0x00)) {
    if (termCount < 96) Serial.printf("网关#%d 0x90 非即时上报 fam=0x%02X retain=%02X%02X\n",
                    curGw + 1, family, body[0], body[1]);
    return;
  }
  uint8_t route = body[2];
  if (route < 1 || route > 64) {
    Serial.printf("网关#%d 0x90 route 越界 fam=0x%02X route=%u\n",
                  curGw + 1, family, (unsigned)route);
    return;
  }
  const uint8_t* attr = body + 3;
  size_t alen = len - 17;   // = data_len - 16

  // 总线面板 / 墙开 / 红外遥控按键事件（即时上报，不做变更去重）
  if (isEventFamily(family)) {
    if (alen < 3) return;
    int idx = findOrRegisterDev(d, family, route);
    if (idx < 0) return;
    Dev& dv = devs[idx];
    dv.lastMs = millis();
    if (family == 0x61 || family == 0x64) {
      if (alen < 4) return;
      dv.power = 1;
      dv.gesture = attr[3];  // 1单击 2双击 3三击 4四击 0xF0长按（1.2.0 语义）
    } else if (family == 0x62) {
      dv.power = (attr[3] != 0) ? 1 : 0;
      dv.vol = attr[3];
    } else {  // 0x41 / 0x51 / 0x71：attr[2]==1 表示触发成功
      dv.power = (attr[2] == 1) ? 1 : 0;
    }
    publishDevState(idx, true);
    return;
  }

  if (alen < 4) return;
  // 0x39 先严格校验再注册，避免配置/查询回执产生空状态的「电表」卡片
  if (family == 0x39) {
    uint16_t retain = ((uint16_t)body[0] << 8) | body[1];
    uint8_t metric = attr[0];
    size_t width = ((retain & 0xF0) == 0x10) ? 9 : 5;
    if (alen != width && !(retain == 0 && alen == 4)) return;
    bool scaled = (metric == 0x01 || metric == 0x03 || metric == 0x04 ||
                   metric == 0x05 || metric == 0x06 || metric == 0x07 ||
                   metric == 0x08 || metric == 0x20);
    if (metric != 0x02 && !(scaled && alen >= 5 && ((attr[1] >> 4) & 0x0F) <= 9)) return;
  }

  int idx = findOrRegisterDev(d, family, route);
  if (idx < 0) return;
  Dev& dv = devs[idx];
  dv.lastMs = millis();

  switch (family) {
    case 0x11: {  // 开关：attr[0..1]=00 00, op=attr[2], val=attr[3]
      if (alen != 4 || attr[0] != 0x00 || attr[1] != 0x00) return;
      uint8_t op = attr[2], v1 = attr[3];
      if ((op != 0x00 && op != 0xF0) || (v1 != 0x00 && v1 != 0xFF)) return;
      dv.power = (v1 == 0xFF) ? 1 : 0;
      break;
    }
    case 0x12: {  // 调光：op=attr[2], val=attr[3]；CCT 2B=attr[3..4]
      uint8_t op = attr[2], v1 = attr[3];
      if (op == 0x00) {
        if (v1 == 0xFF || v1 == 0x00) dv.power = 0;
        else { dv.power = 1; dv.bri = (v1 <= 100) ? v1 : 100; }
      } else if (op == 0xA4 && alen >= 5) {
        dv.cct = (uint16_t)(((uint16_t)attr[3] << 8) | attr[4]);
      } else return;
      break;
    }
    case 0x19: {  // RGBW：op=attr[0], val=attr[3]；CCT 2B=(attr[2]<<8)|attr[3]
      uint8_t op = attr[0], v1 = attr[3];
      if (op == 0x03) {
        if (v1 == 0xFF || v1 == 0x00) dv.power = 0;
        else { dv.power = 1; dv.bri = (v1 <= 100) ? v1 : 100; }
      } else if (op == 0x02 || op == 0xA0) {
        dv.cct = (uint16_t)(((uint16_t)attr[2] << 8) | attr[3]);
      } else if (op == 0x00) {
        uint8_t r = attr[1], g = attr[2], b = attr[3];
        if (dv.pendRgb && r == dv.pendR && g == dv.pendG && b == dv.pendB) {
          // 自己下发的缩放 RGB 回包：保留基色与亮度，只确认开关状态
          dv.pendRgb = false;
          dv.power = (r || g || b) ? 1 : 0;
        } else {
          dv.pendRgb = false;
          if (r || g || b) { dv.cr = r; dv.cg = g; dv.cb = b; dv.power = 1; }
          else dv.power = 0;
        }
      } else return;
      break;
    }
    case 0x21: {  // 窗帘：op=attr[2], val=attr[3]
      uint8_t op = attr[2], v1 = attr[3];
      if (op == 0x10) { dv.pos = v1; dv.power = (v1 != 0xF0 && v1 != 0x00) ? 1 : 0; }
      else if (op == 0x20) dv.tilt = v1;
      else if (op == 0x01) dv.power = (v1 != 0) ? 1 : 0;
      else return;
      break;
    }
    case 0x15: {  // 中央空调：op=attr[2], val=attr[3]
      uint8_t op = attr[2], v1 = attr[3];
      if (op == 0x10) dv.power = (v1 != 0) ? 1 : 0;
      else if (op == 0x20 && v1 >= 1 && v1 <= 6) dv.mode = v1;
      else if (op == 0x40 && v1 >= 16 && v1 <= 32) dv.tmpC = v1;
      else if (op == 0x30 && v1 <= 10) dv.fan = v1;
      else if (op == 0x50 && v1 <= 10) dv.swing = v1;
      else return;
      break;
    }
    case 0x16: {  // 中央地暖：op=attr[1], val16=(attr[2]<<8)|attr[3]
      uint8_t op = attr[1];
      uint16_t v16 = (uint16_t)(((uint16_t)attr[2] << 8) | attr[3]);
      if (op == 0x04) dv.power = (v16 == 0) ? 1 : 0;
      else if (op == 0x06) { dv.tmpC = (uint8_t)(v16 / 10); if (dv.tmpC) dv.power = 1; }
      else return;
      break;
    }
    case 0x17: {  // 中央新风：op=attr[1], val16=(attr[2]<<8)|attr[3]
      uint8_t op = attr[1];
      uint16_t v16 = (uint16_t)(((uint16_t)attr[2] << 8) | attr[3]);
      if (op == 0x10) dv.power = (v16 != 0) ? 1 : 0;
      else if (op == 0x30 && v16 <= 5) dv.fan = (uint8_t)v16;
      else return;
      break;
    }
    case 0x18: {  // 背景音乐：op=attr[2], val=attr[3]
      uint8_t op = attr[2], v1 = attr[3];
      if (op == 0x10) dv.power = (v1 != 0) ? 1 : 0;
      else if (op == 0x30 && v1 <= 100) dv.vol = v1;
      else return;
      break;
    }
    case 0x22: {  // 有线电锁：op=attr[2], val=attr[3]
      uint8_t op = attr[2], v1 = attr[3];
      if (op == 0x10) dv.power = (v1 == 1) ? 1 : 0;
      else return;
      break;
    }
    case 0x31:    // 安防：op=attr[2], val=attr[3]
      if (attr[0] != 0x00 || attr[1] != 0x00) return;
      dv.power = 1;
      break;
    case 0x39: {  // P9 电表：0x01功率 0x02累计电量 0x03电压 0x04电流 0x05频率...
      uint16_t retain = ((uint16_t)body[0] << 8) | body[1];
      uint8_t metric = attr[0];
      size_t width = ((retain & 0xF0) == 0x10) ? 9 : 5;
      bool legacy = (retain == 0 && alen == 4);
      if (alen != width && !legacy) return;
      bool scaled = (metric == 0x01 || metric == 0x03 || metric == 0x04 ||
                     metric == 0x05 || metric == 0x06 || metric == 0x07 ||
                     metric == 0x08 || metric == 0x20);
      if (metric != 0x02 && !scaled) return;   // 过滤阀门/告警/保护/状态等配置帧
      if (metric == 0x02) {
        size_t pos = (alen >= 9) ? 5 : 1;
        if (pos + 4 > alen) return;
        uint32_t raw = ((uint32_t)attr[pos] << 24) | ((uint32_t)attr[pos + 1] << 16) |
                       ((uint32_t)attr[pos + 2] << 8)  | (uint32_t)attr[pos + 3];
        // retain 低 4 位=1：raw/1000 kWh；否则 raw/100 kWh；统一存 0.001 kWh
        dv.energyMWh = ((retain & 0x0F) == 1) ? raw : raw * 10;
      } else {
        if (alen < 5) return;
        uint8_t scale = (attr[1] >> 4) & 0x0F;
        if (scale > 9) return;
        uint32_t raw = ((uint32_t)attr[2] << 16) | ((uint32_t)attr[3] << 8) | attr[4];
        uint32_t div = 1;
        for (uint8_t k = 0; k < scale; k++) div *= 10;
        double val = (double)raw / (double)div;
        if (metric == 0x01) dv.powerW10 = (uint32_t)(val * 10 + 0.5);
        else if (metric == 0x03) dv.volt10 = (uint16_t)(val * 10 + 0.5);
        else if (metric == 0x04) dv.amp100 = (uint16_t)(val * 100 + 0.5);
      }
      dv.power = 1;
      Serial.printf("网关#%d 电表 TID=", curGw + 1);
      printTid(dv.tid);
      Serial.printf(" route=%u metric=0x%02X retain=%04X energy=%u.%03ukWh power=%u.%uW volt=%u.%uV\n",
                    (unsigned)route, (unsigned)metric, (unsigned)retain,
                    (unsigned)(dv.energyMWh / 1000), (unsigned)(dv.energyMWh % 1000),
                    (unsigned)(dv.powerW10 / 10), (unsigned)(dv.powerW10 % 10),
                    (unsigned)(dv.volt10 / 10), (unsigned)(dv.volt10 % 10));
      break;
    }
    default:      // 0x32 环境传感器：数值编码复杂，仅上报在线状态
      dv.power = 1;
      break;
  }
  publishDevState(idx, false);
}

// ===== 原始帧抓取（诊断：未知型号面板/按键上报，GET /api/raw）=====
#define CAP_N 96
#define CAP_BYTES 44
struct CapRec { uint32_t ms; uint16_t dlen; uint8_t gw; uint8_t cmd; uint8_t data[CAP_BYTES]; };
static CapRec capRing[CAP_N];
static uint8_t capHead = 0, capCount = 0;

void capFrame(uint8_t cmd, const uint8_t* d, size_t dlen) {
  // 只记录非心跳/认证/发现类帧，避免心跳把环形缓冲冲掉
  if (cmd == 0x03 || cmd == 0x04 || cmd == 0x05 || cmd == 0x06 ||
      cmd == 0x16 || cmd == 0x07 || cmd == 0x09) return;
  // 过滤电表轮询 / 系统配置等高频噪声，保留面板按键与未知家族帧（含窗帘 0x21 便于诊断）
  if (cmd == 0x90 && dlen >= 13) {
    uint8_t fam = d[12];
    if (fam == 0x39 || fam == 0x91 || fam == 0x92) return;
  }
  CapRec& r = capRing[capHead];
  r.ms = millis(); r.gw = (uint8_t)curGw; r.cmd = cmd;
  size_t n = dlen > CAP_BYTES ? CAP_BYTES : dlen;
  r.dlen = (uint16_t)n;
  if (n) memcpy(r.data, d, n);
  capHead = (uint8_t)((capHead + 1) % CAP_N);
  if (capCount < CAP_N) capCount++;
}

void webRaw() {
  if (web.hasArg("clear")) { capCount = 0; capHead = 0; }
  String j = "{\"n\":" + String((int)capCount) + ",\"cap\":[";
  int start = ((int)capHead - (int)capCount + CAP_N) % CAP_N;
  for (int i = 0; i < (int)capCount; i++) {
    CapRec& r = capRing[(start + i) % CAP_N];
    if (i) j += ",";
    j += "{\"ms\":" + String((unsigned long)r.ms) + ",\"gw\":" + String((int)r.gw) +
         ",\"cmd\":" + String((int)r.cmd) + ",\"hex\":\"";
    for (int k = 0; k < (int)r.dlen; k++) {
      char h[3]; snprintf(h, sizeof(h), "%02X", r.data[k]); j += h;
    }
    j += "\"}";
  }
  j += "]}";
  web.send(200, "application/json; charset=utf-8", j);
}

void handleFrame(uint8_t seq, uint8_t len, uint8_t cmd, const uint8_t* d) {
  capFrame(cmd, d, len > 0 ? (size_t)(len - 1) : 0);
  (void)seq;
  if (cmd == 0x03 && len >= 9) {
    bool reauth = loggedIn && GW.m_beats > 0;   // 同一 TCP 会话内网关周期性重认证（非首次登录）
    memcpy(coordId, d, 8);
    haveCoord = true;
    if (reauth) {
      // P8/P9 网关每隔几分钟会在同一连接上重发认证；若回 0x05 会清 RAM 表并触发 35 秒
      // 全总线 F0 扫线，导致用户点开关被吞或延迟数秒。这里只幂等重绑已知终端。
      GW.m_reauths++;
      sendDiscovery(true);
      queueBindAllTerms();
      GW.m_lastBeatMs = millis();
      Serial.printf("网关#%d 会话内重认证 #%u，跳过全总线重扫\n",
                    curGw + 1, (unsigned)GW.m_reauths);
      return;
    }
    Serial.print("认证成功 coord_id=");
    printTid(coordId);
    Serial.println();
    sendDiscovery(true);
    sendLoginOk();
    delay(150);
    sendDiscovery(true);
    queueBindAllTerms();   // 0x05 会清 RAM 表，立即重绑已记录总线终端
    discoveryOpen = true;
    lastSweepMs = millis();
    sessionStartMs = millis();
    loggedIn = true;
    gws[curGw].m_hbMode   = loadHbMode(coordId);
    gws[curGw].m_loginMs  = millis();
    gws[curGw].m_beats    = 0;
    gws[curGw].m_lastBeatMs = millis();
    Serial.printf("网关#%d 心跳模式=%d (0x%02X)\n", curGw + 1,
                  gws[curGw].m_hbMode, gws[curGw].m_hbMode == 1 ? 0x06 : 0x16);
  } else if (cmd == 0x04) {
    if (len >= 8 && haveCoord) {
      if (memcmp(d, coordId, 8) != 0) {
        Serial.printf("网关#%d 忽略不匹配的心跳 coord_id\n", curGw + 1);
        return;
      }
      GW.m_lastBeatCidOk = 1;
    }
    GW.m_beats++;
    GW.m_lastBeatMs = millis();
    if (GW.m_hbMode != 0 && GW.m_beats >= 6 && millis() - GW.m_loginMs > 120000UL) {
      GW.m_earlyFails = 0;
      saveHbMode(curGw);   // 持续 2 分钟心跳稳定，确认该模式
    }
    sendHeartbeatAck();
  } else if (cmd == 0x07 && len >= 17 && d[9] == 5) {
    // CMD 0x07 sub5: d[0..7]=TID, d[9]=5, d[10]=plen, payload=d+11
    // payload[0..1]=hw_type, [2..4]=fw_version, [5]=phy_num
    size_t plen = d[10];
    if (12 + plen > len || plen < 5) return;
    const uint8_t* p = d + 11;
    uint16_t hw = ((uint16_t)p[0] << 8) | p[1];
    uint8_t phy = (plen >= 6) ? p[5] : 0;
    int ti = noteTerminal(d, hw, p + 2, phy);
    if (ti >= 0 && hw && familyFromHw(hw) != 0x12) pruneDimmerDevs(d);
    Serial.print("总线终端信息 TID=");
    printTid(d);
    Serial.printf(" hw=0x%04X ver=%d.%d.%d phy=%d fam=0x%02X%s\n",
                  hw, p[2], p[3], p[4], phy, familyFromHw(hw),
                  (ti < 0 ? " (表满)" : ""));
  } else if (cmd == 0x09 && len >= 19) {
    // CMD 0x09 data>=18B: d[0..7]=coord_id, d[10..17]=新发现终端 TID
    if (!haveCoord) { memcpy(coordId, d, 8); haveCoord = true; }
    const uint8_t* tid = d + 10;
    noteTerminal(tid);
    queueBind(tid);        // 立即回 CMD 0x0A 激活，否则网关不会持续上报状态
    Serial.print("网关发现总线终端 TID=");
    printTid(tid);
    Serial.println(" -> 已入队 CMD 0x0A 绑定");
  } else if (cmd == 0x90) {
    handleStatusFrame(d, len);
  }
}

void parseStream() {
  while (rxLen >= 7) {
    size_t pos = 0;
    while (pos + 1 < rxLen && !(rxBuf[pos] == 0x5A && rxBuf[pos + 1] == 0xA5)) pos++;
    if (pos > 0) {
      memmove(rxBuf, rxBuf + pos, rxLen - pos);
      rxLen -= pos;
    }
    if (rxLen < 7) return;
    uint8_t seq  = rxBuf[2];
    uint8_t len  = rxBuf[3];
    size_t total = (size_t)len + 7;
    if (total > RXBUF_SIZE) { rxLen = 0; return; }
    if (rxLen < total) return;
    uint8_t cmd  = rxBuf[4];
    const uint8_t* d = rxBuf + 5;
    size_t dlen = (size_t)len - 1;
    uint8_t ck = rxBuf[4 + len];
    uint8_t ckExpect = checksum5a(cmd, d, dlen);
    if (rxBuf[total - 2] == 0x5B && rxBuf[total - 1] == 0xB5 && ck == ckExpect) {
      handleFrame(seq, len, cmd, d);
      memmove(rxBuf, rxBuf + total, rxLen - total);
      rxLen -= total;
    } else {
      memmove(rxBuf, rxBuf + 1, rxLen - 1);
      rxLen--;
    }
  }
}

void connectGateway(int idx) {
  curGw = idx;
  Gateway& g = gws[idx];
  g.m_haveCoord = false; g.m_loggedIn = false; g.m_discoveryOpen = false; g.m_rxLen = 0;
  g.m_reauths = 0;
  g.m_lastConnectTryMs = millis();
  Serial.printf("连接网关#%d %s:%u ...\n", idx + 1, g.ip.c_str(), GATEWAY_PORT);
  // TCP 建连在局域网内通常 <50ms，1500ms 足够；3 秒会在网关忙时卡死主循环造成点击延迟
  if (!g.client.connect(g.ip.c_str(), GATEWAY_PORT, 1500)) {
    g.client.stop();                 // 清掉半开连接，避免占住 LwIP PCB
    if (g.m_failCount < 5) g.m_failCount++;
    Serial.printf("网关连接失败（连续 %d 次），退避后重试\n", g.m_failCount);
    return;
  }
  g.m_failCount = 0;
  g.client.setNoDelay(true);
  g.m_lastRxMs = millis();
  sendAuthChallenge();
  Serial.println("网关已连接，已发 CMD 0x02 认证挑战");
}
int firstOnlineGw() {
  for (int i = 0; i < gwCount; i++)
    if (gws[i].client.connected() && gws[i].m_loggedIn) return i;
  return -1;
}
int anyGwConnected() {
  int n = 0;
  for (int i = 0; i < gwCount; i++) if (gws[i].client.connected() && gws[i].m_loggedIn) n++;
  return n;
}

void onMqttMessage(char* topic, byte* payload, unsigned int length) {
  String t = String(topic);
  bool isSet = t.endsWith("/set");
  // 同时兼容巴法云原生控制（裸主题 light002）与 HA 风格（light002/set）
  String base = isSet ? t.substring(0, t.length() - 4) : t;
  String msg;
  for (unsigned int i = 0; i < length; i++) msg += (char)payload[i];
  msg.trim();
  msg.toLowerCase();
  for (int i = 0; i < devCount; i++) {
    if (base == String(devs[i].topic)) {
      // 裸主题会收到自己发布的状态回声，内容相同则忽略，避免控制环
      if (!isSet && strcmp(msg.c_str(), lastPublished[i]) == 0) return;
      if (!sendCmdNow(i, msg.c_str())) queueCmd(i, msg.c_str());
      return;
    }
  }
  Serial.printf("MQTT 主题未映射: %s\n", base.c_str());
}

void connectMqtt() {
  mqtt.setServer(BEMFA_HOST, BEMFA_PORT);
  mqtt.setCallback(onMqttMessage);
  mqtt.setBufferSize(256);
  Serial.printf("连接巴法云 %s:%u ...\n", BEMFA_HOST, BEMFA_PORT);
  if (mqtt.connect(cfgUid.c_str(), "", "")) {
    int cnt = 0;
    for (int i = 0; i < devCount; i++) {
      if (CATS[devs[i].cat].writable) {
        mqtt.subscribe((String(devs[i].topic) + "/set").c_str(), 0);
        mqtt.subscribe(devs[i].topic, 0);   // 巴法云 App/天猫精灵发到裸主题
        cnt += 2;
      }
    }
    Serial.printf("巴法云已连接，订阅 %d 个控制主题\n", cnt);
  } else {
    Serial.printf("巴法云连接失败 rc=%d\n", mqtt.state());
  }
}

// ============ 本地 Web：状态页 / 配网 / 巴法云设置 / 改名 / 总线绑定 ============
// 设备状态读 lastPublished[]（与发布到巴法云 <topic>/up 同一份），
// 网页开关复用 handleDeviceCommand，与巴法云下行走完全相同的 CMD 0x10 路径。
// HTML 必须放独立 .h：arduino-cli 对 .ino 做原型生成时会破坏 raw string。
#include "web_page.h"

// 设备名称按 topic 存 NVS（key = "n" + topic，NVS key 上限 15 字符）
String devNameOf(int idx) {
  String k = "n" + String(devs[idx].topic);
  return prefs.getString(k.c_str(), "");
}
// 设备所属房间（key = "r" + topic）
String roomOf(int idx) {
  String k = "r" + String(devs[idx].topic);
  if (k.length() > 15) k = k.substring(0, 15);
  return prefs.getString(k.c_str(), "");
}

void loadConfig() {
  prefs.begin("thcfg", false);
  cfgSsid = prefs.getString("ssid", String(DEF_WIFI_SSID));
  cfgPass = prefs.getString("pass", String(DEF_WIFI_PASS));
  cfgUid  = prefs.getString("uid",  String(DEF_BEMFA_UID));
  cfgGw   = prefs.getString("gw",   String(DEF_GATEWAY_IP));
  gwCount = 0;
  String list = prefs.getString("gws", "");
  if (!list.length()) list = cfgGw;               // 兼容旧版单网关配置
  int p = 0;
  while (p < list.length() && gwCount < MAX_GWS) {
    int q = list.indexOf(',', p);
    if (q < 0) q = list.length();
    String one = list.substring(p, q); one.trim();
    int a,b,c,d;
    if (one.length() && one.length() < 16 &&
        sscanf(one.c_str(), "%d.%d.%d.%d", &a,&b,&c,&d) == 4) {
      gws[gwCount].ip = one;
      String nk = "gwn" + one; if (nk.length() > 15) nk = nk.substring(0, 15);
      gws[gwCount].name = prefs.getString(nk.c_str(), "");
      gws[gwCount].m_rxLen = 0;
      gwCount++;
    }
    p = q + 1;
  }
  if (!gwCount) { gws[0].ip = String(DEF_GATEWAY_IP); gwCount = 1; }
  cfgGw = "";
  for (int i = 0; i < gwCount; i++) if (gws[i].ip.length()) { cfgGw = gws[i].ip; break; }
  loadIgnored();
  loadRooms();
  loadScenes();
  loadDevTopicMap();
  loadIgnDevs();
  loadGwIgn();
}
void saveGws() {
  String list;
  cfgGw = "";
  for (int i = 0; i < gwCount; i++) {
    if (!gws[i].ip.length()) continue;
    if (list.length()) list += ",";
    list += gws[i].ip;
    if (!cfgGw.length()) cfgGw = gws[i].ip;
  }
  prefs.putString("gws", list);
  if (cfgGw.length()) prefs.putString("gw", cfgGw);   // 兼容旧读取
}
int configuredGwCount() {
  int n = 0;
  for (int i = 0; i < gwCount; i++) if (gws[i].ip.length()) n++;
  return n;
}
bool validIp(const String& ip) {
  int a,b,c,d;
  return ip.length() && ip.length() < 16 &&
         sscanf(ip.c_str(), "%d.%d.%d.%d", &a,&b,&c,&d) == 4 &&
         a >= 0 && a <= 255 && b >= 0 && b <= 255 &&
         c >= 0 && c <= 255 && d >= 0 && d <= 255;
}

// ---- 自动扫描添加网关：忽略表（用户手动移除的网关不再自动加回）----
void loadGwIgn() {
  gwIgnCount = 0;
  String s = prefs.getString("gwign", "");
  int p = 0;
  while (p < s.length() && gwIgnCount < MAX_GW_IGN) {
    int q = s.indexOf(',', p);
    if (q < 0) q = s.length();
    String one = s.substring(p, q); one.trim();
    if (validIp(one)) gwIgn[gwIgnCount++] = one;
    p = q + 1;
  }
}
void saveGwIgn() {
  String s;
  for (int i = 0; i < gwIgnCount; i++) { if (i) s += ","; s += gwIgn[i]; }
  if (s.length()) prefs.putString("gwign", s);
  else prefs.remove("gwign");
}
bool gwIgnHas(const String& ip) {
  for (int i = 0; i < gwIgnCount; i++) if (gwIgn[i] == ip) return true;
  return false;
}
void gwIgnAdd(const String& ip) {
  if (!validIp(ip) || gwIgnHas(ip)) return;
  if (gwIgnCount >= MAX_GW_IGN) {            // 满了挤掉最早一条
    for (int i = 1; i < gwIgnCount; i++) gwIgn[i - 1] = gwIgn[i];
    gwIgnCount--;
  }
  gwIgn[gwIgnCount++] = ip;
  saveGwIgn();
}
void gwIgnDel(const String& ip) {
  int w = 0;
  for (int i = 0; i < gwIgnCount; i++) if (gwIgn[i] != ip) gwIgn[w++] = gwIgn[i];
  if (w != gwIgnCount) { gwIgnCount = w; saveGwIgn(); }
}
// 扫描发现 / UDP 1011 广播发现后自动加入网关列表（只对 3030 可用或广播网关调用）
bool autoAddGw(const char* ip) {
  String hip = String(ip);
  if (!validIp(hip)) return false;
  if (WiFi.status() == WL_CONNECTED && hip == WiFi.localIP().toString()) return false;  // 不是网桥自己
  for (int i = 0; i < gwCount; i++) if (gws[i].ip == hip) return false;                 // 已在列表
  if (gwIgnHas(hip)) return false;                                                      // 用户手动移除过
  int idx = -1;
  for (int i = 0; i < gwCount; i++) if (!gws[i].ip.length()) { idx = i; break; }
  if (idx < 0 && gwCount < MAX_GWS) idx = gwCount++;
  if (idx < 0) {
    gwAutoMsg = "发现网关 " + hip + "，但已满 " + String(MAX_GWS) + " 台上限，未自动添加";
    return false;
  }
  Gateway& g = gws[idx];
  g.client.stop();
  g.ip = hip;
  String nk = "gwn" + hip; if (nk.length() > 15) nk = nk.substring(0, 15);
  g.name = prefs.getString(nk.c_str(), "");
  g.m_rxLen = 0;
  g.m_lastRxMs = millis();
  g.m_loggedIn = false; g.m_haveCoord = false; g.m_discoveryOpen = false;
  g.m_failCount = 0; g.m_earlyFails = 0; g.m_beats = 0; g.m_reauths = 0; g.m_hbMode = 0;
  g.m_lastConnectTryMs = millis() - 10000;    // loop 下一轮立即连接
  saveGws();
  gwAutoMsg = "已自动添加网关 " + hip;
  Serial.printf("自动添加网关 %s（槽位 #%d）\n", hip.c_str(), idx + 1);
  return true;
}
// 删除某网关下的全部设备通道，取消巴法云订阅
void removeDevsByGw(int gi) {
  int w = 0;
  for (int r = 0; r < devCount; r++) {
    if (devs[r].gw == gi) {
      if (mqtt.connected() && CATS[devs[r].cat].writable) {
        mqtt.unsubscribe((String(devs[r].topic) + "/set").c_str());
        mqtt.unsubscribe(devs[r].topic);
      }
      continue;
    }
    if (w != r) {
      devs[w] = devs[r];
      memcpy(lastPublished[w], lastPublished[r], sizeof(lastPublished[w]));
    }
    w++;
  }
  devCount = w;
}

String jsonEsc(const String& s) {
  String o;
  for (size_t i = 0; i < s.length(); i++) {
    char c = s[i];
    if (c == '"' || c == '\\') { o += '\\'; o += c; }
    else if ((uint8_t)c < 0x20) o += ' ';
    else o += c;
  }
  return o;
}

void tidHex(const uint8_t* tid, char* out) {
  static const char* H = "0123456789ABCDEF";
  for (int i = 0; i < 8; i++) { out[i * 2] = H[tid[i] >> 4]; out[i * 2 + 1] = H[tid[i] & 0xF]; }
  out[16] = 0;
}

String tidHexStr(const uint8_t* tid) { char hx[17]; tidHex(tid, hx); return String(hx); }

String termNameKey(const uint8_t* tid) {
  char hx[17]; tidHex(tid, hx);
  String k = "tn" + String(hx);
  if (k.length() > 15) k = k.substring(0, 15);   // Preferences key 最长 15 字符
  return k;
}
// 电表清零基线 key（<=15 字符）："eb" + TID 前 5 字节(10 hex) + route(hex)
String energyKey(const uint8_t* tid, uint8_t route) {
  char hx[17]; tidHex(tid, hx);
  String k = "eb" + String(hx).substring(0, 10) + String((unsigned)route, 16);
  if (k.length() > 15) k = k.substring(0, 15);
  return k;
}
float energyBaseKwh(const uint8_t* tid, uint8_t route) {
  return prefs.getFloat(energyKey(tid, route).c_str(), 0.0f);
}
String termNameOf(const uint8_t* tid) {
  return prefs.getString(termNameKey(tid).c_str(), "");
}

// ===== 网络升级 OTA（网页上传 .bin 或 URL 拉取 .bin，双 app 分区自动切换） =====
static String otaErr = "";
static String otaMsg = "";
static bool   otaBusy = false;
static bool   otaOk = false;
static int    otaPct = 0;
static size_t otaAllowed = 0, otaWritten = 0;
static String otaUrlQueued = "";
static HTTPClient* otaHttp = nullptr;
static WiFiClient* otaStream = nullptr;
static size_t otaUrlLen = 0;
static unsigned long otaUrlStartMs = 0;

static void otaReset() {
  otaErr = ""; otaMsg = ""; otaBusy = false; otaOk = false;
  otaPct = 0; otaAllowed = 0; otaWritten = 0;
}
static void otaUrlCleanup(bool abortUpdate) {
  if (abortUpdate) Update.abort();
  if (otaHttp) { otaHttp->end(); delete otaHttp; otaHttp = nullptr; }
  otaStream = nullptr;
}

void webOtaUpload() {
  HTTPUpload& up = web.upload();
  if (up.status == UPLOAD_FILE_START) {
    otaReset();
    otaAllowed = ESP.getFreeSketchSpace();
    if (otaAllowed < 8192) { otaErr = "没有可用的 OTA 分区"; return; }
    if (!Update.begin(otaAllowed, U_FLASH)) {
      otaErr = String("升级初始化失败：") + Update.errorString();
      return;
    }
    otaBusy = true;
    otaMsg = "接收固件…";
    Serial.printf("OTA 上传开始: %s, 可用 %u B\n",
                  up.filename.c_str(), (unsigned)otaAllowed);
  } else if (up.status == UPLOAD_FILE_WRITE) {
    if (!otaBusy) return;
    if (otaWritten == 0 && up.buf[0] != 0xE9) {
      otaErr = "不是合法的 ESP32 固件（缺少 0xE9 头）";
      Update.abort(); otaBusy = false; return;
    }
    if (otaWritten + up.currentSize > otaAllowed) {
      otaErr = "固件超过可用分区空间";
      Update.abort(); otaBusy = false; return;
    }
    if (Update.write(up.buf, up.currentSize) != up.currentSize) {
      otaErr = String("写入失败：") + Update.errorString();
      Update.abort(); otaBusy = false; return;
    }
    otaWritten += up.currentSize;
    otaPct = (int)(otaWritten * 100 / otaAllowed);
    otaMsg = "写入中 " + String(otaWritten / 1024) + " KB";
  } else if (up.status == UPLOAD_FILE_END) {
    if (!otaBusy) return;
    otaBusy = false;
    if (otaWritten < 16384) { otaErr = "固件数据过小，已取消"; Update.abort(); return; }
    if (!Update.end(true)) { otaErr = String("固件校验失败：") + Update.errorString(); return; }
    otaOk = true; otaPct = 100; otaMsg = "升级完成，正在重启…";
    Serial.printf("OTA 上传完成: %u B，即将重启\n", (unsigned)otaWritten);
  } else if (up.status == UPLOAD_FILE_ABORTED) {
    if (otaBusy) Update.abort();
    otaBusy = false; otaErr = "上传中断";
  }
}

void webOtaResponse() {
  web.sendHeader("Cache-Control", "no-store");
  if (otaOk) {
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"升级成功，设备正在重启（约 20 秒后刷新页面）\"}");
    delay(1000);
    ESP.restart();
  } else {
    web.send(500, "application/json; charset=utf-8",
             "{\"ok\":0,\"err\":\"" + jsonEsc(otaErr.length() ? otaErr : "升级失败") + "\"}");
  }
}

void webOtaInfo() {
  web.sendHeader("Cache-Control", "no-store");
  String url = web.arg("url");
  if (url.length()) {
    if (otaBusy || otaHttp) {
      web.send(200, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"已有升级任务进行中\"}");
      return;
    }
    otaReset();
    otaUrlQueued = url;
    otaMsg = "准备下载…";
    web.send(200, "application/json; charset=utf-8", "{\"ok\":1,\"msg\":\"已开始从 URL 升级\"}");
    return;
  }
  String j = "{\"ok\":1,\"ver\":\"" FW_VER "\",\"build\":\"";
  j += jsonEsc(FW_BUILD);
  j += "\",\"sketch\":\"" + String(ESP.getSketchSize()) + "\"";
  j += ",\"free\":\"" + String(ESP.getFreeSketchSpace()) + "\"";
  j += ",\"busy\":" + String((otaBusy || otaHttp) ? 1 : 0);
  j += ",\"pct\":" + String(otaPct);
  j += ",\"err\":" + String(otaErr.length() ? 1 : 0);
  j += ",\"msg\":\"" + jsonEsc(otaErr.length() ? otaErr : otaMsg) + "\"}";
  web.send(200, "application/json; charset=utf-8", j);
}

void webReboot() {
  web.send(200, "application/json; charset=utf-8", "{\"ok\":1,\"msg\":\"正在重启…\"}");
  delay(600);
  ESP.restart();
}

void otaPoll() {
  if (otaUrlQueued.length()) {
    String u = otaUrlQueued;
    otaUrlQueued = "";
    if (otaBusy || otaHttp) { otaErr = "已有升级任务进行中"; return; }
    otaReset();
    if (!u.startsWith("http://") && !u.startsWith("https://")) {
      otaErr = "升级地址必须以 http:// 或 https:// 开头"; return;
    }
    otaAllowed = ESP.getFreeSketchSpace();
    if (otaAllowed < 8192) { otaErr = "没有可用的 OTA 分区"; return; }
    otaHttp = new HTTPClient();
    otaHttp->setTimeout(10000);
    if (!otaHttp->begin(u)) { otaErr = "无法连接升级地址"; otaUrlCleanup(false); return; }
    int code = otaHttp->GET();
    if (code != HTTP_CODE_OK) {
      otaErr = "下载失败 HTTP " + String(code); otaUrlCleanup(false); return;
    }
    otaUrlLen = otaHttp->getSize();
    if (otaUrlLen > 0 && otaUrlLen > otaAllowed) {
      otaErr = "固件超过可用分区空间"; otaUrlCleanup(false); return;
    }
    size_t plan = otaUrlLen > 0 ? otaUrlLen : otaAllowed;
    if (!Update.begin(plan, U_FLASH)) {
      otaErr = String("升级初始化失败：") + Update.errorString();
      otaUrlCleanup(false); return;
    }
    otaStream = otaHttp->getStreamPtr();
    otaUrlStartMs = millis();
    otaBusy = true; otaMsg = "下载固件…";
    Serial.printf("OTA URL 开始: %s, 大小 %u B\n", u.c_str(), (unsigned)plan);
    return;
  }
  if (!otaBusy || !otaStream || !otaHttp) return;
  if (millis() - otaUrlStartMs > 180000UL) {
    otaErr = "下载超时"; otaUrlCleanup(true); otaBusy = false; return;
  }
  if (!otaHttp->connected() && !otaStream->available()) {
    otaErr = "下载连接中断"; otaUrlCleanup(true); otaBusy = false; return;
  }
  size_t avail = otaStream->available();
  if (!avail) return;               // 非阻塞：每轮只取一小段，网页保持响应
  uint8_t buf[1024];
  int n = otaStream->read(buf, min(avail, sizeof(buf)));
  if (n <= 0) return;
  if (otaWritten == 0 && buf[0] != 0xE9) {
    otaErr = "不是合法的 ESP32 固件（缺少 0xE9 头）";
    otaUrlCleanup(true); otaBusy = false; return;
  }
  if (otaWritten + (size_t)n > otaAllowed) {
    otaErr = "固件超过可用分区空间";
    otaUrlCleanup(true); otaBusy = false; return;
  }
  if (Update.write(buf, (size_t)n) != (size_t)n) {
    otaErr = String("写入失败：") + Update.errorString();
    otaUrlCleanup(true); otaBusy = false; return;
  }
  otaWritten += (size_t)n;
  otaPct = otaUrlLen > 0 ? (int)(otaWritten * 100 / otaUrlLen)
                         : (int)(otaWritten * 100 / otaAllowed);
  otaMsg = "下载中 " + String(otaWritten / 1024) + " KB";
  if (otaUrlLen > 0 && otaWritten >= otaUrlLen) {
    otaHttp->end(); delete otaHttp; otaHttp = nullptr; otaStream = nullptr;
    if (!Update.end(true)) {
      otaErr = String("固件校验失败：") + Update.errorString();
      otaBusy = false; return;
    }
    otaBusy = false; otaOk = true; otaPct = 100; otaMsg = "升级完成，正在重启…";
    Serial.printf("OTA URL 完成: %u B，即将重启\n", (unsigned)otaWritten);
    delay(1000);
    ESP.restart();
  }
}

// 主动轮询 P9 电表：CMD 0x10 sel=0x20 fam=0x39 payload=[op,0,0,0,0]
static unsigned long lastMeterMs = 0;
static int meterCursor = 0;
void meterQueryRound(bool all) {
  int sent = 0;
  static const uint8_t OPS[4] = {0x02, 0x01, 0x03, 0x04}; // 电量/功率/电压/电流
  for (int k = 0; k < devCount; k++) {
    int di = (meterCursor + k) % devCount;
    const Dev& dv = devs[di];
    if (dv.family != 0x39 || !dv.active) continue;
    if (dv.gw >= MAX_GWS || !gws[dv.gw].client.connected() || !gws[dv.gw].m_loggedIn) continue;
    curGw = dv.gw;
    for (int q = 0; q < 4; q++) {
      const uint8_t p[5] = {OPS[q], 0, 0, 0, 0};
      sendCmd10(dv.tid, 0x20, 0x39, dv.route, p, 5);
    }
    sent += 4;
    meterCursor = (di + 1) % devCount;
    if (!all || sent >= 32) break;   // 每轮最多 8 路，避免总线拥塞
  }
  if (sent) Serial.printf("电表主动查询: %d 帧\n", sent);
}
void meterPoll() {
  if (millis() - lastMeterMs < 8000UL) return;
  if (millis() - lastUserCmdMs < 1000UL || cmdQLen() > 0) return;  // 让出总线给开关指令
  lastMeterMs = millis();
  meterQueryRound(false);   // 每 8 秒轮查一路（电量/功率/电压/电流）
}
void webMeter() {
  meterQueryRound(true);
  web.send(200, "application/json; charset=utf-8",
           "{\"ok\":1,\"msg\":\"已向电表候选终端发送用电量查询\"}");
}
// 电表「清零起算」：只记录 ESP32 侧基线，不改动 P9 电表硬件累计寄存器
void webHbMode() {
  int gi = web.arg("gw").toInt();
  int mode = web.arg("mode").toInt();
  if (gi < 0 || gi >= gwCount || !gws[gi].ip.length() || mode < 0 || mode > 2) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"bad args\"}");
    return;
  }
  gws[gi].m_hbMode = (uint8_t)mode;
  gws[gi].m_earlyFails = 0;
  bool had = gws[gi].m_haveCoord;
  gws[gi].m_haveCoord = true;   // 离线时也可用已记录的 coord_id 持久化心跳模式
  saveHbMode(gi);
  gws[gi].m_haveCoord = had;
  web.send(200, "application/json; charset=utf-8",
           String("{\"ok\":1,\"gw\":") + gi + ",\"mode\":" + mode + "}");
}
void webEnergy() {
  String mode = web.arg("mode");
  String tidS = web.arg("tid");
  int route = web.arg("route").toInt();
  if (mode == "clearall" || mode == "restoreall") {
    int n = 0;
    for (int i = 0; i < devCount; i++) {
      if (devs[i].family != 0x39 || !devs[i].active) continue;
      String k = energyKey(devs[i].tid, devs[i].route);
      if (mode == "clearall") prefs.putFloat(k.c_str(), devs[i].energyMWh / 1000.0f);
      else prefs.remove(k.c_str());
      n++;
    }
    web.send(200, "application/json; charset=utf-8",
             String("{\"ok\":1,\"n\":") + n + ",\"msg\":\"" +
             (mode == "clearall" ? "已为当前电表记录清零基线，从 0 起算" : "已恢复全部电表原始累计值") + "\"}");
    return;
  }
  uint8_t tid[8];
  if (route < 1 || route > 64 || !hexToBytes(tidS.c_str(), tid, 8)) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"msg\":\"参数无效\"}");
    return;
  }
  int idx = -1;
  for (int i = 0; i < devCount; i++) {
    if (devs[i].family == 0x39 && devs[i].route == route && memcmp(devs[i].tid, tid, 8) == 0) { idx = i; break; }
  }
  if (idx < 0) {
    web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"msg\":\"未找到该电表\"}");
    return;
  }
  String k = energyKey(tid, (uint8_t)route);
  if (mode == "clear") {
    prefs.putFloat(k.c_str(), devs[idx].energyMWh / 1000.0f);
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已记录清零基线，从 0.000 kWh 重新起算\"}");
  } else if (mode == "restore") {
    prefs.remove(k.c_str());
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已恢复电表原始累计值\"}");
  } else {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"msg\":\"未知操作\"}");
  }
}

// ==================== 本地场景（ESP32 侧）：录制 / 执行 / 删除 ====================
// 说明：智轩 5A-A5 协议只能「写」网关本地场景表（fam 0x92，编号 1..63），
// 没有读取场景表的指令（ha-thinkhome-local 文档亦确认无法查询场景编号）。
// 因此这里用「录制」方式把旧系统/面板里的场景抓下来：期间执行一次旧场景，
// ESP32 对比所有可控设备状态变化，自动生成一个本地场景（执行时逐条下发同一批指令）。
#define MAX_SCENES 8
#define MAX_SCENE_ACTS 20
#define SCENE_MSG_LEN 20
#define SCENE_NAME_LEN 32
struct SceneAct {
  uint8_t tid[8];
  uint8_t fam;
  uint8_t route;
  char msg[SCENE_MSG_LEN];
};
struct SceneDef {
  bool used;
  char name[SCENE_NAME_LEN];
  int n;
  SceneAct acts[MAX_SCENE_ACTS];
};
static SceneDef scenes[MAX_SCENES];
static bool scnRec = false;
static unsigned long scnRecEnd = 0;
static char scnRecName[SCENE_NAME_LEN] = "";
static char scnBase[MAX_DEVS][40];     // 录制开始时各设备状态快照
static unsigned long scnSeq = 0;
static uint8_t scnRes = 0;             // 0=空闲 1=录制中 2=成功 3=失败
static String scnMsg = "";

void saveScene(int id) {
  String k = "sc" + String(id);
  if (!scenes[id].used || scenes[id].n <= 0) { prefs.remove(k.c_str()); return; }
  String v = String(scenes[id].name);
  for (int i = 0; i < scenes[id].n; i++) {
    char hx[17]; tidHex(scenes[id].acts[i].tid, hx);
    v += "\n"; v += hx;
    v += ","; v += String((unsigned)scenes[id].acts[i].fam);
    v += ","; v += String((unsigned)scenes[id].acts[i].route);
    v += ","; v += scenes[id].acts[i].msg;
  }
  prefs.putString(k.c_str(), v);
}

void loadScenes() {
  for (int i = 0; i < MAX_SCENES; i++) {
    scenes[i].used = false; scenes[i].n = 0; scenes[i].name[0] = 0;
    String v = prefs.getString(("sc" + String(i)).c_str(), "");
    if (!v.length()) continue;
    int s = 0, e = v.indexOf('\n', s);
    String nm = (e < 0) ? v.substring(s) : v.substring(s, e);
    strncpy(scenes[i].name, nm.c_str(), sizeof(scenes[i].name) - 1);
    scenes[i].name[sizeof(scenes[i].name) - 1] = 0;
    s = (e < 0) ? v.length() : e + 1;
    while (s < v.length() && scenes[i].n < MAX_SCENE_ACTS) {
      e = v.indexOf('\n', s);
      String ln = (e < 0) ? v.substring(s) : v.substring(s, e);
      s = (e < 0) ? v.length() : e + 1;
      int c1 = ln.indexOf(','), c2 = ln.indexOf(',', c1 + 1), c3 = ln.indexOf(',', c2 + 1);
      if (c1 < 0 || c2 < 0 || c3 < 0) continue;
      SceneAct& a = scenes[i].acts[scenes[i].n];
      if (!hexToBytes(ln.substring(0, c1).c_str(), a.tid, 8)) continue;
      a.fam = (uint8_t)ln.substring(c1 + 1, c2).toInt();
      a.route = (uint8_t)ln.substring(c2 + 1, c3).toInt();
      strncpy(a.msg, ln.substring(c3 + 1).c_str(), sizeof(a.msg) - 1);
      a.msg[sizeof(a.msg) - 1] = 0;
      if (a.msg[0]) scenes[i].n++;
    }
    scenes[i].used = (scenes[i].n > 0);
  }
}

int sceneFreeSlot() {
  for (int i = 0; i < MAX_SCENES; i++) if (!scenes[i].used) return i;
  return -1;
}

int findDevByAct(const uint8_t* tid, uint8_t fam, uint8_t route) {
  for (int i = 0; i < devCount; i++)
    if (devs[i].family == fam && devs[i].route == route &&
        memcmp(devs[i].tid, tid, 8) == 0) return i;
  return -1;
}

// 把设备当前状态串转成可回放的指令串（与 handleDeviceCommand 的 DSL 对齐）
String sceneCmdFromState(int idx) {
  String s = String(lastPublished[idx]);
  if (devs[idx].family == 0x19) {
    // RGBW 状态串里的 RGB 已按亮度缩放；回放时用 100% 直接套用该 RGB，避免二次缩放变暗
    if (s.startsWith("on#")) {
      int p = s.indexOf('#', 3);
      if (p > 0) return "on#100" + s.substring(p);
    }
  }
  if (devs[idx].family == 0x12 && s.startsWith("on#") && !isCctCapable(devs[idx])) {
    int p = s.indexOf('#', 3);   // 非色温调光只保留亮度
    if (p > 0) return s.substring(0, p);
  }
  return s;
}

void sceneStartRec(const String& name, int secs) {
  scnRec = true;
  scnRecEnd = millis() + (unsigned long)secs * 1000UL;
  strncpy(scnRecName, name.c_str(), sizeof(scnRecName) - 1);
  scnRecName[sizeof(scnRecName) - 1] = 0;
  for (int i = 0; i < devCount; i++) {
    strncpy(scnBase[i], lastPublished[i], sizeof(scnBase[i]) - 1);
    scnBase[i][sizeof(scnBase[i]) - 1] = 0;
  }
  for (int i = devCount; i < MAX_DEVS; i++) scnBase[i][0] = 0;
  scnRes = 1;
  scnSeq++;
  scnMsg = "正在录制场景「" + String(scnRecName) + "」：请在倒计时内触发旧系统 App / 面板上的场景";
}

void sceneFinishRec() {
  if (!scnRec) return;
  scnRec = false;
  int slot = sceneFreeSlot();
  if (slot < 0) {
    scnRes = 3; scnSeq++;
    scnMsg = "场景录制失败：最多保存 8 个场景，请先删除不用的场景";
    return;
  }
  SceneDef& sd = scenes[slot];
  sd.n = 0;
  for (int i = 0; i < devCount && sd.n < MAX_SCENE_ACTS; i++) {
    if (!CATS[devs[i].cat].writable) continue;
    if (devs[i].family == 0x39 || isEventFamily(devs[i].family)) continue;
    if (!lastPublished[i][0]) continue;
    if (strcmp(scnBase[i], lastPublished[i]) == 0) continue;   // 状态没变化
    SceneAct& a = sd.acts[sd.n];
    memcpy(a.tid, devs[i].tid, 8);
    a.fam = devs[i].family;
    a.route = devs[i].route;
    String cmd = sceneCmdFromState(i);
    strncpy(a.msg, cmd.c_str(), sizeof(a.msg) - 1);
    a.msg[sizeof(a.msg) - 1] = 0;
    sd.n++;
  }
  if (sd.n == 0) {
    scnRes = 3; scnSeq++;
    scnMsg = "场景录制失败：期间没有任何可控设备状态变化（请确认已触发旧系统/面板场景）";
    return;
  }
  sd.used = true;
  strncpy(sd.name, scnRecName, sizeof(sd.name) - 1);
  sd.name[sizeof(sd.name) - 1] = 0;
  saveScene(slot);
  scnRes = 2; scnSeq++;
  scnMsg = "场景「" + String(sd.name) + "」已录制并添加，共 " + String(sd.n) + " 个动作";
}

void sceneTick() {
  if (scnRec && millis() >= scnRecEnd) sceneFinishRec();
}

int sceneRun(int id) {
  if (id < 0 || id >= MAX_SCENES || !scenes[id].used) return -1;
  int sent = 0;
  for (int i = 0; i < scenes[id].n; i++) {
    SceneAct& a = scenes[id].acts[i];
    int idx = findDevByAct(a.tid, a.fam, a.route);
    if (idx < 0) continue;
    if (!sendCmdNow(idx, a.msg)) queueCmd(idx, a.msg);
    sent++;
  }
  return sent;
}

void webScene() {
  String act = web.arg("act");
  if (act == "start") {
    if (scnRec) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"已有场景录制进行中\"}");
      return;
    }
    if (sceneFreeSlot() < 0) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"最多保存 8 个场景，请先删除不用的场景\"}");
      return;
    }
    String name = web.arg("name"); name.trim();
    if (!name.length()) name = "场景" + String(sceneFreeSlot() + 1);
    if (name.length() > 30) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"场景名过长（最多约 10 个汉字）\"}");
      return;
    }
    int secs = web.hasArg("secs") ? web.arg("secs").toInt() : 20;
    if (secs < 5 || secs > 60) secs = 20;
    sceneStartRec(name, secs);
    web.send(200, "application/json; charset=utf-8",
             String("{\"ok\":1,\"secs\":") + secs +
             ",\"msg\":\"已开始录制场景「" + jsonEsc(name) +
             "」：请在 " + secs + " 秒内执行旧系统 App / 面板上的场景，ESP32 会自动记录设备变化并添加\"}");
    return;
  }
  if (act == "stop") {
    if (scnRec) sceneFinishRec();
    String ok = (scnRes == 2) ? "1" : "0";
    web.send(200, "application/json; charset=utf-8",
             String("{\"ok\":") + ok + ",\"msg\":\"" + jsonEsc(scnMsg) + "\"}");
    return;
  }
  if (act == "cancel") {
    if (scnRec) { scnRec = false; scnRes = 0; scnSeq++; scnMsg = "已取消场景录制"; }
    web.send(200, "application/json; charset=utf-8", "{\"ok\":1,\"msg\":\"已取消场景录制\"}");
    return;
  }
  int id = web.arg("id").toInt();
  if (id < 0 || id >= MAX_SCENES || !scenes[id].used) {
    web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"场景不存在\"}");
    return;
  }
  if (act == "run") {
    int n = sceneRun(id);
    web.send(200, "application/json; charset=utf-8",
             String("{\"ok\":1,\"n\":") + n + ",\"msg\":\"已执行场景「" +
             jsonEsc(String(scenes[id].name)) + "」，下发 " + n + " 个动作\"}");
  } else if (act == "del") {
    String nm = scenes[id].name;
    scenes[id].used = false; scenes[id].n = 0; scenes[id].name[0] = 0;
    saveScene(id);
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已删除场景「" + jsonEsc(nm) + "」\"}");
  } else {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"未知操作\"}");
  }
}

// 房间全开/全关：自动拉取房间内灯光设备（开关/调光/灯带，含电表配对的 P9C 开关）
void webRoomOp() {
  String room = web.arg("room"); room.trim();
  String op = web.arg("op"); op.toLowerCase();
  bool on = (op == "on" || op == "1");
  if (!on && !(op == "off" || op == "0")) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"op 需为 on/off\"}");
    return;
  }
  if (!room.length()) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"缺少房间名\"}");
    return;
  }
  bool done[MAX_DEVS]; memset(done, 0, sizeof(done));
  int n = 0;
  const char* cmd = on ? "on" : "off";
  for (int i = 0; i < devCount; i++) {
    if (roomOf(i) != room) continue;
    // 所属网关离线的设备不排队（避免点全开后一堆离线设备进入补发队列）
    {
      int gg = devs[i].gw;
      if (gg < 0 || gg >= MAX_GWS || !gws[gg].client.connected() || !gws[gg].m_loggedIn) continue;
    }
    int idx = -1;
    const char* ctl = CATS[devs[i].cat].ctl;
    if (CATS[devs[i].cat].writable &&
        (strcmp(ctl, "switch") == 0 || strcmp(ctl, "dimmer") == 0 || strcmp(ctl, "strip") == 0)) {
      idx = i;
    } else if (devs[i].family == 0x39) {
      // P9 电表：找同终端同通道的开关一起控制
      for (int q = 0; q < devCount; q++) {
        if (devs[q].family == 0x11 && devs[q].gw == devs[i].gw &&
            devs[q].route == devs[i].route && memcmp(devs[q].tid, devs[i].tid, 8) == 0) {
          idx = q; break;
        }
      }
    }
    if (idx < 0 || done[idx]) continue;
    done[idx] = true;
    if (!sendCmdNow(idx, cmd)) queueCmd(idx, cmd);
    n++;
  }
  if (!n) {
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":0,\"err\":\"该房间没有可控制的在线灯光设备（离线网关下的设备已跳过）\",\"n\":0}");
    return;
  }
  web.send(200, "application/json; charset=utf-8",
           String("{\"ok\":1,\"n\":") + n + ",\"msg\":\"已向「" + jsonEsc(room) + "」的 " +
           n + " 路灯光发送" + (on ? "全开" : "全关") + "\"}");
}

// 单个设备的 JSON（与 /api/state 的 devs[i] 完全同构），/api/dev 单设备刷新复用
String devJson(int i) {
  String j;
  j.reserve(150);
  j += "{\"t\":\""; j += devs[i].topic; j += "\"";
  String nm = devNameOf(i);
  if (nm.length()) j += ",\"n\":\"" + jsonEsc(nm) + "\"";
  String rm = roomOf(i);
  if (rm.length()) j += ",\"rm\":\"" + jsonEsc(rm) + "\"";
  j += ",\"f\":"; j += (unsigned)devs[i].family;
  j += ",\"r\":"; j += (unsigned)devs[i].route;
  j += ",\"gw\":"; j += (unsigned)devs[i].gw;
  j += ",\"s\":\"" + jsonEsc(String(lastPublished[i])) + "\"";
  if (devs[i].family == 0x12 && isCctCapable(devs[i])) j += ",\"cc\":1";
  if (devs[i].family == 0x39) {
    double eb = energyBaseKwh(devs[i].tid, devs[i].route);
    if (eb > 0.0005) { j += ",\"eb\":"; j += String(eb, 3); }
    // 配对 P9C 同终端同通道的开关主题：用电量卡片上直接显示开关控制按钮
    for (int q = 0; q < devCount; q++) {
      if (devs[q].family == 0x11 && devs[q].gw == devs[i].gw &&
          devs[q].route == devs[i].route && memcmp(devs[q].tid, devs[i].tid, 8) == 0) {
        j += ",\"sw\":\""; j += devs[q].topic; j += "\"";
        break;
      }
    }
  }
  j += "}";
  return j;
}

// 单设备状态查询：操作（开关/调光/…）后前端只拉这一路，替代整包 /api/state，减轻 ESP32 负担
void webDevState() {
  String t = web.arg("t");
  for (int i = 0; i < devCount; i++) {
    if (t == String(devs[i].topic)) {
      String j = "{\"ok\":1,\"d\":";
      j += devJson(i);
      j += "}";
      web.send(200, "application/json; charset=utf-8", j);
      return;
    }
  }
  web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"no such topic\"}");
}

void webSendRoot() {
  web.sendHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
  web.sendHeader("Pragma", "no-cache");
  web.sendHeader("Expires", "0");
  web.send_P(200, "text/html; charset=utf-8", WEB_HTML);
}

void webSendState() {
  web.sendHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
  // 19KB JSON 每次现拼需 200~700ms，会阻塞主循环导致开关点击延迟；缓存 0.8 秒共享给所有客户端
  if (gStateCacheMs && millis() - gStateCacheMs < 1500 && gStateCache.length()) {
    web.send(200, "application/json; charset=utf-8", gStateCache);
    return;
  }
  gStateCacheMs = millis();
  String j;
  j.reserve(18432);   // 预留容量，避免 18KB 拼接过程中反复 realloc 拷贝
  j = "{";
  j += "\"ver\":\"" FW_VER "\"";   // 网页版本：页面 JS 检测到不一致会自动绕过缓存重载
  j += ",\"ip\":\"" + WiFi.localIP().toString() + "\"";
  j += ",\"ap\":";     j += apMode ? "1" : "0";
  j += ",\"ssid\":\"" + jsonEsc(cfgSsid) + "\"";
  j += ",\"uid\":\"" + jsonEsc(cfgUid) + "\"";
  j += ",\"gwip\":\"" + jsonEsc(cfgGw) + "\"";
  j += ",\"wifi\":";   j += (WiFi.status() == WL_CONNECTED) ? "1" : "0";
  j += ",\"gw\":";     j += anyGwConnected();
  j += ",\"gwall\":";  j += configuredGwCount();
  j += ",\"gws\":[";
  for (int i = 0, k = 0; i < gwCount; i++) {
    if (!gws[i].ip.length()) continue;
    if (k++) j += ",";
    int nd = 0;
    for (int q = 0; q < devCount; q++) if (devs[q].gw == i) nd++;
    j += "{\"ip\":\"" + jsonEsc(gws[i].ip) + "\",\"i\":" + String(i) +
         ",\"n\":\"" + jsonEsc(gws[i].name) + "\"" +
         ",\"on\":" + String((gws[i].client.connected() && gws[i].m_loggedIn) ? 1 : 0) +
         ",\"f\":" + String((unsigned)gws[i].m_failCount) +
         ",\"hb\":" + String((unsigned)gws[i].m_hbMode) +
         ",\"bts\":" + String((unsigned)gws[i].m_beats) +
         ",\"ra\":" + String((unsigned)gws[i].m_reauths) +
         ",\"cid\":\"" + (gws[i].m_haveCoord ? tidHexStr(gws[i].m_coordId) : String("")) + "\"" +
         ",\"dev\":" + String(nd) + "}";
  }
  j += "]";
  j += ",\"mqtt\":";   j += mqtt.connected() ? "1" : "0";
  j += ",\"uptime\":"; j += (unsigned long)(millis() / 1000);
  {
    nvs_stats_t ns; memset(&ns, 0, sizeof(ns));
    if (nvs_get_stats(NULL, &ns) == ESP_OK)
      j += ",\"nvs\":{\"u\":" + String((unsigned)ns.used_entries) +
           ",\"f\":" + String((unsigned)ns.free_entries) +
           ",\"t\":" + String((unsigned)ns.total_entries) + "}";
  }
  j += ",\"ota\":{\"busy\":" + String((otaBusy || otaHttp) ? 1 : 0) +
       ",\"pct\":" + String(otaPct) +
       ",\"err\":" + String(otaErr.length() ? 1 : 0) +
       ",\"msg\":\"" + jsonEsc(otaErr.length() ? otaErr : otaMsg) + "\"" +
       ",\"ver\":\"" FW_VER "\",\"build\":\"" + jsonEsc(FW_BUILD) + "\"" +
       ",\"sketch\":\"" + String(ESP.getSketchSize()) + "\"" +
       ",\"free\":\"" + String(ESP.getFreeSketchSpace()) + "\"}";
  j += ",\"bindmsg\":\"" + jsonEsc(String(lastBindMsg)) + "\"";
  j += ",\"lrn\":{\"a\":"; j += lrnActive ? "1" : "0";
  j += ",\"seq\":"; j += (unsigned long)lrnSeq;
  j += ",\"res\":\""; j += (lrnRes == 1 ? "run" : (lrnRes == 2 ? "ok" : (lrnRes == 3 ? "fail" : ""))); j += "\"";
  long lrnLeft = lrnActive ? (long)(lrnEndMs - millis()) : 0;
  if (lrnLeft < 0) lrnLeft = 0;
  j += ",\"left\":"; j += (unsigned long)((lrnLeft + 999) / 1000);
  j += ",\"t\":\"" + jsonEsc(String(lrnTarget)) + "\"";
  j += ",\"m\":\"" + jsonEsc(String(lrnMsg)) + "\"}";
  j += ",\"rooms\":[";
  for (int i = 0; i < roomCount; i++) {
    if (i) j += ",";
    j += "\"" + jsonEsc(roomList[i]) + "\"";
  }
  j += "],\"devign\":[";
  for (int i = 0; i < ignDevCount; i++) {
    if (i) j += ",";
    j += "{\"i\":"; j += i;
    j += ",\"t\":\""; j += ignDevs[i].topic;
    String nk = "n" + String(ignDevs[i].topic);
    j += "\",\"n\":\"" + jsonEsc(prefs.getString(nk.c_str(), "")) + "\"}";
  }
  j += "],\"ignored\":[";
  for (int i = 0; i < ignCount; i++) {
    if (i) j += ",";
    char hx[17]; tidHex(ignored[i], hx);
    j += "\""; j += hx; j += "\"";
  }
  j += "],\"gwauto\":\"" + jsonEsc(gwAutoMsg) + "\",\"gwign\":[";
  for (int i = 0; i < gwIgnCount; i++) {
    if (i) j += ",";
    j += "\"" + jsonEsc(gwIgn[i]) + "\"";
  }
  j += "],\"gwscan\":{\"active\":"; j += gwScanActive ? "1" : "0";
  j += ",\"auto\":";   j += gwScanAuto ? "1" : "0";
  j += ",\"done\":";   j += gwScanDone ? "1" : "0";
  j += ",\"pct\":";    j += (int)((gwScanIdx * 100L) / 254);
  j += ",\"found\":[";
  for (int i = 0; i < gwFoundCount; i++) {
    if (i) j += ",";
    j += "{\"ip\":\""; j += gwFound[i].ip; j += "\",\"k\":"; j += (int)gwFound[i].kind;
    if (gwFound[i].cid[0]) j += ",\"cid\":\"" + String(gwFound[i].cid) + "\"";
    j += "}";
  }
  j += "]},\"beacons\":[";
  for (int i = 0; i < beaconCount; i++) {
    if (i) j += ",";
    char hx[17]; tidHex(beacons[i].cid, hx);
    j += "{\"ip\":\"" + String(beacons[i].ip) + "\",\"cid\":\"" + hx +
         "\",\"age\":" + String((unsigned long)((millis() - beacons[i].seenMs) / 1000)) + "}";
  }
  j += "]";
  j += ",\"devs\":[";
  for (int i = 0; i < devCount; i++) {
    if (i) j += ",";
    j += devJson(i);
  }
  j += "],\"terms\":[";
  for (int i = 0; i < termCount; i++) {
    if (i) j += ",";
    char hx[17]; tidHex(terms[i].tid, hx);
    j += "{\"t\":\""; j += hx;
    j += "\",\"n\":\"" + jsonEsc(termNameOf(terms[i].tid)) + "\"";
    j += ",\"gw\":"; j += (unsigned)terms[i].gw;
    j += ",\"hw\":"; j += (unsigned)terms[i].hw;
    j += ",\"v\":\""; j += String(terms[i].ver[0]) + "." + String(terms[i].ver[1]) + "." + String(terms[i].ver[2]);
    j += "\",\"phy\":"; j += (unsigned)terms[i].phy;
    j += ",\"f\":"; j += (unsigned)terms[i].family;
    j += ",\"g\":"; j += globalChFor(terms[i].tid, 1);
    j += ",\"on\":"; j += termOnline(i) ? "1" : "0";
    j += ",\"age\":"; j += (unsigned long)((millis() - terms[i].lastSeen) / 1000);
    j += "}";
  }
  j += "],\"binds\":[";
  for (int i = 0; i < bindCount; i++) {
    if (i) j += ",";
    char hx[17]; tidHex(binds[i].tid, hx);
    j += "{\"t\":\""; j += hx;
    j += "\",\"k\":"; j += (unsigned)binds[i].key;
    j += ",\"g\":";  j += (unsigned)binds[i].gesture;
    j += ",\"ty\":"; j += (unsigned)binds[i].type;
    j += ",\"a1\":"; j += (unsigned)binds[i].arg1;
    j += "}";
  }
  j += "]";
  int sweepOn = 0;
  for (int i = 0; i < gwCount; i++) if (gws[i].m_discoveryOpen) sweepOn++;
  j += ",\"cmdq\":"; j += cmdQLen();
  j += ",\"sweep\":"; j += sweepOn;
  j += ",\"lastcmd\":"; j += (unsigned long)((millis() - lastUserCmdMs) / 1000);
  j += ",\"scn\":{\"a\":"; j += scnRec ? 1 : 0;
  long scnLeft = scnRec ? (long)(scnRecEnd - millis()) : 0;
  if (scnLeft < 0) scnLeft = 0;
  j += ",\"left\":"; j += (unsigned long)((scnLeft + 999) / 1000);
  j += ",\"seq\":"; j += scnSeq;
  j += ",\"res\":\""; j += (scnRes == 1 ? "run" : (scnRes == 2 ? "ok" : (scnRes == 3 ? "fail" : ""))); j += "\"";
  j += ",\"name\":\"" + jsonEsc(scnRec ? String(scnRecName) : String("")) + "\"";
  j += ",\"m\":\"" + jsonEsc(scnMsg) + "\"}";
  j += ",\"scenes\":[";
  for (int i = 0, k = 0; i < MAX_SCENES; i++) {
    if (!scenes[i].used) continue;
    if (k++) j += ",";
    j += "{\"id\":"; j += i;
    j += ",\"n\":"; j += scenes[i].n;
    j += ",\"name\":\"" + jsonEsc(String(scenes[i].name)) + "\"}";
  }
  j += "]}";
  gStateCache = j;
  web.send(200, "application/json; charset=utf-8", gStateCache);
}

void webSetDevice() {
  String topic = web.arg("topic");
  String msg   = web.arg("msg");
  msg.trim(); msg.toLowerCase();
  bool argOk = msg.length() > 0 && msg.length() <= 40 &&
               (msg == "on" || msg == "off" || msg == "pause" || msg.startsWith("on#") ||
                msg.startsWith("set#") || msg.startsWith("vol#"));
  if (topic.length() == 0 || !argOk) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"bad args\"}");
    return;
  }
  for (int i = 0; i < devCount; i++) {
    if (topic == String(devs[i].topic)) {
      if (!CATS[devs[i].cat].writable) {
        web.send(403, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"read-only\"}");
        return;
      }
      // 与巴法云下行完全同一路径（CMD 0x10）；网关短暂离线则入队补发
      bool sent = sendCmdNow(i, msg.c_str());
      if (!sent) queueCmd(i, msg.c_str());
      web.send(200, "application/json; charset=utf-8",
               sent ? "{\"ok\":1}" : "{\"ok\":1,\"q\":1,\"msg\":\"网关短暂离线，已入队等待补发\"}");
      return;
    }
  }
  web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"no such topic\"}");
}

// ---- 配置：WiFi / 巴法云 UID / 网关 IP（存 NVS，保存后自动重启生效） ----
void webGetConfig() {
  String j = "{\"ssid\":\"" + jsonEsc(cfgSsid) + "\"";
  j += ",\"uid\":\"" + jsonEsc(cfgUid) + "\"";
  j += ",\"gw\":\"" + jsonEsc(cfgGw) + "\"";
  j += ",\"ap\":"; j += apMode ? "1" : "0";
  j += "}";
  web.send(200, "application/json; charset=utf-8", j);
}

void webSaveConfig() {
  String ssid = web.arg("ssid"); ssid.trim();
  String pass = web.arg("pass");
  String uid  = web.arg("uid");  uid.trim();
  String gw   = web.arg("gw");    gw.trim();
  if (!ssid.length() || ssid.length() > 32 || !uid.length() || uid.length() > 64 ||
      (gw.length() && !validIp(gw))) {
    web.send(400, "application/json; charset=utf-8",
             "{\"ok\":0,\"err\":\"WiFi 名称/私钥/网关 IP 不合法\"}");
    return;
  }
  prefs.putString("ssid", ssid);
  if (pass.length()) prefs.putString("pass", pass);  // 留空表示不改密码
  prefs.putString("uid", uid);
  if (gw.length()) {                 // 兼容旧网页：把主网关设为第 1 台
    if (!gwCount) gwCount = 1;
    if (gws[0].ip != gw) {
      gws[0].client.stop();
      gws[0].m_loggedIn = false; gws[0].m_haveCoord = false;
      gws[0].ip = gw;
      saveGws();
    }
  }
  web.send(200, "application/json; charset=utf-8",
           "{\"ok\":1,\"msg\":\"已保存，设备 1 秒后重启并连接新配置\"}");
  restartAt = millis() + 900;
  Serial.println("配置已保存，即将重启");
}

// ---- 设备名称 ----
void webSetName() {
  String topic = web.arg("topic");
  String name  = web.arg("name"); name.trim();
  if (!topic.length() || name.length() > 36) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"名称过长\"}");
    return;
  }
  for (int i = 0; i < devCount; i++) {
    if (topic == String(devs[i].topic)) {
      String nk = "n" + String(devs[i].topic);
      if (name.length()) prefs.putString(nk.c_str(), name);   // 空 = 恢复默认：删除 key，不占 NVS
      else prefs.remove(nk.c_str());
      web.send(200, "application/json; charset=utf-8", "{\"ok\":1}");
      return;
    }
  }
  web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"no such topic\"}");
}

// ---- 立即扫线（新挂上的总线模块自动上线） ----
void webScan() {
  int n = 0;
  for (int gi = 0; gi < gwCount; gi++) {
    if (!gws[gi].ip.length()) continue;
    curGw = gi;
    if (gws[gi].client.connected() && gws[gi].m_loggedIn) { startDiscoverySweep(); n++; }
  }
  if (!n) {
    web.send(503, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"网关离线\"}");
    return;
  }
  snprintf(lastBindMsg, sizeof(lastBindMsg), "已触发总线扫线，等待终端上线");
  lastBindMsgMs = millis();
  web.send(200, "application/json; charset=utf-8", "{\"ok\":1}");
}

// ---- 总线面板 / 墙开按键绑定 ----
bool webTidArg(const char* key, uint8_t* out) {
  String s = web.arg(key);
  s.toUpperCase();
  s.replace(":", ""); s.replace("-", ""); s.replace(" ", "");
  return hexToBytes(s.c_str(), out, 8);
}

void webBind() {
  String mode = web.arg("mode");
  uint8_t tid[8], target[8];
  bool haveTid    = webTidArg("panel", tid);
  bool haveTarget = webTidArg("target", target);
  int key = web.arg("key").toInt();
  int g   = web.hasArg("g") ? web.arg("g").toInt() : 1;
  int ch  = web.arg("ch").toInt();
  int gch = web.arg("gch").toInt();
  if (g != 1 && g != 2 && g != 3 && g != 4 && g != 0xF0) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"手势不合法\"}");
    return;
  }
  int online = firstOnlineGw();
  if (online < 0) {
    web.send(503, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"网关离线\"}");
    return;
  }
  curGw = online;
  // 高级绑定：优先定向到面板/目标终端所在网关
  uint8_t* routeTid = haveTid ? tid : (haveTarget ? target : nullptr);
  if (routeTid) { int ti = findTerm(routeTid); if (ti >= 0) curGw = terms[ti].gw; }
  String msg;
  if (mode == "easy") {
    // 简易绑定：只选一盏灯，自动反查 TID + 本地通道，发学习绑定帧
    String topic = web.arg("topic");
    int di = -1;
    for (int i = 0; i < devCount; i++)
      if (topic == String(devs[i].topic)) { di = i; break; }
    if (di < 0 || !CATS[devs[di].cat].writable) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"请选择一盏可控灯\"}");
      return;
    }
    curGw = devs[di].gw;              // 学习绑定帧发到这盏灯所在的网关
    String nm = devNameOf(di);
    if (!nm.length()) nm = devs[di].topic;
    startLearnBind(devs[di].gw, devs[di].tid, devs[di].route, nm.c_str());
    msg = "已启动 30 秒学习绑定，请在 30 秒内到现场按一下要用的墙开/面板按键；成功或失败都会通知";
    gch = 0;
  } else if (mode == "learn") {
    if (!haveTarget || ch < 1 || ch > 64) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"需选目标模块与通道\"}");
      return;
    }
    // key=0 + op=BIND -> 网关进入约 30 秒学习模式，现场按一次面板/墙开键即完成绑定
    int ti = findTerm(target);
    int tgi = (ti >= 0) ? terms[ti].gw : curGw;
    char nm[48];
    snprintf(nm, sizeof(nm), "模块%s CH%d", tidHexStr(target).c_str(), (int)ch);
    startLearnBind(tgi, target, (uint8_t)ch, nm);
    msg = "已启动 30 秒学习模式，请在 30 秒内现场按一次墙开/面板按键；成功或失败都会通知";
  } else if (mode == "bind") {
    if (!haveTid || key < 1 || key > 10) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"需选面板 TID 与键号 1..10\"}");
      return;
    }
    if (gch < 1 || gch > 254) gch = haveTarget ? globalChFor(target, ch) : 0;
    if (gch < 1 || gch > 254) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"无法自动换算全局通道（终端 hw/phy 未知），请手填全局通道号，或改用学习绑定\"}");
      return;
    }
    sendPanelKeyCmd(tid, PANEL_OP_BIND, PANEL_TYPE_SWITCH,
                    (uint8_t)gch, 0, (uint8_t)key, (uint8_t)g);
    snprintf(lastBindMsg, sizeof(lastBindMsg),
             "绑定已下发：面板键%d 手势0x%02X -> 全局通道%d（待网关回执）", key, g, gch);
    msg = "绑定帧已下发，全局通道 " + String(gch);
  } else if (mode == "unbind") {
    if (!haveTid || key < 1 || key > 10) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"需选面板 TID 与键号 1..10\"}");
      return;
    }
    sendPanelKeyCmd(tid, PANEL_OP_UNBIND, PANEL_TYPE_HA_EVT, 0, 0, (uint8_t)key, (uint8_t)g);
    snprintf(lastBindMsg, sizeof(lastBindMsg), "解绑已下发：面板键%d 手势0x%02X", key, g);
    msg = "解绑帧已下发";
  } else {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"unknown mode\"}");
    return;
  }
  lastBindMsgMs = millis();
  Serial.println(lastBindMsg);
  web.send(200, "application/json; charset=utf-8",
           "{\"ok\":1,\"msg\":\"" + jsonEsc(msg) + "\",\"gch\":" + String(gch) + "}");
}

// ---- 房间管理：新建/删除房间、把设备加入或移出房间 ----
void webRoomManage() {
  if (web.hasArg("add")) {
    String r = web.arg("add"); r.trim();
    if (!r.length() || r.length() > 20 || roomCount >= MAX_ROOMS) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"房间名 1~20 字，或已达 16 个上限\"}");
      return;
    }
    for (int i = 0; i < roomCount; i++) if (roomList[i] == r) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"房间已存在\"}");
      return;
    }
    roomList[roomCount++] = r;
    saveRooms();
    web.send(200, "application/json; charset=utf-8", "{\"ok\":1,\"msg\":\"已新建房间\"}");
    return;
  }
  if (web.hasArg("del")) {
    String r = web.arg("del"); r.trim();
    int di = -1;
    for (int i = 0; i < roomCount; i++) if (roomList[i] == r) { di = i; break; }
    if (di < 0) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"房间不存在\"}");
      return;
    }
    for (int i = di; i + 1 < roomCount; i++) roomList[i] = roomList[i + 1];
    roomCount--;
    saveRooms();
    for (int i = 0; i < devCount; i++) {
      if (roomOf(i) == r) prefs.remove(("r" + String(devs[i].topic)).c_str());
    }
    web.send(200, "application/json; charset=utf-8", "{\"ok\":1,\"msg\":\"已删除房间\"}");
    return;
  }
  if (web.hasArg("topic")) {
    String topic = web.arg("topic");
    String r = web.arg("room"); r.trim();
    if (r.length() > 20) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"房间名过长\"}");
      return;
    }
    bool valid = !r.length();
    for (int i = 0; i < roomCount; i++) if (roomList[i] == r) valid = true;
    if (!valid) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"房间不存在，请先新建\"}");
      return;
    }
    for (int i = 0; i < devCount; i++) {
      if (topic == String(devs[i].topic)) {
        String k = "r" + String(devs[i].topic);
        if (k.length() > 15) k = k.substring(0, 15);
        if (r.length()) prefs.putString(k.c_str(), r);
        else prefs.remove(k.c_str());
        web.send(200, "application/json; charset=utf-8", "{\"ok\":1}");
        return;
      }
    }
    web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"no such topic\"}");
    return;
  }
  web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"bad args\"}");
}

// ---- 删除离线终端 / 恢复已删除终端 ----
void webTermAction() {
  String mode = web.arg("mode");
  uint8_t tid[8];
  if (!webTidArg("tid", tid)) {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"TID 需 16 位十六进制\"}");
    return;
  }
  if (mode == "del") {
    addIgnored(tid);
    int ti = findTerm(tid);
    if (ti >= 0) {
      for (int i = ti; i + 1 < termCount; i++) terms[i] = terms[i + 1];
      termCount--;
    }
    removeDevsByTid(tid);
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已删除终端及其设备通道，可在下方恢复\"}");
  } else if (mode == "restore") {
    removeIgnored(tid);
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已移出忽略列表，下次扫线会重新发现\"}");
  } else if (mode == "name") {
    String name = web.arg("name"); name.trim();
    if (name.length() > 24) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"名称过长（最多 24 字）\"}");
      return;
    }
    if (name.length()) prefs.putString(termNameKey(tid).c_str(), name);
    else prefs.remove(termNameKey(tid).c_str());
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"模块名称已保存\"}");
  } else {
    web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"unknown mode\"}");
  }
}

// ---- 删除/恢复离线设备：只允许删除所属网关离线的设备；删除后写入忽略表，重启/重连不再自动加回 ----
void webDevDel() {
  String act = web.arg("act");
  if (act == "del") {
    String topic = web.arg("topic");
    int idx = -1;
    for (int i = 0; i < devCount; i++) if (topic == String(devs[i].topic)) { idx = i; break; }
    if (idx < 0) {
      web.send(404, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"未找到该设备\"}");
      return;
    }
    int g = devs[idx].gw;
    bool gwOn = (g >= 0 && g < MAX_GWS && gws[g].client.connected() && gws[g].m_loggedIn);
    if (gwOn) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"仅支持删除离线设备（该设备所属网关在线）\"}");
      return;
    }
    if (ignDevCount >= MAX_IGN_DEV) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"已删除设备已达上限 32 路\"}");
      return;
    }
    String nm = devNameOf(idx);
    uint8_t tid[8]; memcpy(tid, devs[idx].tid, 8);
    uint8_t fam = devs[idx].family, rt = devs[idx].route;
    addIgnDev(tid, fam, rt, devs[idx].topic);
    removeDevByTopic(topic.c_str());
    invalidateStateCache();
    String m = "已删除离线设备";
    if (nm.length()) m += "「" + nm + "」";
    m += "，可在页面底部恢复";
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"" + jsonEsc(m) + "\"}");
    return;
  }
  if (act == "restore") {
    if (!web.hasArg("i")) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"缺少记录序号\"}");
      return;
    }
    int i = web.arg("i").toInt();
    if (i < 0 || i >= ignDevCount) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"记录不存在\"}");
      return;
    }
    removeIgnDev(i);
    invalidateStateCache();
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已恢复：所属网关重新上线或下次上报后会回到原主题\"}");
    return;
  }
  web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"act 需为 del/restore\"}");
}

// ---- 主动开启 AP 配网热点 ----
void startApMode() {
  apMode = true;
  WiFi.mode(WIFI_AP_STA);
  WiFi.softAP(AP_SSID);
  dnsServer.start(53, "*", WiFi.softAPIP());
  Serial.printf("配网热点已开启 %s -> http://%s/\n",
                AP_SSID, WiFi.softAPIP().toString().c_str());
}

void webApMode() {
  if (web.hasArg("mode") && web.arg("mode") == "off") {
    if (apMode) {
      apMode = false;
      dnsServer.stop();
      WiFi.softAPdisconnect(true);
      WiFi.mode(WIFI_STA);
      Serial.println("配网热点已关闭，恢复纯 STA 模式");
    }
    web.send(200, "application/json; charset=utf-8", "{\"ok\":1,\"msg\":\"已关闭配网热点\"}");
    return;
  }
  if (!apMode) startApMode();
  web.send(200, "application/json; charset=utf-8",
           "{\"ok\":1,\"msg\":\"配网热点已开启\",\"ap\":\"" + WiFi.softAPIP().toString() + "\"}");
}

// ---- 扫描附近 WiFi 热点（配网时选网）----
void webWifiScan() {
  int n = WiFi.scanNetworks(false, true);
  if (n < 0) n = 0;
  String ss[40]; int rs[40]; int cnt = 0;
  for (int i = 0; i < n && cnt < 40; i++) {
    String s = WiFi.SSID(i);
    if (!s.length()) continue;
    int r = WiFi.RSSI(i);
    int k = -1;
    for (int j = 0; j < cnt; j++) if (ss[j] == s) { k = j; break; }
    if (k >= 0) { if (r > rs[k]) rs[k] = r; }
    else { ss[cnt] = s; rs[cnt] = r; cnt++; }
  }
  String j = "{\"ok\":1,\"nets\":[";
  for (int i = 0; i < cnt; i++) {
    if (i) j += ",";
    j += "{\"s\":\"" + jsonEsc(ss[i]) + "\",\"r\":" + String(rs[i]) + "}";
  }
  j += "]}";
  web.send(200, "application/json; charset=utf-8", j);
  WiFi.scanDelete();
}

// ---- 局域网网关扫描：后台状态机逐批探测 /24 网段的 3030 端口 ----
void addGwFound(const char* ip, uint8_t kind, const char* cid = "") {
  for (int i = 0; i < gwFoundCount; i++)
    if (strcmp(gwFound[i].ip, ip) == 0) {
      if (kind < gwFound[i].kind) gwFound[i].kind = kind;
      if (cid && cid[0]) strncpy(gwFound[i].cid, cid, 16);
      return;
    }
  if (gwFoundCount >= GW_SCAN_MAX_FOUND) return;
  memset(&gwFound[gwFoundCount], 0, sizeof(gwFound[gwFoundCount]));
  strncpy(gwFound[gwFoundCount].ip, ip, 15);
  gwFound[gwFoundCount].ip[15] = 0;
  gwFound[gwFoundCount].kind = kind;
  if (cid) strncpy(gwFound[gwFoundCount].cid, cid, 16);
  gwFoundCount++;
}

bool parseUdp1011(const uint8_t* raw, size_t n, char* ipOut, uint8_t cidOut[8]) {
  uint8_t buf[20];
  if (n == 40) {                       // ASCII hex 形式
    if (!hexToBytes((const char*)raw, buf, 20)) return false;
  } else if (n == 20) {
    memcpy(buf, raw, 20);
  } else return false;
  static const uint8_t HEAD[5] = {0x61, 0x16, 0x00, 0x0D, 0x01};
  if (memcmp(buf, HEAD, 5) != 0 || buf[18] != 0x71 || buf[19] != 0x17) return false;
  uint16_t sum = 0;
  for (int i = 4; i < 18; i++) sum += buf[i];
  if ((sum & 0xFF) != 255) return false;
  uint8_t a = buf[5], b = buf[6], c = buf[7], d = buf[8];
  if (a == 0 || a >= 224 || (a == 127) || (a == 169 && b == 254)) return false;
  snprintf(ipOut, 16, "%u.%u.%u.%u", a, b, c, d);
  memcpy(cidOut, buf + 9, 8);
  uint8_t all0 = 0, allF = 0;
  for (int i = 0; i < 8; i++) { all0 |= cidOut[i]; allF &= cidOut[i]; }
  return (all0 != 0 && allF != 0xFF);  // 排除 0000000000000000 / FFFFFFFFFFFFFFFF
}

void handleUdp1011Beacon(const char* ip, const uint8_t* cid) {
  int bi = -1;
  for (int i = 0; i < beaconCount; i++)
    if (strcmp(beacons[i].ip, ip) == 0 && memcmp(beacons[i].cid, cid, 8) == 0) { bi = i; break; }
  if (bi < 0) {
    if (beaconCount < MAX_BEACONS) {
      bi = beaconCount++;
      strncpy(beacons[bi].ip, ip, 15); beacons[bi].ip[15] = 0;
      memcpy(beacons[bi].cid, cid, 8);
      char hx[17]; tidHex(cid, hx);
      Serial.printf("UDP 1011 广播发现网关 %s coord=%s\n", ip, hx);
      addGwFound(ip, 3, hx);
    }
  }
  if (bi >= 0) beacons[bi].seenMs = millis();

  // coord_id 身份核对：同一台网关 DHCP 换了 IP 时自动更新配置并重连
  for (int i = 0; i < gwCount; i++) {
    if (!gws[i].ip.length() || !gws[i].m_haveCoord) continue;
    if (memcmp(gws[i].m_coordId, cid, 8) != 0) continue;
    if (gws[i].ip != ip) {
      Serial.printf("网关#%d DHCP 换 IP: %s -> %s，自动更新\n", i + 1, gws[i].ip.c_str(), ip);
      gws[i].client.stop();
      gws[i].ip = ip;
      gws[i].m_rxLen = 0; gws[i].m_loggedIn = false; gws[i].m_haveCoord = false;
      gws[i].m_failCount = 0; gws[i].m_loginMs = 0;
      gws[i].m_lastConnectTryMs = millis() - 10000;
      saveGws();
    }
    break;
  }

  // 新广播到的网关（不在列表且未被忽略）自动加入网关列表
  autoAddGw(ip);
}

void pollUdp1011() {
  if (WiFi.status() != WL_CONNECTED) return;
  int n = udp1011.parsePacket();
  int guard = 0;
  while (n > 0 && guard++ < 8) {
    uint8_t buf[64];
    int r = udp1011.read(buf, min(n, (int)sizeof(buf)));
    udp1011.flush();
    char ip[16]; uint8_t cid[8];
    if (r > 0 && parseUdp1011(buf, (size_t)r, ip, cid)) handleUdp1011Beacon(ip, cid);
    n = udp1011.parsePacket();
  }
}

void gwScanStart() {
  if (WiFi.status() != WL_CONNECTED) return;
  IPAddress ip = WiFi.localIP();
  gwScanPrefix = String(ip[0]) + "." + String(ip[1]) + "." + String(ip[2]) + ".";
  gwScanIdx = 1;
  gwScanActive = true;
  gwScanDone = false;
  gwFoundCount = 0;
  gwScanStartMs = millis();
  gwLastAutoScanMs = millis();          // 任何一次扫描都重置自动扫描计时
  // 先把被动收到的 UDP 1011 广播网关列出来（并自动添加），避免重复探测其 3030
  for (int i = 0; i < beaconCount; i++) {
    char hx[17]; tidHex(beacons[i].cid, hx);
    addGwFound(beacons[i].ip, 3, hx);
    autoAddGw(beacons[i].ip);
  }
  Serial.printf("开始扫描网关 %s1~254 : 3030 + UDP 1011%s\n", gwScanPrefix.c_str(), gwScanAuto ? "（自动）" : "");
}

void gwScanStep() {
  if (!gwScanActive) return;
  String self = WiFi.localIP().toString();
  int batch = gwScanAuto ? 2 : 4;             // 自动扫描每轮只探 2 个 IP，减少对网页/控制的阻塞
  int tmo   = gwScanAuto ? 100 : 120;
  for (int k = 0; k < batch && gwScanIdx <= 254; k++, gwScanIdx++) {
    String host = gwScanPrefix + String(gwScanIdx);
    if (host == self) continue;                    // 跳过 ESP32 自己
    int cfgIdx = -1;
    for (int i = 0; i < gwCount; i++) if (gws[i].ip == host) { cfgIdx = i; break; }
    if (cfgIdx >= 0) {
      // 已接入的网关绝不探测其 3030（P8S 只允许一路 TCP，探测会挤掉现有会话），按当前会话状态列出
      if (gws[cfgIdx].client.connected() && gws[cfgIdx].m_loggedIn) addGwFound(host.c_str(), 1);
      continue;
    }
    uint8_t kind = 0;
    WiFiClient probe;
    if (probe.connect(host.c_str(), GATEWAY_PORT, tmo)) { probe.stop(); kind = 1; }
    else {
      WiFiClient probe2;                            // P8S/P9S 的 USR-WIFI232 配置网页
      if (probe2.connect(host.c_str(), 80, tmo - 20)) { probe2.stop(); kind = 2; }
    }
    if (kind) {
      addGwFound(host.c_str(), kind);
      Serial.printf("扫描发现 %s (%s)%s\n", host.c_str(),
                    kind == 1 ? "3030 网关" : "80 网页设备，可能是 P9S", kind == 1 ? "，自动添加" : "");
      if (kind == 1) autoAddGw(host.c_str());       // 3030 网关：自动加入；仅 80 的网页设备不自动加
    }
  }
  if (gwScanIdx > 254 || millis() - gwScanStartMs > 120000) {
    gwScanActive = false;
    gwScanDone = true;
    Serial.printf("网关扫描完成，发现 %d 台，当前已配置 %d 台\n", gwFoundCount, configuredGwCount());
  }
}

void webGwScan() {
  if (web.hasArg("mode") && web.arg("mode") == "start") { gwScanAuto = false; gwScanStart(); }
  String j = "{\"ok\":1,\"active\":"; j += gwScanActive ? "1" : "0";
  j += ",\"done\":"; j += gwScanDone ? "1" : "0";
  j += ",\"pct\":"; j += (int)((gwScanIdx * 100L) / 254);
  j += ",\"found\":[";
  for (int i = 0; i < gwFoundCount; i++) {
    if (i) j += ",";
    j += "{\"ip\":\""; j += gwFound[i].ip; j += "\",\"k\":"; j += (int)gwFound[i].kind;
    if (gwFound[i].cid[0]) j += ",\"cid\":\"" + String(gwFound[i].cid) + "\"";
    j += "}";
  }
  j += "]}";
  web.send(200, "application/json; charset=utf-8", j);
}

// ---- 多网关管理：列出 / 扫描后添加 / 删除 ----
void webGateway() {
  String mode = web.arg("mode");
  String ip   = web.arg("ip"); ip.trim();
  if (mode == "allow") {                 // 取消忽略：恢复自动发现
    if (!validIp(ip)) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"IP 不合法\"}"); return;
    }
    gwIgnDel(ip);
    invalidateStateCache();
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已恢复自动发现 " + jsonEsc(ip) + "\"}");
    return;
  }
  if (mode == "name") {
    String name = web.arg("name"); name.trim();
    if (!validIp(ip) || name.length() > 24) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"IP 或名称不合法\"}"); return;
    }
    int idx = -1;
    for (int i = 0; i < gwCount; i++) if (gws[i].ip == ip) { idx = i; break; }
    if (idx < 0) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"网关不存在\"}"); return;
    }
    gws[idx].name = name;
    String k = "gwn" + ip; if (k.length() > 15) k = k.substring(0, 15);
    if (name.length()) prefs.putString(k.c_str(), name);
    else prefs.remove(k.c_str());
    invalidateStateCache();
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"网关名称已保存\"}");
    return;
  }
  if (mode == "add") {
    if (!validIp(ip)) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"网关 IP 不合法\"}"); return;
    }
    for (int i = 0; i < gwCount; i++) if (gws[i].ip == ip) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"该网关已添加\"}"); return;
    }
    int idx = -1;
    for (int i = 0; i < gwCount; i++) if (!gws[i].ip.length()) { idx = i; break; }
    if (idx < 0 && gwCount < MAX_GWS) idx = gwCount++;
    if (idx < 0) {
      web.send(400, "application/json; charset=utf-8",
               "{\"ok\":0,\"err\":\"最多支持 4 台网关\"}"); return;
    }
    gws[idx].ip = ip;
    gwIgnDel(ip);                     // 手动添加 = 重新启用自动发现
    String nk = "gwn" + ip; if (nk.length() > 15) nk = nk.substring(0, 15);
    gws[idx].name = prefs.getString(nk.c_str(), "");
    gws[idx].client.stop();
    gws[idx].m_rxLen = 0; gws[idx].m_lastRxMs = millis();
    gws[idx].m_loggedIn = false; gws[idx].m_haveCoord = false;
    gws[idx].m_discoveryOpen = false; gws[idx].m_lastConnectTryMs = 0;
    gws[idx].m_failCount = 0; gws[idx].m_earlyFails = 0; gws[idx].m_beats = 0;
    gws[idx].m_reauths = 0; gws[idx].m_hbMode = 0;
    saveGws();
    invalidateStateCache();
    gws[idx].m_lastConnectTryMs = millis() - 10000;  // loop 下一轮立即连接，不阻塞网页响应
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已添加网关 " + jsonEsc(ip) + "，正在连接\"}");
    return;
  }
  if (mode == "del") {
    int idx = -1;
    for (int i = 0; i < gwCount; i++) if (gws[i].ip == ip) { idx = i; break; }
    if (idx < 0) {
      web.send(400, "application/json; charset=utf-8", "{\"ok\":0,\"err\":\"网关不存在\"}"); return;
    }
    gws[idx].client.stop();
    gws[idx].ip = ""; gws[idx].name = ""; gws[idx].m_rxLen = 0;
    gws[idx].m_loggedIn = false; gws[idx].m_haveCoord = false; gws[idx].m_discoveryOpen = false;
    removeDevsByGw(idx);
    int w = 0;
    for (int r = 0; r < termCount; r++) if (terms[r].gw != idx) terms[w++] = terms[r];
    termCount = w;
    // 清理绑定队列里该网关的待发项
    int n = 0;
    for (int q = bindQHead; q != bindQTail; q = (q + 1) % MAX_BINDQ) {
      if (bindQ[q].gw != idx) { bindQ[n] = bindQ[q]; n++; }
    }
    bindQHead = 0; bindQTail = n;
    saveGws();
    gwIgnAdd(ip);                     // 记入忽略表：自动扫描不会把它加回（手动添加可恢复）
    invalidateStateCache();
    web.send(200, "application/json; charset=utf-8",
             "{\"ok\":1,\"msg\":\"已移除网关 " + jsonEsc(ip) + " 及其设备；自动扫描不会再把它加回，手动添加可恢复\"}");
    return;
  }
  String j = "{\"ok\":1,\"gws\":[";
  for (int i = 0, k = 0; i < gwCount; i++) {
    if (!gws[i].ip.length()) continue;
    if (k++) j += ",";
    j += "{\"ip\":\"" + jsonEsc(gws[i].ip) + "\",\"i\":" + String(i) +
         ",\"n\":\"" + jsonEsc(gws[i].name) + "\"" +
         ",\"on\":" + String((gws[i].client.connected() && gws[i].m_loggedIn) ? 1 : 0) + "}";
  }
  j += "]}";
  web.send(200, "application/json; charset=utf-8", j);
}

void webSetup() {
  web.on("/",          HTTP_GET,  webSendRoot);
  web.on("/api/state", HTTP_GET,  webSendState);
  web.on("/api/dev",   HTTP_GET,  webDevState);
  web.on("/api/set",   HTTP_GET,  webSetDevice);
  web.on("/api/config", HTTP_GET,  webGetConfig);
  web.on("/api/config", HTTP_POST, webSaveConfig);
  web.on("/api/name",   HTTP_GET,  webSetName);
  web.on("/api/room",   HTTP_GET,  webRoomManage);
  web.on("/api/term",   HTTP_GET,  webTermAction);
  web.on("/api/devdel", HTTP_GET,  webDevDel);
  web.on("/api/apmode", HTTP_GET,  webApMode);
  web.on("/api/wifiscan", HTTP_GET, webWifiScan);
  web.on("/api/gwscan", HTTP_GET,  webGwScan);
  web.on("/api/gateway", HTTP_GET, webGateway);
  web.on("/api/scan",  HTTP_GET,  webScan);
  web.on("/api/bind",  HTTP_GET,  webBind);
  web.on("/api/ota",   HTTP_GET,  webOtaInfo);
  web.on("/api/ota",   HTTP_POST, webOtaResponse, webOtaUpload);
  web.on("/api/reboot", HTTP_GET, webReboot);
  web.on("/api/meter",  HTTP_GET, webMeter);
  web.on("/api/energy", HTTP_GET, webEnergy);
  web.on("/api/hb",     HTTP_GET, webHbMode);
  web.on("/api/raw",    HTTP_GET, webRaw);
  web.on("/api/roomop", HTTP_GET, webRoomOp);
  web.on("/api/scene",  HTTP_GET, webScene);
  web.onNotFound([](){ web.send(404, "text/plain", "404"); });
  web.begin();
  Serial.printf("本地网页已启动: http://%s/\n",
                (apMode ? WiFi.softAPIP() : WiFi.localIP()).toString().c_str());
}

void setup() {
  Serial.begin(115200);
  delay(300);
  loadConfig();
  Serial.printf("配置: WiFi=%s 网关=%s 巴法云UID=%s\n",
                cfgSsid.c_str(), cfgGw.c_str(), cfgUid.c_str());

  // 预置客厅 8 路，保证主题顺序与旧版一致：light002 ~ light7002
  uint8_t livingTid[8];
  if (hexToBytes("081AE101181102D7", livingTid, 8)) {
    noteTerminal(livingTid, 0x0008, nullptr, 0);  // 扫线重绑时确保客厅 8 路不丢
    for (uint8_t ch = 1; ch <= 8; ch++) {
      int i = findOrRegisterDev(livingTid, 0x11, ch);
      if (i >= 0) devs[i].power = 0;
    }
  }
  Serial.printf("已预置 %d 个设备通道\n", devCount);

  WiFi.mode(WIFI_STA);
  WiFi.begin(cfgSsid.c_str(), cfgPass.c_str());
  Serial.print("连接 WiFi ");
  Serial.print(cfgSsid);
  int tries = 0;
  while (WiFi.status() != WL_CONNECTED && tries++ < 30) {  // 最多等 15 秒
    delay(500);
    Serial.print(".");
  }
  Serial.println();
  if (WiFi.status() != WL_CONNECTED) {
    // 连不上已保存的 WiFi：自动开 AP 配网热点，网页仍可访问来改配置，不会变砖
    startApMode();
    Serial.printf("WiFi 连接失败，已开启配网热点 %s -> http://%s/\n",
                  AP_SSID, WiFi.softAPIP().toString().c_str());
    webSetup();
    return;
  }
  Serial.print("IP: ");
  Serial.println(WiFi.localIP());
  udp1011.begin(1011);   // 被动接收网关 1011 广播，用于快速发现 / DHCP 换 IP 自愈
  for (int i = 0; i < gwCount; i++) if (gws[i].ip.length()) connectGateway(i);
  connectMqtt();
  webSetup();
}

void loop() {
  web.handleClient();                       // AP 配网模式下也要能访问网页
  if (apMode) dnsServer.processNextRequest();
  if (restartAt && millis() >= restartAt) {
    Serial.println("重启以应用新配置");
    ESP.restart();
  }
  if (WiFi.status() != WL_CONNECTED) {
    if (apMode) return;                     // AP 配网模式只跑网页
    static unsigned long lastWifiTry = 0;
    if (millis() - lastWifiTry > 15000) { lastWifiTry = millis(); WiFi.reconnect(); }
    delay(500);
    return;
  }
  if (!mqtt.connected()) {
    static unsigned long lastTry = 0;
    if (millis() - lastTry > 5000) { lastTry = millis(); connectMqtt(); }
  }
  mqtt.loop();

  bool triedConnect = false;                 // 每轮最多发起一次重连，网页不被长时间阻塞
  for (int gi = 0; gi < gwCount; gi++) {
    if (!gws[gi].ip.length()) continue;
    curGw = gi;                             // 之后所有帧函数默认路由到该网关
    Gateway& g = gws[gi];
    if (!g.client.connected()) {
      noteEarlyDisconnect(gi);
      // 连续失败时指数退避（8s→14s→20s…），避免把只允许 1 路 TCP 的 P8S 打死
      unsigned long backoff = 8000UL + (unsigned long)g.m_failCount * 6000UL;
      if (!triedConnect && millis() - g.m_lastConnectTryMs > backoff) {
        triedConnect = true;
        connectGateway(gi);
      }
      continue;
    }
    while (g.client.available()) {
      uint8_t tmp[128];
      int n = g.client.read(tmp, sizeof(tmp));
      if (n > 0) {
        if (g.m_rxLen + n <= RXBUF_SIZE) {
          memcpy(g.m_rxBuf + g.m_rxLen, tmp, n);
          g.m_rxLen += n;
          g.m_lastRxMs = millis();
          parseStream();
        } else g.m_rxLen = 0;
      }
    }
    if (g.m_discoveryOpen && g.m_loggedIn && millis() - g.m_lastSweepMs > DISCOVERY_SWEEP_MS) {
      sendDiscovery(false);
      g.m_discoveryOpen = false;
      Serial.printf("网关#%d 本次总线扫线窗口结束\n", gi + 1);
    }
    if (g.m_loggedIn && millis() - g.m_lastSweepMs > DISCOVERY_PERIOD_MS &&
        millis() - lastUserCmdMs > 60000UL && cmdQLen() == 0) {
      startDiscoverySweep();   // 周期性重扫，仅在 60 秒无操作时启动，避免打断开关控制
    }
    if (millis() - g.m_lastRxMs > 150000UL) {
      Serial.printf("网关#%d 长时间无响应，主动重连\n", gi + 1);
      g.client.stop();
    }
  }

  drainCmdQueue();   // 先补发网关恢复期间暂存的开关指令
  retrySwitchAck();  // 开关 1 秒未收到回报自动补发一次
  drainBindQueue();  // 逐条发送 CMD 0x0A，间隔 120ms 避免总线拥塞
  // 每 60 秒全量同步一次可控设备状态（按键事件类不参与，避免重复推送旧事件）
  if (mqtt.connected() && millis() - lastMqttSyncMs > 60000) {
    lastMqttSyncMs = millis();
    for (int i = 0; i < devCount; i++) {
      if (CATS[devs[i].cat].writable && !isEventFamily(devs[i].family))
        publishDevState(i, true);
    }
  }
  pollUdp1011();  // UDP 1011 广播监听（coord_id 身份核对 / DHCP 换 IP 自愈）
  learnTick();    // 30 秒学习绑定窗口：到点未按键或网关断开 -> 生成失败通知
  sceneTick();    // 场景录制倒计时到点：对比设备状态变化并自动添加场景
  gwScanStep();   // 网关扫描后台状态机（每轮只探 4 个 IP，不阻塞主流程）
  // 自动扫描并自动添加新网关：启动 15 秒后首次，之后每 5 分钟一次；
  // 仅在有槽位、且最近 60 秒无用户操作、没有待发指令时触发，避免和开关控制抢总线
  if (!gwScanActive && configuredGwCount() < MAX_GWS &&
      (gwLastAutoScanMs == 0 ? millis() > GW_AUTOSCAN_FIRST : millis() - gwLastAutoScanMs > GW_AUTOSCAN_PERIOD) &&
      (lastUserCmdMs == 0 || millis() - lastUserCmdMs > 60000UL) && cmdQLen() == 0 && !lrnActive && !scnRec) {
    gwScanAuto = true;
    gwScanStart();
  }
  otaPoll();      // URL 网络升级分块下载（不阻塞网页与网关通信）
  meterPoll();    // P9 电表用电量周期查询
}
