/*
 * ThinkHome P8S <-> 巴法云 ESP32 独立网桥（多 8 路模块自动发现版）
 * ------------------------------------------------------------------
 * ESP32 不接任何线到八路主机，仅 WiFi：
 *
 *   巴法云 App / 小爱 / 小度 <--MQTT 9501--> ESP32 <--WiFi--> P8S 192.168.x.x:3030
 *
 * 支持同一台 P8S 下挂多台 8 路模块（最多 4 台 = 32 路）。
 * 新增模块挂到 P8S 的 RS-485 总线后，ESP32 从 CMD 0x90 状态上报自动识别
 * 其 TID 并分配下一组巴法云主题，无需改代码、无需重新烧录。
 * 墙开按键由 P8S 本地处理，动作经 CMD 0x90 上报，由 ESP32 同步到巴法云。
 *
 * 依赖：Arduino IDE 安装 esp32 开发板包 + PubSubClient 库
 * 安全：只映射照明回路，不要把总闸/冰箱/弱电箱接进公网主题。
 */

#include <WiFi.h>
#include <WiFiClient.h>
#include <PubSubClient.h>

// ======================= 只需改这 3 处 =======================
const char* WIFI_SSID   = "你的WiFi名称";
const char* WIFI_PASS   = "你的WiFi密码";
const char* BEMFA_UID   = "巴法云用户私钥UID";   // 巴法云控制台复制
const char* GATEWAY_IP  = "192.168.x.x";        // P8S
const uint16_t GATEWAY_PORT = 3030;
// ============================================================

// 已知终端 TID 固定到主题组，保证顺序不漂移；新终端自动追加到空闲组。
// 每组 8 路，主题为 light{n}002（n = 组号*8 + CH-1），全部以 002 结尾（灯具品类）。
//   组 0: light002, light1002 ~ light7002        (081AE...02D7 客厅 0D2D)
//   组 1: light8002, light9002 ~ light15002      (081BE...11A1 P8C 灯控 43 / 1A1)
//   组 2: light16002 ~ light23002                (新模块自动占用)
//   组 3: light24002 ~ light31002                (新模块自动占用)
#define MAX_MODULES 4
const char* PRESET_TIDS[MAX_MODULES] = {
  "081AE101181102D7",
  "081BE101181111A1",
  "",
  ""
};

const char* BEMFA_HOST = "bemfa.com";
const uint16_t BEMFA_PORT = 9501;

struct Module {
  uint8_t  tid[8];
  bool     active;
  bool     chState[9];   // 1..8
};
static Module mods[MAX_MODULES];
static int    modCount = 0;

WiFiClient   gwClient;
WiFiClient   mqttClient;
PubSubClient mqtt(mqttClient);

bool    haveCoord        = false;
uint8_t coordId[8];
unsigned long lastRxMs       = 0;
unsigned long lastMqttSyncMs = 0;
unsigned long sessionStartMs = 0;
bool    discoveryOpen        = false;
bool    loggedIn             = false;

#define RXBUF_SIZE 1024
uint8_t rxBuf[RXBUF_SIZE];
size_t  rxLen = 0;

void dbg(const char* msg) { Serial.println(msg); }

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

String topicFor(int modIdx, int ch) {
  int n = modIdx * 8 + (ch - 1);   // 0..31
  if (n == 0) return String("light002");
  char buf[24];
  snprintf(buf, sizeof(buf), "light%d002", n);
  return String(buf);
}

void printMapping() {
  Serial.println("========== 当前模块/主题映射 ==========");
  for (int m = 0; m < modCount; m++) {
    Serial.printf("模块 #%d TID=", m + 1);
    printTid(mods[m].tid);
    Serial.printf("  主题 %s ~ %s\n",
                  topicFor(m, 1).c_str(), topicFor(m, 8).c_str());
  }
  Serial.println("=======================================");
}

// 按 TID 查找；未注册则占用下一个空闲组并订阅其 /set 主题
int findOrRegisterModule(const uint8_t* tid) {
  for (int m = 0; m < modCount; m++) {
    if (memcmp(mods[m].tid, tid, 8) == 0) return m;
  }
  if (modCount >= MAX_MODULES) return -1;
  int idx = modCount++;
  memcpy(mods[idx].tid, tid, 8);
  mods[idx].active = true;
  for (int ch = 1; ch <= 8; ch++) mods[idx].chState[ch] = false;
  Serial.print("发现新 8 路模块 TID=");
  printTid(tid);
  Serial.printf(" -> 分配主题组 #%d (%s ~ %s)\n", idx + 1,
                topicFor(idx, 1).c_str(), topicFor(idx, 8).c_str());
  if (mqtt.connected()) {
    for (int ch = 1; ch <= 8; ch++) {
      String sub = topicFor(idx, ch) + "/set";
      mqtt.subscribe(sub.c_str(), 0);
    }
  }
  printMapping();
  return idx;
}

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
  uint8_t frame[64];
  size_t n = buildFrame(frame, cmd, data, dlen);
  gwClient.write(frame, n);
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

