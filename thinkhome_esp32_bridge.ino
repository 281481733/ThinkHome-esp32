/*
 * ThinkHome P8S/P9S <-> 巴法云 ESP32 独立网桥（零硬件改动版）
 * ------------------------------------------------------------------
 * ESP32 不接任何线到八路主机！只通过 WiFi 做协议转换：
 *
 *   巴法云 App / 小爱 / 小度
 *        |  MQTT bemfa.com:9501 (client_id = 私钥 UID)
 *        v
 *      ESP32  <--WiFi-->  P8S 192.168.x.x:3030 (5A-A5 协议)
 *
 * 不需要电脑、不需要 Home Assistant、不刷 STM32、不拆机、不改设备配置。
 * 原墙开按键与 RS-485 联动全部保留，墙开动作会同步上报巴法云。
 *
 * 依赖：Arduino IDE 安装 esp32 开发板包 + PubSubClient 库
 * 安全：只映射照明回路，不要把总闸/冰箱/弱电箱接进公网主题。
 */

#include <WiFi.h>
#include <WiFiClient.h>
#include <PubSubClient.h>

// ======================= 只需改这 4 处 =======================
const char* WIFI_SSID   = "你的WiFi名称";
const char* WIFI_PASS   = "你的WiFi密码";
const char* BEMFA_UID   = "巴法云用户私钥UID";   // 巴法云控制台复制
const char* GATEWAY_IP  = "192.168.x.x";        // P8S；P9S 改为 192.168.x.x
const uint16_t GATEWAY_PORT = 3030;

// 实测客厅八路灯控 TID（HA 里 HW_0x0008 / 0D2D）
// 若要控另一台 P8C 灯控 43 (1A1)，改成 "081BE101181111A1"
const char* TARGET_TID_HEX = "081AE101181102D7";
// ============================================================

const char* BEMFA_HOST = "bemfa.com";
const uint16_t BEMFA_PORT = 9501;

// 巴法云灯具主题（后三位 002 = 灯具品类），与 CH1..CH8 一一对应
const char* TOPICS[8] = {
  "light002", "light1002", "light2002", "light3002",
  "light4002", "light5002", "light6002", "light7002"
};

WiFiClient   gwClient;
WiFiClient   mqttClient;
PubSubClient mqtt(mqttClient);

uint8_t targetTid[8];
bool    chState[9] = {false};
bool    haveCoord  = false;
uint8_t coordId[8];
unsigned long lastRxMs       = 0;
unsigned long lastMqttSyncMs = 0;
unsigned long sessionStartMs = 0;
bool    discoveryOpen        = false;
bool    loggedIn             = false;

// 增量帧解析缓冲
#define RXBUF_SIZE 1024
uint8_t rxBuf[RXBUF_SIZE];
size_t  rxLen = 0;

void dbg(const char* msg) { Serial.println(msg); }

