package com.example.carapp

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * rosbridge 连通性探针页（独立入口，与主界面完全解耦）
 *
 * 验证三件事：手机能连上 rosbridge、/cmd_vel 能让车动、/arm/feedback 能收到回读。
 * 定位是给现场不熟悉系统的人员使用的自检工具：一键自检 + 复制测试报告 + 人话错误提示。
 */
class RosbridgeProbeActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "RosProbe"

        // 地址默认值（全工程只在这里出现一次）
        private const val DEFAULT_URL = "ws://192.168.1.100:9090"
        private const val PREFS_NAME = "rosbridge_probe"
        private const val KEY_URL = "ws_url"

        private const val FORWARD_SPEED = 0.3      // 前进速度 m/s（限幅 ±0.5）
        private const val HOLD_PERIOD_MS = 50L     // 20Hz
        private const val MAX_LOG = 50             // 界面日志条数上限
        private const val MAX_KEY_LOG = 30         // 报告里的关键日志条数
        private const val MAX_SHOW_CHARS = 300     // 单条日志最大显示长度
        private const val RENDER_INTERVAL_MS = 100L // UI 刷新限流：最多约 10 次/秒
        private const val TCP_TIMEOUT_MS = 10_000
        private const val WS_CONNECT_TIMEOUT_MS = 10_000L

        // 连接状态
        private const val ST_IDLE = 0
        private const val ST_CONNECTING = 1
        private const val ST_CONNECTED = 2
        private const val ST_CLOSED = 3

        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private val FULL_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        // 自检的 6 个步骤名称
        private val STEP_NAMES = arrayOf(
            "a) TCP 端口探测",
            "b) WebSocket 连接",
            "c) 发 1 帧 0.3m/s",
            "d) 等 1 秒后连发 3 帧零速",
            "e) 按住前进 2 秒(20Hz)后停止",
            "f) 3 秒内收到 /arm/feedback"
        )

        // 顶部大字进度条里每一步显示的文字（含按正常时序估算的剩余时间）
        private val STEP_PROGRESS = arrayOf(
            "正在探测 TCP 端口（最多 10 秒）",
            "正在建立 WebSocket（最多 10 秒）",
            "已发 1 帧前进，车正在动（剩约 3 秒）",
            "等 1 秒后连发 3 帧零速（剩约 3 秒）",
            "按住前进 2 秒，车正在动（剩约 2 秒）",
            "统计回读，马上结束"
        )
    }

    // ---------- 控件 ----------
    private lateinit var tvHeader: TextView
    private lateinit var tvSelfTest: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvProgress: TextView         // 自检进度大字横幅
    private lateinit var swKeyOnly: SwitchCompat      // “只看关键”开关
    private lateinit var tvLog: TextView
    private lateinit var etUrl: EditText
    private lateinit var btnSelfTest: Button
    private lateinit var btnConnect: Button
    private lateinit var btnSingle: Button
    private lateinit var btnHold: Button
    private lateinit var btnEstop: Button
    private lateinit var btnCopy: Button

    // ---------- 网络 ----------
    // 探针页独占一个 OkHttpClient；pingInterval 用来尽早发现半开连接
    private val client = OkHttpClient.Builder()
        .connectTimeout(WS_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private val wsLock = Any()
    private var ws: WebSocket? = null                 // 受 wsLock 保护
    @Volatile private var connState = ST_IDLE
    @Volatile private var everConnected = false        // 是否成功连过一次（用于区分首连/重连）
    @Volatile private var connDetail = ""             // 断开原因（人话）
    @Volatile private var closeLatch: CountDownLatch? = null

    private val msgCount = AtomicInteger(0)           // 收到消息总数
    private val feedbackCount = AtomicInteger(0)      // 其中 /arm/feedback 条数
    private val imageCount = AtomicInteger(0)         // 其中 /camera/image_raw 条数（内容折叠，只计数）
    private val droppedCount = AtomicInteger(0)       // 发送失败/丢弃帧数

    // ---------- 发送线程（20Hz 定时器，不占用主线程） ----------
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ros-probe-send").apply { isDaemon = true }
    }
    private val holdLock = Any()
    private val holding = AtomicBoolean(false)
    private var holdFuture: ScheduledFuture<*>? = null
    private val holdTick = AtomicInteger(0)
    private val holdFrames = AtomicInteger(0)         // 按住期间成功发出的帧数（自检用）

    @Volatile private var estopLatched = false        // 本地记录的急停状态

    // ---------- 自检状态 ----------
    private val selfTestRunning = AtomicBoolean(false)
    @Volatile private var selfAbort = false
    @Volatile private var selfSummary = ""
    private val stepLines = Array(6) { "⬜ ${STEP_NAMES[it]}" }   // 受 logLock 保护
    @Volatile private var hasRunSelfTest = false
    @Volatile private var selfProgress = ""           // 顶部大字进度文字
    private var confirmDialog: AlertDialog? = null    // 自检二次确认框（仅主线程访问）

    // ---------- 日志 ----------
    private val logLock = Any()
    private val logBuf = ArrayDeque<String>()         // 界面日志·全部（含回读，最多 50 条）
    private val uiKeyBuf = ArrayDeque<String>()       // 界面日志·仅关键（独立 50 条窗口，不会被回读挤出）
    private val keyBuf = ArrayDeque<String>()         // 报告用关键日志（最多 30 条）

    private val uiHandler = Handler(Looper.getMainLooper())
    private val renderPending = AtomicBoolean(false)

    private val installTimeText: String by lazy { loadInstallTime() }
    private val versionText: String by lazy { loadVersion() }

    // =====================================================================
    // 生命周期
    // =====================================================================

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_rosbridge_probe)

        // targetSdk 36 强制全屏边到边，给根布局补系统栏内边距，避免顶部信息栏被状态栏盖住。
        // 边到边下 adjustResize 不会自动缩小窗口，所以必须把键盘(ime)高度也算进底部内边距，
        // 横屏弹键盘时左侧控制区才会缩小并滚动到 IP 输入框，不会被键盘遮住
        val root = findViewById<android.view.View>(R.id.probeRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        tvHeader = findViewById(R.id.tvHeader)
        tvSelfTest = findViewById(R.id.tvSelfTest)
        tvStatus = findViewById(R.id.tvStatus)
        tvProgress = findViewById(R.id.tvProgress)
        swKeyOnly = findViewById(R.id.swKeyOnly)
        tvLog = findViewById(R.id.tvLog)
        etUrl = findViewById(R.id.etUrl)
        btnSelfTest = findViewById(R.id.btnSelfTest)
        btnConnect = findViewById(R.id.btnConnect)
        btnSingle = findViewById(R.id.btnSingle)
        btnHold = findViewById(R.id.btnHold)
        btnEstop = findViewById(R.id.btnEstop)
        btnCopy = findViewById(R.id.btnCopy)

        // 读出上次保存的地址
        etUrl.setText(getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_URL, DEFAULT_URL))
        etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = scheduleRender()
        })

        // 切换“只看关键”立刻重绘日志区
        swKeyOnly.setOnCheckedChangeListener { _, _ -> scheduleRender() }

        // 点“一键自检”先二次确认，点“开始自检”才真的跑
        btnSelfTest.setOnClickListener { confirmSelfTest() }
        btnConnect.setOnClickListener {
            val url = etUrl.text.toString().trim()
            saveUrl(url)
            connect(url)
        }
        btnSingle.setOnClickListener { onSingleFrame() }
        btnEstop.setOnClickListener { onEstop() }
        btnCopy.setOnClickListener { copyReport() }

        // 按住前进：DOWN 开始发，UP / CANCEL 都必须停（CANCEL 是手指划出按钮时系统发的）
        btnHold.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 禁止外层 ScrollView 抢走触摸，否则会误触发 CANCEL
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.isPressed = true
                    if (connState != ST_CONNECTED) {
                        Toast.makeText(this, "还没连上，请先点“连接”", Toast.LENGTH_SHORT).show()
                    } else {
                        startHold()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    stopHold(force = false)
                }
            }
            true
        }

        addLog("系统", "探针页已打开", true)
        scheduleRender()
    }

    override fun onPause() {
        super.onPause()
        // 切后台/来电/弹窗：立刻中止自检并让车停下
        selfAbort = true
        haltMotion()
    }

    override fun onStop() {
        super.onStop()
        // 按 Home 键只会走到 onStop，不会 destroy，这里再兜一次
        selfAbort = true
        haltMotion()
    }

    override fun onDestroy() {
        super.onDestroy()
        selfAbort = true
        uiHandler.removeCallbacksAndMessages(null)
        confirmDialog?.dismiss()   // 避免窗口泄漏
        confirmDialog = null

        // 1) 取消 20Hz 定时任务
        synchronized(holdLock) {
            holding.set(false)
            holdFuture?.cancel(false)
            holdFuture = null
        }
        // 2) 在 shutdown 之前提交 3 帧零速（shutdown 之后再提交会被拒绝，等于一帧没发）
        sendZeroBurst()
        // 3) shutdown 后最多等 1 秒，让已排队的零速帧发完
        executor.shutdown()
        try {
            executor.awaitTermination(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        // 4) 正常关闭 WebSocket(1000)，等 onClosed 回调（最多 0.5 秒），超时则强制取消
        val socket = synchronized(wsLock) { ws }
        if (socket != null) {
            try {
                val latch = CountDownLatch(1)
                closeLatch = latch
                socket.close(1000, "probe exit")
                if (!latch.await(500, TimeUnit.MILLISECONDS)) socket.cancel()
            } catch (e: Exception) {
                Log.e(TAG, "关闭 WebSocket 异常：${e.message}")
            }
        }
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    // =====================================================================
    // WebSocket 连接
    // =====================================================================

    /** 校验地址，合法返回 null，不合法返回人话提示 */
    private fun validateUrl(url: String): String? {
        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
            return "地址格式不对：必须以 ws:// 开头，例如 ws://192.168.1.100:9090"
        }
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return "地址格式不对：$url\n技术细节：${e.message}"
        }
        if (uri.host.isNullOrEmpty()) return "地址里没有找到 IP，请检查：$url"
        if (uri.port == -1) return "地址里缺少端口，请写成 ws://IP:9090 的形式"
        return null
    }

    /** 放弃当前连接（之后它的回调都会被当成过期回调忽略） */
    private fun abandonSocket() {
        val old = synchronized(wsLock) {
            val s = ws
            ws = null
            s
        }
        try {
            old?.cancel()
        } catch (e: Exception) {
            Log.e(TAG, "取消旧连接异常：${e.message}")
        }
    }

    private fun isCurrent(socket: WebSocket): Boolean = synchronized(wsLock) { socket === ws }

    /** 建立连接。订阅关系断线后不保留，所以每次 onOpen 都重新订阅 */
    private fun connect(url: String) {
        val bad = validateUrl(url)
        if (bad != null) {
            setState(ST_CLOSED, bad)
            return
        }
        abandonSocket()
        msgCount.set(0)
        feedbackCount.set(0)
        imageCount.set(0)
        // 新建连接（含断线重连）时，车端的急停状态对本机已经不可知：
        // 车可能重启过（锁已消失），也可能仍然锁死。一律按“未锁死”显示，
        // 这样下一次点击发出去的是 true（锁死），方向永远是安全的。
        // 若沿用旧状态，车已解锁时会误显示“已锁死”，给出错误的安全感。
        val hadLatched = estopLatched
        estopLatched = false
        if (hadLatched) {
            Toast.makeText(
                this,
                "重新连接：急停状态未知，已重置。如果车还锁着，连点两次急停即可解除",
                Toast.LENGTH_LONG
            ).show()
        }
        setState(ST_CONNECTING, "")
        try {
            val request = Request.Builder().url(url).build()
            // 持锁创建并赋值：回调线程里的 isCurrent 会等到赋值完成，避免“连接失败太快被当成过期回调”
            synchronized(wsLock) {
                ws = client.newWebSocket(request, object : WebSocketListener() {

                    // 连接建立成功：立刻订阅 /arm/feedback（带 type）
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (!isCurrent(webSocket)) return
                        // 注意：connect() 已把状态置为 ST_CONNECTING，这里不能用 connState 判断
                        // 是否重连，必须靠独立的 everConnected 标志
                        val wasReconnect = everConnected
                        everConnected = true
                        setState(ST_CONNECTED, "")
                        sendJson("""{"op":"subscribe","topic":"/arm/feedback","type":"sensor_msgs/msg/JointState"}""")
                        if (wasReconnect) {
                            // 断线期间车端可能重启（锁消失）也可能一直锁着，本机无从得知。
                            // 明确告诉操作者：车上现在的急停状态需要手动对齐，避免误判成"车坏了"。
                            addLog(
                                "⚠提示",
                                "已重连。车端急停状态本机不可知：若非你手动解除过，建议先点一次\"急停\"再点\"解除急停\"，把两边对齐",
                                true
                            )
                        }
                    }

                    // 收到文本消息
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!isCurrent(webSocket)) return
                        msgCount.incrementAndGet()
                        // 假 rosbridge 会无视订阅全量广播 /camera/image_raw，每条是 3000+ 字符的
                        // Base64。真 rosbridge 只在订阅后推送，探针页也不订阅它。这里折叠成计数，
                        // 否则日志区和测试报告会被图片数据占满，真正该看的错误行反而被挤掉。
                        if (isImageMsg(text)) {
                            val n = imageCount.incrementAndGet()
                            if (n == 1 || n % 20 == 0) {
                                addLog("◀图", "收到图像帧（累计 $n 条，内容已折叠）", false)
                            }
                            return
                        }
                        val isFeedback = isFeedbackMsg(text)
                        if (isFeedback) feedbackCount.incrementAndGet()
                        // 回读消息可能很密，不计入关键日志；rosbridge 的 status/错误消息要计入
                        addLog("◀收", text, !isFeedback)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (!isCurrent(webSocket)) return
                        msgCount.incrementAndGet()
                        addLog("◀收", "(二进制 ${bytes.size} 字节)", false)
                    }

                    // 对方要求关闭
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        try {
                            webSocket.close(1000, null)
                        } catch (e: Exception) {
                            Log.e(TAG, "应答关闭异常：${e.message}")
                        }
                        if (!isCurrent(webSocket)) return
                        setState(ST_CLOSED, humanError(url, null, null, "对方主动断开了连接（代码 $code ${reason}）"))
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closeLatch?.countDown()
                        if (!isCurrent(webSocket)) return
                        if (connState != ST_CLOSED) {
                            setState(ST_CLOSED, humanError(url, null, null, "连接已关闭（代码 $code ${reason}）"))
                        }
                    }

                    // 连接异常或断开
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        closeLatch?.countDown()
                        if (!isCurrent(webSocket)) return
                        val wasOpen = connState == ST_CONNECTED
                        setState(
                            ST_CLOSED,
                            humanError(url, t, response?.code, if (wasOpen) "连接中途断开了" else null)
                        )
                    }
                })
            }
        } catch (e: Exception) {
            // 捕获构建连接过程中可能出现的异常
            setState(ST_CLOSED, humanError(url, e, null, null))
        }
    }

    private fun isFeedbackMsg(text: String): Boolean = try {
        val j = JSONObject(text)
        j.optString("op") == "publish" && j.optString("topic") == "/arm/feedback"
    } catch (e: Exception) {
        false
    }

    private fun isImageMsg(text: String): Boolean = try {
        val j = JSONObject(text)
        j.optString("op") == "publish" && j.optString("topic") == "/camera/image_raw"
    } catch (e: Exception) {
        false
    }

    private fun setState(state: Int, detail: String) {
        connState = state
        connDetail = detail
        val name = when (state) {
            ST_CONNECTING -> "连接中"
            ST_CONNECTED -> "已连接"
            ST_CLOSED -> "断开"
            else -> "未连接"
        }
        addLog("状态", if (detail.isEmpty()) name else "$name：${detail.lineSequence().first()}", true)
    }

    /**
     * 把异常翻译成现场人员能看懂的话 + 下一步动作
     * head 不为空时直接作为第一行（用于“对方主动断开”之类没有异常对象的情况）
     */
    private fun humanError(url: String, t: Throwable?, httpCode: Int?, head: String?): String {
        val raw = when {
            t != null -> "${t.javaClass.simpleName}: ${t.message}"
            else -> "无异常对象"
        }
        val msg = t?.message ?: ""
        val title: String
        val focus: String
        when {
            httpCode != null && httpCode != 101 -> {
                title = "连上了 $url，但对方不是 rosbridge（HTTP $httpCode）"
                focus = "重点看第 2、3 条：这个 IP:端口上跑的可能是别的服务"
            }
            t is SocketTimeoutException -> {
                title = "连接 $url 超时（长时间没有回应）"
                focus = "多半是第 1 条（不在同一个 WiFi）或第 3 条（IP 填错）"
            }
            t is UnknownHostException -> {
                title = "无法识别地址 $url"
                focus = "重点看第 3 条：IP 是否填对、有没有多余空格"
            }
            t is ConnectException && msg.contains("refused", ignoreCase = true) -> {
                title = "连不上 $url（对方拒绝连接）"
                focus = "IP 是通的但端口没人监听，重点看第 2 条：rosbridge 没启动"
            }
            t is NoRouteToHostException || t is ConnectException ||
                (t is SocketException && msg.contains("unreachable", ignoreCase = true)) -> {
                title = "连不上 $url（找不到这台设备）"
                focus = "重点看第 1 条：手机没连小车 WiFi，或 IP 网段不对"
            }
            head != null -> {
                title = head
                focus = "如果是刚启动/重启过树莓派，等 1 分钟再点“连接”"
            }
            else -> {
                title = "连接 $url 失败"
                focus = "请把下方技术细节发给开发同学"
            }
        }
        return buildString {
            append(head?.takeIf { it != title }?.let { "$it\n" } ?: "")
            append(title).append('\n')
            append("请依次确认：\n")
            append("1) 手机是否已连上小车的 WiFi\n")
            append("2) 树莓派上 rosbridge 是否在运行\n")
            append("3) IP 是否填对\n")
            append(focus).append('\n')
            append("技术细节：").append(raw)
        }
    }

    // =====================================================================
    // 发送
    // =====================================================================

    private fun twistJson(x: Double): String =
        """{"op":"publish","topic":"/cmd_vel","type":"geometry_msgs/msg/Twist","msg":{"linear":{"x":$x},"angular":{"z":0.0}}}"""

    /**
     * 统一发送入口。WebSocket.send() 队列满时返回 false 而不是抛异常，
     * 所以必须检查返回值并统计丢弃帧数。
     */
    private fun sendJson(json: String, logIt: Boolean = true): Boolean {
        val socket = synchronized(wsLock) { ws }
        if (socket == null || connState != ST_CONNECTED) {
            droppedCount.incrementAndGet()
            scheduleRender()
            return false
        }
        return try {
            val ok = socket.send(json)
            if (ok) {
                if (logIt) addLog("▶发", json, true)
            } else {
                val n = droppedCount.incrementAndGet()
                // 队列持续满时每 20 次才记一条，避免日志被刷屏
                if (n % 20 == 1) addLog("⚠丢", "发送队列已满，丢弃 1 帧（累计 $n）", true)
                scheduleRender()
            }
            ok
        } catch (e: Exception) {
            droppedCount.incrementAndGet()
            addLog("⚠错", "发送异常：${e.message}", true)
            false
        }
    }

    /** 开始按住前进：独立线程 20Hz 持续发 */
    private fun startHold(): Boolean {
        synchronized(holdLock) {
            if (!holding.compareAndSet(false, true)) return false
            holdTick.set(0)
            try {
                holdFuture = executor.scheduleAtFixedRate({
                    try {
                        val n = holdTick.getAndIncrement()
                        // 20Hz 全部入日志会把 50 条挤光，所以只记第 1 帧和之后每 10 帧一条
                        if (sendJson(twistJson(FORWARD_SPEED), logIt = n % 10 == 0)) {
                            holdFrames.incrementAndGet()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "按住发送异常：${e.message}")
                    }
                }, 0, HOLD_PERIOD_MS, TimeUnit.MILLISECONDS)
            } catch (e: RejectedExecutionException) {
                holding.set(false)
                return false
            }
        }
        return true
    }

    /** 松开：取消定时任务，再连发 3 帧零速，然后彻底静默 */
    private fun stopHold(force: Boolean) {
        synchronized(holdLock) {
            val was = holding.getAndSet(false)
            if (!was && !force) return
            holdFuture?.cancel(false)
            holdFuture = null
        }
        sendZeroBurst()
    }

    /** 兜底停车：切后台 / 自检中断时调用，只有连着才发 */
    private fun haltMotion() {
        val wasHolding = holding.get()
        stopHold(force = wasHolding)
    }

    /**
     * 连发 3 帧零速（间隔 20ms）。提交到同一个单线程执行器，
     * 保证排在所有前进帧之后，不会出现“零速之后又冒出一帧前进”。
     */
    private fun sendZeroBurst() {
        try {
            executor.execute {
                try {
                    repeat(3) { i ->
                        if (i > 0) Thread.sleep(20)
                        sendJson(twistJson(0.0), logIt = true)
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: Exception) {
                    Log.e(TAG, "零速帧发送异常：${e.message}")
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.e(TAG, "执行器已关闭，零速帧未发出")
        }
    }

    // =====================================================================
    // 三个手动按钮
    // =====================================================================

    /** 只发 1 帧 0.3m/s，之后什么都不做：用来验证驱动侧 0.5 秒超时是否生效 */
    private fun onSingleFrame() {
        if (connState != ST_CONNECTED) {
            Toast.makeText(this, "还没连上，请先点“连接”", Toast.LENGTH_SHORT).show()
            return
        }
        // 放到发送线程里，不在主线程做网络相关操作
        try {
            executor.execute { sendJson(twistJson(FORWARD_SPEED)) }
            Toast.makeText(this, "已发 1 帧：车应只动约 0.5 秒就自己停", Toast.LENGTH_SHORT).show()
        } catch (e: RejectedExecutionException) {
            Log.e(TAG, "执行器已关闭")
        }
    }

    /** 急停：第一次发 true（锁死），再点一次发 false（解除） */
    private fun onEstop() {
        if (connState != ST_CONNECTED) {
            Toast.makeText(this, "还没连上，急停没有发出去！", Toast.LENGTH_LONG).show()
            return
        }
        val target = !estopLatched
        val ok = sendJson("""{"op":"publish","topic":"/estop","type":"std_msgs/msg/Bool","msg":{"data":$target}}""")
        if (ok) {
            estopLatched = target
            scheduleRender()
            Toast.makeText(
                this,
                if (target) "已锁死，车不会再动；再点一次恢复" else "已解除，车重新听指令",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(this, "急停发送失败，请看日志", Toast.LENGTH_LONG).show()
        }
    }

    // =====================================================================
    // 一键自检
    // =====================================================================

    /** 自检前的二次确认：小车会前进两次，必须让人先确认安全 */
    private fun confirmSelfTest() {
        if (selfTestRunning.get() || confirmDialog?.isShowing == true) return
        confirmDialog = AlertDialog.Builder(this)
            .setTitle("确认开始自检？")
            .setMessage("小车会前进两次。请确认车轮已架空，或前方 2 米内没有人。")
            .setPositiveButton("开始自检") { _, _ -> startSelfTest() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startSelfTest() {
        if (!selfTestRunning.compareAndSet(false, true)) return
        selfProgress = "自检准备中…"
        val url = etUrl.text.toString().trim()
        saveUrl(url)
        selfAbort = false
        hasRunSelfTest = true
        selfSummary = ""
        synchronized(logLock) {
            for (i in 0..5) stepLines[i] = "⬜ ${STEP_NAMES[i]}"
        }
        addLog("自检", "开始一键自检，地址 $url", true)
        scheduleRender()
        Thread({
            try {
                runSelfTest(url)
            } catch (e: Exception) {
                Log.e(TAG, "自检异常：${e.message}")
                selfSummary = "自检程序出错：${e.message}（请复制报告发给开发同学）"
            } finally {
                haltMotion()
                selfTestRunning.set(false)
                scheduleRender()
            }
        }, "ros-probe-selftest").apply { isDaemon = true }.start()
    }

    private fun setStep(i: Int, ok: Boolean?, detail: String, icon: String? = null) {
        val mark = icon ?: when (ok) {
            null -> "⏳"
            true -> "✅"
            false -> "❌"
        }
        // 步骤开始（ok == null）时刷新顶部大字进度
        if (ok == null) selfProgress = "自检 ${i + 1}/6 · ${STEP_PROGRESS[i]}"
        synchronized(logLock) {
            stepLines[i] = buildString {
                append(mark).append(' ').append(STEP_NAMES[i])
                if (detail.isNotEmpty()) append('\n').append(detail.prependIndent("     "))
            }
        }
        scheduleRender()
    }

    /** 可被中断的睡眠，返回 false 表示自检已被中断 */
    private fun sleepChecked(ms: Long): Boolean {
        var left = ms
        while (left > 0) {
            if (selfAbort) return false
            val s = minOf(left, 20L)
            try {
                Thread.sleep(s)
            } catch (e: InterruptedException) {
                return false
            }
            left -= s
        }
        return !selfAbort
    }

    private fun runSelfTest(url: String) {
        var passed = 0
        val failed = ArrayList<String>()
        var skipped = 0

        fun done(i: Int, ok: Boolean, detail: String) {
            setStep(i, ok, detail)
            addLog("自检", "${STEP_NAMES[i]} → ${if (ok) "通过" else "失败"}", true)
            if (ok) passed++ else failed.add(STEP_NAMES[i])
        }

        fun finish() {
            val head = if (failed.isEmpty() && skipped == 0) {
                "通过 $passed/6，全部通过"
            } else {
                "通过 $passed/6，失败项：${failed.joinToString("、")}" +
                    if (skipped > 0) "（其后 $skipped 项因此未执行）" else ""
            }
            selfSummary = head + "\n请现场人工确认：\n" +
                "① c 步：车只往前动约半秒就自己停下（说明 0.5 秒超时保护有效）\n" +
                "② e 步：车匀速前进约 2 秒后停下，不再继续跑"
            addLog("自检", head, true)
        }

        fun skipFrom(from: Int) {
            for (k in from..5) setStep(k, false, "未执行（前面的步骤失败）", icon = "⏭")
            skipped = 6 - from
        }

        fun interrupted() {
            haltMotion()
            selfSummary = "自检已中断（页面被切到后台或关闭），请回到本页重新点“一键自检”"
            addLog("自检", "自检被中断", true)
        }

        // a) 纯 TCP 探测
        setStep(0, null, "正在连 $url 的端口（最多 10 秒）…")
        val tcpErr = tcpProbe(url)
        if (selfAbort) return interrupted()
        if (tcpErr != null) {
            done(0, false, tcpErr)
            skipFrom(1)
            return finish()
        }
        done(0, true, "端口可达")

        // b) WebSocket 连接
        setStep(1, null, "正在建立 WebSocket 连接…")
        connect(url)
        val deadline = System.currentTimeMillis() + WS_CONNECT_TIMEOUT_MS
        while (connState == ST_CONNECTING && System.currentTimeMillis() < deadline && !selfAbort) {
            if (!sleepChecked(50)) break
        }
        if (selfAbort) return interrupted()
        if (connState != ST_CONNECTED) {
            val reason = if (connState == ST_CONNECTING) {
                abandonSocket()
                humanError(url, SocketTimeoutException("WebSocket 握手超过 10 秒"), null, null)
            } else {
                connDetail
            }
            done(1, false, reason)
            skipFrom(2)
            return finish()
        }
        done(1, true, "已连接，已自动订阅 /arm/feedback")

        // 记下起点：f 步统计 c~e 这 3 秒内的回读条数
        val fb0 = feedbackCount.get()

        // c) 发 1 帧 0.3m/s
        setStep(2, null, "")
        val d0 = droppedCount.get()
        val sentOk = sendJson(twistJson(FORWARD_SPEED))
        done(
            2, sentOk && droppedCount.get() == d0,
            if (sentOk) "已发出 1 帧（车应只动约 0.5 秒）" else "发送失败，连接可能已断开"
        )

        // d) 等 1 秒后连发 3 帧零速
        setStep(3, null, "等待 1 秒…")
        if (!sleepChecked(1000)) return interrupted()
        val d1 = droppedCount.get()
        sendZeroBurst()
        selfProgress = "自检 4/6 · 已连发 3 帧零速（剩约 2 秒）"
        scheduleRender()
        if (!sleepChecked(200)) return interrupted()   // 3 帧约需 40ms，留足余量
        done(3, droppedCount.get() == d1, "已连发 3 帧零速")

        // e) 走一遍按住逻辑 2 秒（20Hz），然后停止
        setStep(4, null, "按住中…")
        holdFrames.set(0)
        val d2 = droppedCount.get()
        if (!startHold()) {
            done(4, false, "无法启动发送线程")
        } else {
            val finished = sleepChecked(2000)
            stopHold(force = true)
            if (!finished) return interrupted()
            if (!sleepChecked(200)) return interrupted()
            val frames = holdFrames.get()
            val lost = droppedCount.get() - d2
            // 2 秒 20Hz 理论 40 帧，容忍调度抖动，≥30 帧且没有丢帧才算通过
            done(4, frames >= 30 && lost == 0, "2 秒内发出 $frames 帧（理论约 40），丢帧 $lost")
        }

        // f) 统计这 3 秒内收到的 /arm/feedback 条数
        val fbDelta = feedbackCount.get() - fb0
        if (fbDelta > 0) {
            done(5, true, "共收到 $fbDelta 条")
        } else {
            done(
                5, false,
                "一条都没收到。可能原因：\n" +
                    "· 机械臂/反馈节点没启动\n" +
                    "· 该话题只在关节变化时才发布\n" +
                    "· 话题名或类型不一致（看日志里有没有 rosbridge 的报错）"
            )
        }
        finish()
    }

    /** 纯 TCP 探测 IP:端口，成功返回 null，失败返回人话错误 */
    private fun tcpProbe(url: String): String? {
        validateUrl(url)?.let { return it }
        val uri = URI(url)
        return try {
            Socket().use { it.connect(InetSocketAddress(uri.host, uri.port), TCP_TIMEOUT_MS) }
            null
        } catch (e: Exception) {
            humanError(url, e, null, null)
        }
    }

    // =====================================================================
    // 日志 / 报告 / 界面刷新
    // =====================================================================

    private fun addLog(prefix: String, text: String, key: Boolean) {
        val shown = if (text.length > MAX_SHOW_CHARS) {
            text.take(MAX_SHOW_CHARS) + "…(共${text.length}字符)"
        } else text
        val line = "${LocalTime.now().format(TIME_FMT)} $prefix $shown"
        synchronized(logLock) {
            logBuf.addLast(line)
            while (logBuf.size > MAX_LOG) logBuf.removeFirst()
            if (key) {
                keyBuf.addLast(line)
                while (keyBuf.size > MAX_KEY_LOG) keyBuf.removeFirst()
                // 界面“只看关键”用独立窗口，回读再密也挤不掉错误行
                uiKeyBuf.addLast(line)
                while (uiKeyBuf.size > MAX_LOG) uiKeyBuf.removeFirst()
            }
        }
        scheduleRender()
    }

    /** 限流刷新：缓存始终完整，只是界面最多每 100ms 重绘一次 */
    private fun scheduleRender() {
        if (renderPending.compareAndSet(false, true)) {
            uiHandler.postDelayed({
                renderPending.set(false)
                render()
            }, RENDER_INTERVAL_MS)
        }
    }

    private fun currentHost(): String {
        val text = if (::etUrl.isInitialized) etUrl.text.toString().trim() else ""
        return try {
            URI(text).host ?: text
        } catch (e: Exception) {
            text
        }
    }

    private fun render() {
        // 回读不进界面日志，只在顶部状态栏计数
        // 竖屏宽度有限，时间只留“月-日 时:分”，保证整行放得下不换行
        val shortTime = installTimeText.let { if (it.length >= 16) it.substring(5, 16) else it }
        tvHeader.text = "$versionText · 安装 $shortTime · IP ${currentHost()} · 回读 ${feedbackCount.get()}"

        val stateText = when (connState) {
            ST_CONNECTING -> "连接中…"
            ST_CONNECTED -> "已连接"
            ST_CLOSED -> "断开\n$connDetail"
            else -> "未连接"
        }
        tvStatus.text = "连接状态：$stateText\n" +
            "收到消息：${msgCount.get()} 条\n" +
            "发送丢弃帧：${droppedCount.get()}"

        val running = selfTestRunning.get()
        tvProgress.visibility = if (running) View.VISIBLE else View.GONE
        if (running) tvProgress.text = selfProgress
        btnSelfTest.isEnabled = !running
        btnSelfTest.text = if (running) "自检进行中…请勿操作" else "一键自检"
        // 自检期间禁用手动按钮，避免和自检的发送抢车
        btnSingle.isEnabled = !running
        btnHold.isEnabled = !running
        btnEstop.isEnabled = !running
        // 断线时车的真实状态未知（可能被锁死、也可能树莓派重启后已解锁），
        // 按钮不能表达任何车端状态，只说明"现在按发不出去"
        btnEstop.text = when {
            connState != ST_CONNECTED -> "急停（未连接，发不出去）"
            estopLatched -> "解除急停"
            else -> "急停"
        }

        val steps: String
        val logs: String
        synchronized(logLock) {
            steps = stepLines.joinToString("\n")
            // 只看关键：只显示 key=true 的行；关闭时显示全部（含回读）
            logs = (if (swKeyOnly.isChecked) uiKeyBuf else logBuf).toList().asReversed().joinToString("\n")
        }
        tvSelfTest.text = if (hasRunSelfTest) steps + (if (selfSummary.isNotEmpty()) "\n\n$selfSummary" else "") else ""
        tvLog.text = logs
    }

    private fun copyReport() {
        val report = buildReport()
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("rosbridge 测试报告", report))
            Toast.makeText(this, "已复制，粘贴发给开发同学", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "复制失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun buildReport(): String {
        val url = etUrl.text.toString().trim()
        val steps: String
        val keys: String
        synchronized(logLock) {
            steps = stepLines.joinToString("\n")
            keys = keyBuf.joinToString("\n")
        }
        return buildString {
            append("CarApp ROS探针 版本 $versionText | 安装时间 $installTimeText\n")
            append("测试时间 ${LocalDateTime.now().format(FULL_FMT)} | 填写的地址 $url\n")
            append("\n【一键自检】\n")
            if (hasRunSelfTest) {
                append(steps).append("\n")
                if (selfSummary.isNotEmpty()) append(selfSummary).append("\n")
            } else {
                append("（尚未运行一键自检）\n")
            }
            append("\n【连接状态】\n")
            append(
                when (connState) {
                    ST_CONNECTING -> "连接中"
                    ST_CONNECTED -> "已连接"
                    ST_CLOSED -> "断开\n$connDetail"
                    else -> "未连接"
                }
            ).append('\n')
            append("收到消息 ${msgCount.get()} 条（/arm/feedback ${feedbackCount.get()} 条），发送丢弃帧 ${droppedCount.get()}\n")
            append("\n【最近 ${MAX_KEY_LOG} 条关键日志】\n")
            append(keys)
        }
    }

    // =====================================================================
    // 其它
    // =====================================================================

    private fun saveUrl(url: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_URL, url).apply()
    }

    private fun loadVersion(): String = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        "v${pi.versionName}(${PackageInfoCompat.getLongVersionCode(pi)})"
    } catch (e: Exception) {
        "未知"
    }

    /** 安装时间：取 APK 安装/更新时间（现场每次装新包，它就是这个包的到手时间） */
    private fun loadInstallTime(): String = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        LocalDateTime.ofInstant(Instant.ofEpochMilli(pi.lastUpdateTime), ZoneId.systemDefault())
            .format(FULL_FMT)
    } catch (e: Exception) {
        "未知"
    }
}
