package com.marvis.bandremote.command

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.marvis.bandremote.protocol.Cmd
import com.marvis.bandremote.protocol.Protocol
import com.marvis.bandremote.service.GesturePath
import com.marvis.bandremote.service.GestureResult
import com.marvis.bandremote.service.GestureResultListener
import com.marvis.bandremote.service.RemoteAccessibilityService
import com.marvis.bandremote.transport.BandTransport
import com.marvis.bandremote.transport.BaseTransport
import com.marvis.bandremote.transport.LinkState
import com.marvis.bandremote.ui.CursorPointer
import com.marvis.bandremote.util.Prefs
import com.marvis.bandremote.util.TraceLevel
import com.marvis.bandremote.util.VolumeController
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ============================================================
 *  手环指令接收 / 分发模块
 * ============================================================
 *
 *  作为 BandTransport.Listener 挂在通道上：
 *    收到一帧 -> 解析 -> 路由到无障碍服务 / 音量控制 / 应用启动 -> 回 ACK
 *
 *  ★ 本轮改为非阻塞 ACK 模型：手势类指令「提交 -> 挂起 ACK -> onCompleted 发 OK /
 *    onCancelled·异常·2000ms 超时发 ERR:EXEC」；其余指令保持同步 ACK。
 *    ACK 帧内容与结果码表一字不变（BR1 协议冻结），唯一变化的是 ACK 发送时机。
 *
 *  所有需要系统能力的动作都做「服务未开启」兜底，避免指令丢失后无反馈。
 */
class CommandDispatcher(private val context: Context) : BandTransport.Listener {

    companion object {
        private const val TAG = "CommandDispatcher"

        /** 延迟 ACK 指令集合：仅手势注入类。NOTIFY_DISMISS/LOCK 属 performGlobalAction，不在此列 */
        private val GESTURE_CMDS = setOf(
            Cmd.SWIPE_UP, Cmd.SWIPE_DOWN, Cmd.SWIPE_LEFT, Cmd.SWIPE_RIGHT, Cmd.CLICK, Cmd.DRAG
        )

        /** 保持同步 ACK 的指令集合；与 GESTURE_CMDS 并列，二者之外即未知指令 */
        private val SYNC_CMDS = setOf(
            Cmd.BACK, Cmd.HOME, Cmd.RECENTS, Cmd.LOCK,
            Cmd.VOLUME_UP, Cmd.VOLUME_DOWN, Cmd.VOLUME_MUTE,
            Cmd.CURSOR_ON, Cmd.CURSOR_OFF, Cmd.APP_LAUNCH, Cmd.NOTIFY_DISMISS, Cmd.QUICK_SETTINGS
        )

        /** 手机端延迟 ACK 超时兜底。必须 < 手环 5000ms / 其余 3000ms（2000 < 3000 < 5000） */
        private const val ACK_TIMEOUT_MS = 2000L

        /**
         * CURSOR_ON 的「临时预览」ARG（向后兼容扩展，不新增指令字）。
         *   ARG = ""        用户手动开鼠标模式 → 持久化 prefs.mouseMode
         *   ARG = "preview" 拖拽预览临时显示 → **不写 prefs**，随后 CURSOR_OFF 只隐藏不留痕
         * ★ 旧 rpk 永远只发空 ARG，命中老路径，行为不变。
         */
        private const val CURSOR_ARG_PREVIEW = "preview"
    }

    /**
     * 挂起中的 ACK：一个 seq 一份。
     * settled / armed 只在 main 线程读写，普通 Boolean 足够（无需 AtomicBoolean）。
     * ★ 无 startedAt / 无预装 timeout（增量附录 §1.1 去掉冗余字段）；armAt 为
     *   dispatchGesture 真正提交时刻，仅用于 queueDelayMs 排队观测，不参与结算判定。
     */
    private class PendingAck(val seq: Int, val text: String, val cmd: String) {
        var settled = false
        var armed = false
        var armAt: Long = 0L
        var timeout: Runnable? = null
    }

    private val pendingAcks = ConcurrentHashMap<Int, PendingAck>()

    /** 状态回调（悬浮窗 / Activity 注册以刷新 UI） */
    interface StatusCallback {
        fun onLinkState(state: LinkState, detail: String)
        fun onCommand(cmdText: String, ok: Boolean)
    }

    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(context)

    /**
     * 当前指针是不是「拖拽预览」临时显示出来的（不是用户手动开的鼠标模式）。
     * ★ 用途：CURSOR_OFF 时决定要不要写 prefs.mouseMode —— 预览结束不该改动用户设置。
     * ★ 只在 main 线程读写（runSyncAction 与 ACK 同在 main），普通 Boolean 足够。
     */
    private var previewCursor = false

