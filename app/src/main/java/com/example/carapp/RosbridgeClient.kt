package com.example.carapp

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 直连树莓派 rosbridge 的客户端。
 *
 * 设计来源：`RosbridgeProbeActivity` 里已经实测通过的逻辑，抽取成可复用类。
 * 区别是这里多了自动重连、订阅恢复、以及在断线时不会留下"车还在跑"的隐患。
 *
 * 线程约定：
 * - 所有 [Listener] 回调都在**主线程**触发，调用方可以直接改 UI
 * - 20Hz 心跳跑在独立的单线程定时器上，不占用主线程
 * - 发送不走主线程，`WebSocket.send()` 本身是非阻塞的
 *
 * 关节顺序（重要，弄错会把机械臂拽走）：
 * - ROS `/arm/command`、`/arm/feedback` 的 position 顺序是 `[p1..p5, base]`
 * - App 内部（`Arm3DView.applyPose`）的顺序是 `[base, p1..p5]`
 * - 本类内部负责两边的换算，对外一律使用 App 顺序
 */
class RosbridgeClient(private val listener: Listener) {

    interface Listener {
        /** 连接状态变化。detail 是给人看的原因，连上时为空串 */
        fun onStateChanged(state: State, detail: String)

        /** 机械臂回读，顺序为 App 顺序 [base, p1..p5]，单位是固件原始计数不是度数 */
        fun onArmFeedback(angles: FloatArray)

        /** 机械臂是否可下发（/arm/online）。false 时应该禁用所有机械臂操作 */
        fun onArmOnline(online: Boolean)

        /** 电池电压（伏）。0 表示还没收到 */
        fun onBatteryVoltage(volts: Double)

        /** AI 回复文本（/ai/reply） */
        fun onAiReply(text: String)
    }

    enum class State { IDLE, CONNECTING, CONNECTED, CLOSED }

    companion object {
        private const val TAG = "RosbridgeClient"

        /** 控制心跳周期：20Hz，每 50ms 发一次 /cmd_vel */
        const val CMD_PERIOD_MS = 50L

        /** 速度限幅，与驱动节点 l150pro_driver_node.py 的钳位一致 */
        const val MAX_VX = 0.5
        const val MAX_WZ = 1.5

        /** 松手时补发几帧零速。3 帧约 60ms，连丢 3 包几乎不可能 */
        private const val ZERO_BURST_COUNT = 3
        private const val ZERO_BURST_GAP_MS = 20L

        /** 重连退避区间（毫秒），用完后一直按最后一档重试 */
        private val RECONNECT_DELAYS = longArrayOf(1_000, 2_000, 4_000, 8_000, 10_000)

        /** 机械臂回读关节数：p1~p5 + base */
        const val ARM_JOINT_COUNT = 6

        /** 回读过期阈值，与后端 ARM_FEEDBACK_STALE_MS 一致 */
        const val ARM_FEEDBACK_STALE_MS = 1_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // 每个客户端独占一个 OkHttpClient：pingInterval 用来尽早发现半开连接，
    // 否则对端掉线后要等 TCP 超时才触发 onFailure，期间所有指令都发进黑洞
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private var executor: ScheduledExecutorService = newExecutor()

    private val wsLock = Any()
    private var webSocket: WebSocket? = null

    @Volatile
    private var state = State.IDLE

    /** 用户主动断开时置 true，避免 onFailure 里又触发重连 */
    @Volatile
    private var manualClose = false

    private var reconnectAttempt = 0
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var reconnectRunnable: Runnable? = null
    private var lastUrl: String? = null

    /** 当前目标速度，心跳按这个值持续发布 */
    @Volatile
    private var targetVx = 0.0

    @Volatile
    private var targetWz = 0.0

    /** 心跳是否在跑 */
    @Volatile
    private var heartbeatRunning = false

    /** 发送队列满导致的丢弃帧数，界面可以显示出来 */
    val droppedFrames = AtomicInteger(0)

    /** 最近一次收到机械臂回读的时刻（SystemClock 毫秒），用于判断回读是否新鲜 */
    @Volatile
    private var lastArmFeedbackAt = 0L

    /** 最近一次成功的机械臂回读，App 顺序 */
    @Volatile
    private var lastArmAngles: FloatArray? = null

    private fun newExecutor(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "rosbridge-tx").apply { isDaemon = true }
        }

    // ==================== 连接管理 ====================

    fun isConnected(): Boolean = state == State.CONNECTED

