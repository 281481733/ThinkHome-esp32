/*
 * ThinkHome P8S 八路主机 —— ESP32 直驱 + 巴法云 MQTT（完全不依赖 HA / 智轩云）
 *
 * 接线（务必断电操作，板后有 220V 强电）：
 *   ESP32 GPIO25/26/27/32/33/21/22/23  ->  ULN2800AFWG 的 1~8 脚 (IN1~IN8)
 *   ESP32 GND                          ->  ULN2800 9 脚 GND + 原板 GND（共地）
 *   STM32F103RCT6 NRST (7 脚)          ->  原板 GND（保持复位，GPIO 高阻，避免与 ESP32 抢驱动）
 *   ESP32 独立 5V >=1A 供电            ->  勿从原板 3.3V LDO 取电
 *   断开原 USR-WIFI232 模块供电（不再需要）
 *
 * 巴法云：主题按后三位识别品类，灯具用 002 结尾，8 路主题如下。
 *   订阅 <topic>/set 接收 on/off；上报裸 <topic> 同步状态。
 *   MQTT: bemfa.com:9501，client_id = 用户私钥 UID，用户名/密码留空。
 *
 * 依赖：Arduino IDE 安装 esp32 开发板包 + PubSubClient 库（Nick O'Leary）
 */

#include <WiFi.h>
#include <PubSubClient.h>

// ==================== 只需修改这 3 项 ====================
const char* WIFI_SSID = "你的WiFi名称";
const char* WIFI_PASS = "你的WiFi密码";
const char* BEMFA_UID = "巴法云控制台的用户私钥UID";
// =======================================================

const char* MQTT_HOST = "bemfa.com";
const int   MQTT_PORT = 9501;

// 避开 ESP32 启动绑定脚 0/2/5/12/15 与 Flash 脚 6~11
const uint8_t RELAY_PINS[8] = {25, 26, 27, 32, 33, 21, 22, 23};

// 巴法云按主题后三位识别设备品类，灯具 = 002；主题仅字母/数字
const char* TOPICS[8] = {
  "light002",   // CH1
  "light1002",  // CH2
  "light2002",  // CH3
  "light3002",  // CH4
  "light4002",  // CH5
  "light5002",  // CH6
  "light6002",  // CH7
  "light7002"   // CH8
};

// ULN2800 输入高 -> 继电器吸合。若现场实测逻辑相反，改成 false
const bool ACTIVE_HIGH = true;

WiFiClient espClient;
PubSubClient mqtt(espClient);
bool relayState[8] = {false, false, false, false, false, false, false, false};
unsigned long lastReport = 0;

void setRelay(int ch, bool on) {
  if (ch < 0 || ch > 7) return;
  relayState[ch] = on;
  digitalWrite(RELAY_PINS[ch], on == ACTIVE_HIGH ? HIGH : LOW);
  Serial.printf("CH%d -> %s (%s)\n", ch + 1, on ? "ON" : "OFF", TOPICS[ch]);
  mqtt.publish(TOPICS[ch], on ? "on" : "off", true);
}

void reportAll() {
  for (int i = 0; i < 8; i++) {
    mqtt.publish(TOPICS[i], relayState[i] ? "on" : "off", true);
  }
}

void callback(char* topic, byte* payload, unsigned int length) {
  String t(topic);
  String msg;
  for (unsigned int i = 0; i < length; i++) msg += (char)payload[i];
  msg.trim();
  msg.toLowerCase();

  if (!t.endsWith("/set")) return;
  String base = t.substring(0, t.length() - 4);

  for (int i = 0; i < 8; i++) {
    if (base == TOPICS[i]) {
      if (msg == "on" || msg == "1" || msg == "true") {
        setRelay(i, true);
      } else if (msg == "off" || msg == "0" || msg == "false") {
        setRelay(i, false);
      } else {
        Serial.printf("忽略未知指令: %s\n", msg.c_str());
      }
      return;
    }
  }
}

void connectWiFi() {
  if (WiFi.status() == WL_CONNECTED) return;
  Serial.print("连接 WiFi ");
  Serial.println(WIFI_SSID);
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  int retry = 0;
  while (WiFi.status() != WL_CONNECTED && retry++ < 40) {
    delay(500);
    Serial.print(".");
  }
  Serial.println();
  if (WiFi.status() == WL_CONNECTED) {
    Serial.print("WiFi 已连接，IP: ");
    Serial.println(WiFi.localIP());
  }
}

void connectMQTT() {
  if (mqtt.connected()) return;
  // 巴法云用私钥 UID 作为 MQTT client_id（在 connect 时传入）
  mqtt.setKeepAlive(60);
  mqtt.setServer(MQTT_HOST, MQTT_PORT);
  mqtt.setCallback(callback);
  Serial.print("连接巴法云 MQTT...");
  if (mqtt.connect(BEMFA_UID, "", "")) {
    Serial.println("成功");
    for (int i = 0; i < 8; i++) {
      String sub = String(TOPICS[i]) + "/set";
      mqtt.subscribe(sub.c_str());
    }
    reportAll();
  } else {
    Serial.printf("失败 rc=%d\n", mqtt.state());
  }
}

void setup() {
  Serial.begin(115200);
  delay(300);

  // 上电全部关闭，避免 220V 继电器误动作
  for (int i = 0; i < 8; i++) {
    pinMode(RELAY_PINS[i], OUTPUT);
    digitalWrite(RELAY_PINS[i], ACTIVE_HIGH ? LOW : HIGH);
    relayState[i] = false;
  }
  Serial.println("8 路继电器已初始化为全关");

  connectWiFi();
  connectMQTT();
}

void loop() {
  if (WiFi.status() != WL_CONNECTED) {
    delay(1000);
    connectWiFi();
  }
  if (!mqtt.connected()) {
    delay(2000);
    connectMQTT();
  }
  mqtt.loop();

  // 每 60 秒同步一次状态，便于巴法云 App/音箱与本地一致
  if (millis() - lastReport > 60000) {
    lastReport = millis();
    if (mqtt.connected()) reportAll();
  }
}
