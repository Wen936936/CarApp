package com.example.carapp

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.filament.Engine
import com.google.android.filament.MaterialInstance
import io.github.sceneview.SceneView
import io.github.sceneview.material.setColor
import io.github.sceneview.math.Position
import io.github.sceneview.math.Rotation
import io.github.sceneview.math.Size
import io.github.sceneview.node.CubeNode
import io.github.sceneview.node.CylinderNode
import io.github.sceneview.node.Node

/**
 * 3D 机械臂视图
 *
 * 用 SceneView（基于 Filament）渲染一个由基础几何体拼装的 6 关节机械臂：
 * - base：底座偏航（绕 Y 轴）
 * - p1：大臂俯仰
 * - p2：小臂俯仰
 * - p3：腕部俯仰
 * - p4：腕部自转（绕 Y 轴）
 * - p5：夹爪开合（两个爪子反向摆动）
 *
 * 关节之间是真正的父子节点关系：父节点旋转时，子节点连同几何体一起被带动。
 * 几何体的"枢轴"都放在关节处，通过 CubeNode/CylinderNode 的 center 参数把几何体
 * 往 +Y 方向偏移，这样节点旋转时就是绕关节转，而不是绕几何体中心转。
 *
 * 本步骤（第一步）只负责渲染 + 展示姿态，不接受任何拖动操作。
 */