    /**
     * 连接 rosbridge。重复调用会先关掉旧连接。
     * @param url 形如 ws://192.168.43.50:9090
     */
    fun connect(url: String) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("ws://") && !trimmed.startsWith("wss://")) {
            postState(State.CLOSED, "地址要以 ws:// 开头，例如 ws://192.168.43.50:9090")
            return
        }

        manualClose = false
        lastUrl = trimmed
        reconnectAttempt = 0
        cancelReconnect()

        // 上一次 disconnect 会把执行器关掉，重连时必须换一个新的
        if (executor.isShutdown) executor = newExecutor()

        // 旧连接上的订阅和心跳全部作废；先补一帧零速再拆，避免车保持上一次的速度
        cancelHeartbeat()
        closeSocket()

        postState(State.CONNECTING, "")

        val request = Request.Builder().url(trimmed).build()
        synchronized(wsLock) {
            webSocket = httpClient.newWebSocket(request, socketListener)
        }
    }

    /** 主动断开：先停心跳、补 3 帧零速，再关连接。不会触发重连 */
    fun disconnect() {
        manualClose = true
        cancelReconnect()
        cancelHeartbeat()
        flushZeroBurst()

        val closedExecutor = executor
        if (!closedExecutor.isShutdown) closedExecutor.shutdown()

        // awaitTermination 会阻塞，不能放在主线程；用独立线程等零速帧发完再关 socket
        Thread {
            try {
                closedExecutor.awaitTermination(800, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            closeSocket()
            postState(State.CLOSED, "已断开")
        }.apply { isDaemon = true }.start()
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(webSocket)) return
            reconnectAttempt = 0
            postState(State.CONNECTED, "")
            // 订阅关系断线后不会保留，每次连上都要重新订阅
            subscribeAll()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            handleMessage(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isCurrent(webSocket)) return
            cancelHeartbeat()
            postState(State.CLOSED, humanReadableError(t))
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isCurrent(webSocket)) return
            cancelHeartbeat()
            postState(State.CLOSED, "连接已关闭（$code ${reason}）")
            scheduleReconnect()
        }
    }

    private fun isCurrent(socket: WebSocket): Boolean = synchronized(wsLock) { socket === webSocket }

    private fun closeSocket() {
        val old = synchronized(wsLock) {
            val cur = webSocket
            webSocket = null
            cur
        }
        try {
            old?.close(1000, "客户端关闭")
        } catch (e: Exception) {
            Log.w(TAG, "关闭旧连接异常：${e.message}")
        }
    }

    private fun subscribeAll() {
        subscribe("/arm/feedback", "sensor_msgs/msg/JointState")
        subscribe("/arm/online", "std_msgs/msg/Bool")
        subscribe("/battery_voltage", "std_msgs/msg/Float32")
        // /ai/reply 是自定义结构 {text, action}，不是标准消息类型。
        // 带 type 反而会被 rosbridge 按标准类型反序列化而失败，所以这里不带，让它从 ROS 图上查。
        subscribe("/ai/reply")
    }

    private fun subscribe(topic: String, type: String? = null) {
        val json = if (type == null) {
            """{"op":"subscribe","topic":"$topic"}"""
        } else {
            """{"op":"subscribe","topic":"$topic","type":"$type"}"""
        }
        sendRaw(json)
    }

    private fun scheduleReconnect() {
        if (manualClose || lastUrl == null) return
        val delay = RECONNECT_DELAYS[minOf(reconnectAttempt, RECONNECT_DELAYS.size - 1)]
        reconnectAttempt++
        cancelReconnect()
        reconnectRunnable = Runnable {
            val url = lastUrl ?: return@Runnable
            if (manualClose || state == State.CONNECTED) return@Runnable
            Log.i(TAG, "第 $reconnectAttempt 次重连：$url")
            postState(State.CONNECTING, "正在重连（第 $reconnectAttempt 次）")
            val request = Request.Builder().url(url).build()
            synchronized(wsLock) {
                webSocket = httpClient.newWebSocket(request, socketListener)
            }
        }.also { reconnectHandler.postDelayed(it, delay) }
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { reconnectHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    // ==================== 底盘速度 ====================

    /**
     * 设置目标速度并启动心跳。
     *
     * 为什么必须"持续发"：驱动节点 l150pro_driver_node 的 `CMD_STALE_S = 0.5`，
     * 超过 0.5 秒没有新的 /cmd_vel 就按零速处理。速度是租约，不是事件。
     */
    fun setVelocity(vx: Double, wz: Double) {
        targetVx = vx.coerceIn(-MAX_VX, MAX_VX)
        targetWz = wz.coerceIn(-MAX_WZ, MAX_WZ)
        startHeartbeatIfNeeded()
    }

    /**
     * 松手停车：停心跳，然后连发 3 帧零速，之后彻底静默。
     *
     * 为什么是 3 帧而不是 1 帧：只发 1 帧时，WIFI 抖动丢一个包，车就会带着上一帧的
     * 速度继续走满 0.5 秒才被看门狗兜住。3 帧连丢的概率可以忽略。
     * 为什么不持续发零速：那会让驱动侧的 0.5 秒看门狗永远不触发，
     * 把唯一的软件安全网变成死代码（原来的后端就是这个问题）。
     */
    fun stopMotion() {
        cancelHeartbeat()
        targetVx = 0.0
        targetWz = 0.0
        flushZeroBurst()
    }

    private fun startHeartbeatIfNeeded() {
        if (heartbeatRunning) return
        if (executor.isShutdown) return
        heartbeatRunning = true
        try {
            executor.scheduleAtFixedRate({
                if (!heartbeatRunning) return@scheduleAtFixedRate
                sendVelocityRaw(targetVx, targetWz)
            }, 0, CMD_PERIOD_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            heartbeatRunning = false
            Log.w(TAG, "启动心跳失败：${e.message}")
        }
    }

    private fun cancelHeartbeat() {
        heartbeatRunning = false
    }

    /** 提交 3 帧零速。必须提交到同一个单线程执行器，保证顺序不会被打乱 */
    private fun flushZeroBurst() {
        if (!isConnected()) return
        if (executor.isShutdown) return
        try {
            repeat(ZERO_BURST_COUNT) { i ->
                executor.schedule({ sendVelocityRaw(0.0, 0.0) },
                    i * ZERO_BURST_GAP_MS, TimeUnit.MILLISECONDS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "提交零速帧失败：${e.message}")
        }
    }

    private fun sendVelocityRaw(vx: Double, wz: Double) {
        val json = String.format(
            Locale.US,
            """{"op":"publish","topic":"/cmd_vel","type":"geometry_msgs/msg/Twist",""" +
                """"msg":{"linear":{"x":%.3f,"y":0.0,"z":0.0},"angular":{"x":0.0,"y":0.0,"z":%.3f}}}""",
            vx, wz
        )
        sendRaw(json)
    }

    // ==================== 机械臂 ====================

    /**
     * 下发机械臂姿态。
     * @param angles App 顺序 [base, p1..p5]，固件原始计数（不是度数）
     */
    fun publishArm(angles: FloatArray) {
        if (angles.size != ARM_JOINT_COUNT) {
            Log.w(TAG, "机械臂姿态长度不是 $ARM_JOINT_COUNT，忽略")
            return
        }
        // App 顺序 [base, p1..p5] → ROS 顺序 [p1..p5, base]
        val pos = intArrayOf(
            angles[1].toInt(), angles[2].toInt(), angles[3].toInt(),
            angles[4].toInt(), angles[5].toInt(), angles[0].toInt()
        )
        sendRaw(
            """{"op":"publish","topic":"/arm/command","type":"sensor_msgs/msg/JointState",""" +
                """"msg":{"name":["gripper","wrist_roll","wrist_pitch","forearm","shoulder","base"],""" +
                """"position":[${pos[0]},${pos[1]},${pos[2]},${pos[3]},${pos[4]},${pos[5]}]}}"""
        )
    }

    /**
     * 机械臂归位。调用 /arm/rehome 服务（std_srvs/srv/Trigger）。
     * 整个过程 5~15 秒，期间机械臂会动，UI 应给出"归位中"的提示。
     */
    fun rehome() {
        sendRaw(
            """{"op":"call_service","id":"rehome-${System.currentTimeMillis()}",""" +
                """"service":"/arm/rehome","type":"std_srvs/srv/Trigger","args":{}}"""
        )
    }

    /** 急停锁存。true 锁死（底盘清零 + 机械臂保持），false 解除。话题无回读，状态只能本地记账 */
    fun setEstop(locked: Boolean) {
        sendRaw(
            """{"op":"publish","topic":"/estop","type":"std_msgs/msg/Bool","msg":{"data":$locked}}"""
        )
    }

    /**
     * 最近一帧机械臂回读。返回 null 表示：从没收到过，或者超过 [ARM_FEEDBACK_STALE_MS] 没刷新。
     *
     * 下发机械臂指令前**必须**先判断这个，否则会拿几秒前的旧角度去驱动，
     * 机械臂会突然甩到那个位置。
     */
    fun freshArmAngles(): FloatArray? {
        val angles = lastArmAngles ?: return null
        val age = System.currentTimeMillis() - lastArmFeedbackAt
        if (age > ARM_FEEDBACK_STALE_MS) return null
        return angles
    }

    // ==================== 通用发布 ====================

    /**
     * 发布任意话题，给 LED / 蜂鸣器 / 图像识别开关这类后续要接的功能用。
     * msgJson 必须是完整的 JSON 对象字符串，例如 `{"data":true}`。
     */
    fun publishRaw(topic: String, type: String, msgJson: String) {
        sendRaw("""{"op":"publish","topic":"$topic","type":"$type","msg":$msgJson}""")
    }

    /**
     * 发 AI 输入。
     *
     * 格式与后端 `RosbridgeClient.sendAiText` 完全一致：
     * `{"op":"publish","topic":"/ai/input","msg":{"text":"...","image":"..."}}`
     *
     * 注意**不能带 type**：/ai/input 是自定义结构 {text, image}，不是标准消息类型，
     * 带了 type 会被 rosbridge 按标准类型反序列化而失败。
     */
    fun publishAiInput(text: String, imageBase64: String = "") {
        val obj = JSONObject().apply {
            put("text", text)
            put("image", imageBase64)
        }
        sendRaw("""{"op":"publish","topic":"/ai/input","msg":$obj}""")
    }

    // ==================== 收消息 ====================

    private fun handleMessage(text: String) {
        try {
            val json = JSONObject(text)
            val op = json.optString("op")
            if (op != "publish") return
            val topic = json.optString("topic")
            val msg = json.optJSONObject("msg") ?: return

            when (topic) {
                "/arm/feedback" -> handleArmFeedback(msg)
                "/arm/online" -> {
                    val online = msg.optBoolean("data", false)
                    mainHandler.post { listener.onArmOnline(online) }
                }
                "/battery_voltage" -> {
                    val volts = msg.optDouble("data", 0.0)
                    mainHandler.post { listener.onBatteryVoltage(volts) }
                }
                "/ai/reply" -> {
                    // 兼容两种：纯字符串，或 {text, action} 结构
                    val reply = if (msg.has("text")) msg.optString("text") else msg.optString("data")
                    if (reply.isNotEmpty()) mainHandler.post { listener.onAiReply(reply) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "消息解析异常：${e.message}")
        }
    }

    private fun handleArmFeedback(msg: JSONObject) {
        val position = msg.optJSONArray("position") ?: return
        if (position.length() < ARM_JOINT_COUNT) return

        // ROS 顺序 [p1..p5, base] → App 顺序 [base, p1..p5]
        val angles = FloatArray(ARM_JOINT_COUNT)
        angles[0] = position.getDouble(5).toFloat()
        for (i in 0..4) {
            angles[i + 1] = position.getDouble(i).toFloat()
        }

        lastArmAngles = angles
        lastArmFeedbackAt = System.currentTimeMillis()
        mainHandler.post { listener.onArmFeedback(angles) }
    }

    // ==================== 发送 ====================

    private fun sendRaw(json: String): Boolean {
        val socket = synchronized(wsLock) { webSocket } ?: return false
        return try {
            val ok = socket.send(json)
            if (!ok) {
                // OkHttp 的 send() 在发送队列满时返回 false，**不抛异常**。
                // 不检查返回值的话，界面显示"正在发"，实际一帧都没出去。
                droppedFrames.incrementAndGet()
                Log.w(TAG, "发送队列已满，丢弃一帧：${json.take(60)}")
            }
            ok
        } catch (e: Exception) {
            droppedFrames.incrementAndGet()
            Log.w(TAG, "发送异常：${e.message}")
            false
        }
    }

    private fun postState(newState: State, detail: String) {
        state = newState
        mainHandler.post { listener.onStateChanged(newState, detail) }
    }

    private fun humanReadableError(t: Throwable): String {
        val raw = t.message ?: t.javaClass.simpleName
        return when {
            raw.contains("Failed to connect", true) || raw.contains("Connection refused", true) ->
                "连不上 rosbridge：检查手机是否在同一局域网、树莓派上 rosbridge 是否在跑"
            raw.contains("timeout", true) || raw.contains("timed out", true) ->
                "连接超时：网络不通，或被 AP 隔离挡了"
            raw.contains("EHOSTUNREACH", true) || raw.contains("Network is unreachable", true) ->
                "网络不可达：手机可能没连上 WiFi"
            else -> "连接断开：$raw"
        }
    }
}