    /** 预览开始前是否已有用户开启的持久鼠标指针（CURSOR_OFF 时决定是否保留显示） */
    private var previewKeepVisibleOnOff = false

    /** 支持多个订阅者（Activity / 悬浮窗）同时监听状态 */
    private val callbacks = CopyOnWriteArrayList<StatusCallback>()

    fun addStatusCallback(cb: StatusCallback) {
        if (!callbacks.contains(cb)) {
            callbacks.add(cb)
        }
    }

    fun removeStatusCallback(cb: StatusCallback) {
        callbacks.remove(cb)
    }

    @Volatile
    private var transport: BandTransport? = null

    /** 最近一次指令（供 UI 显示） */
    @Volatile
    var lastCommandText: String = "-"
        private set

    fun bindTransport(t: BandTransport) {
        this.transport = t
        // 切换通道时清空挂起项并撤销各自 timeout，防止 switchTransport 后旧 seq 悬空（B-1 自检点）
        main.post {
            pendingAcks.values.forEach { p -> p.timeout?.let { main.removeCallbacks(it) } }
            pendingAcks.clear()
        }
    }

    // ---------------- BandTransport.Listener ----------------

    override fun onStateChanged(state: LinkState, detail: String) {
        main.post {
            if (state == LinkState.DISCONNECTED && previewCursor) {
                previewCursor = false
                if (!previewKeepVisibleOnOff) {
                    RemoteAccessibilityService.instance?.setMouseMode(false)
                }
                previewKeepVisibleOnOff = false
            }
            callbacks.forEach { it.onLinkState(state, detail) }
        }
    }

    override fun onFrame(frame: Protocol.Frame) {
        when (frame.cmd) {
            Cmd.ACK, Cmd.PONG -> {
                // 回执 / 心跳应答：仅记录（重复 ACK 帧在此被静默丢弃，不结算、不改状态）
                Log.d(TAG, "recv ${frame.cmd} seq=${frame.seq} arg=${frame.arg}")
            }
            Cmd.PING -> {
                // 手环心跳，回复 PONG 维持链路。
                // 协议要求：BR1|PONG|<与 PING 相同的 SEQ>|<空 ARG>（见 docs/PROTOCOL.md 2.6 / 3.2）。
                // 不能走 transport.send()——它会自增一个新的 SEQ，并把原 SEQ 当成 ARG 塞进帧里，
                // 导致对端按 SEQ 配对时永远匹配不上。故与 ack() 一样直接走 sendRaw。
                val t = transport ?: return
                (t as? BaseTransport)?.sendRaw(Protocol.encode(Cmd.PONG, frame.seq, ""))
            }
            else -> execute(frame)
        }
    }

    // ---------------- 指令执行 ----------------

    /**
     * 路由判定 / 参数解析 / trace 在调用线程（互联通道为 band-rx 后台线程），
     * 实际动作（dispatchGesture / CursorPointer / performGlobalAction / startActivity / ack）
     * 统一切回 main，与 v0.3.0 一致，零线程回归。
     */
    private fun execute(frame: Protocol.Frame) {
        val text = frame.text
        lastCommandText = text
        Log.i(TAG, "执行指令 $text (${frame.cmd}) arg=${frame.arg}")

        val svc = RemoteAccessibilityService.instance
        // ★ ⑤ trace 分级：CURSOR_MOVE 高频帧降为 PERIODIC（每 10 次留痕），其余 CRITICAL 100% 留痕
        prefs.traceA11y(
            "exec $text svc=${if (svc == null) "null" else RemoteAccessibilityService.instanceTag()}",
            if (frame.cmd == Cmd.CURSOR_MOVE) TraceLevel.PERIODIC else TraceLevel.CRITICAL
        )
        if (svc == null) {
            ackSync(frame.seq, "ERR:NO_A11Y", text, false)
            return
        }

        // ★★ 显式跳过：CURSOR_MOVE 保持 v0.3.0「不逐帧回 ACK、仅失败回 ERR:EXEC、无 postResult」。
        //    放在手势 / 同步分支之前，完全不创建 PendingAck、不注册超时、不经过回调契约。
        if (frame.cmd == Cmd.CURSOR_MOVE) {
            main.post {
                val ok = handleCursorMove(svc, frame.arg)
                if (!ok) ack(frame.seq, "ERR:EXEC")
            }
            return
        }

        // ★ 实施必检点 1：未知指令作为独立分支，单独 ackSync 后 return，
        //   绝不落入 runSyncAction 的 else 再叠加一次统一 ackSync（防「一 seq 两 ACK」）。
        if (frame.cmd !in GESTURE_CMDS && frame.cmd !in SYNC_CMDS) {
            Log.w(TAG, "未知指令：${frame.cmd}")
            ackSync(frame.seq, "ERR:UNKNOWN", text, false)
            return
        }

        if (frame.cmd in GESTURE_CMDS) {
            submitGesture(frame, svc)          // 挂起 ACK，等回调 / 超时
        } else {
            // 同步动作 + 同步 ACK 打包进同一个 main Runnable
            main.post {
                val ok = runSyncAction(frame, svc)
                ack(frame.seq, if (ok) "OK" else "ERR:EXEC")
                postResult(text, ok)
            }
        }
    }

