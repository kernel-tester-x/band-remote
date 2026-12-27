package com.marvis.bandremote.util

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 追踪分级：
 * - CRITICAL：错误 / 状态变更 / 失败 / 手势终态 / 超时 / ACK 结算，100% 留痕、绝不采样、立即 commit。
 * - PERIODIC：仅周期性高频事件（CURSOR_MOVE exec / PROBE）降频，不覆盖 linkDetail。
 */
enum class TraceLevel { CRITICAL, PERIODIC }

/**
 * 轻量配置存储（SharedPreferences 封装）
 */
class Prefs(context: Context) {

    companion object {
        private const val SP_NAME = "band_remote_prefs"

        private const val KEY_MOUSE_MODE = "mouse_mode"
        private const val KEY_SHORTCUT_PKG = "shortcut_package"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_TRANSPORT = "transport_mode"
        private const val KEY_FLOAT_WINDOW = "float_window"
        private const val KEY_A11Y_TRACE = "a11y_trace"
        private const val KEY_LINK_TRACE = "link_trace"
        private const val KEY_LINK_DETAIL = "link_detail"

        /** ② P1 拖拽模式开关：仅手机端本地配置，不进协议。默认 legacy（与 v0.3.0 行为一致） */
        private const val KEY_DRAG_MODE = "drag_mode"
        const val DRAG_MODE_LEGACY = "legacy"
        const val DRAG_MODE_TRUE_DRAG = "trueDrag"

        /** 通道模式常量 */
        const val TRANSPORT_MOCK = "mock"
        const val TRANSPORT_BLE = "ble"
        const val TRANSPORT_INTERCONNECT = "interconnect"

        /**
         * SimpleDateFormat 非线程安全 —— 每线程一份静态复用（main / band-rx / SDK 回调线程各自独立，
         * 无锁竞争）。避免 v0.3.0 每次 trace 都 new 一个 SDF。
         */
        private val TS = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        }
        private fun ts(): String = TS.get()!!.format(Date())

        /**
         * ⑤ 单一后台写线程：把「读-改-写」复合操作全部收敛到该线程，消除跨线程丢记录 / 乱序，
         * 同时把 SharedPreferences 写盘移出主线程。进程级唯一（companion），daemon 不阻塞退出。
         */
        private val traceWriter: ExecutorService = Executors.newSingleThreadExecutor {
            Thread(it, "band-trace").apply { isDaemon = true }
        }

