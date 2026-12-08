package com.example.carapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import kotlin.math.max

/**
 * 视频画面的缩放 / 平移控制器。
 *
 * 只管"纹理怎么显示到屏幕上"，不碰播放器：ExoPlayer 负责往 TextureView 的纹理里画帧，
 * 这里通过 setTransform(Matrix) 决定这块纹理拉伸多少倍、挪到哪里。
 * 两者互不干扰，所以缩放过程中新帧照常刷新，画面不会跳回原始大小。
 *
 * 核心约束：**画面永远盖满容器，绝不露黑边**。
 * 做法是先算一个"铺满倍数" s0 = max(viewW/videoW, viewH/videoH)，
 * 用户缩放只在这个倍数上乘 zoom（1.0~4.0），并且平移量每一帧都钳制在合法范围内。
 *
 * 线程约定：所有方法都必须在主线程调用（手势、动画、布局回调本身就在主线程）。
 */
class VideoZoomController(private val textureView: TextureView) {

    companion object {
        /** 最小缩放：1.0 表示刚好铺满容器 */
        private const val MIN_ZOOM = 1.0f

        /** 最大缩放：再大就只剩马赛克了，K230 的分辨率撑不住 */
        private const val MAX_ZOOM = 4.0f

        /** 双击归位动画时长，250ms 足够看出"收回去"的过程又不拖沓 */
        private const val RESET_DURATION_MS = 250L

        /**
         * 判定"已放大"的阈值。
         * 用 1.01 而不是 1.0：捏合松手时 zoom 常常停在 1.0001 这种值上，
         * 严格判 1.0 会让单指拖动时灵时不灵。
         */
        private const val DRAG_ZOOM_THRESHOLD = 1.01f
    }

    // 视频原始尺寸（像素），由 CameraPlayer 的 onVideoSizeChanged 传进来
    private var videoWidth = 0
    private var videoHeight = 0

    // 用户缩放倍数，1.0 = 铺满容器，范围 MIN_ZOOM..MAX_ZOOM
    private var zoom = MIN_ZOOM

    // 用户平移量，单位像素，相对于"居中"位置的偏移；实际生效前会被钳制
    private var panX = 0f
    private var panY = 0f

    // 复用同一个 Matrix 对象，避免每次手势都 new 一个
    private val matrix = Matrix()

    // 双击归位动画，重复触发时先取消上一次，避免两个动画抢着改 zoom
    private var resetAnimator: ValueAnimator? = null