    /**
     * 延迟 ACK 提交口。
     * ★ 增量附录 §1.2：armTimeout(seq) 与 performXxx 打包进**同一个 main Runnable**，
     *   计时起点紧邻 dispatchGesture 真正提交，rx→main 批帧排队不再被算进 2s
     *   （原在 rx 线程预装 postDelayed 会在手势尚未注入时先发 ERR:EXEC，制造新假阴性）。
     */
    private fun submitGesture(frame: Protocol.Frame, svc: RemoteAccessibilityService) {
        val seq = frame.seq
        pendingAcks[seq] = PendingAck(seq, frame.text, frame.cmd)

        val listener = GestureResultListener { result ->
            // 执行层已保证终态恰好一次；统一切回 main，防 ROM 回调线程差异
            main.post {
                prefs.traceA11y(
                    "gesture ${frame.cmd} path=${result.path} degraded=${result.degraded} ${result.traceTag}",
                    TraceLevel.CRITICAL
                )
                settle(seq, if (result.ok) "OK" else "ERR:EXEC", result.ok, result.traceTag)
            }
        }

        main.post {
            armTimeout(seq)
            when (frame.cmd) {
                Cmd.CLICK -> handleClick(svc, frame.arg, listener)
                Cmd.DRAG -> handleDrag(svc, frame.arg, listener)
                else -> {
                    val dir = when (frame.cmd) {
                        Cmd.SWIPE_UP -> RemoteAccessibilityService.SwipeDirection.UP
                        Cmd.SWIPE_DOWN -> RemoteAccessibilityService.SwipeDirection.DOWN
                        Cmd.SWIPE_LEFT -> RemoteAccessibilityService.SwipeDirection.LEFT
                        else -> RemoteAccessibilityService.SwipeDirection.RIGHT
                    }
                    svc.performSwipe(dir, 240L, listener)
                }
            }
        }
    }

    /** 仅 main 线程调用；p.armed 幂等防重复 postDelayed */
    private fun armTimeout(seq: Int) {
        val p = pendingAcks[seq] ?: return
        if (p.armed) return
        p.armed = true
        p.armAt = SystemClock.uptimeMillis()          // dispatchGesture 提交时刻
        val t = Runnable {
            // ★ 超时语义 = 未确认（屏幕可能已执行），与 gesture CANCELLED（真失败）严格二分
            settle(
                seq, "ERR:EXEC", false,
                "GESTURE_TIMEOUT_UNCONFIRMED seq=$seq cmd=${p.cmd} ${ACK_TIMEOUT_MS}ms 无回调（屏幕可能已执行）-> ACK ERR:EXEC"
            )
        }
        p.timeout = t
        main.postDelayed(t, ACK_TIMEOUT_MS)
    }