// CMD 0x05 登录 ACK，DATA=0x01
void sendLoginOk() {
  const uint8_t data[1] = {0x01};
  sendFrame(0x05, data, 1);
}

// CMD 0x16 心跳 ACK，DATA=0xE9
void sendHeartbeatAck() {
  const uint8_t data[1] = {0xE9};
  sendFrame(0x16, data, 1);
}

// CMD 0x10 单路开关：00 | TID[8] | 00 00 00 00 | 10 11 00 00 | CH | 00 00 F0 | FF/00
void sendSwitch(int modIdx, uint8_t channel, bool on) {
  if (modIdx < 0 || modIdx >= modCount) return;
  if (channel < 1 || channel > 8) return;
  uint8_t data[22] = {0};
  memcpy(data + 1, mods[modIdx].tid, 8);
  data[13] = 0x10;
  data[14] = 0x11;
  data[17] = channel;
  data[18] = 0x00;
  data[19] = 0x00;
  data[20] = 0xF0;
  data[21] = on ? 0xFF : 0x00;
  sendFrame(0x10, data, sizeof(data));
  Serial.printf("TX 模块#%d CH%d = %s\n", modIdx + 1, channel, on ? "ON" : "OFF");
}

// CMD 0x90 状态上报解析：d[0..7]=TID, d[11]=sub, d[12]=family(0x11),
// body=d+13: [0..1]=retain, [2]=CH, [3..5]=attr, [6]=0xFF ON / 0x00 OFF
void handleStatusFrame(const uint8_t* d, size_t len) {
  if (len < 21) return;
  uint8_t sub = d[11], family = d[12];
  if (family != 0x11) return;
  if (sub != 0x11 && sub != 0x21 && sub != 0x81) return;
  const uint8_t* body = d + 13;
  if (body[0] != 0x00 || body[1] != 0x00) return;
  uint8_t ch = body[2];
  if (ch < 1 || ch > 8) return;
  const uint8_t* attr = body + 3;
  if (attr[0] != 0x00 || attr[1] != 0x00) return;
  if (attr[2] != 0x00 && attr[2] != 0xF0) return;
  if (attr[3] != 0x00 && attr[3] != 0xFF) return;
  bool on = (attr[3] == 0xFF);

  int m = findOrRegisterModule(d);
  if (m < 0) return;
  if (mods[m].chState[ch] == on) return;
  mods[m].chState[ch] = on;
  String topic = topicFor(m, ch);
  Serial.printf("RX 模块#%d CH%d = %s -> %s\n",
                m + 1, ch, on ? "ON" : "OFF", topic.c_str());
  if (mqtt.connected()) mqtt.publish(topic.c_str(), on ? "on" : "off", false);
}

