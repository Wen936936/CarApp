# CarApp 小车控制端

## 当前状态（先读这段，否则容易按旧假设写代码）

项目正在做**架构改造**：从「三层」改为「两层直连」。

| | 架构 | 状态 |
|---|---|---|
| **现状** | App → SpringBoot 后端(:8080, HTTP/WS) → 树莓派 rosbridge(:9090) | 仍在运行，主 App 走这条 |
| **目标** | App → 树莓派 rosbridge(:9090) 直连；视频 App 直拉 K230 RTSP | 只完成了探针页验证，主 App 未改 |

**关键：除了 `RosbridgeProbeActivity.kt`，其余代码都还是三层架构，网络层一行未动。**

---

## 代码结构

| 文件 | 行数 | 职责 |
|---|---|---|
| `MainActivity.kt` | 1933 | **全部业务逻辑都在这一个文件里**：摇杆、机械臂、AI 对话、地图、巡逻、动作录制、视频 |
| `RosbridgeProbeActivity.kt` | 1044 | rosbridge 探针页（独立入口），验证直连链路用 |
| `Arm3DView.kt` | 309 | 3D 机械臂模型 |

`MainActivity` 里的关键状态字段都是**散落的成员变量**（`armAngles`、`joystickX/Y`、`joystickHandler`、`chatWebSocket`、`cameraWebSocket` 等），没有 ViewModel、没有 Repository、没有依赖注入。这是改造时最主要的工作量。

## 现有依赖（`app/build.gradle.kts`）

```
okhttp 4.12.0         网络（HTTP + WebSocket 都靠它）
virtualjoystick 1.10.1 虚拟摇杆
sceneview             3D 渲染（机械臂模型）
androidx: activity-ktx / appcompat / constraintlayout / core-ktx / material
```

**没有 media3 / ExoPlayer。** 规划中的「ExoPlayer 直拉 RTSP」尚未引入，需要时再加。

---

## rosbridge 消息格式（已实测通过，照抄，不要猜）

### 发布速度

```json
{"op":"publish","topic":"/cmd_vel","type":"geometry_msgs/msg/Twist",
 "msg":{"linear":{"x":0.3},"angular":{"z":0.0}}}
```

- `type` **必须带**。话题还没出现在 ROS 图上时，不带 `type` 会让 rosbridge 推不出消息类型而报错
- 限幅：`linear.x` ±0.5 m/s，`angular.z` ±1.5 rad/s，超出由驱动节点钳位

### 订阅机械臂回读

```json
{"op":"subscribe","topic":"/arm/feedback","type":"sensor_msgs/msg/JointState"}
```

- **断线后订阅不会保留**，重连必须重新 subscribe

### 急停（锁存）

```json
{"op":"publish","topic":"/estop","type":"std_msgs/msg/Bool","msg":{"data":true}}
```

`true` 锁死（底盘清零 + 机械臂保持），`false` 解除。**话题无回读**，手机端只能本地记账，断线后车端真实状态不可知。

### 调用服务

```json
{"op":"call_service","service":"/arm/rehome","args":{}}
```

---

## 车端安全链（三层，改网络层前必须理解）

| 层 | 位置 | 触发条件 | 停车延迟 |
|---|---|---|---|
| 1 | **STM32 固件** | 200ms 收不到有效串口下行帧 | ~200ms |
| 2 | **树莓派 `l150pro_driver_node`** | 0.5s 收不到 `/cmd_vel`（`CMD_STALE_S`） | ~500ms |
| 3 | App/后端主动发零速 | 松手时 | 0~100ms |

`/cmd_vel` 是**租约模型**，不是事件模型：速度只"有效"0.5 秒，要让车持续动就必须持续重发（20Hz = 每 50ms 一次）。

**安全兜底必须在车上（第 1、2 层），不能依赖手机。** Android 的 Handler 会被 Doze 降频、后台清理、发热卡死杀掉。

松手停车的正确做法：**连发 3 帧零速（间隔 20ms）后彻底静默**，不是持续低速率发零速。

---

## 探针页（`RosbridgeProbeActivity.kt`）

独立 LAUNCHER 入口，桌面叫「ROS 探针」，和主 App 并列。用于验证「手机能否直连 rosbridge」，不参与最终交付。

已验证通过（假服务器 + 真机 adb 实测）：
- 6 项一键自检全绿：TCP 9090 / WebSocket / 发 1 帧 / 3 帧零速 / 20Hz×2 秒（42 帧 0 丢弃）/ 收到回读
- 断线三态：已连接 → 断线（按钮显示"未连接，发不出去"）→ 重连（重置急停 + 提示车端状态未知）
- `/camera/image_raw` 已折叠为计数，避免 3541 字符 Base64 挤满日志

关键常量：`FORWARD_SPEED=0.3`、`HOLD_PERIOD_MS=50`（20Hz）、`TCP_TIMEOUT_MS=10000`。