    /**
     * 幂等收敛：onCompleted / onCancelled / 2000ms 超时任一先到即锁定结果，后到者一律忽略。
     * 全链路唯一结算点 —— 一个 seq 只发一帧 ACK。
     */
    private fun settle(seq: Int, result: String, ok: Boolean, traceTag: String) {
        val p = pendingAcks[seq] ?: return          // ① 已结算/已移除：晚到者直接丢弃，不补发第二帧
        if (p.settled) return                        // ② 幂等标志：先到者锁定结果
        p.settled = true                             // ③ 只在 main 线程读写，普通 Boolean 足够
        p.timeout?.let { main.removeCallbacks(it) }  // ④ 撤销尚未触发的超时定时器
        pendingAcks.remove(seq)                      // ⑤ 移除挂起项，后续回调无对象可结算

        // ⑤ 可观测（A.10 #16 / 附录 §1.6）：uptimeMillis 全链路 CRITICAL 100% 留痕，绝不采样。
        //    queueDelayMs 用实测分布替代猜 main 拥塞上界；本轮只观测，不据此改超时值。
        val ackAt = SystemClock.uptimeMillis()
        val elapsedMs = ackAt - p.armAt
        val queueDelayMs = elapsedMs - ACK_TIMEOUT_MS
        prefs.traceA11y(
            "ACK_SETTLE seq=$seq armAt=${p.armAt} ackAt=$ackAt elapsedMs=$elapsedMs queueDelayMs=$queueDelayMs uptimeMillis result=$result",
            TraceLevel.CRITICAL
        )

        // ★ 实施必检点（附录 §2.1）：判断已由归档的 "ACK_TIMEOUT" 同步升级为匹配新标签，
        //   否则超时 trace 会漏写。结果码仍 ERR:EXEC，不新增结果码、不给 TIMEOUT 上线。
        if (traceTag.contains("GESTURE_TIMEOUT_UNCONFIRMED")) {
            prefs.traceA11y(traceTag, TraceLevel.CRITICAL)
        }

        ack(seq, result)                             // ⑥ 全链路唯一一次 ACK 发送
        postResult(p.text, ok)
    }

    /** 同步 ACK 路径（svc==null / 未知指令 / CURSOR_MOVE 之外的非手势指令） */
    private fun ackSync(seq: Int, result: String, text: String, ok: Boolean) {
        main.post { ack(seq, result); postResult(text, ok) }
    }

    /** 同步动作分支，保持 v0.3.0 语义，返回 Boolean（不是手势，无回调）。else 绝不回 ACK。 */
    private fun runSyncAction(frame: Protocol.Frame, svc: RemoteAccessibilityService): Boolean =
        when (frame.cmd) {
            Cmd.BACK -> svc.performBack()
            Cmd.HOME -> svc.performHome()
            Cmd.RECENTS -> svc.performRecents()
            Cmd.LOCK -> svc.lockScreen()
            Cmd.VOLUME_UP -> VolumeController.volumeUp(context)
            Cmd.VOLUME_DOWN -> VolumeController.volumeDown(context)
            Cmd.VOLUME_MUTE -> VolumeController.toggleMute(context)
            Cmd.CURSOR_ON -> handleCursorOn(svc, frame.arg)
            Cmd.CURSOR_OFF -> handleCursorOff(svc)
            Cmd.APP_LAUNCH -> launchApp(frame.arg)
            Cmd.NOTIFY_DISMISS -> svc.performNotifications()  // = GLOBAL_ACTION_NOTIFICATIONS，非手势
            Cmd.QUICK_SETTINGS -> svc.performQuickSettings()  // = GLOBAL_ACTION_QUICK_SETTINGS，非手势
            // 未知指令已在 execute() 独立分支处理；此处只返回 false，绝不 ack（防双 ACK）
            else -> false
        }

    /**
     * 打开虚拟指针。
     *   ARG = ""        用户手动开鼠标模式 → 写 prefs.mouseMode（v0.3.0 语义不变）
     *   ARG = "preview" 拖拽预览临时显示 → **不写 prefs**
     */
    private fun handleCursorOn(svc: RemoteAccessibilityService, arg: String?): Boolean {
        val preview = arg?.trim().equals(CURSOR_ARG_PREVIEW, ignoreCase = true)
        if (preview) {
            if (!CursorPointer.canDraw(svc)) {
                return false
            }
            previewCursor = true
            previewKeepVisibleOnOff = prefs.mouseMode && svc.isMouseModeActive()
            // 若原本未显示指针，等待紧随其后的 CURSOR_MOVE n: 通过 showAt 首帧直落起点，消除屏幕中心闪跳
            return true
        }
        previewCursor = false
        previewKeepVisibleOnOff = false
        prefs.mouseMode = true
        return svc.setMouseMode(true)
    }

    /**
     * 关闭虚拟指针。
     * ★ 预览态只隐藏、不写 prefs —— 若进入预览前用户已开启鼠标模式，收尾时保留其原有指针显示。
     */
    private fun handleCursorOff(svc: RemoteAccessibilityService): Boolean {
        if (previewCursor) {
            val keep = previewKeepVisibleOnOff
            previewCursor = false
            previewKeepVisibleOnOff = false
            if (keep) {
                Log.d(TAG, "CURSOR_OFF 收尾拖拽预览：保持原有鼠标指针显示，不改 prefs.mouseMode")
                return true
            }
            Log.d(TAG, "CURSOR_OFF 收尾拖拽预览：只隐藏指针，不改 prefs.mouseMode")
            return svc.setMouseMode(false)
        }
        prefs.mouseMode = false
        return svc.setMouseMode(false)
    }

