package com.example.carapp

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.text.method.ScrollingMovementMethod
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.controlwear.virtual.joystick.android.JoystickView
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

/**
 * 录制的单个动作
 * type：动作类型，取值 "command"（小车控制）/ "led"（LED颜色）/ "arm"（机械臂姿态）
 * params：该动作的参数，例如 "forward"、"red"、"90,90,90,90,90,90"
 * timestamp：相对录制开始时刻的毫秒数，回放时按它延迟发送
 */
data class RecordedAction(
    val type: String,
    val params: String,
    val timestamp: Long
)

/**
 * 小车控制主界面
 * 控制指令直接通过 RosbridgeClient 发到树莓派的 rosbridge（ws://ip:9090），
 * 不再经过 SpringBoot 后端；摄像头画面暂时仍走老的 WebSocket 推流。
 */

/** 3S 锂电警戒线：低于此值保护板随时可能切断，必须提示换电池 */
private const val BATTERY_CRITICAL_V = 10.5

/** 3S 锂电标称电压：低于它说明电量已过半，提醒换电但不报警 */
private const val BATTERY_LOW_V = 11.1

/** 电压 UI 刷新间隔，避免话题高频推送时反复重绘 */
private const val BATTERY_UI_MIN_GAP_MS = 200L

/**
 * 设置对话框里的 IP 校验：四段 1~3 位数字。
 * 只用于校验"纯 IP"输入；用户填完整 rtsp:// 地址时不做这个校验（地址里可能有路径和鉴权）
 */
private val IP_PATTERN = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

class MainActivity : AppCompatActivity() {

    // OkHttp 客户端，全局复用一个实例，避免重复创建连接池
    // 视频已经改走 RTSP，这里现在只给地图接口用
    private val client = OkHttpClient()

    private lateinit var tvStatus: TextView
    private lateinit var tvBattery: TextView

    // ============ 视频链路（直连 K230 的 RTSP，和控制链路完全分开）============

    // ExoPlayer 渲染目标：画面直接进纹理，不再走 Base64 → Bitmap → ImageView
    private lateinit var videoView: TextureView

    // 视频链路状态文字（连接中/重连中/已停止），和 tvStatus 分开显示互不覆盖
    private lateinit var tvVideoState: TextView

    // 播放器封装，负责建连、断线退避重连、抓帧
    private lateinit var cameraPlayer: CameraPlayer

    // 缩放/平移控制器，维护 TextureView 的变换矩阵
    private lateinit var videoZoom: VideoZoomController

    // 电池电压 UI 的上次刷新时刻，用来限制刷新频率
    private var lastBatteryUiAt = 0L
    private lateinit var btnBuzzer: Button
    private lateinit var tvChatLog: TextView
    private lateinit var etChatInput: EditText

    // SLAM 地图相关控件
    private lateinit var tvMapTitle: TextView
    private lateinit var ivMap: ImageView
    private lateinit var tvMapStatus: TextView

    // 从后端拉到的地图尺寸，点击地图时用它们把像素换算成地图格子坐标
    private var mapWidth = 0
    private var mapHeight = 0

    // 最近一次点击地图换算出的格子坐标，供“添加A/B/C点”按钮直接取用
    private var lastClickedMapX: Int? = null
    private var lastClickedMapY: Int? = null

    // ============ 多点巡逻相关 ============

    // 巡逻点坐标，初始为空，需先点地图再点“添加X点”才会被赋值
    private var pointA: Pair<Int, Int>? = null
    private var pointB: Pair<Int, Int>? = null
    private var pointC: Pair<Int, Int>? = null

    private lateinit var tvPatrolLog: TextView

    // 是否正在巡逻，以及当前该前往第几个点（0=A，1=B，2=C，循环取模）
    private var isPatrolling = false
    private var patrolIndex = 0

    // 巡逻循环用的 Handler，复用“录像定时抓帧”同一套思路：到点发指令，再排下一次
    private val patrolHandler = Handler(Looper.getMainLooper())
    private val patrolTask = object : Runnable {
        override fun run() {
            if (!isPatrolling) return

            val points = listOf("A" to pointA, "B" to pointB, "C" to pointC)
            val (name, point) = points[patrolIndex % points.size]

            // 理论上开始巡逻前已校验三个点都已设置，这里仅做兜底，异常时停止巡逻
            if (point == null) {
                tvPatrolLog.text = "巡逻点 $name 未设置，巡逻已停止"
                isPatrolling = false
                return
            }

            tvPatrolLog.text = "正在前往 $name 点...(${point.first},${point.second})"
            sendNavGoal(point.first, point.second)

            patrolIndex++
            // 延迟 3 秒模拟小车走到目标点耗时，再发下一个点
            patrolHandler.postDelayed(this, 3000)
        }
    }

    // ============ 横屏摇杆：全向模拟量控制 ============

    // 摇杆当前坐标，范围 -100~100：
    // x 为横向分量，右正左负；y 为纵向分量，上正下负（即上=前进、下=后退）
    private var joystickX = 0
    private var joystickY = 0

    // 是否已经推出位移（等价于"手指按在摇杆上且不在原点"）。
    // 真正的 20Hz 持续发布由 RosbridgeClient 内部的心跳维护，这里只负责判断该开始还是该停。
    private var isJoystickActive = false

    // 直连树莓派 rosbridge 的客户端，替代原来的 SpringBoot 后端网络层
    private lateinit var ros: RosbridgeClient

    // 一次性方向指令的自动停车定时器（动作回放用）。
    // 直连后没有后端那层 0.8 秒租约了，所以这里自己补一个：
    // 发一次方向就走一小段然后停，否则回放里一条 forward 会让车一直跑下去。
    private val pulseHandler = Handler(Looper.getMainLooper())
    private val pulseStop = Runnable { if (::ros.isInitialized) ros.stopMotion() }

    /** 回放里"走一下"的持续时长，与原来后端的 CMD_HOLD_MS 保持一致 */
    private val pulseDurationMs = 800L

    // 喇叭当前是否处于响的状态，用于点击按钮时在 响/停 之间切换
    private var isBuzzerOn = false

    // 机械臂 3D 视图：纯代码渲染的 6 关节模型，替代原来的 6 个滑动条
    private lateinit var armView: Arm3DView

    // 机械臂 6 个关节的当前真实角度（顺序：base、p1、p2、p3、p4、p5，单位度）
    // null 表示还没从后端 /car/arm/status 拿到真实姿态：
    // 这种情况下禁止发送任何机械臂指令，避免把 App 里的默认值当成真实角度把机械臂拽走
    private var armAngles: FloatArray? = null

    // ============ 相机基本功能相关 ============

    // 拍照、录像按钮，录像按钮的文字需要在运行时切换，所以存成成员变量
    private lateinit var btnRecord: Button

    // 缩放倍数和变换矩阵已经全部搬进 VideoZoomController，
    // 这里保留字段只会出现"两处各记一份、对不上"的问题，所以不再保留。

    // 模拟录像：用主线程 Handler 每 500ms 抓一帧，帧序列存在内存 List 里
    private val recordHandler = Handler(Looper.getMainLooper())
    private val recordFrames = ArrayList<Bitmap>()
    private var isRecording = false
    // 抓帧任务，抽成字段是为了停止录像时能 removeCallbacks 掉
    private val recordTask = object : Runnable {
        override fun run() {
            // 抓一帧当前画面存进帧序列，抓完再排下一次，形成 500ms 一次的循环
            captureCameraBitmap()?.let { recordFrames.add(it) }
            if (isRecording) {
                recordHandler.postDelayed(this, 500)
            }
        }
    }

    // ============ 动作录制相关 ============
    // 命名为 isActionRecording 而不是 isRecording，是因为上面相机录像已经占用了 isRecording 这个名字

    // 本轮录制下来的动作序列，开始录制时清空，停止录制后保留供回放使用
    private val recordedActions = ArrayList<RecordedAction>()

    // 是否正在录制动作
    private var isActionRecording = false

    // 录制开始的系统时间，用于把每个动作换算成相对毫秒数
    private var actionRecordStartTime = 0L

    private lateinit var tvRecordLog: TextView
    private lateinit var btnPlayRecord: Button

    // 是否正在回放，回放期间禁用回放按钮，避免重复点击
    private var isPlayingActions = false

    // 回放用的 Handler，按每个动作的 timestamp 依次 postDelayed
    private val playbackHandler = Handler(Looper.getMainLooper())

    // ============ 设置：后端地址读取/保存 ============

    /**
     * 给后端地址补协议头：已写了 http:// 或 https:// 就原样保留，否则直接拼上 http://
     * 只做 trim() 和前缀判断，不做任何替换或截取，避免把端口和 IP 拼错
     */
    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    /**
     * 从 SharedPreferences 读取后端地址，没存过时默认用模拟器可访问的 10.0.2.2:8080
     * 读出来先补协议头，保证各处拼出来的 URL 都是 OkHttp 能解析的
     */
    private fun loadBaseUrl(): String {
        val prefs = getSharedPreferences("car_app_prefs", MODE_PRIVATE)
        val raw = prefs.getString("base_url", "http://10.0.2.2:8080") ?: "http://10.0.2.2:8080"
        return normalizeBaseUrl(raw)
    }