        /** PERIODIC 降频计数：第 1 次与每 10 次留 1 条（仅 traceA11y 的高频 exec 使用） */
        private val periodicCounter = AtomicLong(0)
    }

    private val sp = context.applicationContext
        .getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    /** 鼠标（指针）模式开关 */
    var mouseMode: Boolean
        get() = sp.getBoolean(KEY_MOUSE_MODE, false)
        set(value) = sp.edit().putBoolean(KEY_MOUSE_MODE, value).apply()

    /** 自定义快捷启动应用包名 */
    var shortcutPackage: String
        get() = sp.getString(KEY_SHORTCUT_PKG, "") ?: ""
        set(value) = sp.edit().putString(KEY_SHORTCUT_PKG, value).apply()

    /** 开机自启动 */
    var autoStart: Boolean
        get() = sp.getBoolean(KEY_AUTO_START, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_START, value).apply()

    /** 传输通道模式：mock / ble / interconnect */
    var transportMode: String
        // ★ 默认改为小米互联：这是手环 9 上唯一可用的通道。
        //   注意：SDK（xms-wearable-lib_1.4_release.aar）不随本仓库分发，
        //   需按 README 说明自行从官方 CDN 下载后放入 android-app/app/libs/；
        //   找不到 SDK 时 InterconnectTransport 会自动降级提示。
        get() = sp.getString(KEY_TRANSPORT, TRANSPORT_INTERCONNECT) ?: TRANSPORT_INTERCONNECT
        set(value) = sp.edit().putString(KEY_TRANSPORT, value).apply()

    /** 是否展示悬浮窗状态提示 */
    var floatingWindow: Boolean
        get() = sp.getBoolean(KEY_FLOAT_WINDOW, true)
        set(value) = sp.edit().putBoolean(KEY_FLOAT_WINDOW, value).apply()

    /** ② P1 模式开关：本地配置，不进协议。默认 legacy（保证装机后 DRAG 行为与 v0.3.0 一致） */
    var dragMode: String
        get() = sp.getString(KEY_DRAG_MODE, DRAG_MODE_LEGACY) ?: DRAG_MODE_LEGACY
        set(value) = sp.edit().putString(KEY_DRAG_MODE, value).apply()

    /** 无障碍服务事件追踪（诊断用，仅保留最近 12 条） */
    var a11yTrace: String
        get() = sp.getString(KEY_A11Y_TRACE, "") ?: ""
        set(value) = sp.edit().putString(KEY_A11Y_TRACE, value).apply()

    /**
     * 链路状态追踪（诊断用，仅保留最近 60 条）。
     *
     * 为什么需要它：本机 logcat 读不到，且界面只显示"未连接"这类笼统状态，
     * 无法区分是「没发现节点 / 权限被拒 / 监听注册失败」等哪一种；
     * 落盘后可经 adb `run-as com.marvis.bandremote cat` 直接读出确切原因。
     */
    var linkTrace: String
        get() = sp.getString(KEY_LINK_TRACE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LINK_TRACE, value).apply()

    /** 最近一次链路状态说明（界面直接展示，便于真机自查） */
    var linkDetail: String
        get() = sp.getString(KEY_LINK_DETAIL, "") ?: ""
        set(value) = sp.edit().putString(KEY_LINK_DETAIL, value).apply()

    /**
     * 追加一条无障碍事件记录。
     * CRITICAL 100% 留痕、绝不采样；PERIODIC 每 10 次留 1 条（高频 CURSOR_MOVE exec）。
     * 所有现有 traceA11y(event) 调用点经默认参数保持向后兼容。
     */
    fun traceA11y(event: String, level: TraceLevel = TraceLevel.CRITICAL) {
        if (level == TraceLevel.PERIODIC && !periodicPass()) return
        val line = ts() + " " + event
        traceWriter.execute { append(KEY_A11Y_TRACE, 12, line, level, null) }
    }

    /**
     * 追加一条链路记录。
     * PERIODIC（PROBE）已由调用侧 probeCount 采样，故此处不再二次降频，但**不更新 linkDetail**，
     * 保证 MainActivity「失败原因直显」不被周期探活冲掉。
     * CRITICAL（状态变更 / SEND_FAIL / TASK_TIMEOUT / WEARAPP / NODES）同步更新 linkDetail。
     */
    fun traceLink(event: String, level: TraceLevel = TraceLevel.CRITICAL) {
        val line = ts() + " " + event
        traceWriter.execute { append(KEY_LINK_TRACE, 60, line, level, event) }
    }

    private fun periodicPass(): Boolean {
        val n = periodicCounter.incrementAndGet()
        return n == 1L || n % 10L == 0L
    }

    /** 只在 traceWriter 单线程内执行：读-改-写 + 写盘，无竞态、无乱序 */
    private fun append(key: String, max: Int, line: String, level: TraceLevel, detailEvent: String?) {
        try {
            val lines = (sp.getString(key, "") ?: "").split("\n").filter { it.isNotBlank() }
            val next = (lines + line).takeLast(max).joinToString("\n")
            val editor = sp.edit().putString(key, next)
            // linkDetail 收敛：仅 CRITICAL 更新，PERIODIC 不覆盖
            if (level == TraceLevel.CRITICAL && detailEvent != null) {
                editor.putString(KEY_LINK_DETAIL, detailEvent)
            }
            // CRITICAL 立即 commit（进程被杀前不丢）；PERIODIC 批量 apply
            if (level == TraceLevel.CRITICAL) editor.commit() else editor.apply()
        } catch (e: Throwable) {
            android.util.Log.w("Prefs", "trace 写入失败：" + e.message)
        }
    }
}