class Arm3DView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        // 机械臂关节数量：base、p1、p2、p3、p4、p5
        const val JOINT_COUNT = 6

        // 后端角度是 0~180、90 表示"竖直/初始"的约定，
        // 模型里把 90 映射成 0 度旋转，所以下面所有姿态都要先减 90
        private const val NEUTRAL_ANGLE = 90f

        // 未连接硬件时统一刷成的灰色（防止误以为模型姿态就是真实姿态）
        private const val COLOR_DISCONNECTED = 0xFF6E7781.toInt()

        // 各部件初始颜色
        private const val COLOR_BASE = 0xFF37474F.toInt()   // 深灰：底座
        private const val COLOR_LINK = 0xFFFF7A33.toInt()   // 橙色：连杆
        private const val COLOR_JOINT = 0xFFB0BEC5.toInt()  // 浅灰：关节/夹爪
    }

    // SceneView 必须作为子 View 加进来（它继承 SurfaceView，是一个独立的渲染表面）
    private val sceneView: SceneView = SceneView(context)

    // 未连接时盖在模型上的半透明灰色蒙层
    private val scrimView: View = View(context).apply {
        setBackgroundColor(0x66000000)
    }

    // 未连接时居中的提示文字
    private val hintView: TextView = TextView(context).apply {
        text = "等待硬件连接"
        setTextColor(0xFFCFD8DC.toInt())
        textSize = 14f
        gravity = Gravity.CENTER
    }

    // 所有材质实例 -> 它的原始颜色。断开连接时整体刷灰，恢复连接时按原色还原
    private val materialColors = LinkedHashMap<MaterialInstance, Int>()

    // ============ 关节节点引用：拖拽阶段直接改这些节点的 rotation ============

    // 根节点：整个机械臂的挂载点（后续整体缩放/平移都改它）
    private lateinit var rootNode: Node

    // base：绕 Y 轴旋转
    private lateinit var baseNode: Node

    // p1~p3：绕 Z 轴俯仰
    private lateinit var p1Node: Node
    private lateinit var p2Node: Node
    private lateinit var p3Node: Node

    // p4：绕 Y 轴自转
    private lateinit var p4Node: Node

    // p5：两个夹爪指，开合时反向旋转
    private lateinit var jawLeftNode: Node
    private lateinit var jawRightNode: Node

    // 当前是否已拿到硬件真实姿态（未连接时不可拖动、显示灰色和提示）
    var isConnected: Boolean = false
        private set

    init {
        // SceneView 铺满整个自定义 View
        addView(
            sceneView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        // 上层依次是灰色蒙层和提示文字
        addView(
            scrimView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            hintView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        buildArm()

        // 第一步只渲染静止模型：关闭触摸，避免 SceneView 自己的相机手势
        // 抢走右侧 ScrollView 的上下滑动。拖拽阶段再把这里打开。
        sceneView.isEnabled = false

        // 启动时一律先按"未连接"处理，等 MainActivity 拉到 /car/arm/status 后再点亮
        setConnected(false)

        // 初始放在"全部 90 度"的中立姿态，仅用于显示，不会发给后端
        applyPose(FloatArray(JOINT_COUNT) { NEUTRAL_ANGLE })
    }

    /**
     * 纯代码拼装 6 关节机械臂
     * 坐标系约定：Y 轴向上，Z 轴朝向观察者；连杆默认沿 +Y 方向延伸
     */
    private fun buildArm() {
        val engine = sceneView.engine
        val baseMat = createMaterial(COLOR_BASE)
        val linkMat = createMaterial(COLOR_LINK)
        val jointMat = createMaterial(COLOR_JOINT)

        // 根节点挂到场景里
        rootNode = Node(engine)
        sceneView.addChildNode(rootNode)

        // ============ base：底座 ============
        baseNode = Node(engine)
        rootNode.addChildNode(baseNode)
        // 底盘（不参与旋转的视觉元素也挂在 baseNode 下，转动底座时整体跟着转）
        baseNode.addChildNode(
            cylinder(engine, radius = 0.16f, height = 0.05f, centerY = 0.025f, material = baseMat)
        )
        // 可旋转的立柱
        baseNode.addChildNode(
            cylinder(engine, radius = 0.075f, height = 0.14f, centerY = 0.12f, material = baseMat)
        )

        // ============ p1：肩关节 + 大臂 ============
        // 肩关节在立柱顶部（局部坐标 y = 0.19），它是 p1 的旋转枢轴
        p1Node = Node(engine).apply { position = Position(0f, 0.19f, 0f) }
        baseNode.addChildNode(p1Node)
        // 肩关节圆柱：默认圆柱轴是 Y，这里绕 X 转 90° 让轴朝 Z，和俯仰的旋转轴一致
        p1Node.addChildNode(jointCylinder(engine, radius = 0.06f, height = 0.16f, material = jointMat))
        // 大臂：几何体从枢轴沿 +Y 偏出半个长度
        p1Node.addChildNode(
            box(engine, width = 0.09f, height = 0.45f, depth = 0.09f, centerY = 0.225f, material = linkMat)
        )

        // ============ p2：肘关节 + 小臂 ============
        p2Node = Node(engine).apply { position = Position(0f, 0.45f, 0f) }
        p1Node.addChildNode(p2Node)
        p2Node.addChildNode(jointCylinder(engine, radius = 0.05f, height = 0.13f, material = jointMat))
        p2Node.addChildNode(
            box(engine, width = 0.075f, height = 0.36f, depth = 0.075f, centerY = 0.18f, material = linkMat)
        )

        // ============ p3：腕部俯仰 ============
        p3Node = Node(engine).apply { position = Position(0f, 0.36f, 0f) }
        p2Node.addChildNode(p3Node)
        p3Node.addChildNode(jointCylinder(engine, radius = 0.045f, height = 0.11f, material = jointMat))
        p3Node.addChildNode(
            box(engine, width = 0.06f, height = 0.10f, depth = 0.06f, centerY = 0.05f, material = linkMat)
        )

        // ============ p4：腕部自转 ============
        p4Node = Node(engine).apply { position = Position(0f, 0.10f, 0f) }
        p3Node.addChildNode(p4Node)
        // 夹爪基座
        p4Node.addChildNode(
            box(engine, width = 0.10f, height = 0.04f, depth = 0.07f, centerY = 0.02f, material = jointMat)
        )

        // ============ p5：夹爪开合 ============
        // 两个爪子各自的枢轴在夹爪基座左右两侧，几何体从枢轴往上偏，
        // 这样绕 Z 轴反向旋转时就是"张开/闭合"，而不是整块平移
        jawLeftNode = Node(engine).apply { position = Position(-0.03f, 0.04f, 0f) }
        p4Node.addChildNode(jawLeftNode)
        jawLeftNode.addChildNode(
            box(engine, width = 0.022f, height = 0.10f, depth = 0.05f, centerY = 0.05f, material = jointMat)
        )

        jawRightNode = Node(engine).apply { position = Position(0.03f, 0.04f, 0f) }
        p4Node.addChildNode(jawRightNode)
        jawRightNode.addChildNode(
            box(engine, width = 0.022f, height = 0.10f, depth = 0.05f, centerY = 0.05f, material = jointMat)
        )

        // 相机：斜前方 45° 俯视，目标点放在机械臂中段
        sceneView.cameraNode.position = Position(1.45f, 1.15f, 1.75f)
        sceneView.cameraNode.lookAt(Position(0f, 0.55f, 0f))
    }

    /**
     * 应用一组关节角度（顺序：base、p1、p2、p3、p4、p5，单位度）
     * 只改 3D 模型姿态，不发送任何网络请求
     */
    fun applyPose(angles: FloatArray) {
        if (angles.size != JOINT_COUNT) return

        // base：绕 Y 轴偏航，90 度对应正前方
        baseNode.rotation = Rotation(0f, angles[0] - NEUTRAL_ANGLE, 0f)

        // p1~p3：绕 Z 轴俯仰，90 度对应竖直
        p1Node.rotation = Rotation(0f, 0f, angles[1] - NEUTRAL_ANGLE)
        p2Node.rotation = Rotation(0f, 0f, angles[2] - NEUTRAL_ANGLE)
        p3Node.rotation = Rotation(0f, 0f, angles[3] - NEUTRAL_ANGLE)

        // p4：绕 Y 轴自转
        p4Node.rotation = Rotation(0f, angles[4] - NEUTRAL_ANGLE, 0f)

        // p5：两个爪子反向摆开，90 度对应闭合
        val openAngle = (angles[5] - NEUTRAL_ANGLE) * 0.5f
        jawLeftNode.rotation = Rotation(0f, 0f, openAngle)
        jawRightNode.rotation = Rotation(0f, 0f, -openAngle)
    }

    /**
     * 切换"已连接/未连接"外观
     * 未连接：整体刷灰 + 蒙层 + "等待硬件连接"，且不允许拖动（第一步本来也没有拖动）
     */
    fun setConnected(connected: Boolean) {
        isConnected = connected

        // 未连接时所有材质统一变成灰色，恢复时还原成各自原色
        materialColors.forEach { (material, color) ->
            material.setColor(if (connected) color else COLOR_DISCONNECTED)
        }

        scrimView.visibility = if (connected) View.GONE else View.VISIBLE
        hintView.visibility = if (connected) View.GONE else View.VISIBLE
    }

    /**
     * 创建一个带颜色的材质实例，并记下原色，供 setConnected 切换灰色时还原
     */
    private fun createMaterial(color: Int): MaterialInstance =
        sceneView.materialLoader.createColorInstance(color).also { materialColors[it] = color }

    /** 长方体：center 是几何体中心相对节点原点的偏移 */
    private fun box(
        engine: Engine,
        width: Float,
        height: Float,
        depth: Float,
        centerX: Float = 0f,
        centerY: Float = 0f,
        centerZ: Float = 0f,
        material: MaterialInstance
    ): CubeNode = CubeNode(
        engine = engine,
        size = Size(width, height, depth),
        center = Position(centerX, centerY, centerZ),
        materialInstance = material
    )

    /** 竖直圆柱（轴沿 Y）：用于底座、立柱 */
    private fun cylinder(
        engine: Engine,
        radius: Float,
        height: Float,
        centerX: Float = 0f,
        centerY: Float = 0f,
        centerZ: Float = 0f,
        material: MaterialInstance
    ): CylinderNode = CylinderNode(
        engine = engine,
        radius = radius,
        height = height,
        center = Position(centerX, centerY, centerZ),
        sideCount = 32,
        materialInstance = material
    )

    /** 关节圆柱：轴沿 Z（和俯仰旋转轴一致），枢轴就在节点原点 */
    private fun jointCylinder(
        engine: Engine,
        radius: Float,
        height: Float,
        material: MaterialInstance
    ): CylinderNode = cylinder(
        engine = engine,
        radius = radius,
        height = height,
        centerZ = 0f,
        material = material
    ).apply {
        // 绕 X 轴 90° 把圆柱轴从 Y 转到 Z
        rotation = Rotation(90f, 0f, 0f)
    }
}