    /**
     * 直连 rosbridge 的地址：ws://<树莓派 IP>:9090
     *
     * 优先读单独存的 ros_url；没存过就用后端地址里的主机名推一个。
     * 这样在设置里只要改一次 IP，所有链路（控制、视频）都跟着走，不用改两处。
     */
    private fun loadRosUrl(): String {
        val prefs = getSharedPreferences("car_app_prefs", MODE_PRIVATE)
        val saved = prefs.getString("ros_url", null)
        if (!saved.isNullOrBlank()) return saved.trim()
        val host = loadBaseUrl().toHttpUrlOrNull()?.host ?: "192.168.43.50"
        return "ws://$host:9090"
    }

    /**
     * K230 视频流地址：rtsp://<IP>:8554/k230
     *
     * 优先读单独存的 rtsp_url（用户可能填了完整的 rtsp://… 地址，原样使用）；
     * 没存过就用树莓派 IP 推一个默认值——K230 通常和树莓派在同一网段，
     * 大部分现场直接能出画面，不用先跑去设置里再填一遍。
     *
     * 注意端口是 8554（RTSP 服务），不是后端那个 8080。
     */
    private fun loadRtspUrl(): String {
        val prefs = getSharedPreferences("car_app_prefs", MODE_PRIVATE)
        val saved = prefs.getString("rtsp_url", null)
        if (!saved.isNullOrBlank()) return saved.trim()
        return "rtsp://${currentHost()}:8554/k230"
    }

    /**
     * 解析地址，解析失败时只弹 Toast 提示，不再让 OkHttp 抛 IllegalArgumentException 闪退
     * 返回 true 表示可以继续发请求
     */
    private fun checkUrl(url: String, extraStatus: TextView? = null): Boolean {
        // OkHttp 的 HttpUrl 只认 http/https，校验 WebSocket 地址时先把 ws/wss 换回 http/https
        val httpUrl = url
            .replaceFirst("ws://", "http://")
            .replaceFirst("wss://", "https://")
        if (httpUrl.toHttpUrlOrNull() == null) {
            Log.e("Net", "地址解析失败：$url")
            Toast.makeText(this, "地址解析失败", Toast.LENGTH_SHORT).show()
            extraStatus?.text = "地址解析失败，请到设置里修改后端地址"
            return false
        }
        return true
    }

    /**
     * 弹出设置对话框，让用户输入后端地址（如 http://192.168.0.105:8080）并保存到 SharedPreferences
     * 因为 WebSocket 连接和各处请求地址都是运行时读取，保存后仍提示需要重启 App，避免已建立的连接行为不一致
     */
    /** 从已保存的地址里取出主机名，用于设置框回填和推导直连地址 */
    private fun currentHost(): String =
        loadBaseUrl().toHttpUrlOrNull()?.host ?: "192.168.43.50"

    /**
     * 设置对话框：两个输入框，分别对应两条完全独立的链路。
     *
     * 1) 树莓派 IP —— 控制链路（rosbridge 9090）+ 地图接口（8080），都是同一台机器，
     *    所以仍然只让用户填 IP，端口由程序补全；
     * 2) K230 视频地址 —— 视频链路（RTSP 8554），和树莓派是两台设备，必须单独填。
     *    允许填纯 IP（自动拼 rtsp://IP:8554/k230），也可以填完整的 rtsp:// 地址原样使用。
     */
    private fun showSettingsDialog() {
        val density = resources.displayMetrics.density
        val gap = (12 * density).toInt()

        // 树莓派 IP：回填当前主机名
        val ipInput = makeDialogInput(currentHost(), "例如 192.168.43.50")
        // 视频地址：回填当前生效值（可能是用户存的完整地址，也可能是按 IP 拼出来的默认值）
        val rtspInput = makeDialogInput(
            loadRtspUrl(),
            "例如 192.168.43.50，或 rtsp://192.168.1.8:8554/k230"
        )

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(makeDialogLabel("树莓派 IP（控制与地图）"))
            addView(ipInput)
            // 两组输入之间留一点空隙，避免两个白框粘在一起分不清
            addView(View(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(1, gap)
            })
            addView(makeDialogLabel("K230 视频地址（IP 或完整 rtsp:// 地址）"))
            addView(rtspInput)
        }

        AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(container)
            .setPositiveButton("保存并重连") { _, _ ->
                // 容错：允许用户粘进 http:// 前缀、端口或路径，这里只取主机名
                val host = extractHost(ipInput.text.toString())

                if (!IP_PATTERN.matches(host)) {
                    Toast.makeText(this, "树莓派 IP 格式不对，应该像 192.168.43.50", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }

                // 视频地址三种填法都要支持：
                // 1) 纯 IP —— 按 K230 的默认服务拼成 rtsp://IP:8554/k230
                // 2) rtsp:// 完整地址 —— 原样保存（可能带自定义端口、路径、甚至鉴权信息）
                // 3) http:// 或 https:// 地址 —— 原样保存，给本机验证播放/缩放/抓帧
                //    和现场 RTSP 打不开时的录播应急演示用
                // IP 正则只对第 1 种生效；URL 形式只判非空，不做 IP 格式校验
                val rtspRaw = rtspInput.text.toString().trim()
                val isFullUrl = rtspRaw.startsWith("rtsp://", ignoreCase = true) ||
                    rtspRaw.startsWith("http://", ignoreCase = true) ||
                    rtspRaw.startsWith("https://", ignoreCase = true)

                if (rtspRaw.isEmpty()) {
                    Toast.makeText(this, "视频地址不能为空", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }

                val rtspUrl = if (isFullUrl) {
                    rtspRaw
                } else {
                    val k230Host = extractHost(rtspRaw)
                    if (!IP_PATTERN.matches(k230Host)) {
                        Toast.makeText(
                            this,
                            "视频地址填 IP，或 rtsp:// / http:// 开头的完整地址",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setPositiveButton
                    }
                    "rtsp://$k230Host:8554/k230"
                }

                // 先记下旧地址，保存之后 loadRtspUrl() 读到的就是新值，没法再比较
                val oldRtspUrl = loadRtspUrl()

                getSharedPreferences("car_app_prefs", MODE_PRIVATE)
                    .edit()
                    .putString("base_url", "http://$host:8080")
                    .putString("ros_url", "ws://$host:9090")
                    .putString("rtsp_url", rtspUrl)
                    .apply()

                // 立即用新地址重连，不要求用户手动杀掉 App
                if (::ros.isInitialized) {
                    ros.stopMotion()
                    ros.connect("ws://$host:9090")
                }
                // 视频地址真的变了才重连，没变就保持当前流不动，避免按钮点一下画面闪一下
                if (::cameraPlayer.isInitialized && rtspUrl != oldRtspUrl) {
                    cameraPlayer.start(rtspUrl)
                }
                Toast.makeText(this, "已保存，正在连接 $host", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 从用户输入里取出主机名：
     * 去掉 http://、ws://、rtsp:// 之类的前缀，再去掉路径和端口。
     * 只取主机名，端口统一由程序按用途补全，避免用户把 9090 填进视频地址
     */
    private fun extractHost(raw: String): String {
        return raw.trim()
            .removePrefix("rtsp://").removePrefix("RTSP://")
            .removePrefix("http://").removePrefix("https://")
            .removePrefix("ws://").removePrefix("wss://")
            .substringBefore("/").substringBefore(":")
    }

    /**
     * 设置对话框里的输入框。
     * 强制白底黑字：弹窗底色随系统日/夜模式变化，只固定文字颜色会在深色弹窗上变成黑底黑字，
     * 所以连背景一起固定成白底，保证任何主题下输入内容都清晰可见
     */
    private fun makeDialogInput(value: String, hintText: String): EditText {
        return EditText(this).apply {
            setText(value)
            hint = hintText
            setTextColor(Color.BLACK)
            setHintTextColor(Color.parseColor("#888888"))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_edittext_dialog)
            // 给输入框加一点内边距，避免紧贴对话框边缘
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
    }

    /**
     * 设置对话框里每个输入框上方的小标题。
     * 用深色底 + 白字：弹窗底色本身随系统主题变，这样在浅色和深色弹窗上都读得清
     */
    private fun makeDialogLabel(text: String): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(Color.parseColor("#DD1F1F1F"))
            setPadding(
                (8 * density).toInt(),
                (4 * density).toInt(),
                (8 * density).toInt(),
                (4 * density).toInt()
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ============ 沉浸式全屏：隐藏顶部状态栏 ============
        // 1) setDecorFitsSystemWindows(false) 让布局延伸到系统栏区域（否则内容仍会被状态栏挤压）；
        //    注意调用位置必须在 setContentView 之前，这样窗口装饰参数才会作用于本次布局
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 2) 通过 WindowInsetsControllerCompat 隐藏状态栏
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.statusBars())
        // 状态栏隐藏后允许从屏幕边缘滑动临时呼出（部分机型需要这个参数才生效）
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        // 主题是深色底，系统栏图标必须用浅色，否则导航栏手势条/图标在深色背景上看不见
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        setContentView(R.layout.activity_main)

        // ============ 给根布局补上系统栏安全区 ============
        // setDecorFitsSystemWindows(false) 之后内容会一直画到屏幕边缘，
        // 这里给根布局加左右/底部安全区，避免横屏时被导航栏压住左下角的摇杆和右侧卡片。
        val rootLayout = findViewById<View>(R.id.rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val barInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                barInsets.left,
                view.paddingTop,
                barInsets.right,
                barInsets.bottom
            )
            insets
        }

        tvStatus = findViewById(R.id.tvStatus)
        tvBattery = findViewById(R.id.tvBattery)

        // ============ 视频链路初始化 ============
        // 视频改走 RTSP 独立链路后，这里只做三件事：绑定控件、建缩放控制器、建播放器。
        // 真正的建连放在 onStart() 里，这样切后台再回来会自动恢复，不用手动重连。
        videoView = findViewById(R.id.videoView)
        tvVideoState = findViewById(R.id.tvVideoState)

        // 缩放控制器：捏合缩放、双击归位、单指拖动都在它内部处理，
        // 这里只把手势事件转发进去（TextureView 自己不处理手势）
        videoZoom = VideoZoomController(videoView)
        videoView.setOnTouchListener { _, event -> videoZoom.onTouchEvent(event) }

        cameraPlayer = CameraPlayer(this, videoView, object : CameraPlayer.Listener {

            /**
             * 视频状态变化：只在非"正在播放"时显示文字。
             * 播放正常时把提示藏起来，避免遮挡画面
             */
            override fun onState(state: CameraPlayer.State, detail: String) {
                when (state) {
                    CameraPlayer.State.CONNECTING -> showVideoState("视频连接中…")
                    CameraPlayer.State.PLAYING -> tvVideoState.visibility = View.GONE
                    // detail 是倒计时秒数，由 CameraPlayer 算好，这里只拼文案
                    CameraPlayer.State.RETRYING -> showVideoState("视频断开，${detail} 秒后重试")
                    CameraPlayer.State.FAILED -> showVideoState("视频已停止")
                }
            }

            /**
             * 拿到原始视频尺寸后立刻告诉缩放控制器。
             * 没有它就算不出"铺满容器"的倍数，画面会停在默认大小（这种情况会露黑边）
             */
            override fun onVideoSize(width: Int, height: Int) {
                videoZoom.setVideoSize(width, height)
            }
        })

        // ============ 建立直连 ============
        // 取代原来的 SpringBoot 后端：所有控制指令直接发到树莓派的 rosbridge。
        // 连接是异步的，这里先发起，连上之前摇杆会提示"未连接"，不会静默失败。
        ros = RosbridgeClient(object : RosbridgeClient.Listener {
            override fun onStateChanged(state: RosbridgeClient.State, detail: String) {
                when (state) {
                    RosbridgeClient.State.CONNECTED -> {
                        tvStatus.text = "已连接 ${loadRosUrl()}"
                        // 连上之后立刻拉一次机械臂真实姿态，拿不到就一直保持灰色
                        ros.freshArmAngles()?.let { applyArmAngles(it) }
                    }
                    RosbridgeClient.State.CONNECTING -> tvStatus.text = detail.ifEmpty { "正在连接…" }
                    RosbridgeClient.State.CLOSED -> {
                        tvStatus.text = "未连接：$detail"
                        // 断线后电压读数已经失效，清掉，避免用户拿旧数字判断电量
                        resetBatteryDisplay()
                    }
                    RosbridgeClient.State.IDLE -> Unit
                }
            }

            override fun onArmFeedback(angles: FloatArray) {
                applyArmAngles(angles)
            }

            override fun onArmOnline(online: Boolean) {
                // 机械臂掉线时不点亮模型，避免界面给出"可以操作"的错误暗示
                armView.setConnected(online && ros.freshArmAngles() != null)
            }

            override fun onBatteryVoltage(volts: Double) {
                updateBatteryDisplay(volts)
            }

            override fun onAiReply(text: String) {
                appendChatLog("AI：$text")
            }
        })
        // 注意：真正建连放在 onCreate 末尾，此时所有控件都已绑定，
        // 连接回调可以安全地更新 UI

        // 方向控制全部交给左侧悬浮摇杆：拖动时更新目标速度，松手停心跳并连发 3 帧零速
        bindJoystick()
        // LED 颜色按钮：红、绿、蓝、白、关
        findViewById<Button>(R.id.btnLedRed).setOnClickListener { sendLedColor("red") }
        findViewById<Button>(R.id.btnLedGreen).setOnClickListener { sendLedColor("green") }
        findViewById<Button>(R.id.btnLedBlue).setOnClickListener { sendLedColor("blue") }
        findViewById<Button>(R.id.btnLedWhite).setOnClickListener { sendLedColor("white") }
        findViewById<Button>(R.id.btnLedOff).setOnClickListener { sendLedColor("off") }

        // LED 模式按钮：常亮、流水灯、闪烁
        findViewById<Button>(R.id.btnLedModeSteady).setOnClickListener { sendLedMode("steady") }
        findViewById<Button>(R.id.btnLedModeFlow).setOnClickListener { sendLedMode("flow") }
        findViewById<Button>(R.id.btnLedModeBlink).setOnClickListener { sendLedMode("blink") }

        // 喇叭按钮：点击在 响/停 两个状态间切换
        btnBuzzer = findViewById(R.id.btnBuzzer)
        btnBuzzer.setOnClickListener { toggleBuzzer() }

        // 图像处理开关：勾选状态变化时通知后端开启/关闭 YOLO/OpenCV 处理
        findViewById<Switch>(R.id.swImageProcess).setOnCheckedChangeListener { _, isChecked ->
            sendImageProcessSwitch(isChecked)
        }

        // 机械臂归位按钮：让机械臂回到预设初始姿态
        findViewById<Button>(R.id.btnArmReset).setOnClickListener { sendArmReset() }

        // 机械臂 3D 视图：构造时先按"未连接"的灰色状态渲染，
        // 启动时绝不下发任何机械臂指令，等 /car/arm/status 返回真实角度后再点亮模型
        armView = findViewById(R.id.armView)

        // AI 对话区域：聊天记录框允许内部滚动，输入框与发送按钮绑定点击事件
        tvChatLog = findViewById(R.id.tvChatLog)
        // TextView 默认不可滚动，设置该 MovementMethod 后超出高度的内容可上下滑动查看
        tvChatLog.movementMethod = ScrollingMovementMethod()
        etChatInput = findViewById(R.id.etChatInput)
        findViewById<Button>(R.id.btnSendChat).setOnClickListener { sendChatMessage() }
        // 拍照发AI：抓取当前摄像头画面，转成 Base64 后连同文字一起发给 AI
        findViewById<Button>(R.id.btnSnapAndChat).setOnClickListener { snapAndSendToAi() }

        // SLAM 地图区域：绑定控件，拉取地图数据，并给地图加上点击选点事件
        tvMapTitle = findViewById(R.id.tvMapTitle)
        ivMap = findViewById(R.id.ivMap)
        tvMapStatus = findViewById(R.id.tvMapStatus)
        ivMap.setOnTouchListener { _, event -> handleMapTouch(event) }
        loadMap()

        // 多点巡逻区域：绑定控件与点击事件
        tvPatrolLog = findViewById(R.id.tvPatrolLog)
        findViewById<Button>(R.id.btnAddPointA).setOnClickListener { addPatrolPoint("A") }
        findViewById<Button>(R.id.btnAddPointB).setOnClickListener { addPatrolPoint("B") }
        findViewById<Button>(R.id.btnAddPointC).setOnClickListener { addPatrolPoint("C") }
        findViewById<Button>(R.id.btnStartPatrol).setOnClickListener { startPatrol() }
        findViewById<Button>(R.id.btnStopPatrol).setOnClickListener { stopPatrol() }

        // 动作录制区域：绑定控件与点击事件
        tvRecordLog = findViewById(R.id.tvRecordLog)
        findViewById<Button>(R.id.btnStartRecord).setOnClickListener { startActionRecord() }
        findViewById<Button>(R.id.btnStopRecord).setOnClickListener { stopActionRecord() }
        btnPlayRecord = findViewById(R.id.btnPlayRecord)
        btnPlayRecord.setOnClickListener { playActionRecord() }

        // 摄像头已改为 RTSP 直连，建连在 onStart() 里做（见 onStart），
        // 这样切后台再回来会自动恢复，不会出现"进过后台就再也没有画面"的问题

        // AI 回复不再走独立 WebSocket：直连后由 RosbridgeClient 订阅 /ai/reply，
        // 通过 onAiReply 回调追加到聊天记录

        // ============ 相机基本功能：缩放 / 拍照 / 录像 ============
        // 放大：在当前倍数上乘 1.2
        findViewById<Button>(R.id.btnZoomIn).setOnClickListener { zoomCamera(1.2f) }
        // 缩小：在当前倍数上除 1.2
        findViewById<Button>(R.id.btnZoomOut).setOnClickListener { zoomCamera(1f / 1.2f) }
        // 拍照：把当前画面存进系统相册
        findViewById<Button>(R.id.btnSnap).setOnClickListener { saveCameraBitmapToGallery() }
        // 录像：开始/停止之间切换
        btnRecord = findViewById(R.id.btnRecord)
        btnRecord.setOnClickListener { toggleRecording() }

        // 设置按钮：弹出对话框修改后端地址
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }

        // 横竖屏旋转会重建 Activity（走正常的 onCreate 流程，layout-land 才能被自动选中），
        // 这里把上次 onSaveInstanceState 存的聊天记录/巡逻点/机械臂滑动条数值找回来，避免被重置
        restoreState(savedInstanceState)

        // 机械臂姿态改为直连后由 /arm/feedback 实时回读（onArmFeedback 里处理），
        // 不再轮询后端 /car/arm/status。拿不到回读就一直保持灰色，绝不发任何控制指令。

        // 最后建连：此时所有控件都已绑定，连接回调可以安全地更新 UI
        ros.connect(loadRosUrl())
    }

    /**
     * 更新画面右上角的电池电压。
     *
     * 阈值按 3S 锂电标定（11.1V 标称 / 12.6V 满电）：
     *   > 11.1V      青色，电量充足
     *   10.5 ~ 11.1V 橙色，电量偏低，该准备换电池
     *   < 10.5V      红色，保护板随时可能切断，必须马上收车
     *
     * 电机启动瞬间会带载掉压 0.3~0.8V，所以阈值没有贴着标称电压设，
     * 否则满电的车一加速就报警。
     */
    private fun updateBatteryDisplay(volts: Double) {
        // 0 表示这一轮没有有效读数（话题还没出现 / 发布端异常），保持原样不覆盖
        if (volts <= 0) return

        val now = System.currentTimeMillis()
        if (now - lastBatteryUiAt < BATTERY_UI_MIN_GAP_MS) return
        lastBatteryUiAt = now

        val colorRes = when {
            volts < BATTERY_CRITICAL_V -> R.color.battery_danger
            volts < BATTERY_LOW_V -> R.color.battery_warn
            else -> R.color.color_primary
        }
        tvBattery.text = String.format(Locale.US, "%.1fV", volts)
        tvBattery.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    /** 断线或从未连上时把电压清成 "--"，不留在屏上误导判断 */
    private fun resetBatteryDisplay() {
        lastBatteryUiAt = 0L
        tvBattery.text = "--"
        tvBattery.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
    }

    /**
     * 应用一帧机械臂回读：缓存角度、更新 3D 模型。
     * 回调由 RosbridgeClient 在主线程触发，可以直接操作控件。
     */
    private fun applyArmAngles(angles: FloatArray) {
        armAngles = angles
        armView.applyPose(angles)
        armView.setConnected(true)
    }

    /**
     * 把聊天记录、巡逻点 A/B/C、机械臂 6 个滑动条的当前进度存进 outState，
     * 供旋转屏幕重建 Activity 后在 onCreate 里还原，避免状态被清空
     *
     * 注意：这里只存"已录制的动作列表" recordedActions（数据本身），
     * 不存 isActionRecording / isPlayingActions 这两个状态标志位——
     * 它们旋转后要被中断而不是恢复，详见 restoreState() 和 onDestroy() 里的处理
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("chat_log", tvChatLog.text.toString())
        outState.putIntArray("point_a", pointA?.let { intArrayOf(it.first, it.second) })
        outState.putIntArray("point_b", pointB?.let { intArrayOf(it.first, it.second) })
        outState.putIntArray("point_c", pointC?.let { intArrayOf(it.first, it.second) })
        // 是否正在巡逻、巡逻到第几个点，也要存下来，否则旋转屏幕重建 Activity 后巡逻循环会被打断
        outState.putBoolean("is_patrolling", isPatrolling)
        outState.putInt("patrol_index", patrolIndex)
        // 机械臂角度：只有拿到过真实角度才存，没拿到就存 null，
        // 旋转屏幕后继续保持"等待硬件连接"状态，绝不用默认值顶替
        outState.putFloatArray("arm_angles", armAngles)
        // 已录制的动作列表序列化成 JSON 字符串存进 Bundle，旋转后在 restoreState 里还原
        outState.putString("recorded_actions", serializeRecordedActions())
    }

    /**
     * 从 savedInstanceState 还原聊天记录、巡逻点、机械臂滑动条数值
     * 首次启动（savedInstanceState 为 null，比如冷启动或进程被杀后重建）时什么都不做，走默认值即可
     */
    private fun restoreState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return

        savedInstanceState.getString("chat_log")?.let { tvChatLog.text = it }

        fun readPoint(key: String): Pair<Int, Int>? {
            val arr = savedInstanceState.getIntArray(key) ?: return null
            return if (arr.size == 2) arr[0] to arr[1] else null
        }
        pointA = readPoint("point_a")
        pointB = readPoint("point_b")
        pointC = readPoint("point_c")
        tvPatrolLog.text = patrolSummaryText()

        // 还原巡逻状态：如果旋转前正在巡逻，这里直接从 patrolIndex 接力重启循环，
        // 不走 startPatrol()（它会把 patrolIndex 重置为 0，并对“已在巡逻”做拦截提示，不适用于恢复场景）；
        // 如果旋转前没在巡逻，isPatrolling 读出来是 false，什么都不做
        isPatrolling = savedInstanceState.getBoolean("is_patrolling", false)
        patrolIndex = savedInstanceState.getInt("patrol_index", 0)
        if (isPatrolling) {
            // 防御性移除一次，避免极端情况下任务被重复排队
            patrolHandler.removeCallbacks(patrolTask)
            patrolHandler.post(patrolTask)
        }

        // 还原机械臂角度：只有旋转前确实拿到过真实角度才恢复；
        // 恢复后模型直接点亮，否则保持构造时的灰色"等待硬件连接"状态
        savedInstanceState.getFloatArray("arm_angles")?.let { angles ->
            if (angles.size == Arm3DView.JOINT_COUNT) {
                armAngles = angles
                armView.applyPose(angles)
                armView.setConnected(true)
            }
        }

        // 还原"已录制的动作列表"：旋转前录了哪些动作，旋转后原样找回，并刷新 tvRecordLog 显示
        val recordedJson = savedInstanceState.getString("recorded_actions")
        if (!recordedJson.isNullOrEmpty()) {
            recordedActions.clear()
            recordedActions.addAll(deserializeRecordedActions(recordedJson))
            tvRecordLog.text = buildRecordLogText()
        }

        // 注意：isActionRecording / isPlayingActions 这两个状态标志位故意不从 Bundle 读取，
        // 新建的 Activity 实例里它们保持字段默认值 false，相当于"旋转后自动中断录制/回放"：
        // 1. 旋转前如果正在录制（isActionRecording==true），新实例里自然是 false，不会继续往 recordedActions 里追加动作；
        // 2. 旋转前如果正在回放（isPlayingActions==true），旧实例已在 onDestroy 里调用
        //    playbackHandler.removeCallbacksAndMessages(null) 清空了所有排队的回放任务，
        //    新实例的 isPlayingActions 为 false、btnPlayRecord 文字也是布局默认的"回放"，不会残留"回放中..."状态。
        // 理由：旋转是环境变化，继续录制/回放会导致时间戳混乱（新实例的 actionRecordStartTime 已经不对应旧的录制起点）。
    }

    /**
     * 把 recordedActions 序列化成 JSON 字符串，供 onSaveInstanceState 存进 Bundle
     * 每条动作存成 {"type":..,"params":..,"timestamp":..} 的 JSON 对象
     */
    private fun serializeRecordedActions(): String {
        val array = JSONArray()
        for (action in recordedActions) {
            val obj = JSONObject()
            obj.put("type", action.type)
            obj.put("params", action.params)
            obj.put("timestamp", action.timestamp)
            array.put(obj)
        }
        return array.toString()
    }

    /**
     * 把 serializeRecordedActions 存的 JSON 字符串还原成 RecordedAction 列表
     * 解析失败（数据损坏等极端情况）时返回空列表，不让旋转屏幕直接崩溃
     */
    private fun deserializeRecordedActions(json: String): List<RecordedAction> {
        val result = ArrayList<RecordedAction>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                result.add(
                    RecordedAction(
                        obj.getString("type"),
                        obj.getString("params"),
                        obj.getLong("timestamp")
                    )
                )
            }
        } catch (e: Exception) {
            Log.e("Record", "动作记录反序列化失败：${e.message}")
        }
        return result
    }

    /**
     * 按 recordedActions 当前内容拼出 tvRecordLog 应显示的完整文本
     * 格式与 recordAction() 里逐条 append 的格式保持一致，供旋转屏幕恢复状态时整体刷新显示
     */
    private fun buildRecordLogText(): String {
        val sb = StringBuilder("已恢复 ${recordedActions.size} 个动作：\n")
        for (action in recordedActions) {
            sb.append("[${action.timestamp / 1000.0}s] ${action.type}: ${action.params}\n")
        }
        return sb.toString()
    }

    /**
     * 缩放视频画面：按 factor 乘一次当前倍数，范围由 VideoZoomController 限制在 1.0~4.0。
     *
     * 放大/缩小按钮和双指捏合走的是同一套逻辑，所以两种操作可以叠加，
     * 不会出现"按钮改一个倍数、捏合改另一个倍数"的错乱。
     * 锚点取画面中心：按钮缩放没有触点，从中间放大最符合直觉。
     */
    private fun zoomCamera(factor: Float) {
        videoZoom.zoomBy(videoView.width / 2f, videoView.height / 2f, factor)
    }

    /**
     * 把视频区右下角的状态文字显示出来。
     * 播放正常时这个控件是隐藏的，只有异常状态才需要占用画面
     */
    private fun showVideoState(text: String) {
        tvVideoState.text = text
        tvVideoState.visibility = View.VISIBLE
    }

    /**
     * 取出视频当前画面。
     *
     * 函数名和签名保持不变：录像定时抓帧（recordTask）、存相册、拍照发 AI 三处都在调用它，
     * 换成 TextureView 之后内部实现变了，调用方完全不用改。
     * 还没有画面（播放器未就绪 / 已停止）时返回 null，三个调用点都自带 null 处理。
     */
    private fun captureCameraBitmap(): Bitmap? {
        return cameraPlayer.captureFrame()
    }

    /**
     * 拍照：把当前画面以 JPEG 写入系统相册（MediaStore）
     * JPEG 压缩和磁盘写入都比较耗时，放到子线程做，完成后回主线程弹 Toast
     */
    private fun saveCameraBitmapToGallery() {
        // 用 ?: 提前返回，把下面的代码都收进非空分支，省掉反复判空
        val bitmap = captureCameraBitmap() ?: run {
            Toast.makeText(this, "还没有画面，无法拍照", Toast.LENGTH_SHORT).show()
            return
        }

        val displayName = "carapp_${System.currentTimeMillis()}.jpg"

        // 写相册属于磁盘操作，不能在主线程做，否则可能卡顿甚至 ANR
        Thread {
            var success = false
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        // Android 10 起走分区存储，指定子目录即可，不再需要写权限
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES + "/CarApp"
                        )
                        // 标记为"写入中"，写完再置 0，避免相册扫到半截文件
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }

                val resolver = contentResolver
                val uri = resolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                )
                if (uri == null) {
                    Log.e("Snap", "插入 MediaStore 失败，uri 为空")
                } else {
                    resolver.openOutputStream(uri)?.use { output ->
                        // 90 的质量在清晰度和体积之间比较平衡
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
                        success = true
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        // 写入结束，清除 pending 标记，照片才会正式出现在相册里
                        val done = ContentValues().apply {
                            put(MediaStore.Images.Media.IS_PENDING, 0)
                        }
                        resolver.update(uri, done, null, null)
                    }
                }
            } catch (e: Exception) {
                Log.e("Snap", "保存照片失败：${e.message}")
            }

            runOnUiThread {
                val msg = if (success) "已保存到相册" else "保存失败，请查看日志"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                Log.d("Snap", msg)
            }
        }.start()
    }

    /**
     * 录像按钮：在开始/停止之间切换
     * 当前为模拟实现——不开真正的编码器，只是每 500ms 抓一帧存进内存
     * 后续要改成真 MP4 的话，把 recordTask 换成 MediaRecorder / MediaCodec 即可
     */
    private fun toggleRecording() {
        if (isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    /**
     * 开始录像：清空上一轮的帧，把按钮文字换成“停止录像”，并启动定时抓帧
     */
    private fun startRecording() {
        // 先清掉上一轮残留的帧，避免两次录像的帧混在一起
        recordFrames.clear()
        isRecording = true
        btnRecord.text = "停止录像"
        Toast.makeText(this, "开始录像", Toast.LENGTH_SHORT).show()
        // 先等一个周期再抓第一帧，避免点击瞬间就抓到和上一轮重复的画面
        recordHandler.postDelayed(recordTask, 500)
    }

    /**
     * 停止录像：停掉定时任务，报告一共抓了多少帧
     */
    private fun stopRecording() {
        isRecording = false
        // 只置标志位不够，已排队的任务还会再跑一次，必须显式移除
        recordHandler.removeCallbacks(recordTask)
        btnRecord.text = "录像"
        Toast.makeText(this, "录像结束，共 ${recordFrames.size} 帧", Toast.LENGTH_SHORT).show()
        Log.d("Record", "录像结束，共 ${recordFrames.size} 帧")
        recordFrames.clear()
    }

    /**
     * 处理地图上的触摸事件，只在手指抬起（ACTION_UP）时触发导航
     * 这样拖动滚动页面时不会误发目标点，只有真正的点击才生效
     */
    private fun handleMapTouch(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_UP) return true

        // 地图未加载成功时无法换算坐标，直接忽略点击
        if (mapWidth <= 0 || mapHeight <= 0) {
            tvMapStatus.text = "地图尚未加载，无法选点"
            return true
        }

        val viewWidth = ivMap.width
        val viewHeight = ivMap.height
        if (viewWidth <= 0 || viewHeight <= 0) return true

        // 触摸点在 ImageView 内按比例换算成地图格子坐标
        // 用 coerceIn 限制在合法范围内，避免点到边缘时算出越界坐标
        val x = ((event.x / viewWidth) * mapWidth).toInt().coerceIn(0, mapWidth - 1)
        val y = ((event.y / viewHeight) * mapHeight).toInt().coerceIn(0, mapHeight - 1)

        // 记下这次点击的坐标，供“添加A/B/C点”按钮直接取用
        lastClickedMapX = x
        lastClickedMapY = y

        tvMapStatus.text = "已选目标点：x=$x, y=$y，发送中…"
        sendNavGoal(x, y)
        return true
    }

    /**
     * 从后端拉取假地图数据：GET /car/map
     * 返回 JSON 形如：{"width":8,"height":8,"data":[100,100,0,...]}
     * data 按行优先排列，0 表示空地（白块），100 表示障碍（黑块）
     */
    private fun loadMap() {
        val url = "${loadBaseUrl()}/car/map"
        if (!checkUrl(url, tvMapStatus)) return

        try {
            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            // 使用异步请求，避免阻塞主线程
            client.newCall(request).enqueue(object : Callback {

                // 网络异常、连接失败等情况的回调
                override fun onFailure(call: Call, e: IOException) {
                    runOnUiThread {
                        tvMapStatus.text = "地图加载失败：${e.message}"
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        // 请求失败时不用读 body，直接在界面提示状态码
                        if (!res.isSuccessful) {
                            runOnUiThread {
                                tvMapStatus.text = "地图加载失败，状态码：${res.code}"
                            }
                            return
                        }

                        val body = res.body?.string() ?: ""
                        // 打印原始响应，方便对比后端到底返回了什么结构
                        Log.d("Map", "地图原始响应：$body")
                        // 解析和绘图比较耗时，放到子线程做，画好后再回主线程贴图
                        try {
                            val json = JSONObject(body)
                            val width = json.getInt("width")
                            val height = json.getInt("height")
                            val dataArray = json.getJSONArray("data")

                            // 统计障碍格数量，用于判断是否"解析成功但画面全白"
                            // 后端约定非 0 即障碍（历史上是 1，现在是 100），所以按 != 0 统计
                            val cells = flattenMapData(dataArray)
                            val obstacleCount = cells.count { it != 0 }
                            Log.d(
                                "Map",
                                "地图尺寸 ${width}x${height}，data 元素 ${dataArray.length()} 个，" +
                                    "拍平后 ${cells.size} 个，其中障碍 $obstacleCount 个"
                            )

                            // 解析成功但数据为空或长度对不上，属于后端返回格式不对，明确提示而不是静默画白图
                            if (cells.isEmpty()) {
                                runOnUiThread {
                                    tvMapStatus.text = "地图数据为空，请检查后端 /car/map 的 data 字段"
                                }
                                return
                            }

                            val bitmap = drawMapBitmap(width, height, dataArray)
                            mapWidth = width
                            mapHeight = height

                            runOnUiThread {
                                ivMap.setImageBitmap(bitmap)
                                tvMapStatus.text = if (obstacleCount == 0) {
                                    // 全是空地时提示一下，避免用户以为地图没画出来
                                    "地图已加载：${width} x ${height}（全部为空地），点击地图选目标点"
                                } else {
                                    "地图已加载：${width} x ${height}，障碍 $obstacleCount 个，点击地图选目标点"
                                }
                            }
                        } catch (e: Exception) {
                            // JSON 字段缺失或格式不对时提示，避免界面一直停在旧状态
                            Log.e("Map", "地图解析失败：${e.message}")
                            runOnUiThread {
                                tvMapStatus.text = "地图数据解析失败：${e.message}"
                            }
                        }
                    }
                }
            })
        } catch (e: Exception) {
            // 捕获构建请求或发起请求过程中可能出现的异常
            tvMapStatus.text = "地图请求异常：${e.message}"
        }
    }

    /**
     * 把地图格子数据画成一张 Bitmap：非 0 画黑块（障碍），0 画白块（空地）
     * width/height 为格子数，data 为按行优先排列的格子值数组
     */
    private fun drawMapBitmap(width: Int, height: Int, data: JSONArray): Bitmap {
        // 每个格子占多少像素。原来只有 8，拉伸到 ImageView 后线条会糊成一片，放大到 40 更清晰
        val cellSize = 40
        val bitmap = Bitmap.createBitmap(width * cellSize, height * cellSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // 先铺一层白色底，保证 0 的位置是白块
        canvas.drawColor(Color.WHITE)

        val paint = Paint()

        // 兼容扁平数组 [0,1,...] 和嵌套数组 [[0,1],[1,0]] 两种格式，统一拍平后按行优先取值
        val cells = flattenMapData(data)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                // 数据长度不足时按空白处理，避免越界崩溃
                if (index >= cells.size) continue
                // 非 0 一律当障碍画黑块（后端目前用 100 表示障碍，0 表示空地）
                if (cells[index] != 0) {
                    paint.color = Color.BLACK
                    canvas.drawRect(
                        (x * cellSize).toFloat(),
                        (y * cellSize).toFloat(),
                        ((x + 1) * cellSize).toFloat(),
                        ((y + 1) * cellSize).toFloat(),
                        paint
                    )
                }
            }
        }

        // 画灰色网格线。这一步是关键：即使地图全是空地（全 0），也能看出 8x8 的格子结构，
        // 不会像一张白纸那样让人以为"图没加载出来"
        paint.style = Paint.Style.STROKE
        paint.color = Color.parseColor("#999999")
        paint.strokeWidth = 1f
        for (x in 0..width) {
            val px = (x * cellSize).toFloat()
            canvas.drawLine(px, 0f, px, (height * cellSize).toFloat(), paint)
        }
        for (y in 0..height) {
            val py = (y * cellSize).toFloat()
            canvas.drawLine(0f, py, (width * cellSize).toFloat(), py, paint)
        }

        // 外边框加粗描边，让地图边界更明显
        paint.color = Color.parseColor("#333333")
        paint.strokeWidth = 3f
        canvas.drawRect(
            1.5f,
            1.5f,
            (width * cellSize) - 1.5f,
            (height * cellSize) - 1.5f,
            paint
        )

        return bitmap
    }

    /**
     * 把地图 data 统一拍平成一维 Int 列表
     * 后端可能返回扁平数组 [0,1,0,...]，也可能返回按行嵌套的数组 [[0,1],[1,0]]
     * 嵌套数组直接 optInt 会全部取到默认值 0（不报错），画出来就是一张全白图，所以这里先做兼容
     */
    private fun flattenMapData(data: JSONArray): List<Int> {
        val result = ArrayList<Int>()
        // 第一个元素仍是 JSONArray，说明是嵌套结构，逐行拍平
        if (data.length() > 0 && data.optJSONArray(0) != null) {
            for (r in 0 until data.length()) {
                val row = data.optJSONArray(r) ?: continue
                for (c in 0 until row.length()) {
                    result.add(row.optInt(c, 0))
                }
            }
        } else {
            for (i in 0 until data.length()) {
                result.add(data.optInt(i, 0))
            }
        }
        return result
    }

    /**
     * 发送导航目标点：POST /car/nav/goal?x=xxx&y=yyy
     * 当前后端为占位实现，会返回“导航功能开发中”，这里把返回内容显示到 tvMapStatus
     */
    /**
     * 发送导航目标点。
     *
     * ⚠️ 真机目前**没有部署 nav2**，`/goal_pose` 上没有接收方，发出去不会有任何效果。
     * 这里按标准 PoseStamped 格式发出，等导航栈部署后即可生效，不用再改 App。
     *
     * 另一个待确认点：x/y 现在是地图上的像素坐标，这里直接当米用。
     * 真实地图有分辨率（米/像素），nav2 部署后需要按它换算，否则目标点会偏。
     */
    private fun sendNavGoal(x: Int, y: Int) {
        if (!ros.isConnected()) {
            tvMapStatus.text = "未连接，目标点没有发出去"
            return
        }
        val msg = """{"header":{"frame_id":"map"},""" +
            """"pose":{"position":{"x":${x.toDouble()},"y":${y.toDouble()},"z":0.0},""" +
            """"orientation":{"x":0.0,"y":0.0,"z":0.0,"w":1.0}}}"""
        ros.publishRaw("/goal_pose", "geometry_msgs/msg/PoseStamped", msg)
        tvMapStatus.text = "目标点($x,$y)已发布（真机未部署导航，暂不生效）"
    }

    /**
     * 把地图上最近一次点击的坐标存成巡逻点 A/B/C
     * 还没点过地图时 lastClickedMapX/Y 为空，提示用户先点地图选点
     */
    private fun addPatrolPoint(name: String) {
        val x = lastClickedMapX
        val y = lastClickedMapY
        if (x == null || y == null) {
            Toast.makeText(this, "请先点击地图选择坐标，再添加 $name 点", Toast.LENGTH_SHORT).show()
            return
        }

        when (name) {
            "A" -> pointA = x to y
            "B" -> pointB = x to y
            "C" -> pointC = x to y
        }

        tvPatrolLog.text = patrolSummaryText()
    }

    /**
     * 拼出当前 A/B/C 三个巡逻点的坐标摘要，未设置的点显示“未设置”
     */
    private fun patrolSummaryText(): String {
        fun fmt(p: Pair<Int, Int>?) = p?.let { "(${it.first},${it.second})" } ?: "未设置"
        return "A点:${fmt(pointA)}  B点:${fmt(pointB)}  C点:${fmt(pointC)}"
    }

    /**
     * 开始巡逻：A/B/C 三个点必须都已设置，否则提示用户先补齐
     * 从 A 点开始，立即发第一个目标点，后续由 patrolTask 每 3 秒接力发送下一个点
     */
    private fun startPatrol() {
        if (isPatrolling) {
            Toast.makeText(this, "巡逻已在进行中", Toast.LENGTH_SHORT).show()
            return
        }
        if (pointA == null || pointB == null || pointC == null) {
            Toast.makeText(this, "请先设置 A、B、C 三个巡逻点", Toast.LENGTH_SHORT).show()
            return
        }

        isPatrolling = true
        patrolIndex = 0
        patrolHandler.post(patrolTask)
    }

    /**
     * 停止巡逻：置标志位并移除已排队的巡逻任务，避免停止后还会再发一次
     */
    private fun stopPatrol() {
        isPatrolling = false
        patrolHandler.removeCallbacks(patrolTask)
        tvPatrolLog.text = "巡逻已停止"
    }

    /**
     * 开始录制动作：清空上一轮的历史记录，记下开始时间，并置位 isActionRecording
     */
    private fun startActionRecord() {
        recordedActions.clear()
        isActionRecording = true
        actionRecordStartTime = System.currentTimeMillis()
        tvRecordLog.text = "开始录制...\n"
        Toast.makeText(this, "开始录制动作", Toast.LENGTH_SHORT).show()
    }

    /**
     * 停止录制动作：只置位标志，已经录到的 recordedActions 原样保留，供“回放”使用
     */
    private fun stopActionRecord() {
        isActionRecording = false
        Toast.makeText(this, "录制结束，共 ${recordedActions.size} 个动作", Toast.LENGTH_SHORT).show()
    }

    /**
     * 记录一个动作：仅在 isActionRecording 为 true 时生效
     * 计算相对录制开始时刻的毫秒数存入 recordedActions，并把记录追加显示到 tvRecordLog
     * 这个方法会在 sendCommand、sendLedColor、sendArmPose 内部被调用，覆盖小车控制/LED/机械臂三类动作
     */
    private fun recordAction(type: String, params: String) {
        if (!isActionRecording) return
        val elapsed = System.currentTimeMillis() - actionRecordStartTime
        recordedActions.add(RecordedAction(type, params, elapsed))
        tvRecordLog.append("[${elapsed / 1000.0}s] $type: $params\n")
    }

    /**
     * 回放录制的动作：按每个动作的 timestamp 依次延迟发送，回放中禁用“回放”按钮避免重复点击
     */
    private fun playActionRecord() {
        if (isPlayingActions) return
        if (recordedActions.isEmpty()) {
            Toast.makeText(this, "还没有录制任何动作", Toast.LENGTH_SHORT).show()
            return
        }

        isPlayingActions = true
        btnPlayRecord.isEnabled = false
        btnPlayRecord.text = "回放中..."

        for (action in recordedActions) {
            // postDelayed 的延迟就是动作录制时的相对毫秒数，第 1 个动作在 0.5s 就延迟 500ms 执行
            playbackHandler.postDelayed({ executeRecordedAction(action) }, action.timestamp)
        }

        // 最后一个动作执行完之后，再恢复“回放”按钮
        val lastTimestamp = recordedActions.last().timestamp
        playbackHandler.postDelayed({
            isPlayingActions = false
            btnPlayRecord.isEnabled = true
            btnPlayRecord.text = "回放"
            Toast.makeText(this, "回放结束", Toast.LENGTH_SHORT).show()
        }, lastTimestamp + 200)
    }

    /**
     * 按动作类型把一条录制记录重新发送出去
     * command -> sendCommand，led -> sendLedColor，arm -> 把 "base,p1,p2,p3,p4,p5" 拆开发送机械臂姿态
     */
    private fun executeRecordedAction(action: RecordedAction) {
        when (action.type) {
            "command" -> sendCommand(action.params)
            "led" -> sendLedColor(action.params)
            "arm" -> {
                val values = action.params.split(",").mapNotNull { it.trim().toIntOrNull() }
                if (values.size == Arm3DView.JOINT_COUNT) {
                    // 回放时先同步 3D 模型姿态，再发送指令，界面和实际动作保持一致
                    val angles = FloatArray(Arm3DView.JOINT_COUNT) { values[it].toFloat() }
                    armAngles = angles
                    armView.applyPose(angles)
                    sendArmPose(angles)
                }
            }
        }
    }

    /**
     * 把一行文字追加到聊天记录，并让记录框自动滚动到最新一行，方便看到最新回复
     */
    private fun appendChatLog(line: String) {
        tvChatLog.append("$line\n")
        // 内容更新后把滚动位置移到末尾，避免新消息被挡在可视区域之外
        val scrollAmount = tvChatLog.layout?.let {
            it.getLineTop(tvChatLog.lineCount) - tvChatLog.height
        } ?: 0
        if (scrollAmount > 0) {
            tvChatLog.scrollTo(0, scrollAmount)
        }
    }

    /**
     * 读取输入框内容发送给 AI
     * 1. 为空时不发送
     * 2. 先在聊天记录里显示“我：xxx”并清空输入框，让操作有即时反馈
     * 3. 后端接口已改为 POST + JSON body：{"text":"xxx","image":""}，AI 的回复仍由 WebSocket 推送
     */
    private fun sendChatMessage() {
        val input = etChatInput.text.toString().trim()
        if (input.isEmpty()) {
            Toast.makeText(this, "请输入内容", Toast.LENGTH_SHORT).show()
            return
        }

        appendChatLog("我：$input")
        etChatInput.setText("")

        if (!ros.isConnected()) {
            appendChatLog("系统：未连接，消息没有发出去")
            return
        }
        // 直连后直接往 /ai/input 发，回复通过订阅 /ai/reply 回到 onAiReply 回调
        ros.publishAiInput(input, "")
        tvStatus.text = "已发送给 AI"
    }

    /**
     * 拍照发AI：抓取当前摄像头画面，转成 Base64 后连同输入框文字一起发给 AI
     * 1. 没有画面（还没收到第一帧）时弹 Toast 提示，不发送
     * 2. 有画面时压缩成 JPEG 再转 Base64，输入框为空则用默认文案“看看这是什么”
     * 3. 后端接口已改为 POST + JSON body：{"text":"xxx","image":"base64字符串"}，AI 的回复仍由 WebSocket 推送
     */
    private fun snapAndSendToAi() {
        // 复用现有的抓帧方法，没有画面时直接提示并返回
        val bitmap = captureCameraBitmap() ?: run {
            Toast.makeText(this, "还没有画面，无法发送", Toast.LENGTH_SHORT).show()
            return
        }

        // 压缩成 JPEG 再转 Base64，90 的质量在清晰度和体积之间比较平衡
        val outputStream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, outputStream)
        val base64Image = Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)

        // 输入框为空时使用默认文案
        val inputText = etChatInput.text.toString().trim().ifEmpty { "看看这是什么" }

        appendChatLog("我：[图片] $inputText")
        etChatInput.setText("")

        if (!ros.isConnected()) {
            appendChatLog("系统：未连接，图片没有发出去")
            return
        }
        // 图片和文字一起发到 /ai/input，回复走 onAiReply
        ros.publishAiInput(inputText, base64Image)
        tvStatus.text = "已发送图片给 AI"
    }

    /**
     * 发送机械臂姿态指令：POST /car/arm?p1=xxx&p2=xxx&p3=xxx&p4=xxx&p5=xxx&base=xxx
     * 只有明确传入手柄角度（拖拽松手、回放录制动作）时才会调用，
     * 启动阶段没有任何代码会走到这里，避免用默认值把机械臂拽走
     */
    private fun sendArmPose(angles: FloatArray) {
        if (angles.size != Arm3DView.JOINT_COUNT) return

        // 安全闸：回读过期就一律拒绝下发。
        // 拿几秒前的角度去驱动，机械臂会突然甩到那个位置——这是唯一可能打坏设备的路径，
        // 所以判断放在最前面，比任何提示都优先。
        if (ros.freshArmAngles() == null) {
            Toast.makeText(this, "机械臂回读已过期，暂不能下发指令", Toast.LENGTH_SHORT).show()
            tvStatus.text = "机械臂回读过期（超过 1 秒没刷新），已拦截指令"
            return
        }
        if (!ros.isConnected()) {
            tvStatus.text = "未连接，机械臂指令没有发出去"
            return
        }

        // 正在录制动作时，把这次机械臂姿态记下来，供后续“回放”使用。
        // 记录顺序固定为 base,p1,p2,p3,p4,p5，回放时按同样顺序还原
        recordAction("arm", angles.joinToString(",") { it.toInt().toString() })

        ros.publishArm(angles)
        tvStatus.text = "机械臂姿态已下发"
    }

    /**
     * 绑定左侧悬浮摇杆，做全向模拟量控制
     *
     * 摇杆库回调（onMove）给出的是角度和力度：
     * 角度按逆时针 0~360 计算，右=0°、上=90°、左=180°、下=270°；
     * 力度 0~100，松手时库会自动回中并回调一次力度 0。
     *
     * 这里把极坐标（角度+力度）换算成直角坐标（x/y），两者都是 -100~100。
     * 回调只负责更新当前坐标，真正的发送交给 100ms 的心跳任务，
     * 因为库默认每 50ms 回调一次，直接发会把后端刷爆。
     */
    private fun bindJoystick() {
        val joystick = findViewById<JoystickView?>(R.id.joystick) ?: return
        joystick.setOnMoveListener({ angle, strength ->
            // 极坐标转直角坐标，约定：右为 x 正方向，上（前进）为 y 正方向
            // 摇杆库的角度本身就是数学约定：右=0°、上=90°、左=180°、下=270°，
            // 所以 cos 直接得 x、sin 直接得 y，不需要再翻转符号
            val rad = Math.toRadians(angle.toDouble())
            val x = (strength * Math.cos(rad)).toInt().coerceIn(-100, 100)
            val y = (strength * Math.sin(rad)).toInt().coerceIn(-100, 100)
            onJoystickMove(x, y)
        })
    }

    /**
     * 摇杆坐标变化时的处理：
     * 1. 回到原点（x/y 都为 0）：判定为松手，立刻停掉心跳并补发一次 (0,0) 让底盘急停；
     * 2. 有位移且心跳没在跑：启动 100ms 心跳，并马上发一次，让小车没有任何延迟地响应；
     * 3. 心跳已经在跑：只更新坐标，由下一次心跳把新坐标带出去。
     *
     * 注意力度很小时 (0,0) 和轻微位移都可能出现，这里用“是否已有位移”而不是力度阈值判断，
     * 避免手指按住不动时被误判成松手。
     */
    private fun onJoystickMove(x: Int, y: Int) {
        joystickX = x
        joystickY = y

        if (x == 0 && y == 0) {
            // 已经在停止状态就什么都不做，避免原点抖动时重复发零速
            if (!isJoystickActive) return
            isJoystickActive = false
            ros.stopMotion()
            return
        }

        // 每次移动只更新目标速度。20Hz 的持续发布由 RosbridgeClient 内部的心跳负责，
        // 所以手指按住不动（摇杆库不再回调）时，车依然按最后的目标速度走
        isJoystickActive = true
        sendMotion(x, y)
    }

    /**
     * 发送全向速度指令：POST /car/motion?x=xxx&y=yyy
     * x、y 均为 -100~100 的模拟量，后端按这两个分量算出底盘各轮速度
     */
    /**
     * 把摇杆坐标换算成底盘速度并下发。
     *
     * 摇杆 x、y 是 -100~100 的模拟量，换算成 /cmd_vel 的物理量：
     * - 前后 y → linear.x，满推 0.5 m/s（驱动侧上限）
     * - 左右 x → angular.z，满推 1.5 rad/s（驱动侧上限）
     *
     * 这里只更新目标速度，真正的 20Hz 持续发布由 RosbridgeClient 的心跳做。
     * 因为底盘速度是"租约"而不是"事件"：驱动节点 0.5 秒收不到 /cmd_vel 就按零速处理，
     * 所以必须持续发，不能按一次发一次。
     */
    private fun sendMotion(x: Int, y: Int) {
        if (!ros.isConnected()) {
            tvStatus.text = "未连接：请确认树莓派 IP，且 rosbridge 在运行"
            return
        }
        val vx = y / 100.0 * RosbridgeClient.MAX_VX
        val wz = x / 100.0 * RosbridgeClient.MAX_WZ
        ros.setVelocity(vx, wz)
        tvStatus.text = String.format(Locale.US, "速度 %.2f m/s，转向 %.2f rad/s", vx, wz)
    }

    /**
     * 页面可见时开始拉流。
     *
     * 放在 onStart 而不是 onCreate：切后台再回来会重新走一次 onStart，
     * 播放器能自己恢复，不用用户手动重连。地址变了（设置里改过）也会在这里生效。
     */
    override fun onStart() {
        super.onStart()
        if (::cameraPlayer.isInitialized) {
            cameraPlayer.start(loadRtspUrl())
        }
    }

    /**
     * 页面不可见时停播。
     *
     * 只停播不释放：后台没有画面可看，继续解码纯属浪费电和带宽；
     * 但释放了下次回来又要重新握手 RTSP，卡顿更明显。
     */
    override fun onStop() {
        super.onStop()
        if (::cameraPlayer.isInitialized) {
            cameraPlayer.stop()
        }
    }

    override fun onDestroy() {
        // 先停车再交给系统回收：ros.disconnect() 内部会依次做
        // 停心跳 → 连发 3 帧零速 → 等发送线程跑完 → 关 WebSocket。
        // 顺序放在 super.onDestroy() 之前，保证清理一定被执行。
        isJoystickActive = false
        if (::ros.isInitialized) ros.disconnect()

        super.onDestroy()
        // 页面销毁时彻底释放播放器（含解码器、渲染纹理引用），避免内存泄漏
        if (::cameraPlayer.isInitialized) cameraPlayer.release()

        // 页面被销毁时若还在"录像"，停掉定时抓帧并释放帧序列，
        // 否则 Handler 会一直持有 Activity 引用导致内存泄漏
        if (isRecording) {
            isRecording = false
            recordHandler.removeCallbacks(recordTask)
        }
        recordFrames.clear()

        // 页面销毁时若还在巡逻，同样要停掉循环任务，避免 Handler 持有 Activity 引用
        if (isPatrolling) {
            isPatrolling = false
            patrolHandler.removeCallbacks(patrolTask)
        }

        // 页面销毁时若还在回放动作，移除所有已排队的回放任务，避免 Handler 持有 Activity 引用
        // 旋转屏幕也会走到这里（先 onSaveInstanceState 再 onDestroy 再重建新实例），
        // 这正好用来实现"旋转时中断回放"：旧实例排队的回放任务被清空，新实例的 isPlayingActions 默认是 false，
        // 不会继续按旧的时间戳发送指令，避免时间戳错乱
        if (isPlayingActions) {
            isPlayingActions = false
            playbackHandler.removeCallbacksAndMessages(null)
        }

        // 页面销毁时若还在录制动作，这里只需置位标志，无需额外清理：
        // recordAction() 是同步调用（不走 Handler 排队），新实例的 isActionRecording 字段默认就是 false，
        // 旋转后不会继续往 recordedActions 里追加动作，相当于"旋转时自动停止录制"
        isActionRecording = false
    }

    /**
     * 切到后台时立刻停车。
     *
     * 按住摇杆时按 Home 键，Activity 只会走 onPause/onStop，不会走 onDestroy，
     * 只靠 onDestroy 兜不住——车会一直按最后的目标速度走，直到驱动侧 0.5 秒看门狗生效。
     * 这里主动停，是为了让正常路径快于看门狗，而不是依赖它。
     */
    override fun onPause() {
        super.onPause()
        isJoystickActive = false
        if (::ros.isInitialized) ros.stopMotion()
    }

    /**
     * 向后端发送控制指令
     * action 取值：forward / backward / stop / left / right
     */
    /**
     * 发一条"有方向的"底盘指令（只用于动作回放，界面上没有方向按钮，方向控制由摇杆负责）。
     * action 取值：forward / backward / stop / left / right
     *
     * 直连后速度必须持续发才有效，所以这里走"脉冲"语义：
     * 设目标速度 → 800ms 后自动停车。连续两条方向指令会重置计时器，
     * 效果等同于"最后这条指令驱动 0.8 秒"。
     */
    private fun sendCommand(action: String) {
        // 正在录制动作时，把这次小车控制记下来，供后续“回放”使用
        recordAction("command", action)

        if (!ros.isConnected()) {
            tvStatus.text = "未连接，指令[$action]没有发出去"
            return
        }

        pulseHandler.removeCallbacks(pulseStop)
        when (action) {
            "forward" -> ros.setVelocity(0.3, 0.0)
            "backward" -> ros.setVelocity(-0.3, 0.0)
            // ROS 约定 angular.z 为正 = 逆时针 = 左转
            "left" -> ros.setVelocity(0.0, 0.8)
            "right" -> ros.setVelocity(0.0, -0.8)
            "stop" -> {
                ros.stopMotion()
                tvStatus.text = "已停车"
                return
            }
            else -> {
                tvStatus.text = "未知指令[$action]"
                return
            }
        }
        tvStatus.text = "指令[$action]已下发"
        pulseHandler.postDelayed(pulseStop, pulseDurationMs)
    }

    /**
     * 发送机械臂归位指令：POST /car/arm/reset
     * 无参数，请求体为空，让机械臂回到预设初始姿态
     */
    /**
     * 机械臂归位：调用树莓派的 /arm/rehome 服务。
     * 固件走的是与上电同一套流程，全程 5~15 秒且机械臂会大幅移动，所以要给"归位中"的提示。
     * 归位结束后姿态由 /arm/feedback 自动回读刷新，不需要再轮询。
     */
    private fun sendArmReset() {
        if (!ros.isConnected()) {
            Toast.makeText(this, "未连接，归位指令没有发出去", Toast.LENGTH_SHORT).show()
            return
        }
        ros.rehome()
        tvStatus.text = "机械臂归位中，请等待 5~15 秒"
        Toast.makeText(this, "机械臂正在归位，期间会大幅移动，请勿靠近", Toast.LENGTH_LONG).show()
    }

    /**
     * 发送 LED 颜色控制指令：POST /car/led?color=xxx
     * color 取值：red / green / blue / white / off
     */
    private fun sendLedColor(color: String) {
        // 正在录制动作时，把这次 LED 颜色记下来，供后续“回放”使用
        recordAction("led", color)

        // 真机上目前没有 /led/cmd 的驱动节点（固件有 WS2811 灯带，但仓库里没写 ROS 驱动）。
        // 按约定话题发出去，等硬件侧补齐节点就能生效；在此之前点击不会有可见效果。
        ros.publishRaw("/led/cmd", "std_msgs/msg/String", """{"data":"$color"}""")
        tvStatus.text = "LED[$color]已下发（真机待节点支持）"
    }

    /**
     * 发送 LED 模式控制指令：POST /car/led/mode?mode=xxx
     * mode 取值：steady（常亮） / flow（流水灯） / blink（闪烁）
     */
    private fun sendLedMode(mode: String) {
        ros.publishRaw("/led/mode", "std_msgs/msg/String", """{"data":"$mode"}""")
        tvStatus.text = "LED模式[$mode]已下发（真机待节点支持）"
    }

    /**
     * 切换喇叭的 响/停 状态。
     * 真机同样还没有 /buzzer/cmd 节点，先按约定话题发出去。
     */
    private fun toggleBuzzer() {
        val action = if (isBuzzerOn) "off" else "on"
        ros.publishRaw("/buzzer/cmd", "std_msgs/msg/String", """{"data":"$action"}""")
        // 发送是本地即时返回的，不存在等待响应，所以直接切状态
        isBuzzerOn = !isBuzzerOn
        btnBuzzer.text = if (isBuzzerOn) "喇叭：停" else "喇叭：响"
        tvStatus.text = "喇叭[$action]已下发（真机待节点支持）"
    }

    /**
     * 发送图像处理开关指令：POST /car/image/process?enabled=true|false
     * enabled 为 true 表示开启 YOLO/OpenCV 处理，false 表示关闭恢复原始画面
     */
    private fun sendImageProcessSwitch(enabled: Boolean) {
        // 真机上 K230 的推理是常开的，没有 /image/process 开关节点，先按约定话题发出去
        ros.publishRaw("/image/process", "std_msgs/msg/Bool", """{"data":$enabled}""")
        val description = if (enabled) "图像处理开启" else "图像处理关闭"
        tvStatus.text = "$description 已下发（真机待节点支持）"
    }
}
