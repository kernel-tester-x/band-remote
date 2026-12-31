package com.marvis.bandremote.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.marvis.bandremote.protocol.Protocol
import com.marvis.bandremote.ui.CursorPointer
import com.marvis.bandremote.util.Prefs
import com.marvis.bandremote.util.TraceLevel

// ============================================================
//  手势结果契约（顶层声明，同文件，不新增文件；command 包依赖 service 包，方向合理）
//  仅供 trace / A/B 验收口径，不进协议、不进 ACK 结果码表。
// ============================================================

/** 最终生效路径：降级成功 ok 仍可为 true，但 path 必须是 LEGACY_*，禁止记为「真拖拽成功」 */
enum class GesturePath {
    TRUE_DRAG,             // 两段 continueStroke 真拖拽，未降级
    LEGACY_SWITCH_OFF,     // L1：dragMode != trueDrag
    LEGACY_SDK_LOW,        // L1：SDK_INT < 26
    LEGACY_EXCEPTION,      // L1：build() / dispatchGesture 抛异常后立即回退
    LEGACY_AFTER_CANCEL,   // L2：trueDrag onCancelled 后同帧自动重试一次 legacy
    CLICK, SWIPE           // 点击 / 四向滑动（无降级概念）
}

/**
 * @param ok       true -> ACK "OK"；false -> ACK "ERR:EXEC"。结果码表不变。
 * @param path     最终生效路径。★ 降级成功 ok 仍可为 true，但 path 必须是 LEGACY_*。
 * @param traceTag 写 a11y_trace 的补充（降级级别 / 异常原因 / 回调线程名 / 是否到达）
 */
data class GestureResult(val ok: Boolean, val path: GesturePath, val traceTag: String) {
    val degraded: Boolean get() = path.name.startsWith("LEGACY_")
}

/** 非阻塞结果回传。执行层在可观测终态保证「恰好一次」；ROM 完全不回调时由分发层 2s 兜底 */
fun interface GestureResultListener { fun onGestureResult(result: GestureResult) }

/** 一次 getRealMetrics + 一次 display.rotation，供起止点 / 日志共用，消除旋转竞态 */
private data class DisplaySnapshot(val w: Int, val h: Int, val rotation: Int)

/**
 * ============================================================
 *  无障碍服务 —— 手势 / 系统操作执行核心
 * ============================================================
 *
 *  能力来源：AccessibilityService.dispatchGesture（API 24+，本工程 minSdk = 24）
 *
 *  ★ 手势方法族签名由 Boolean 改为 Unit + GestureResultListener：
 *    dispatchGesture 的 Boolean 只表示「调用已提交」，不是执行结果，保留它就有被误用为 ACK
 *    依据的口子。改为 Unit + 全量结果走 listener，从签名层面根除 ACK 假阳性。
 *
 *  ★ 该类被 android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE" 保护，
 *    只能由系统绑定；外部通过 [instance] 取用（进程内单例）。
 */
class RemoteAccessibilityService : AccessibilityService() {

    /** 滑动方向 */
    enum class SwipeDirection { UP, DOWN, LEFT, RIGHT }

    companion object {
        private const val TAG = "RemoteA11yService"

        /** 拖拽手势时长（ms）：偏长以区别于快速滑动；legacy 600ms 直线保留为默认 */
        private const val DRAG_DURATION_MS = 600L

        /** 两段 stroke 时长：建议值，真机 A/B 调参（评审 §2.1 / §6 #2） */
        private const val HOLD_MS = 600L
        private const val DRAG_MS = 400L   // HOLD+DRAG ≈ 1000ms，远低于手势总时长上限

        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        /** 无障碍服务是否已开启 */
        fun isRunning(): Boolean = instance != null

        /** 当前实例身份标识（诊断用） */
        fun instanceTag(): String =
            instance?.let { "live@" + Integer.toHexString(System.identityHashCode(it)) } ?: "null"
    }

    /** 执行层统一切回 main（配合 InterconnectTransport 批帧后台化，从任意线程调用均安全） */
    private val main = Handler(Looper.getMainLooper())

    // ---------------- 生命周期 ----------------