    /**
     * 指针移动。ARG 两种形式（向后兼容扩展，不新增指令字）：
     *   "dx,dy"        相对上一次上报的增量（手环手势区像素，可负）—— v0.3.0 语义，鼠标模式用
     *   "n:<nx>,<ny>"  归一化绝对坐标（0~1）—— 拖拽预览用，与 DRAG 同一换算口径
     * 签名不变，仍返 Boolean（CURSOR_MOVE 特例的失败判定）。
     */
    private fun handleCursorMove(svc: RemoteAccessibilityService, arg: String): Boolean {
        val raw = arg.trim()
        if (raw.startsWith(Protocol.NORMALIZED_PREFIX, ignoreCase = true)) {
            val pt = Protocol.decodePointArg(raw)
            if (pt == null || !pt.normalized) {
                Log.w(TAG, "CURSOR_MOVE 归一化坐标非法（应为 n:nx,ny，各分量 0~1）：$arg")
                return false
            }
            return svc.warpCursorNormalized(pt.x, pt.y)
        }
        val delta = Protocol.decodeDeltaArg(arg)
        if (delta == null) {
            Log.w(TAG, "CURSOR_MOVE 位移参数非法（应为 dx,dy，非零且不超单帧上限）：$arg")
            return false
        }
        return svc.moveCursor(delta.dx, delta.dy)
    }

    /**
     * 点击：ARG 支持三种写法（见 docs/PROTOCOL.md 2.4 / 2.7）
     *   ""             空参 —— 鼠标模式：在虚拟指针当前位置单击
     *   "n:<nx>,<ny>"  归一化坐标（0~1）
     *   "<x>,<y>"      历史绝对坐标（物理像素），保持向后兼容。
     * ★ Boolean -> Unit + listener；参数非法必须回传终态，否则该 seq 只能等 2s 超时。
     */
    private fun handleClick(svc: RemoteAccessibilityService, arg: String, cb: GestureResultListener) {
        if (arg.isBlank()) {
            svc.clickAtCursor(cb)
            return
        }
        val point = Protocol.decodePointArg(arg)
        if (point == null) {
            Log.w(TAG, "CLICK 坐标参数非法（应为 n:nx,ny 或 x,y）：$arg")
            cb.onGestureResult(
                GestureResult(false, GesturePath.CLICK, "ARG_INVALID CLICK $arg -> ERR:EXEC")
            )
            return
        }
        if (point.normalized) {
            svc.performClickNormalized(point.x, point.y, cb)
        } else {
            // 绝对坐标点击时同步指针位置，保持「指针所见即点击处」
            svc.syncCursorTo(point.x, point.y)
            svc.performClick(point.x, point.y, cb)
        }
    }

    /** 拖拽：ARG = "n:x1,y1,x2,y2"（归一化起止点）。参数非法同样立即回终态。 */
    private fun handleDrag(svc: RemoteAccessibilityService, arg: String, cb: GestureResultListener) {
        val d = Protocol.decodeDragArg(arg)
        if (d == null) {
            Log.w(TAG, "DRAG 参数非法（应为 n:x1,y1,x2,y2）：$arg")
            // path 仅作占位：未进入任何执行路径，ok=false，不参与真拖拽 / 降级统计
            cb.onGestureResult(
                GestureResult(false, GesturePath.SWIPE, "ARG_INVALID DRAG $arg -> ERR:EXEC")
            )
            return
        }
        svc.performDragNormalized(d.x1, d.y1, d.x2, d.y2, cb)
    }

    /**
     * 启动自定义快捷应用（代码不动，只纳入回归验收：验证任意非预置包名能启动）
     */
    private fun launchApp(pkg: String): Boolean {
        if (pkg.isBlank()) {
            return false
        }
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                Log.w(TAG, "未找到可启动的包：$pkg")
                false
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "启动应用失败：$pkg", e)
            false
        }
    }

    // ---------------- 回执 ----------------

    private fun ack(seq: Int, result: String) {
        // 通过 Protocol.encode 走通道原始发送（ACK 是协议级回执）
        val t = transport ?: return
        val raw = Protocol.encode(Cmd.ACK, seq, result)
        // 借助 sendRaw 通道能力：这里复用 send 的序号机制会污染序号，故直接调用 sendRaw
        (t as? BaseTransport)?.sendRaw(raw)
    }

    private fun postResult(text: String, ok: Boolean) {
        main.post { callbacks.forEach { it.onCommand(text, ok) } }
    }
}