    // 拖动的上一次触点，按事件增量累计到 pan 上
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    // 捏合手势识别：两指距离变化 → 连续缩放，锚定两指中点
    private val scaleDetector = ScaleGestureDetector(
        textureView.context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                // 相机画面只做放大不做缩小：factor 直接相乘，锚点是两指中点
                zoomBy(detector.focusX, detector.focusY, detector.scaleFactor)
                return true
            }
        }
    )

    // 双击识别：双击回到 1.0x 并居中（即"自适应"状态）
    private val gestureDetector = GestureDetector(
        textureView.context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                resetToFit(animated = true)
                return true
            }
        }
    )

    init {
        // 旋转屏幕、软键盘弹出、分屏等都会改变控件尺寸。
        // 这时 videoWidth/videoHeight 还是旧的，必须用新的控件尺寸重算一次矩阵，
        // 否则会出现画面缩在角落或者露出黑边。
        textureView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val sizeChanged = (right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)
            // 首次布局时 old 尺寸是 0，也算变化；没变化就不重算，省掉无谓的 setTransform
            if (sizeChanged || (oldRight - oldLeft) == 0 || (oldBottom - oldTop) == 0) {
                applyMatrix()
            }
        }
    }

    /**
     * 设置视频原始尺寸（像素）。
     * CameraPlayer 在 onVideoSizeChanged 里回调，收到之前画面不显示（没有尺寸就算不出铺满倍数）。
     */
    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == videoWidth && height == videoHeight) return
        videoWidth = width
        videoHeight = height
        // 换分辨率（比如 K230 重启后换了输出尺寸）时，保留用户的缩放倍数，
        // 但平移量按新尺寸重新钳制，避免画面被推到容器外
        applyMatrix()
    }

    /**
     * 以 (focusX, focusY) 为锚点缩放。
     *
     * 锚点通常是两指中点，这样捏合时手指下面的那一点不会跑；
     * 按钮缩放时传容器中心即可，效果就是"从中间放大"。
     *
     * 实现按"锚点在新旧变换下保持不动"推导：
     *   txNew = fx - r * (fx - tx)      // r 为新旧缩放比
     * 再把 txNew 换算回 panX 交给 applyMatrix 统一钳制。
     */
    fun zoomBy(focusX: Float, focusY: Float, factor: Float) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        // 先夹再比，保证不会出现"因子是 1.00x 但浮点误差导致重算一遍"的抖动
        val newZoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (newZoom == zoom) return

        val s0 = fitScale(viewWidth, viewHeight)
        // 当前实际生效的平移量（已经被钳制过的值），不能直接用 panX 原值
        val tx = currentTranslateX(viewWidth, s0)
        val ty = currentTranslateY(viewHeight, s0)

        val ratio = newZoom / zoom
        val newContentWidth = videoWidth * s0 * newZoom
        val newContentHeight = videoHeight * s0 * newZoom

        // 锚点保持不动的目标平移量
        val targetTx = focusX - ratio * (focusX - tx)
        val targetTy = focusY - ratio * (focusY - ty)

        zoom = newZoom
        // 反算回 panX：tx 与 panX 的关系是 tx = (viewW - cw)/2 + panX
        panX = targetTx - (viewWidth - newContentWidth) / 2f
        panY = targetTy - (viewHeight - newContentHeight) / 2f

        // 越界的平移量在 applyMatrix 里被钳掉，并写回 panX/panY
        applyMatrix()
    }

    /**
     * 回到"自适应"状态：1.0x 且居中。
     * animated 为 true 时用 250ms 动画过渡（双击触发）；false 时立即生效。
     */
    fun resetToFit(animated: Boolean = true) {
        resetAnimator?.cancel()
        resetAnimator = null

        if (!animated) {
            zoom = MIN_ZOOM
            panX = 0f
            panY = 0f
            applyMatrix()
            return
        }

        val startZoom = zoom
        val startPanX = panX
        val startPanY = panY

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = RESET_DURATION_MS
            addUpdateListener { anim ->
                val fraction = anim.animatedValue as Float
                // zoom 线性收敛到 1.0，pan 线性收敛到 0；
                // 每帧都过一遍 applyMatrix，所以动画过程中也不会露黑边
                zoom = startZoom + (MIN_ZOOM - startZoom) * fraction
                panX = startPanX * (1f - fraction)
                panY = startPanY * (1f - fraction)
                applyMatrix()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    // 动画最后一帧可能因浮点误差停在 1.0001，这里再钉一次，
                    // 保证结束后一定是标准的自适应状态
                    zoom = MIN_ZOOM
                    panX = 0f
                    panY = 0f
                    applyMatrix()
                    if (resetAnimator === animation) resetAnimator = null
                }
            })
        }
        resetAnimator = animator
        animator.start()
    }

    /**
     * 把手势事件交给本控制器处理。
     * MainActivity 用 videoView.setOnTouchListener { _, e -> videoZoom.onTouchEvent(e) } 转发进来。
     *
     * @return 恒为 true，表示事件已消费，不会落到别的控件上
     */
    fun onTouchEvent(event: MotionEvent): Boolean {
        // 双击会触发归位动画，动画期间用户又按下手指，先停掉动画，避免手势和动画打架
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            resetAnimator?.cancel()
            resetAnimator = null
            // 告诉父容器"这一串手势归我处理"，别在中途截走。
            // 否则父容器一旦判定为滑动就会把事件抢走，双指捏合会做到一半突然断掉。
            // 手势结束不用主动恢复，系统在事件序列结束后会自动复位
            textureView.parent?.requestDisallowInterceptTouchEvent(true)
        }

        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                // 手指按下的位置记为基准点。多指按下时记的是新按下的那根手指
                val index = event.actionIndex.coerceIn(0, event.pointerCount - 1)
                lastTouchX = event.getX(index)
                lastTouchY = event.getY(index)
            }

            MotionEvent.ACTION_MOVE -> {
                // 捏合进行中不做单指拖动：两指的位移已经由缩放手势体现，
                // 再叠加一次会让画面乱飞
                if (!scaleDetector.isInProgress && zoom > DRAG_ZOOM_THRESHOLD) {
                    val index = event.findPointerIndex(event.getPointerId(0))
                        .let { if (it >= 0) it else 0 }
                    val x = event.getX(index)
                    val y = event.getY(index)
                    panX += x - lastTouchX
                    panY += y - lastTouchY
                    lastTouchX = x
                    lastTouchY = y
                    // applyMatrix 会把越界的量钳掉并写回，所以这里不需要额外判断
                    applyMatrix()
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 抬起一根手指后，剩下那根的位置和基准点对不上，重新取一次，
                // 否则松指瞬间画面会跳一下
                val upIndex = event.actionIndex
                val remainIndex = if (upIndex == 0) 1 else 0
                if (remainIndex < event.pointerCount) {
                    lastTouchX = event.getX(remainIndex)
                    lastTouchY = event.getY(remainIndex)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 松手时不再做任何事：缩放和位移已经是最终值
            }
        }
        return true
    }

    // ============ 矩阵计算 ============

    /** 铺满容器所需的最小倍数：取宽高两个方向中较大的那个，保证不留黑边 */
    private fun fitScale(viewWidth: Float, viewHeight: Float): Float {
        return max(viewWidth / videoWidth, viewHeight / videoHeight)
    }

    /** 当前实际生效的横向平移量（钳制后的值） */
    private fun currentTranslateX(viewWidth: Float, s0: Float): Float {
        val contentWidth = videoWidth * s0 * zoom
        return clampTranslate((viewWidth - contentWidth) / 2f + panX, viewWidth - contentWidth)
    }

    /** 当前实际生效的纵向平移量（钳制后的值） */
    private fun currentTranslateY(viewHeight: Float, s0: Float): Float {
        val contentHeight = videoHeight * s0 * zoom
        return clampTranslate((viewHeight - contentHeight) / 2f + panY, viewHeight - contentHeight)
    }

    /**
     * 把平移量钳制到"画面刚好盖满容器"的范围内。
     *
     * 内容比容器大时，minLimit = viewSize - contentSize 是个负数，
     * 平移量只能落在这个负数和 0 之间：0 是左/上边缘对齐，minLimit 是右/下边缘对齐。
     * 一旦越界就会露出黑边，所以必须每帧钳。
     */
    private fun clampTranslate(value: Float, minLimit: Float): Float {
        // 理论上不会发生（zoom ≥ 1 时内容永远不小于容器），
        // 但布局尺寸在测量过程中可能是 0，这时退回居中，避免 coerceIn 的 min > max 抛异常
        if (minLimit >= 0f) return minLimit / 2f
        return value.coerceIn(minLimit, 0f)
    }

    /** 按当前的 zoom/panX/panY 重算矩阵并应用到控件上 */
    private fun applyMatrix() {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        val s0 = fitScale(viewWidth, viewHeight)
        val scale = s0 * zoom
        val contentWidth = videoWidth * scale
        val contentHeight = videoHeight * scale

        val tx = clampTranslate((viewWidth - contentWidth) / 2f + panX, viewWidth - contentWidth)
        val ty = clampTranslate((viewHeight - contentHeight) / 2f + panY, viewHeight - contentHeight)

        // 把钳制后的结果写回，保证状态与实际显示一致。
        // 不做这一步的话，用户一直往一个方向拖，panX 会无限变大，
        // 之后想往回拖就得先"拖回"这段虚假的偏移量，手感会变得像卡住。
        panX = tx - (viewWidth - contentWidth) / 2f
        panY = ty - (viewHeight - contentHeight) / 2f

        matrix.reset()
        matrix.setScale(scale, scale)
        matrix.postTranslate(tx, ty)
        textureView.setTransform(matrix)
    }
}