void handleFrame(uint8_t seq, uint8_t len, uint8_t cmd, const uint8_t* d) {
  (void)seq;
  if (cmd == 0x03 && len >= 9) {
    memcpy(coordId, d, 8);
    haveCoord = true;
    Serial.print("认证成功 coord_id=");
    printTid(coordId);
    Serial.println();
    sendDiscovery(true);
    sendLoginOk();
    delay(150);
    sendDiscovery(true);
    sessionStartMs = millis();
    loggedIn = true;
  } else if (cmd == 0x04) {
    sendHeartbeatAck();
  } else if (cmd == 0x09 && len >= 19) {
    Serial.print("网关发现终端 TID=");
    printTid(d + 10);
    Serial.println();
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

void connectGateway() {
  haveCoord = false;
  loggedIn = false;
  discoveryOpen = false;
  rxLen = 0;
  Serial.printf("连接 ThinkHome 网关 %s:%u ...\n", GATEWAY_IP, GATEWAY_PORT);
  if (!gwClient.connect(GATEWAY_IP, GATEWAY_PORT, 8000)) {
    Serial.println("网关连接失败，5 秒后重试");
    return;
  }
  gwClient.setNoDelay(true);
  lastRxMs = millis();
  sendAuthChallenge();
  Serial.println("网关已连接，已发 CMD 0x02 认证挑战");
}

void onMqttMessage(char* topic, byte* payload, unsigned int length) {
  String t = String(topic);
  String msg;
  for (unsigned int i = 0; i < length; i++) msg += (char)payload[i];
  msg.trim();
  msg.toLowerCase();
  if (!t.endsWith("/set")) return;
  String base = t.substring(0, t.length() - 4);
  if (msg != "on" && msg != "off") return;
  for (int m = 0; m < modCount; m++) {
    for (int ch = 1; ch <= 8; ch++) {
      if (base == topicFor(m, ch)) {
        Serial.printf("MQTT %s=%s -> 模块#%d CH%d\n",
                      base.c_str(), msg.c_str(), m + 1, ch);
        sendSwitch(m, ch, msg == "on");
        return;
      }
    }
  }
  Serial.printf("MQTT 主题未映射: %s\n", base.c_str());
}

void connectMqtt() {
  mqtt.setServer(BEMFA_HOST, BEMFA_PORT);
  mqtt.setCallback(onMqttMessage);
  mqtt.setBufferSize(256);
  Serial.printf("连接巴法云 %s:%u ...\n", BEMFA_HOST, BEMFA_PORT);
  if (mqtt.connect(BEMFA_UID, "", "", 60)) {
    Serial.println("巴法云已连接，订阅 " + String(modCount * 8) + " 个主题");
    for (int m = 0; m < modCount; m++) {
      for (int ch = 1; ch <= 8; ch++) {
        String sub = topicFor(m, ch) + "/set";
        mqtt.subscribe(sub.c_str(), 0);
      }
    }
  } else {
    Serial.printf("巴法云连接失败 rc=%d\n", mqtt.state());
  }
}

void setup() {
  Serial.begin(115200);
  delay(300);
  for (int m = 0; m < MAX_MODULES; m++) {
    if (strlen(PRESET_TIDS[m]) == 0) break;
    uint8_t tid[8];
    if (!hexToBytes(PRESET_TIDS[m], tid, 8)) {
      Serial.printf("PRESET_TIDS[%d] 格式错误，需 16 位十六进制\n", m);
      while (true) delay(1000);
    }
    memcpy(mods[m].tid, tid, 8);
    mods[m].active = true;
    for (int ch = 1; ch <= 8; ch++) mods[m].chState[ch] = false;
    modCount++;
  }
  printMapping();
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  Serial.print("连接 WiFi");
  while (WiFi.status() != WL_CONNECTED) {
    delay(500);
    Serial.print(".");
  }
  Serial.println();
  Serial.print("IP: ");
  Serial.println(WiFi.localIP());
  connectGateway();
  connectMqtt();
}

void loop() {
  if (WiFi.status() != WL_CONNECTED) {
    delay(1000);
    return;
  }
  if (!mqtt.connected()) {
    static unsigned long lastTry = 0;
    if (millis() - lastTry > 5000) { lastTry = millis(); connectMqtt(); }
  }
  mqtt.loop();

  if (!gwClient.connected()) {
    static unsigned long lastTry = 0;
    if (millis() - lastTry > 5000) { lastTry = millis(); connectGateway(); }
    return;
  }

  while (gwClient.available()) {
    uint8_t tmp[128];
    int n = gwClient.read(tmp, sizeof(tmp));
    if (n > 0) {
      if (rxLen + n <= RXBUF_SIZE) {
        memcpy(rxBuf + rxLen, tmp, n);
        rxLen += n;
        lastRxMs = millis();
        parseStream();
      } else {
        rxLen = 0;
      }
    }
  }

  if (discoveryOpen && loggedIn && millis() - sessionStartMs > 35000) {
    sendDiscovery(false);
    Serial.println("发现窗口结束");
  }

  if (millis() - lastRxMs > 90000) {
    Serial.println("网关长时间无响应，主动重连");
    gwClient.stop();
  }

  // 每 60 秒全量同步所有已发现模块的状态到巴法云
  if (mqtt.connected() && millis() - lastMqttSyncMs > 60000) {
    lastMqttSyncMs = millis();
    for (int m = 0; m < modCount; m++) {
      for (int ch = 1; ch <= 8; ch++) {
        String topic = topicFor(m, ch);
        mqtt.publish(topic.c_str(), mods[m].chState[ch] ? "on" : "off", false);
      }
    }
  }
}