    private fun trace(event: String, level: TraceLevel = TraceLevel.CRITICAL) {
        try {
            Prefs(applicationContext).traceA11y(event, level)
        } catch (e: Exception) {
            Log.w(TAG, "trace 写入失败", e)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        trace("onServiceConnected pid=${android.os.Process.myPid()} tag=${instanceTag()}")
        Log.i(TAG, "无障碍服务已连接，dispatchGesture 可用")
        // 鼠标模式若处于开启状态（无障碍服务重启、系统回收后重连），恢复虚拟指针
        try {
            if (Prefs(applicationContext).mouseMode) {
                val ok = CursorPointer.show(this)
                trace("mouseMode 恢复指针 ok=$ok")
            }
        } catch (e: Exception) {
            Log.w(TAG, "恢复虚拟指针失败", e)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        trace("onUnbind 之前 tag=${instanceTag()}")
        CursorPointer.hide()
        instance = null
        Log.i(TAG, "无障碍服务已解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        trace("onDestroy 之前 tag=${instanceTag()}")
        CursorPointer.hide()
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 骨架暂不消费事件流；后续做「元素级点击 / 焦点跳转」时在此解析
        // 注意：服务配置里不放 android:accessibilityFlags，避免系统持续回灌事件流
    }

    override fun onInterrupt() {
        Log.w(TAG, "无障碍服务被中断")
    }

    /**
     * 已在 main 则直接 dispatchGesture（避免二次 post 把排队夹进 2s 计时），
     * 否则 post 回 main。增量附录 §1.2：armTimeout → performXxx → dispatchOnMain → dispatchGesture
     * 全在**同一个 main Runnable 内同步串下**，计时起点紧邻真正提交。
     */
    private fun dispatchOnMain(
        gesture: GestureDescription,
        gcb: AccessibilityService.GestureResultCallback
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchGesture(gesture, gcb, null)
        } else {
            main.post { dispatchGesture(gesture, gcb, null) }
        }
    }

    // ---------------- 手势 ----------------

    /**
     * 按方向执行滑屏。结果一律走 listener（onCompleted -> ok=true / onCancelled -> ok=false）。
     * @param durationMs 手势时长，过短可能被系统判定为滑动而非点击
     */
    fun performSwipe(direction: SwipeDirection, durationMs: Long = 240L, cb: GestureResultListener) {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        // 边缘留白，避免触发系统手势区（如边缘返回）
        val mx = w * 0.15f
        val my = h * 0.15f

        val p: FloatArray = when (direction) {
            SwipeDirection.UP -> floatArrayOf(w * 0.5f, h - my, w * 0.5f, my)
            SwipeDirection.DOWN -> floatArrayOf(w * 0.5f, my, w * 0.5f, h - my)
            SwipeDirection.LEFT -> floatArrayOf(w - mx, h * 0.5f, mx, h * 0.5f)
            SwipeDirection.RIGHT -> floatArrayOf(mx, h * 0.5f, w - mx, h * 0.5f)
        }
        dispatchSwipe(p[0], p[1], p[2], p[3], durationMs, cb)
    }

    /**
     * 指定起止点滑屏。
     * ★ 单段 StrokeDescription + 单个 addStroke 的构造形态与 240/600ms 时长共用语义**不变**
     *   （评审 §1.2 / §3「勿改 dispatchSwipe」）；本轮只把「结果出口」从 Boolean 换成 listener，
     *   这是修 ACK 假阳性的必要前提。
     */
    fun dispatchSwipe(
        startX: Float, startY: Float, endX: Float, endY: Float,
        durationMs: Long = 240L, cb: GestureResultListener
    ) {
        val path = Path().apply { moveTo(startX, startY); lineTo(endX, endY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val gcb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                trace(
                    "gesture completed (${startX.toInt()},${startY.toInt()})->" +
                        "(${endX.toInt()},${endY.toInt()}) ${durationMs}ms " +
                        "thread=${Thread.currentThread().name}"
                )
                cb.onGestureResult(GestureResult(true, GesturePath.SWIPE, "swipe completed ${durationMs}ms"))
            }

            override fun onCancelled(g: GestureDescription?) {
                // ★ 关键留痕，CRITICAL 绝不采样
                trace(
                    "gesture CANCELLED (${startX.toInt()},${startY.toInt()})->" +
                        "(${endX.toInt()},${endY.toInt()}) ${durationMs}ms",
                    TraceLevel.CRITICAL
                )
                cb.onGestureResult(
                    GestureResult(false, GesturePath.SWIPE, "gesture CANCELLED ${durationMs}ms")
                )
            }
        }
        try {
            dispatchOnMain(gesture, gcb)     // 不在方法内阻塞等回调
        } catch (e: Throwable) {
            Log.e(TAG, "dispatchSwipe 失败", e)
            trace("gesture EXCEPTION ${e.message}", TraceLevel.CRITICAL)
            cb.onGestureResult(
                GestureResult(false, GesturePath.SWIPE, "gesture EXCEPTION ${e.message}")
            )
        }
    }

    /**
     * 单击指定坐标。v0.3.0 完全无回调（假阳性同源），本轮补接同一 GestureResultCallback 语义。
     */
    fun performClick(x: Float, y: Float, cb: GestureResultListener) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val gcb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                trace("gesture completed CLICK (${x.toInt()},${y.toInt()}) thread=${Thread.currentThread().name}")
                cb.onGestureResult(GestureResult(true, GesturePath.CLICK, "click completed"))
            }

            override fun onCancelled(g: GestureDescription?) {
                trace("gesture CANCELLED CLICK (${x.toInt()},${y.toInt()})", TraceLevel.CRITICAL)
                cb.onGestureResult(
                    GestureResult(false, GesturePath.CLICK, "gesture CANCELLED click")
                )
            }
        }
        try {
            dispatchOnMain(gesture, gcb)
        } catch (e: Throwable) {
            Log.e(TAG, "performClick 失败", e)
            cb.onGestureResult(
                GestureResult(false, GesturePath.CLICK, "click EXCEPTION ${e.message}")
            )
        }
    }

    // ---------------- 归一化坐标 -> 屏幕像素（一次取屏参） ----------------

    /**
     * 取当前旋转方向下的「真实屏幕」尺寸（含状态栏 / 导航栏）。
     * Display.getRealMetrics 返回的宽高会随旋转交换；dispatchGesture 坐标系同样是整屏物理像素。
     */
    private fun currentDisplaySize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val display: Display? = wm?.defaultDisplay
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
        } else {
            dm.setTo(resources.displayMetrics)
        }
        return dm.widthPixels to dm.heightPixels
    }

    /** 一次 getRealMetrics + 一次 display.rotation，供起止点 / 日志共用 */
    private fun displaySnapshot(): DisplaySnapshot {
        val dm = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val d = wm?.defaultDisplay
        if (d != null) {
            @Suppress("DEPRECATION")
            d.getRealMetrics(dm)
        } else {
            dm.setTo(resources.displayMetrics)
        }
        @Suppress("DEPRECATION")
        val rot = d?.rotation ?: Surface.ROTATION_0
        return DisplaySnapshot(dm.widthPixels, dm.heightPixels, rot)
    }

    /**
     * 归一化 -> 像素。四分支换算与边界裁剪逐行沿用原 normalizedToPixel，仅把 (w,h,rotation) 改入参。
     * ROTATION_90  : ((1-ny)*w, nx*h)   ROTATION_180 : ((1-nx)*w, (1-ny)*h)
     * ROTATION_270 : (ny*w, (1-nx)*h)   ROTATION_0   : (nx*w, ny*h)
     */
    private fun mapToPixel(nx: Float, ny: Float, w: Int, h: Int, rotation: Int): PointF {
        val cx = nx.coerceIn(0f, 1f)
        val cy = ny.coerceIn(0f, 1f)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val p = when (rotation) {
            Surface.ROTATION_90 -> PointF((1f - cy) * wf, cx * hf)
            Surface.ROTATION_180 -> PointF((1f - cx) * wf, (1f - cy) * hf)
            Surface.ROTATION_270 -> PointF(cy * wf, (1f - cx) * hf)
            else -> PointF(cx * wf, cy * hf)          // ROTATION_0
        }
        p.x = p.x.coerceIn(0f, wf - 1f)
        p.y = p.y.coerceIn(0f, hf - 1f)
        return p
    }

    /** 保留公开便捷方法，内部委托快照，签名不变 */
    fun normalizedToPixel(nx: Float, ny: Float): PointF {
        val s = displaySnapshot()
        return mapToPixel(nx, ny, s.w, s.h, s.rotation)
    }

    /** 在归一化坐标处点击（手环 CLICK 默认路径，非鼠标模式） */
    fun performClickNormalized(nx: Float, ny: Float, cb: GestureResultListener) {
        val s = displaySnapshot()
        val p = mapToPixel(nx, ny, s.w, s.h, s.rotation)
        Log.i(TAG, "CLICK 归一化($nx, $ny) -> 像素(${p.x}, ${p.y}) rotation=${s.rotation}")
        syncCursorTo(p.x, p.y)
        performClick(p.x, p.y, cb)
    }

    /**
     * 两点之间执行拖拽（手环 DRAG）。
     * ④ 一次取 (w,h,rotation) 快照，起止点共用同一基准，消除两次换算间旋转导致的坐标系错乱。
     * 默认 dragMode=legacy → 600ms 直线，与 v0.3.0 完全一致；P1 绝不替换既有路径。
     */
    fun performDragNormalized(
        x1: Float, y1: Float, x2: Float, y2: Float,
        cb: GestureResultListener
    ) {
        val s = displaySnapshot()
        val a = mapToPixel(x1, y1, s.w, s.h, s.rotation)
        val b = mapToPixel(x2, y2, s.w, s.h, s.rotation)
        Log.i(
            TAG,
            "DRAG 归一化($x1,$y1)->($x2,$y2) -> 像素(${a.x},${a.y})->(${b.x},${b.y}) rotation=${s.rotation}"
        )
        syncCursorTo(b.x, b.y)
        val mode = Prefs(applicationContext).dragMode
        if (mode == Prefs.DRAG_MODE_TRUE_DRAG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            dispatchDragTwoStage(a.x, a.y, b.x, b.y, s.w, HOLD_MS, DRAG_MS, cb)   // S1
        } else {
            // L1：开关关 / SDK<26，立即回退 600ms 直线
            val p = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                GesturePath.LEGACY_SDK_LOW
            } else {
                GesturePath.LEGACY_SWITCH_OFF
            }
            legacy(
                a.x, a.y, b.x, b.y, p,
                if (p == GesturePath.LEGACY_SDK_LOW) "SDK_INT<26" else "switch=legacy", cb
            )
        }
    }

    /**
     * ② P1 两段 continueStroke 真拖拽（独立方法，不改 dispatchSwipe 单段路径）。
     * 严格按 Android GestureDescription.continueStroke 链式规范：
     *   ① 第 1 段手势下发 s1（willContinue=true），在 onCompleted 后再下发 s2（continueStroke）
     *   ② s2 相对自身 dispatchGesture 的 startTime 为 0L，末段 willContinue=false
     *   ③ 4 参构造 / continueStroke 需 API 26，<26 由调用方与此处双重防御回退
     *   ④ 第 2 段 Path 起点与第 1 段终点严格一致，且驻留亚像素位移不越过屏幕右边界
     *   ⑤ build() / dispatchGesture 抛异常 -> try/catch 兜底回退 legacy
     */
    @SuppressLint("NewApi")
    private fun dispatchDragTwoStage(
        sx: Float, sy: Float, ex: Float, ey: Float,
        screenW: Int,
        holdMs: Long = HOLD_MS, dragMs: Long = DRAG_MS,
        cb: GestureResultListener
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // ③ 防御性二次判定
            legacy(sx, sy, ex, ey, GesturePath.LEGACY_SDK_LOW, "SDK_INT<26", cb)
            return
        }
        try {
            val holdEndX = if (sx + 1f < screenW) sx + 1f else (sx - 1f).coerceAtLeast(0f)
            val hold = Path().apply { moveTo(sx, sy); lineTo(holdEndX, sy) }   // ⑥ 亚像素位移，防右边缘越界
            val drag = Path().apply { moveTo(holdEndX, sy); lineTo(ex, ey) }   // 起点与 hold 终点严格一致
            val s1 = GestureDescription.StrokeDescription(hold, 0L, holdMs, true)
            val s2 = s1.continueStroke(drag, 0L, dragMs, false)
            val g1 = GestureDescription.Builder().addStroke(s1).build()
            val g2 = GestureDescription.Builder().addStroke(s2).build()
            val gcb2 = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    trace(
                        "gesture completed path=trueDrag HOLD=$holdMs DRAG=$dragMs " +
                            "thread=${Thread.currentThread().name}"
                    )
                    cb.onGestureResult(GestureResult(true, GesturePath.TRUE_DRAG, "trueDrag completed"))
                }

                override fun onCancelled(g: GestureDescription?) {
                    // S3 -> L2：同帧自动重试一次 600ms 直线；legacy 的 onCancelled 不再回退（防递归）
                    trace("gesture CANCELLED trueDrag(stage2) -> L2 legacy retry=1/1", TraceLevel.CRITICAL)
                    legacy(sx, sy, ex, ey, GesturePath.LEGACY_AFTER_CANCEL, "after-cancel-stage2", cb)
                }
            }
            val gcb1 = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    try {
                        dispatchOnMain(g2, gcb2)
                    } catch (e: Throwable) {
                        trace(
                            "trueDrag stage2 EXCEPTION ${e.javaClass.simpleName}:${e.message} -> L1 legacy",
                            TraceLevel.CRITICAL
                        )
                        legacy(sx, sy, ex, ey, GesturePath.LEGACY_EXCEPTION, "exception-stage2:${e.message}", cb)
                    }
                }

                override fun onCancelled(g: GestureDescription?) {
                    trace("gesture CANCELLED trueDrag(stage1) -> L2 legacy retry=1/1", TraceLevel.CRITICAL)
                    legacy(sx, sy, ex, ey, GesturePath.LEGACY_AFTER_CANCEL, "after-cancel-stage1", cb)
                }
            }
            dispatchOnMain(g1, gcb1)
        } catch (e: Throwable) {
            // ⑤ L1：build() / dispatchGesture 抛异常立即回退
            trace("trueDrag EXCEPTION ${e.javaClass.simpleName}:${e.message} -> L1 legacy", TraceLevel.CRITICAL)
            legacy(sx, sy, ex, ey, GesturePath.LEGACY_EXCEPTION, "exception:${e.message}", cb)
        }
    }

    /**
     * 统一 legacy 提交口：600ms 直线，带 finalPath 标记；只递归一次，绝不无限重试。
     * 降级成功 ok 仍可为 true（动作确实执行了），但 path 必须是 LEGACY_*、
     * traceTag 带 degraded=true finalPath=...，禁止记为「真拖拽成功」。
     */
    private fun legacy(
        sx: Float, sy: Float, ex: Float, ey: Float,
        path: GesturePath, reason: String, cb: GestureResultListener
    ) {
        trace("DRAG fallback reason=$reason path=${path.name} -> legacy(${DRAG_DURATION_MS}ms)", TraceLevel.CRITICAL)
        dispatchSwipe(sx, sy, ex, ey, DRAG_DURATION_MS, GestureResultListener { r ->
            cb.onGestureResult(
                r.copy(
                    path = path,
                    traceTag = "${r.traceTag} | degraded=true finalPath=${path.name} reason=$reason"
                )
            )
        })
    }

    // ---------------- 指针遥控（鼠标模式） ----------------

    /**
     * 开关鼠标模式。显示 / 隐藏虚拟指针。
     * 「鼠标模式」标志位由 CommandDispatcher 写入 Prefs，此处只负责指针的显示 / 隐藏。
     * @return 开启时需要悬浮窗权限，权限缺失返回 false（调用方按 ERR:EXEC 回执）
     */
    fun setMouseMode(on: Boolean): Boolean {
        return if (on) {
            val ok = CursorPointer.show(this)
            if (ok) {
                Log.i(TAG, "鼠标模式已开启，虚拟指针就绪")
            } else {
                Log.w(TAG, "鼠标模式开启失败：缺少「显示在其他应用上层」权限")
            }
            ok
        } else {
            CursorPointer.hide()
            Log.i(TAG, "鼠标模式已关闭，虚拟指针已隐藏")
            true
        }
    }

    /** 鼠标模式是否处于激活状态（虚拟指针正在显示） */
    fun isMouseModeActive(): Boolean = CursorPointer.isShowing()

    /**
     * 指针按增量移动（手环 CURSOR_MOVE）。
     * CursorPointer.moveBy 内部 @Synchronized + 视图刷新已 post 到 main；此处随帧在保序
     * Executor 上依次叠加，不产生跨线程回调，增量帧不会被异步 ACK 重排。
     * @return 指针是否成功移动
     */
    fun moveCursor(bandDx: Float, bandDy: Float): Boolean {
        if (!CursorPointer.isShowing() && !CursorPointer.show(this)) {
            Log.w(TAG, "CURSOR_MOVE 被忽略：虚拟指针不可用（缺「显示在其他应用上层」权限）")
            return false
        }
        val gain = cursorGain()
        val p = CursorPointer.moveBy(bandDx * gain, bandDy * gain) ?: return false
        Log.d(TAG, "指针移动 手环($bandDx, $bandDy) x$gain -> (${p.x}, ${p.y})")
        return true
    }

    /**
     * 指针**绝对**定位（拖拽预览专用，CURSOR_MOVE 的 "n:" 形式）。
     *
     * ★ 与 performDragNormalized 走同一条 displaySnapshot + mapToPixel 路径，
     *   保证「预览时指针停的位置」与「真正拖拽的起点」严格一致 —— 否则预览会说谎。
     * ★ 指针不可用时只返回 false，不抛异常：预览是可选增强，缺悬浮窗权限时
     *   手环侧仍按原逻辑直接下发 DRAG，功能不受影响。
     *
     * @param nx 归一化横坐标 0~1（基准手机自然竖屏，按旋转换算）
     * @return 指针是否可用并已定位
     */
    fun warpCursorNormalized(nx: Float, ny: Float): Boolean {
        val s = displaySnapshot()
        val p = mapToPixel(nx, ny, s.w, s.h, s.rotation)
        if (!CursorPointer.isShowing()) {
            if (!CursorPointer.showAt(this, p.x, p.y)) {
                Log.w(TAG, "CURSOR_MOVE(n:) 被忽略：虚拟指针不可用（缺「显示在其他应用上层」权限）")
                return false
            }
            return true
        }
        CursorPointer.warpTo(p.x, p.y)
        return true
    }

    /** 在指针当前位置单击（鼠标模式下的手环点按）；结果走 listener，参数非法也须回传终态 */
    fun clickAtCursor(cb: GestureResultListener) {
        val p = CursorPointer.position()
        if (p == null) {
            Log.w(TAG, "鼠标模式单击失败：指针未显示")
            cb.onGestureResult(
                GestureResult(false, GesturePath.CLICK, "ARG_INVALID clickAtCursor pointer=null")
            )
            return
        }
        Log.i(TAG, "鼠标模式单击 @ (${p.x}, ${p.y})")
        performClick(p.x, p.y, cb)
    }

    /**
     * 坐标型点击 / 拖拽时把指针同步到落点。
     * CursorPointer.addView/removeView/warpTo 统一切回 main（B-4 分层），签名不变。
     */
    fun syncCursorTo(x: Float, y: Float) {
        main.post {
            if (CursorPointer.isShowing()) {
                CursorPointer.warpTo(x, y)
            }
        }
    }

    /**
     * 位移增益：把「手环手势区像素」等比映射到「手机屏幕像素」。
     * ★ 只用于鼠标模式 CURSOR_MOVE 增量帧；DRAG 起止点由 mapToPixel 直接换算，不经过此系数。
     */
    private fun cursorGain(): Float {
        val (w, _) = currentDisplaySize()
        return (w.toFloat() / Protocol.BAND_DESIGN_WIDTH).coerceIn(0.5f, 20f)
    }

    // ---------------- 系统导航 ----------------

    /** 返回 */
    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    /** 返回桌面 */
    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** 多任务（最近任务） */
    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /** 下拉通知栏 */
    fun performNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    /** 下拉快捷设置 */
    fun performQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    /** 锁屏（需要 Android 9.0 / API 28 及以上） */
    fun lockScreen(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }
        Log.w(TAG, "锁屏需要 Android 9.0 及以上，当前 API = ${Build.VERSION.SDK_INT}")
        return false
    }
}