**交付前**：只删 `AndroidManifest.xml` 里该 activity 的 `<intent-filter>`（桌面图标消失），**活动声明和代码都保留**，它是故障二分定位工具。

---

## 后端（`E:\java\SpringBoot_Text`，改造中将被删除，仅作参考）

- 端口 8080；17 个 HTTP 接口（`/car/command`、`/car/motion`、`/car/arm`、`/car/map`、`/car/nav/goal`、`/car/ai/chat` 等）
- 2 个 WebSocket：`/ws/camera`（推 Base64 图像帧）、`/ws/chat`（AI 对话）
- 配置在 `application.properties`，话题：`/cmd_vel`、`/camera/image_raw`、`/arm/command`、`/arm/feedback`、`/arm/rehome`、`/led/cmd`、`/buzzer/cmd`、`/ai/input`、`/ai/reply`、`/map`、`/goal_pose`
- **AI 不调用外部大模型**，只是转发 ROS 话题
- `FakeRosbridgeServer.java` 有独立 `main()`，端口 9090，开发期可当假数据源（**无视订阅全量广播**，会推 `/camera/image_raw`）

### 后端已知 bug（待修）

`RosbridgeClient.publishCmdTick()` 每 50ms **无条件**发一次 `/cmd_vel`，车停一下午也照发四个小时。后果：

1. 让第 2 层 0.5 秒看门狗变成**永远不会触发的死代码**
2. `/cmd_vel` 上永远有流量，`ros2 topic hz` 失去诊断价值
3. 保活和停车被混成一件事

**删掉它不会削弱安全，反而让第 1、2 层首次真正开始工作。** 删前必须先做验证实验：车 0.3m/s 前进时 `kill -9` 发送端，掐表确认 0.5~0.6 秒停下。

---

## 硬约束

1. **`targetSdk` 必须保持 36**，不能升。API 37 起默认禁止访问局域网，本架构依赖两个局域网 IP（树莓派 + K230）
2. **`minSdk` 26**
3. 主 App 锁横屏（3D 机械臂 + 摇杆布局需要），探针页锁竖屏
4. 改动 `MainActivity.kt` 要格外谨慎：它是唯一能演示的成品，改坏了连演示都做不了
5. 所有代码加中文注释

---

## 常用命令

```bash
# 编译（Git Bash）
cd /e/java/CarApp && ./gradlew assembleDebug
# cmd 里：cd /d E:\java\CarApp && gradlew.bat assembleDebug

# 产物
app/build/outputs/apk/debug/app-debug.apk    # 43MB，debug 签名可直接装
# 注意：同目录 app-release-unsigned.apk 未签名，装不上

# 装到手机
ADB="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk

# 直接打开探针页
"$ADB" shell am start -n com.example.carapp/.RosbridgeProbeActivity
```

---

## 已知的坑（都踩过）

> 每条都带「怎么确认 / 怎么修」的完整版在 `故障排查手册.md`，现场排查看那份。

| 现象 | 原因 |
|---|---|
| 手机连不上树莓派 9090 | rosbridge 默认绑 `127.0.0.1`，必须改成 `0.0.0.0`；`ss -lntp \| grep 9090` 确认 |
| 同 WiFi 下设备互 ping 不通 | 路由器开了 AP 隔离（客户端隔离），换手机热点或查端口别用 ping |
| 手机连小车 WiFi 后断网 | 弹"无法访问互联网"时选错，会自动切回流量，必须选【保持连接】 |
| K230 没有 RTSP、没有任何端口 | `config_local.py` 缺失或 `WIFI_SSID` 填错，K230 只支持 2.4GHz |
| RTSP 只有 8fps | Pi 上没有进程收 8555 端口，K230 会自动降帧 |
| 车"能停"但其实是 PS2 在刹车 | `ps2_teleop_node` 无条件 25Hz 发 `/cmd_vel`，会把探针的指令盖掉 |
| 老驱动无超时保护 | 必须跑 `raspot_teleop` 的 `l150pro_driver_node`，老的 `l150pro_driver` 中途死掉会带着最后指令一直走 |
| adb 输入 `ws://` 变拼音 | 中文输入法拦截，先 `adb shell ime disable com.iflytek.inputmethod/.FlyIME` |

---

## 改造路线（当前进度）

1. ✅ 探针页写出来，假服务器验证 6/6
2. ⏳ **等真车确认**：0.5 秒看门狗是否真的生效、车是否真的动
3. ⬜ 把探针页验证过的连接逻辑重组成 `LocalRosbridgeDataSource`
4. ⬜ 主 App 接一条链路（先摇杆），确认没退步
5. ⬜ 逐条铺开：机械臂 → AI → 地图 → 视频（视频换 ExoPlayer 需实测延迟）
6. ⬜ 交付前摘掉探针页桌面入口
