package com.example.carapp

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * K230 视频播放器：ExoPlayer 直拉 RTSP，画面画到外部的 TextureView 上。
 *
 * 为什么不用 PlayerView：
 * PlayerView 的 resizeMode 只有 fit / crop / zoom 三档，做不到 1.0x~4.0x 的连续缩放，
 * 所以这里直接把 TextureView 交给 ExoPlayer 渲染，缩放和平移由 [VideoZoomController]
 * 通过 setTransform(Matrix) 自己算——两者互不干扰：ExoPlayer 只管往纹理里画帧，
 * 变换矩阵只管这个纹理怎么显示到屏幕上。
 *
 * 线程约定：ExoPlayer 必须在主线程创建、使用和释放，所以对外的方法内部都会切回主线程，
 * 调用方从哪个线程调用都可以。
 *
 * 视频链路和 /cmd_vel 完全独立：控制走 WebSocket(9090)，视频走 RTSP(8554)，
 * 互不抢占同一条 TCP，摇杆不会再被图像帧卡住。
 */
class CameraPlayer(
    private val context: Context,
    private val textureView: TextureView,
    private val listener: Listener
) {

    /** 视频状态。界面上只在非 [State.PLAYING] 时显示提示文字 */
    enum class State {
        /** 正在建立连接 / 缓冲首帧 */
        CONNECTING,

        /** 已经在出画面 */
        PLAYING,

        /** 出错，正在等下一次重连；detail 是还要等几秒（十进制整数，如 "4"） */
        RETRYING,

        /** 已停止，不再自动重连 */
        FAILED
    }

    interface Listener {
        /**
         * 状态变化回调，保证在主线程触发。
         * detail 只在 RETRYING 时有意义，表示距下次重连的秒数；其它状态传空串。
         */
        fun onState(state: State, detail: String)

        /** 拿到视频原始尺寸（像素），缩放要按它算铺满倍数 */
        fun onVideoSize(width: Int, height: Int)
    }

    companion object {
        private const val TAG = "CameraPlayer"

        /** 首次重连等 2 秒，之后每次翻倍 */
        private const val BASE_RETRY_MS = 2000

        /** 重连间隔上限，避免越等越久 */
        private const val MAX_RETRY_MS = 10_000

        /** RTSP 握手/拉流超时，交给 media3 自己判定 */
        private const val RTSP_TIMEOUT_MS = 8000L

        /** 应用层看门狗：开播后超过这个时间还没出首帧，就强制走重连 */
        private const val WATCHDOG_MS = 10_000L

        /** 播放中卡流检查周期：每 2 秒看一次播放进度有没有往前走 */
        private const val STALL_CHECK_MS = 2000L

        /** 连续这么多次检查进度都没前进，就判定为卡流并强制重连（2 次 = 约 4 秒） */
        private const val STALL_MAX_COUNT = 2
    }

    // 所有 ExoPlayer 操作和重连计时都挂在这上面，保证在主线程执行
    private val mainHandler = Handler(Looper.getMainLooper())

    // 当前播放器实例，null 表示还没建或已释放
    private var player: ExoPlayer? = null

    // 调用方希望播放的地址；null 表示"当前不该播"（切后台或已退出），此时出错也不重连
    private var desiredUrl: String? = null

    // 当前播放器实际用的地址，和 desiredUrl 相同且 player 还在时，走"继续播"而不是重建
    private var builtUrl: String? = null

    // 连续失败次数，用来算退避间隔；出一帧画面就清零
    private var retryAttempt = 0

    // 上一次卡流检查时看到的播放进度（毫秒），用来判断画面有没有在走
    private var lastPositionMs = 0L

    // 连续几次检查发现进度没前进；达到 STALL_MAX_COUNT 就判定卡流
    private var stallCount = 0

    // 是否已经出过画面，决定从后台恢复时先报 PLAYING 还是 CONNECTING
    private var renderedFirstFrame = false

    // 本次开播的起点（elapsedRealtime），只用于日志诊断
    private var startedAt = 0L

    // 看门狗：TCP 通但 RTSP 无响应时 media3 会一直阻塞、不报 onPlayerError，
    // 不能指望播放器一定报错，所以应用层自己兜底
    private val watchdogRunnable = Runnable {
        if (desiredUrl == null || renderedFirstFrame) return@Runnable
        Log.w(TAG, "看门狗触发：${SystemClock.elapsedRealtime() - startedAt}ms 未出首帧，强制重连")
        player?.stop()
        scheduleRetry()
    }

    // 待执行的重连任务，停止/释放时要能取消掉
    private val retryRunnable = Runnable {
        val url = desiredUrl
        // 等待期间用户可能已经切后台或改了地址，这里再确认一次
        if (url != null) openPlayer(url)
    }

    // 播放中卡流守护（兜底，常规断流下不会触发）：
    // 只防"连接正常、数据源不报错、但也没有新帧"这一种情况。
    // HTTP 数据源默认读超时 8 秒（DefaultHttpDataSource.DEFAULT_READ_TIMEOUT_MILLIS），
    // 实测断流后会超时重试自愈，currentPosition 只停约 2 秒就继续，凑不满"连续两次"
    // 判定，本守护不触发。RTSP 的 RTP 通道超时同为 8 秒（这一点尚未实测）。
    // 真正会触发的是：编码器卡死但仍发空包/重复帧，数据源不超时、画面却不动。
    private val stallCheckRunnable = object : Runnable {
        override fun run() {
            val p = player
            // 没在播（已停止/切后台）、还没出首帧、或播放器被释放了，都不归这里管
            if (desiredUrl == null || !renderedFirstFrame || p == null) return
            val pos = p.currentPosition
            // 诊断用：真车拔网线验证完再删。每 STALL_CHECK_MS 一条，正常播放时 pos 应持续增长
            Log.i(
                TAG,
                "哨兵 pos=${p.currentPosition} buf=${p.bufferedPosition} " +
                    "loading=${p.isLoading} state=${p.playbackState}"
            )
            if (pos > lastPositionMs) {
                // 进度在走，说明还在正常出帧
                lastPositionMs = pos
                stallCount = 0
            } else {
                stallCount++
                if (stallCount >= STALL_MAX_COUNT) {
                    Log.w(TAG, "播放中卡流：${pos}ms 连续 ${stallCount} 次未前进，强制重连")
                    stallCount = 0
                    scheduleRetry()
                    return
                }
            }
            mainHandler.postDelayed(this, STALL_CHECK_MS)
        }
    }

    // ============ 对外方法 ============

    /**
     * 开始播放。
     *
     * 地址没变且播放器还在（典型场景：Activity 从后台回到前台）时只是恢复播放，
     * 不重建连接，避免每次切后台回来都要重新握手、重新缓冲。
     * 地址变了或还没建播时，会先释放旧实例再新建。
     */
    fun start(url: String) {
        runOnMain {
            desiredUrl = url
            val existing = player
            if (existing != null && builtUrl == url) {
                existing.playWhenReady = true
                existing.play()
                if (!renderedFirstFrame) {
                    armWatchdog()
                } else {
                    // 从后台回来走这条分支：stop() 已经把卡流检查撤掉了，而恢复播放
                    // 不会重新触发 onRenderedFirstFrame（渲染器没有被重置），
                    // 所以必须在这里手动重新武装，否则回前台后卡流守护全程失效。
                    // 重置基准：暂停期间进度不动，拿旧值比会立刻误判一次卡流。
                    lastPositionMs = 0L
                    stallCount = 0
                    mainHandler.removeCallbacks(stallCheckRunnable)
                    mainHandler.postDelayed(stallCheckRunnable, STALL_CHECK_MS)
                }
                listener.onState(
                    if (renderedFirstFrame) State.PLAYING else State.CONNECTING,
                    ""
                )
                return@runOnMain
            }
            retryAttempt = 0
            openPlayer(url)
        }
    }

    /**
     * 停播但保留播放器实例（切后台用）。
     *
     * 只暂停，不 release：ExoPlayer 释放后下次还得重新建，重建又要走一次 RTSP 握手。
     * 同时把 desiredUrl 清掉，这样在后台期间即使冒出错误也不会触发重连，
     * 不会出现"App 在后台偷偷连视频"的情况。
     */
    fun stop() {
        runOnMain {
            desiredUrl = null
            mainHandler.removeCallbacks(retryRunnable)
            mainHandler.removeCallbacks(watchdogRunnable)
            // 停播后不再需要卡流检查，否则下一轮还会对着已暂停的播放器判卡流
            mainHandler.removeCallbacks(stallCheckRunnable)
            player?.let {
                it.playWhenReady = false
                it.pause()
            }
            listener.onState(State.FAILED, "")
        }
    }

    /** 彻底释放，onDestroy 调。释放后再调 start() 会重新创建播放器 */
    fun release() {
        runOnMain {
            desiredUrl = null
            mainHandler.removeCallbacks(retryRunnable)
            mainHandler.removeCallbacks(watchdogRunnable)
            // 释放后 player 已经是 null，卡流检查必须一起撤掉，避免残留任务一直挂着
            mainHandler.removeCallbacks(stallCheckRunnable)
            releaseInternalPlayer()
        }
    }

    /**
     * 抓当前画面。还没有画面（TextureView 未就绪 / 播放器已停）时返回 null。
     *
     * 注意：必须在主线程调用——TextureView.getBitmap() 内部要读纹理，跨线程调用会拿到空图。
     * 现有的三个调用点（录像定时抓帧、存相册、拍照发 AI）都在主线程上，符合这个要求。
     */
    fun captureFrame(): Bitmap? {
        if (!textureView.isAvailable) return null
        val width = textureView.width
        val height = textureView.height
        // getBitmap 传 0 会抛 IllegalArgumentException，布局还没测量完时直接放弃这一帧
        if (width <= 0 || height <= 0) return null
        return try {
            textureView.getBitmap(width, height)
        } catch (e: Exception) {
            Log.e(TAG, "抓帧失败：${e.message}")
            null
        }
    }

    // ============ 内部实现 ============

    /**
     * 用指定地址新建播放器并开播。
     * 调用前必须保证在主线程，且旧实例已经释放（否则两个 ExoPlayer 会同时解码）。
     */
    private fun openPlayer(url: String) {
        // 新建实例前先撤掉旧的卡流检查并重置计数，否则会拿旧进度误判新播放器卡流
        mainHandler.removeCallbacks(stallCheckRunnable)
        lastPositionMs = 0L
        stallCount = 0
        mainHandler.removeCallbacks(retryRunnable)
        releaseInternalPlayer()
        renderedFirstFrame = false
        listener.onState(State.CONNECTING, "")
        armWatchdog()

        val exo = try {
            ExoPlayer.Builder(context.applicationContext).build()
        } catch (e: Exception) {
            // 极少数机型上解码器初始化会失败，这种情况重试也没用，直接报失败等下次 start。
            // 注意必须撤掉上面刚武装的看门狗：否则 10 秒后它会把这个"永久失败"又拉进重连循环
            mainHandler.removeCallbacks(watchdogRunnable)
            Log.e(TAG, "创建 ExoPlayer 失败：${e.message}")
            listener.onState(State.FAILED, "")
            return
        }

        exo.setVideoTextureView(textureView)
        exo.addListener(playerListener)
        player = exo
        builtUrl = url

        // 按 scheme 分流：
        // - rtsp:// 是主路径，现场就是这条（K230 推 RTSP 8554），RTP 必须强制走 TCP；
        // - 其它（http/https）走通用数据源，用来在本机没有 RTSP 服务时验证播放/缩放/抓帧，
        //   现场 RTSP 打不开时也能拿录播文件应急演示。
        // 两个分支都保留，不要为了"只支持 RTSP"把 else 砍掉。
        val isRtsp = url.startsWith("rtsp://", ignoreCase = true)
        val dataSourceFactory = DefaultDataSource.Factory(context.applicationContext)
        val mediaSource = if (isRtsp) {
            // 注意：media3 1.5.1 的 RtspMediaSource.Factory 不接受 DataSource.Factory
            // （既没有带参构造，也没有 setDataSourceFactory），RTSP 走的是它自己的
            // RtpDataChannel/SocketFactory 通道，本来就不经过 DefaultDataSource。
            // 所以这里只能用无参构造 + setForceUseRtpTcp，这条分支仍是现场主路径。
            RtspMediaSource.Factory()
                // RTP 强制走 TCP：K230 的 UDP 包在手机 WiFi 下丢得很厉害，画面会碎成马赛克
                .setForceUseRtpTcp(true)
                // 显式超时：默认值在"连上但无响应"时等得过久
                .setTimeoutMs(RTSP_TIMEOUT_MS)
                .createMediaSource(MediaItem.fromUri(url))
        } else {
            DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(MediaItem.fromUri(url))
        }
        Log.i(TAG, "source=${if (isRtsp) "rtsp" else "http"} url=$url")

        exo.setMediaSource(mediaSource)
        exo.playWhenReady = true
        exo.prepare()
    }

    /** 重新开始计时；先移除旧的，避免叠加触发多次重试 */
    private fun armWatchdog() {
        startedAt = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_MS)
    }

    /** 释放当前播放器（如果有），并把引用清干净 */
    private fun releaseInternalPlayer() {
        val old = player ?: return
        player = null
        builtUrl = null
        old.removeListener(playerListener)
        // 先解绑 TextureView，再 release，避免播放器内部还持着已销毁的控件
        old.setVideoTextureView(null)
        old.release()
    }

    /** 算出第 attempt 次重连要等多久：2s、4s、8s，之后一直 10s */
    private fun backoffDelayMs(attempt: Int): Int {
        // 移位前先夹一下，防止 attempt 很大时溢出成负数
        val delay = BASE_RETRY_MS shl attempt.coerceIn(0, 4)
        return delay.coerceAtMost(MAX_RETRY_MS)
    }

    /** 出错后安排下一次重连。无限重试，直到用户停止或页面销毁 */
    private fun scheduleRetry() {
        // 用户已经主动停了（切后台/换地址），不要再偷偷连回来
        if (desiredUrl == null) return

        // 出错的实例状态已经不可靠，重连前先释放，避免多个 ExoPlayer 叠加占内存
        mainHandler.removeCallbacks(watchdogRunnable)
        // 卡流检查也要撤掉：重连期间 player 已被释放，留着它没有意义，还可能叠加触发
        mainHandler.removeCallbacks(stallCheckRunnable)
        releaseInternalPlayer()

        val delayMs = backoffDelayMs(retryAttempt)
        retryAttempt++
        // detail 只报秒数，界面自己拼文案，避免这里和 UI 文案耦合
        listener.onState(State.RETRYING, (delayMs / 1000).toString())
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.postDelayed(retryRunnable, delayMs.toLong())
    }

    /** 播放器回调，全部在主线程触发 */
    private val playerListener = object : Player.Listener {

        override fun onRenderedFirstFrame() {
            // 真正出画面才算连上，prepare 成功不算——RTSP 经常握手成功但一路无帧
            renderedFirstFrame = true
            mainHandler.removeCallbacks(watchdogRunnable)
            retryAttempt = 0
            // 首帧到手，看门狗的活干完了，接下来交给卡流守护
            lastPositionMs = 0L
            stallCount = 0
            mainHandler.removeCallbacks(stallCheckRunnable)
            mainHandler.postDelayed(stallCheckRunnable, STALL_CHECK_MS)
            listener.onState(State.PLAYING, "")
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            // 宽高为 0 是"未知尺寸"的占位回调，交给缩放模块算会除零，直接忽略
            if (videoSize.width > 0 && videoSize.height > 0) {
                listener.onVideoSize(videoSize.width, videoSize.height)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "播放出错 ${error.errorCodeName}：${error.message}")
            scheduleRetry()
        }
    }

    /** ExoPlayer 只能在主线程碰，这里统一兜一层 */
    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }
}