bool hexToBytes(const char* hex, uint8_t* out, size_t n) {
  if (strlen(hex) < n * 2) return false;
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

uint8_t checksum5a(uint8_t cmd, const uint8_t* data, size_t dlen) {
  uint32_t s = cmd;
  for (size_t i = 0; i < dlen; i++) s += data[i];
  return (uint8_t)((0xFF - (s & 0xFF)) & 0xFF);
}

// 构造 5A-A5 帧：5A A5 | SEQ | LEN | CMD | DATA | CK | 5B B5
size_t buildFrame(uint8_t* out, uint8_t cmd, const uint8_t* data, size_t dlen) {
  size_t offset = 0;
  out[offset++] = 0x5A;
  out[offset++] = 0xA5;
  out[offset++] = 0x00;                 // SEQ
  out[offset++] = (uint8_t)(1 + dlen);  // LEN = CMD + DATA
  out[offset++] = cmd;
  if (dlen && data) memcpy(out + offset, data, dlen);
  offset += dlen;
  out[offset++] = checksum5a(cmd, data, dlen);
  out[offset++] = 0x5B;
  out[offset++] = 0xB5;
  return offset;
}

void sendFrame(uint8_t cmd, const uint8_t* data, size_t dlen) {
  if (!gwClient.connected()) return;
  uint8_t frame[64];
  size_t n = buildFrame(frame, cmd, data, dlen);
  gwClient.write(frame, n);
}

// CMD 0x02 认证挑战（期望收到 CMD 0x03 带 coord_id）
void sendAuthChallenge() {
  const uint8_t data[6] = {0x01, 0x02, 0x03, 0x04, 0x05, 0x06};
  sendFrame(0x02, data, 6);
}

// CMD 0xFE 打开/关闭 RAM 发现标志
void sendDiscovery(bool enable) {
  if (!haveCoord) return;
  uint8_t data[12] = {0};
  memcpy(data, coordId, 8);
  data[11] = enable ? 0x11 : 0x10;
  sendFrame(0xFE, data, 12);
  discoveryOpen = enable;
}

// CMD 0x05 登录 ACK（DATA=0x01，实测帧 5A A5 00 02 05 01 F9 5B B5）
void sendLoginOk() {
  const uint8_t data[1] = {0x01};
  sendFrame(0x05, data, 1);
}

// CMD 0x16 心跳 ACK（实测 P8S normal 模式有效：5A A5 00 02 16 E9 00 5B B5）
void sendHeartbeatAck() {
  const uint8_t data[1] = {0xE9};
  sendFrame(0x16, data, 1);
}

// CMD 0x10 单路开关：00 | TID[8] | 00 00 00 00 | 10 11 00 00 | CH | 00 00 F0 | FF/00
void sendSwitch(uint8_t channel, bool on) {
  if (channel < 1 || channel > 8) return;
  uint8_t data[22] = {0};
  memcpy(data + 1, targetTid, 8);   // 1..8   TID
  // 9..12 保留 00 00 00 00
  data[13] = 0x10;                  // SEL
  data[14] = 0x11;                  // FAM_SWITCH
  // 15..16 RETAIN 00 00
  data[17] = channel;               // ROUTE = CH
  data[18] = 0x00;
  data[19] = 0x00;
  data[20] = 0xF0;
  data[21] = on ? 0xFF : 0x00;
  sendFrame(0x10, data, sizeof(data));
  Serial.printf("TX switch CH%d = %s\n", channel, on ? "ON" : "OFF");
}

bool tidMatches(const uint8_t* d) {
  return memcmp(d, targetTid, 8) == 0;
}

// 状态上报解析：CMD 0x90, family 0x11, sub in {0x11,0x21,0x81}
void handleStatusFrame(const uint8_t* d, size_t len) {
  // len 为帧的 LEN 字段 (= 1 + DATA 长度)，解析需至少 20 字节 DATA + 1
  if (len < 21) return;
  if (!tidMatches(d)) return;
  uint8_t sub = d[11], family = d[12];
  if (family != 0x11) return;
  if (sub != 0x11 && sub != 0x21 && sub != 0x81) return;
  const uint8_t* body = d + 13;
  if (body[0] != 0x00 || body[1] != 0x00) return;  // retain == 0
  uint8_t ch = body[2];
  if (ch < 1 || ch > 8) return;
  const uint8_t* attr = body + 3;
  if (attr[0] != 0x00 || attr[1] != 0x00) return;
  if (attr[2] != 0x00 && attr[2] != 0xF0) return;
  if (attr[3] != 0x00 && attr[3] != 0xFF) return;
  bool on = (attr[3] == 0xFF);
  if (chState[ch] != on) {
    chState[ch] = on;
    Serial.printf("RX 状态 CH%d = %s -> %s\n", ch, on ? "ON" : "OFF", TOPICS[ch - 1]);
    if (mqtt.connected()) mqtt.publish(TOPICS[ch - 1], on ? "on" : "off", false);
  }
}

void handleFrame(uint8_t seq, uint8_t len, uint8_t cmd, const uint8_t* d) {
  (void)seq;
  if (cmd == 0x03 && len >= 9) {          // 认证应答，d[0..7] = coord_id
    memcpy(coordId, d, 8);
    haveCoord = true;
    Serial.print("认证成功 coord_id=");
    for (int i = 0; i < 8; i++) Serial.printf("%02X", coordId[i]);
    Serial.println();
    sendDiscovery(true);                   // 打开发现
    sendLoginOk();                         // 登录 ACK
    delay(150);
    sendDiscovery(true);                   // 加固发现标志
    sessionStartMs = millis();
    loggedIn = true;
  } else if (cmd == 0x04) {                // 心跳，必须逐个回复
    sendHeartbeatAck();
  } else if (cmd == 0x09 && len >= 19) {   // 发现终端上报
    if (tidMatches(d + 10)) Serial.println("发现目标八路灯控终端");
  } else if (cmd == 0x90) {                // 设备状态上报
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
    if (rxLen < total) return;             // 等待 TCP 分片补齐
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
      memmove(rxBuf, rxBuf + 1, rxLen - 1); // 失步则逐字节重新同步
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
  for (int i = 0; i < 8; i++) {
    if (base == TOPICS[i]) {
      Serial.printf("MQTT %s=%s -> CH%d\n", base.c_str(), msg.c_str(), i + 1);
      sendSwitch(i + 1, msg == "on");
      return;
    }
  }
}

void connectMqtt() {
  mqtt.setServer(BEMFA_HOST, BEMFA_PORT);
  mqtt.setCallback(onMqttMessage);
  mqtt.setBufferSize(256);
  Serial.printf("连接巴法云 %s:%u ...\n", BEMFA_HOST, BEMFA_PORT);
  // 巴法云 MQTT：client_id = 用户私钥 UID，用户名/密码留空
  if (mqtt.connect(BEMFA_UID, "", "", 60)) {
    Serial.println("巴法云已连接");
    for (int i = 0; i < 8; i++) {
      String sub = String(TOPICS[i]) + "/set";
      mqtt.subscribe(sub.c_str(), 0);
    }
  } else {
    Serial.printf("巴法云连接失败 rc=%d\n", mqtt.state());
  }
}

void setup() {
  Serial.begin(115200);
  delay(300);
  if (!hexToBytes(TARGET_TID_HEX, targetTid, 8)) {
    Serial.println("TARGET_TID_HEX 格式错误，需 16 位十六进制");
    while (true) delay(1000);
  }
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

  // TCP 3030 断线重连
  if (!gwClient.connected()) {
    static unsigned long lastTry = 0;
    if (millis() - lastTry > 5000) { lastTry = millis(); connectGateway(); }
    return;
  }

  // 读网关字节流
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
        rxLen = 0;  // 缓冲溢出，丢弃后重新同步
      }
    }
  }

  // 发现窗口约 35 秒后关闭 RAM 发现标志（与上游实现一致）
  if (discoveryOpen && loggedIn && millis() - sessionStartMs > 35000) {
    sendDiscovery(false);
    Serial.println("发现窗口结束");
  }

  // 超过 90 秒无数据视为连接假死，主动重连
  if (millis() - lastRxMs > 90000) {
    Serial.println("网关长时间无响应，主动重连");
    gwClient.stop();
  }

  // 每 60 秒全量同步一次 8 路状态到巴法云
  if (mqtt.connected() && millis() - lastMqttSyncMs > 60000) {
    lastMqttSyncMs = millis();
    for (int i = 0; i < 8; i++) {
      mqtt.publish(TOPICS[i], chState[i + 1] ? "on" : "off", false);
    }
  }
}
