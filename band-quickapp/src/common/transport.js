/**
 * ============================================================
 *  互联通道封装（手环端 · 可替换）
 * ============================================================
 *
 *  职责：
 *    1. 通过 @system.interconnect（小米互联蓝牙通道）与手机端 App 建立连接；
 *    2. 向上层提供与具体通道无关的 send(cmd, arg) / onMessage(cb) 接口；
 *    3. 当 interconnect 不可用（模拟器 / SDK 未提供 / 未配对 / 未登录小米账号）时，
 *       自动降级为「本地模拟通道」，保证工程在任意环境下都能跑通交互逻辑。
 *
 *  ★ 可替换点 ★
 *    - 若你的 Vela SDK 版本 interconnect API 名称不同（如 connect/send/onMessage 等），
 *      只需修改本文件中标注 [ADAPTER] 的一处即可，上层协议与页面代码无需改动。
 *    - 通道唯一为 @system.interconnect（手环 9 不支持 BLE / system.fetch / system.request）；
 *      未来若需替换通道，在 [ADAPTER] 标记处替换实现并保持同样接口即可。
 */

import protocol from './protocol'
import logger from './logger'

// ------------------------------------------------------------------
// 通道状态枚举
// ------------------------------------------------------------------
export const STATE = {
  DISCONNECTED: 0,  // 未连接
  CONNECTING: 1,    // 连接中
  CONNECTED: 2      // 已连接
}

// ------------------------------------------------------------------
// 恢复状态机 / ACK 超时参数（v0.3.1 本地优化）
// ------------------------------------------------------------------
const COOLDOWN_MS = 3000
const PROBE_INTERVAL_MS = 3000
const PROBE_MAX = 20
const RETRY_INTERVAL_MS = 3000
const AUTO_RETRY_MAX = 5
const NO_PONG_ESCALATE = 3          // 连续 3 次（≈9s）无 PONG 才升级重建
const KEEPALIVE_INTERVAL_MS = 10000
const HEARTBEAT_INTERVAL_MS = 20000
export const ACK_TIMEOUT_MS_DEFAULT = 3000
export const ACK_TIMEOUT_MS_GESTURE = 5000
// ★ 仅 6 个手势指令字走延迟 ACK；不含 CURSOR_MOVE（该指令不逐帧回 ACK、不登记 pending）
export const GESTURE_LONG_ACK = {
  CLICK: 1, DRAG: 1,
  SWIPE_UP: 1, SWIPE_DOWN: 1, SWIPE_LEFT: 1, SWIPE_RIGHT: 1
}

/** 按指令字解析 ACK 超时：显式 timeoutMs 优先，其次手势白名单，其余取默认值 */
function resolveAckTimeout(cmd, timeoutMs) {
  if (typeof timeoutMs === 'number' && timeoutMs > 0) {
    return timeoutMs
  }
  return GESTURE_LONG_ACK[cmd] ? ACK_TIMEOUT_MS_GESTURE : ACK_TIMEOUT_MS_DEFAULT
}

/**
 * ★ 构建标识，会显示在手环连接页上。
 *   用途：排查时一眼确认「手上装的到底是哪一版」——此前反复出现
 *   "我改了但用户装的还是旧版"的错位，白跑很多轮。改这里必须同步 +1。
 */
export const BUILD_TAG = 'v0.3.1'

/**
 * 本版包含的能力清单（同样显示在页面上，便于核对）。
 */
export const BUILD_FEATURES = [
  'require 加载系统模块',
  'init 后立即探活（不等 onopen）',
  'data 用 {frame} 对象包装（对齐 bandqq）',
  'conn 能力 dump（判断实例是否有效）',
  '发送失败参数全 dump'
]

/** 把回调参数原样转成可读字符串（不猜结构，便于在页面上直接看） */
function dumpArgs(args) {
  return (args || []).map((a) => {
    if (a === null) return 'null'
    if (a === undefined) return 'undefined'
    if (typeof a === 'object') {
      try {
        return JSON.stringify(a)
      } catch (e) {
        return String(a)
      }
    }
    return String(a)
  }).join(' | ')
}

// ★★ 互联模块句柄。
//   bandqq（同为小米手环9 + AstroBox + 蓝牙互联，已验证可行）在 api.js 里明确注释：
//   「使用 Vela 快应用支持的 require() 方式加载系统模块」。
//   我们此前改成「页面 import 后注入」，但 import 拿到的是默认导出包装对象，
//   require 拿到的是模块本体，两者 instance() 的行为可能不同 ——
//   这正是手环端"能建实例却发送失败、始终未连接"的最大可疑点。
//   故恢复以 require 为主，页面注入仅作兜底。
let interconnect = null
let systemInterconnect = null

/**
 * 页面注入的互联模块（兜底路径，正常应走 resolveInterconnect 的 require）
 */
export function setInterconnectModule(mod) {
  if (mod) {
    interconnect = mod
    logger.log('互联模块已由页面注入（兜底）')
  }
}

/**
 * 解析互联模块：优先 require（与 bandqq 一致），失败再退回页面注入。
 */
function resolveInterconnect() {
  if (systemInterconnect) {
    return systemInterconnect
  }
  try {
    systemInterconnect = require('@system.interconnect')
    if (systemInterconnect) {
      logger.log('互联模块：require 获取成功')
      return systemInterconnect
    }
  } catch (e) {
    logger.warn('require @system.interconnect 失败', e)
  }
  if (interconnect) {
    logger.log('互联模块：回退用页面注入的对象')
    return interconnect
  }
  return null
}

class Transport {
  constructor() {
    this.state = STATE.DISCONNECTED
    this.mock = false                 // 是否处于本地模拟模式
    this.inited = false               // 是否已完成初始化（保证 init 幂等）
    this.conn = null                  // 小米互联连接实例（instance() 返回值）
    this.seq = 0                      // 指令自增序号
    this.listeners = []               // 状态变化监听
    this.messageHandlers = []         // 收到手机端下发消息的监听
    // seq -> { cb, timeoutMs, timer }，等待 ACK（⑥ 预留结构；本轮调用点不传 cb，pending 恒空）
    this.pending = {}
    this.heartbeatTimer = null
    // v0.3.1 ⑤ 恢复状态机：三类定时器 + 去重 / 冷却 / 计数
    this.probeTimer = null
    this.autoRetryTimer = null
    this.keepAliveTimer = null
    this._recovering = false
    this.lastLostAt = 0
    this._failCount = 0
    this.phase = 'idle'               // idle|connecting|recovering|connected|mock
    this.probeCount = 0
    this.retryCount = 0
    this.noPongCount = 0
    this._connGen = 0
    this._diagTimer = null
    this._legacyMsgBound = false
    this._keepAliveTicks = 0
    // ② P4：连接收敛点之后的同步钩子
    this.postConnectHooks = []
    this.lastError = ''
    // ★ 诊断信息：手环端日志在本机完全读不到，只能把这些值渲染到页面上给人看。
    this.diag = {
      ready: '',      // getReadyState 返回的状态
      apkStatus: '',  // getApkStatus()：手机端 App 状态
      code: '',       // diagnosis() 返回码：0=OK / 204=超时 / 1001=对端未安装
      msg: '',        // 最近一次诊断/错误的文字
      capability: ''  // conn 实例上的可用方法列表（判断 instance() 是否有效）
    }
  }

  // ---------------- 对外：状态 ----------------

  getState() {
    return this.state
  }

  /**
   * 状态文本，页面直接展示
   */
  getStateText() {
    if (this.mock) {
      return '本地模拟'
    }
    switch (this.state) {
      case STATE.CONNECTED: return '已连接'
      case STATE.CONNECTING: return '连接中'
      default: return '未连接'
    }
  }

  /**
   * 是否可真实下发（未连接时为 false，页面可提示用户）
   */
  isOnline() {
    return this.state === STATE.CONNECTED
  }

  /**
   * 注册状态变化监听，返回一个「注销函数」。
   * ★ 页面 onDestroy 必须调用它：transport 是单例，页面反复进出时旧回调会
   *   一直留在数组里，既泄漏内存，也会在页面销毁后继续写页面 data。
   */
  onStateChange(cb) {
    if (typeof cb !== 'function') {
      return () => {}
    }
    this.listeners.push(cb)
    return () => this.offStateChange(cb)
  }

  offStateChange(cb) {
    const i = this.listeners.indexOf(cb)
    if (i >= 0) {
      this.listeners.splice(i, 1)
    }
  }

  /** 注册消息监听，返回注销函数（用法同 onStateChange） */
  onMessage(cb) {
    if (typeof cb !== 'function') {
      return () => {}
    }
    this.messageHandlers.push(cb)
    return () => this.offMessage(cb)
  }

  offMessage(cb) {
    const i = this.messageHandlers.indexOf(cb)
    if (i >= 0) {
      this.messageHandlers.splice(i, 1)
    }
  }

  /**
   * ② P4：注册「连接收敛点之后」的同步钩子，返回注销函数。
   * ★ 注册时若已 CONNECTED 立即回调一次（单例在 index 页已建连、进 remote 页不会再触发 markConnected）。
   */
  onConnected(cb) {
    if (typeof cb !== 'function') {
      return () => {}
    }
    this.postConnectHooks.push(cb)
    if (this.state === STATE.CONNECTED) {
      try {
        cb()
      } catch (e) {
        logger.error('连接后钩子异常', e)
      }
    }
    return () => {
      const i = this.postConnectHooks.indexOf(cb)
      if (i >= 0) {
        this.postConnectHooks.splice(i, 1)
      }
    }
  }

  flushPostConnect() {
    this.postConnectHooks.forEach((cb) => {
      try {
        cb()
      } catch (e) {
        logger.error('连接后钩子异常', e)
      }
    })
  }

  emitState() {
    const text = this.getStateText()
    this.listeners.forEach((cb) => {
      try {
        cb(this.state, text, this.mock)
      } catch (e) {
        logger.error('状态监听回调异常', e)
      }
    })
  }

  // ---------------- 对外：初始化 / 释放 ----------------

  /**
   * 初始化通道。失败自动降级模拟。
   * 幂等：重复调用不会重复注册（页面切换可能多次触发）
   */
  init() {
    if (this.inited) {
      logger.log('通道已初始化，跳过重复 init')
      return
    }

    // ★ 优先 require（与 bandqq 一致），失败再退回页面 import 注入的对象
    const mod = resolveInterconnect()
    if (!mod) {
      // ★ 注意：这里刻意【不】置 inited —— 模块没到位时允许后续页面再次重试
      this.enterMock('interconnect 模块不可用')
      return
    }
    this.inited = true
    this.state = STATE.CONNECTING
    this.emitState()

    try {
      // ★ 官方 API（以官方互联 demo 的 index.ux 为基准）：
      //   interconnect.instance() 无参数，返回连接实例 conn；
      //   conn 上挂 onmessage / onopen / onclose / onerror；
      //   用 conn.send({ data }) 下发，用 conn.getReadyState({success}) 查询连断（1 连 / 2 断）。
      //   旧实现把 instance 当作「带 name/success/fail 的注册调用」，且把 send/onmessage
      //   挂在模块对象上 —— 这两处错误导致永远进入本地模拟，这就是「能打开不能遥控」的根因。
      this.conn = mod.instance()

      // ★ 空实例守卫：互联服务未就绪时 instance() 可能返回 null / undefined。
      //   继续给 conn 挂 onmessage 等回调会抛 TypeError，被外层 catch 吞成
      //   笼统的「初始化异常」，掩盖真实原因。这里显式降级并写精确原因，
      //   同时复位 inited，保证「重新连接」按钮能再次走完整 init()。
      if (!this.conn) {
        this.inited = false
        this.enterMock('instance() 返回空实例')
        return
      }

      this._connGen += 1
      const gen = this._connGen

      // ★★ 探测 conn 的真实能力：把可用方法名列到页面上。
      //   此前 conn 上连 diagnosis 都没有，强烈怀疑 instance() 返回的不是有效实例
      //   （可能拿错了模块对象 / 需要参数 / 需要先完成某步）。 dump 出来一看便知。
      this.probeConnCapability()

      this.conn.onmessage = (res) => {
        if (gen !== this._connGen) return
        const raw = res && (res.data || res.message) ? (res.data || res.message) : res
        this.handleIncoming(raw)
      }
      this.conn.onopen = () => {
        if (gen !== this._connGen) return
        logger.log('interconnect 通道已打开')
        this.markConnected('onopen')
      }
      this.conn.onclose = (res) => {
        if (gen !== this._connGen) return
        // ★ 记录关闭原因：之前只改状态不留原因，导致"手环连不上"完全无法定位
        const reason = res && (res.data || res.message || res.reason)
        logger.warn('interconnect 通道已关闭', JSON.stringify(res))
        // ★ 仅当尚无更有用原因时写（保护「发送失败 args=[...]」，与 runDiagnosis 同源约定）
        if (!this.diag.msg) {
          this.diag.msg = '通道关闭' + (reason ? '：' + reason : '')
        }
        if (this.keepAliveTimer !== null) {
          this.stopKeepAlive()
          this._recovering = false
          this.lastLostAt = 0
        }
        // ⑤ 不再自行停心跳 / 广播，统一收敛到恢复状态机。
        //    ★ 必须走 onLinkLost（先落状态再转交）：通道关闭时 state 仍是 CONNECTED，
        //      直接调 enterRecovering 会被 CONNECTED 守卫当成迟到回调挡掉。
        this.onLinkLost('通道关闭')
        // 关掉后立刻诊断一次，把原因码抓到手
        this._clearDiagTimer()
        this._diagTimer = setTimeout(() => {
          this._diagTimer = null
          if (gen === this._connGen) {
            this.runDiagnosis()
          }
        }, 500)
      }
      this.conn.onerror = (res) => {
        if (gen !== this._connGen) return
        logger.warn('interconnect 通道错误', JSON.stringify(res))
        this.diag.msg = '错误 ' + ((res && (res.data || res.message)) || (res && res.code) || '')
        this.emitState()
      }

      // 主动查询一次当前连接状态，兜底 onopen 不触发的情况
      if (typeof this.conn.getReadyState === 'function') {
        this.conn.getReadyState({
          success: (res) => {
            if (gen !== this._connGen) return
            this.diag.ready = String((res && res.status) !== undefined ? res.status : '')
            if (res && res.status === 1) {
              logger.log('getReadyState 已连接')
              this.markConnected('getReadyState')
            } else {
              logger.log('getReadyState 未连接 status=' + (res && res.status))
            }
          },
          fail: (res, code) => {
            if (gen !== this._connGen) return
            logger.warn('getReadyState 失败 code=' + code)
            this.diag.msg = 'getReadyState 失败 code=' + code
            this.emitState()
          }
        })
      }

      // 抓取手机端 App 状态（同步）
      if (typeof this.conn.getApkStatus === 'function') {
        try {
          this.diag.apkStatus = String(this.conn.getApkStatus())
          logger.log('getApkStatus =', this.diag.apkStatus)
        } catch (e) {
          logger.warn('getApkStatus 异常', e)
        }
      }

      // ★ 连接诊断：返回码是定位"手环连不上手机"的唯一线索
      //   0=正常 / 204=超时 / 1001=对端应用未安装（其余按 SDK 定义）
      this.runDiagnosis()

      // [ADAPTER] 兼容旧式事件监听（个别固件版本）
      // ★ 空值守卫 + 去重：避免多次重建实例时重复绑定回调。
      if (!this._legacyMsgBound && interconnect && typeof interconnect.on === 'function') {
        this._legacyMsgBound = true
        interconnect.on('message', (data) => this.handleIncoming(data))
      }

      // ★★ 主动探活发送（最关键的一步，见 startProbing 的说明）
      //   「首次发送才激活通道」：一直不发，onopen 可能永远不触发，形成死锁，
      //   故 init 末尾必须立刻发出第一帧 PING —— 本轮由恢复状态机单一入口承接。
      // ★ 自动重试重建实例：官方 demo 在 onShow() 里每次都重新 instance()，
      //   说明单次 instance() 并不保证拿到可用实例（互联服务可能晚于应用就绪）。
      //   我们原来 init() 幂等、只创建一次，一旦首次失败就永远卡在"连接中"。
      this.enterRecovering('init', { firstConnect: true })
    } catch (e) {
      logger.error('初始化 interconnect 异常', e)
      this.enterMock('初始化异常')
    }
  }

  /**
   * ⑤ 恢复状态机的**唯一入口**（幂等 + 去重 + 冷却）。
   *
   * 设计要点（v0.3.1 本地优化，见手环端 spec B1/B4）：
   *   - 同一批 N 个 fail 回调只累加 `_failCount`，**不重启定时器、不重建实例**，
   *     否则一次粘包失败会叠加出 N 条重建链，把通道彻底打散；
   *   - 非首次建连受 `COOLDOWN_MS`(3s) 冷却窗口约束，避免抖动期反复进出恢复态；
   *   - 恢复动作固定为「先轻后重」：先 3s 一次 PING 探活，连续 3 次（≈9s）无 PONG
   *     才升级为 `release(true)+init()` 重建实例；
   *   - 本方法**刻意不写 `diag.msg`** —— 精确原因（如 `发送失败 args=[...]`）
   *     已由 send/sendRaw/onclose 写入，这里覆盖只会让真正原因传不出来。
   *
   * @param {string} reason 触发原因，仅用于日志定位
   * @param {{firstConnect?: boolean}} [opts] firstConnect=true 表示 init 首次建连
   */
  enterRecovering(reason, opts) {
    const first = !!(opts && opts.firstConnect)
    const now = Date.now()
    // 已连上 / 模拟模式下无需恢复
    if (this.mock || this.state === STATE.CONNECTED) {
      return
    }
    if (this._recovering) {
      this._failCount += 1
      logger.warn('恢复中，仅累加失败计数 reason=' + reason + ' count=' + this._failCount)
      return
    }
    if (!first && this.lastLostAt && now - this.lastLostAt < COOLDOWN_MS) {
      logger.warn('冷却窗口内，跳过恢复 reason=' + reason)
      return
    }
    this.lastLostAt = now
    this._recovering = true
    this._failCount = 1
    this.phase = first ? 'connecting' : 'recovering'
    this.probeCount = 0
    this.retryCount = 0
    this.noPongCount = 0
    if (!first) {
      // 首次建连保留 init 已置的 CONNECTING（连接页显示蓝字「连接中」）
      this.state = STATE.DISCONNECTED
    }
    logger.log('进入恢复状态机 reason=' + reason + ' first=' + first)
    this.stopHeartbeat()
    this.emitState()
    this.startProbing()
    this.startAutoRetry()
  }

  /**
   * 恢复期「诊断码 0」降级用：只发一帧 PING，**不置 CONNECTED**。
   *
   * ★ 为什么不能直接 markConnected：diagnosis() 只说明对端可达，不代表
   *   上下行数据通道已通（历史 bug：手机端装了应用但手环没通时会假连接）。
   *   恢复期一律以「收到 PONG」为唯一收敛判据。
   */
  triggerProbeOnce() {
    if (this.mock || !this.conn) {
      return
    }
    this.sendRaw(protocol.encode(protocol.CMD.PING, this.seq, ''))
  }

  /**
   * ★★★ 主动探活：不看当前是否「已连接」，无条件周期发送 PING。
   *
   * 为什么必须有（本项目的关键根因之一）：
   *   参考已验证可行的 bandqq（同为小米手环9 + AstroBox 安装 + 蓝牙互联），
   *   它在 app.onCreate 里 init() 之后【立刻连续 send()】，完全不等 onopen；
   *   且 waitReady() 只有 10s 超时，超时后照样发。
   *   → 小米互联通道表现为「首次发送才激活」：一直不发，onopen 可能永远不触发。
   *
   *   我们原来的逻辑是「等 onopen / getReadyState=1 → 置 CONNECTED → 才允许发」，
   *   而 CONNECTED 又依赖 onopen，形成死锁：永远不发 → 永远连不上 → 永远卡在"连接中"。
   *
   * 闭环：手环发 PING → 手机收到首帧置 CONNECTED 并回 PONG → 手环收到 PONG 置 CONNECTED。
   */
  startProbing() {
    this.stopProbing()
    const shoot = () => {
      if (this.mock || !this.conn) {
        return   // 跳过本轮（重建瞬间 conn 为空），不停定时器
      }
      // ★ sendRaw：不分配 SEQ、不登记 pending（PING/PONG 特例）
      this.sendRaw(protocol.encode(protocol.CMD.PING, this.seq, ''))
    }
    shoot() // 立刻先发一帧，不等任何连接确认
    this.probeTimer = setInterval(() => {
      if (this.state === STATE.CONNECTED) {
        this.stopProbing() // 已连上，交给常规 20s 心跳
        return
      }
      this.probeCount += 1
      this.noPongCount += 1
      if (this.probeCount >= PROBE_MAX) {
        this.stopProbing()
        this.diag.msg = '探活 20 次无回应，转 10s 保底探活'
        this.emitState()
        this.startKeepAlive()   // ★ 达上限不彻底停
        return
      }
      shoot()
    }, PROBE_INTERVAL_MS)
  }

  stopProbing() {
    if (this.probeTimer) {
      clearInterval(this.probeTimer)
      this.probeTimer = null
    }
  }

  /**
   * 列出 conn 实例上可用的方法名，写入 diag 供页面显示。
   * ★ 用途：判断 instance() 返回的是否为有效实例。
   *   若方法列表为空或明显不含 send / onmessage 支持，说明拿到的对象不对。
   */
  probeConnCapability() {
    try {
      const names = []
      let o = this.conn
      let depth = 0
      while (o && o !== Object.prototype && depth < 6) {
        Object.getOwnPropertyNames(o).forEach((n) => {
          if (names.indexOf(n) < 0) {
            let t = null
            try {
              t = typeof this.conn[n]
            } catch (e) {
              t = '?'
            }
            if (t === 'function' || t === 'object') {
              names.push(n + (t === 'function' ? '()' : ''))
            }
          }
        })
        o = Object.getPrototypeOf(o)
        depth += 1
      }
      this.diag.capability = names.join(' ')
      logger.log('conn 能力：' + this.diag.capability)
      this.emitState()
    } catch (e) {
      logger.error('探测 conn 能力失败', e)
      this.diag.capability = '探测失败'
    }
  }

  /**
   * 未连上时周期性重建互联实例（最多 5 次）。
   * 参考官方 demo：页面每次 onShow 都会重新 instance()。
   */
  startAutoRetry() {
    this.stopAutoRetry()
    this.autoRetryTimer = setInterval(() => {
      if (this.state === STATE.CONNECTED) {
        this.stopAutoRetry()
        return
      }
      if (this.retryCount >= AUTO_RETRY_MAX) {
        this.stopAutoRetry()
        this.startKeepAlive()
        return
      }
      // ★ 先轻后重：连续 NO_PONG_ESCALATE 次（≈9s）无 PONG 才升级为重建实例
      if (this.noPongCount < NO_PONG_ESCALATE) {
        return
      }
      this.noPongCount = 0
      this.retryCount += 1
      this.diag.msg = '重建实例 ' + this.retryCount + '/' + AUTO_RETRY_MAX
      this.emitState()
      try {
        // ★ 传 true：保留重试 / 探活定时器与恢复态。否则 release() 会把恢复定时器也停掉。
        this.release(true)
        this.init()
      } catch (e) {
        logger.error('重建异常', e)
      }
      // release(true) 保留定时器与恢复态；init() 内 enterRecovering 因 _recovering=true 被去重
    }, RETRY_INTERVAL_MS)
  }

  stopAutoRetry() {
    if (this.autoRetryTimer) {
      clearInterval(this.autoRetryTimer)
      this.autoRetryTimer = null
    }
  }

  /**
   * ⑤ 保底常驻探活：探活 20 次 / 重建 5 次都用尽后，降频到 10s 一帧 PING。
   *
   * ★ 为什么不能彻底停：彻底停掉就等于放弃，用户只能手动点「重新连接」；
   *   而互联服务晚于应用就绪是常态，降频保活能在用户毫无感知的情况下自愈。
   * ★ 已连上 / 模拟模式 / conn 为空时本帧跳过（不清定时器），与 startProbing 同口径。
   */
  startKeepAlive() {
    if (this.keepAliveTimer || this.mock) {
      return
    }
    this._keepAliveTicks = 0
    logger.log('转入 10s 保底探活')
    this.keepAliveTimer = setInterval(() => {
      if (this.state === STATE.CONNECTED || this.mock) {
        return
      }
      if (!this.conn || this._keepAliveTicks >= 3) {
        this._keepAliveTicks = 0
        logger.log('保底探活触发低频重建')
        try {
          this.release(true)
          this.init()
        } catch (e) {
          logger.error('保底重建异常', e)
        }
        return
      }
      this._keepAliveTicks += 1
      this.sendRaw(protocol.encode(protocol.CMD.PING, this.seq, ''))
    }, KEEPALIVE_INTERVAL_MS)
  }

  stopKeepAlive() {
    if (this.keepAliveTimer) {
      clearInterval(this.keepAliveTimer)
      this.keepAliveTimer = null
    }
    this._keepAliveTicks = 0
  }

  _clearDiagTimer() {
    if (this._diagTimer) {
      clearTimeout(this._diagTimer)
      this._diagTimer = null
    }
  }

  /**
   * 释放资源
   * @param {boolean} [keepRetry=false] 为 true 时保留自动重试定时器（供 startAutoRetry 调用）
   */
  release(keepRetry) {
    this._connGen += 1
    this._clearDiagTimer()
    this.stopHeartbeat()
    if (!keepRetry) {
      // 人工兜底（reconnect / app.onDestroy）：四类定时器全停 + 清恢复态 + 清待决 pending
      this.stopProbing()
      this.stopAutoRetry()
      this.stopKeepAlive()
      Object.keys(this.pending).forEach((k) => {
        const entry = this.pending[k]
        if (entry && typeof entry === 'object' && entry.timer) {
          clearTimeout(entry.timer)
        }
      })
      this.pending = {}
      this._recovering = false
      this.lastLostAt = 0
      this._failCount = 0
      this.probeCount = 0
      this.retryCount = 0
      this.noPongCount = 0
      this.phase = 'idle'
    }
    // keepRetry=true（恢复内部重建）：保留三类定时器与全部恢复态字段，只换 conn
    try {
      if (this.conn && typeof this.conn.release === 'function') {
        this.conn.release()
      }
    } catch (e) {
      logger.warn('release 异常', e)
    }
    this.conn = null
    this.state = STATE.DISCONNECTED
    this.inited = false
    this.mock = false
    this.emitState()
  }

  // ---------------- 对外：发送 ----------------

  /**
   * 下发一条指令
   * @param {string} cmd  protocol.CMD 中的指令字
   * @param {string} [arg] 参数
   * @param {Function} [cb] ACK 回调 (ok, arg)
   * @param {number} [timeoutMs] 本指令 ACK 超时（显式优先；未传按指令字白名单取 5000 / 3000）
   * @returns {number} 本次使用的 seq
   */
  send(cmd, arg, cb, timeoutMs) {
    this.seq += 1
    const seq = this.seq
    const frame = protocol.encode(cmd, seq, arg)
    const t = resolveAckTimeout(cmd, timeoutMs)

    // ⑥ 预留能力：调用点均不传 cb，if (cb) 恒假，超时定时器从未注册；
    //    5000 / 3000 为设计意图值，非手环运行时门槛（本轮不新增 cb、不改 UI 文案）。
    if (cb) {
      const timer = setTimeout(() => {
        const e = this.pending[seq]
        if (!e) {
          return
        }
        delete this.pending[seq]
        const fn = typeof e === 'function' ? e : e.cb
        fn(false, 'TIMEOUT')   // TIMEOUT 仅本地生成，不上线
      }, t)
      this.pending[seq] = { cb: cb, timeoutMs: t, timer: timer }
    }

    // ★ 仅当明确处于模拟模式、或连接实例尚未建立时才走模拟；
    //   不再以 isOnline()（要求 state==CONNECTED）作为门槛 —— 因为 onopen
    //   可能晚于用户首次点击到达，而此时 conn 已可下发。
    if (this.mock || !this.conn) {
      logger.log('[MOCK TX]', frame.replace(protocol.EOL, ''))
      return seq
    }

    const gen = this._connGen
    try {
      this.conn.send({
        // ★ 与 sendRaw 一致：data 用对象包装（对齐 bandqq），不要直接传字符串
        data: { frame: frame },
        success: () => logger.log('[TX OK]', cmd, seq),
        fail: (...args) => {
          if (gen !== this._connGen) return
          logger.warn('[TX FAIL]', cmd, seq, args)
          this.diag.msg = '发送失败 args=[' + dumpArgs(args) + ']'
          this.onLinkLost('发送失败')
        }
      })
    } catch (e) {
      logger.error('发送异常', e)
      this.diag.msg = '发送异常 ' + (e && e.message ? e.message : String(e))
      this.onLinkLost('发送异常')
    }
    return seq
  }

  /**
   * 直接下发一条**已编码**的帧，不重新分配 SEQ。
   *
   * ★ 为什么需要它：PONG 这类应答帧必须沿用对端 PING 的 SEQ（协议 2.6 / 3.2），
   *   而 send() 一定会自增新 SEQ，二者不可互相替代。
   *
   * ★★ data 必须用对象 { frame } 包装，不能直接传字符串：
   *   参考已验证可行的 bandqq，它传的是 payload 对象；我们原来直接传字符串，
   *   实测 fail 回调被触发、且 code=undefined（本固件上 fail 的参数结构与
   *   官方 demo 的 fail(res, code) 不一致）。故改为对象并对齐。
   *
   * @param {string} frame 已由 protocol.encode 生成的完整帧（含换行）
   * @returns {boolean} 是否真实下发（模拟模式返回 false）
   */
  sendRaw(frame) {
    if (this.mock || !this.conn) {
      logger.log('[MOCK TX]', String(frame).replace(protocol.EOL, ''))
      return false
    }
    const gen = this._connGen
    try {
      this.conn.send({
        data: { frame: frame },
        success: () => logger.log('[TX OK]', String(frame).replace(protocol.EOL, '')),
        // ★ 不猜参数结构：官方 demo 写作 fail(res, code)，但实测本固件上 code 恒 undefined，
        //   说明签名可能是 fail(res) / fail(code) / fail(res, code) 之一。
        //   直接把全部参数 dump 到页面，避免再次靠猜。
        fail: (...args) => {
          if (gen !== this._connGen) return
          logger.warn('[TX FAIL]', args)
          this.diag.msg = '发送失败 args=[' + dumpArgs(args) + ']'
          this.onLinkLost('发送失败')
        }
      })
      return true
    } catch (e) {
      logger.error('发送异常', e)
      this.diag.msg = '发送异常 ' + (e && e.message ? e.message : String(e))
      this.onLinkLost('发送异常')
      return false
    }
  }

  // ---------------- 内部 ----------------

  /**
   * 处理手机端下发（ACK / PONG 等）
   */
  handleIncoming(data) {
    let raw = ''
    if (typeof data === 'string') {
      raw = data
    } else if (data && typeof data.data === 'string') {
      raw = data.data
    } else if (data && typeof data.message === 'string') {
      raw = data.message
    }
    if (!raw) {
      return
    }

    // 兼容单帧与多帧粘连（按 \n 拆）
    const lines = raw.split(/\n+/).filter((s) => s.length > 0)
    lines.forEach((line) => {
      const frame = protocol.decode(line)
      if (!frame) {
        return
      }
      logger.log('[RX]', frame.cmd, frame.seq, frame.arg)

      if (frame.cmd === protocol.CMD.ACK) {
        const entry = this.pending[frame.seq]
        if (entry) {
          delete this.pending[frame.seq]
          // ⑥ pending 结构已由「函数」改为 {cb, timeoutMs, timer}；此处兼容旧函数值
          const fn = typeof entry === 'function' ? entry : entry.cb
          if (entry && typeof entry === 'object' && entry.timer) {
            clearTimeout(entry.timer)
          }
          if (typeof fn === 'function') {
            fn(frame.arg === 'OK', frame.arg)
          }
        }
        // ★ 基线约束（B3 ④'）：ACK 到此为止，绝不透传 messageHandlers
        return
      }
      if (frame.cmd === protocol.CMD.PONG) {
        // ★ 手机端应答了我们的探活 → 双向通道打通，据此置为已连接
        //   （不依赖 onopen，摆脱"等 onopen 才发、不发又等不到 onopen"的死锁）
        this.markConnected('pong')
        return
      }
      if (frame.cmd === protocol.CMD.PING) {
        // 手机端心跳，回 PONG。
        // ★ 协议要求：BR1|PONG|<与 PING 相同的 SEQ>|<空 ARG>（docs/PROTOCOL.md 2.6 / 3.2）。
        //   不能直接 send(PONG, String(frame.seq)) —— send() 会自增一个新 SEQ，
        //   并把原 SEQ 当成 ARG 塞进帧里，对端按 SEQ 配对时永远匹配不上。
        this.sendRaw(protocol.encode(protocol.CMD.PONG, frame.seq, ''))
        return
      }

      // 其余指令透传给页面
      this.messageHandlers.forEach((cb) => {
        try {
          cb(frame)
        } catch (e) {
          logger.error('消息回调异常', e)
        }
      })
    })
  }

  /**
   * 连接诊断（官方 API：conn.diagnosis({timeout, success, fail})）
   *
   * ★ 为什么必须有：手环端的日志在本机完全读不到，而"手机已连接、手环没连上"这类
   *   单向故障只能靠诊断码区分原因。结果写进 this.diag 并广播，由页面渲染出来给人看。
   *   已知返回码：0=正常 / 204=超时 / 1001=对端应用未安装。
   */
  runDiagnosis() {
    if (!this.conn || typeof this.conn.diagnosis !== 'function') {
      // ★ 接口不可用时只记日志、不覆盖 diag.msg —— 此前这里会盖掉更有用的
      //   「发送失败 args=[...]」，导致真正的错误原因传不出来。
      logger.warn('diagnosis 接口在本固件上不可用（conn 无 diagnosis 方法）')
      return
    }
    const gen = this._connGen
    try {
      this.conn.diagnosis({
        timeout: 10000,
        success: (res) => {
          if (gen !== this._connGen) return
          const code = res && res.status !== undefined ? res.status : res
          this.diag.code = String(code)
          this.diag.msg = '诊断码 ' + code
          logger.log('diagnosis 返回', code, JSON.stringify(res))
          // 诊断通过说明对端可达，顺手把状态拉起（并发握手帧让手机端确认）
          if (String(code) === '0') {
            // ★ 恢复期不可直接置 CONNECTED：diagnosis 只说明对端可达，
            //   不代表上下行数据通道已通；降级为「触发一轮探活」，由 PONG 决定收敛
            if (this._recovering || this.phase === 'recovering') {
              this.triggerProbeOnce()
            } else {
              this.markConnected('diagnosis')
            }
          }
          this.emitState()
        },
        fail: (res, code) => {
          if (gen !== this._connGen) return
          this.diag.code = String(code)
          this.diag.msg = '诊断失败 code=' + code
          logger.warn('diagnosis 失败 code=' + code, JSON.stringify(res))
          this.emitState()
        }
      })
    } catch (e) {
      logger.error('diagnosis 异常', e)
      this.diag.msg = '诊断异常'
      this.emitState()
    }
  }

  /**
   * 标记已连接，并**立刻发出一帧握手**。
   *
   * ★ 为什么必须主动发：手机端把「收到手环端第一帧」作为真正连通的判据
   *   （此前它只要 addListener 成功就显示"已连接"，那是假象 —— 手环上没装应用也会显示已连接）。
   *   不主动发的话，要等 20 秒后的第一次心跳，手机端才会变「已连接」，排查时会误以为没通。
   *
   * @param {string} source 触发来源，便于定位（onopen / getReadyState / diagnosis）
   */
  markConnected(source) {
    const was = this.state
    this.stopProbing()    // 探活已达成目的，交给常规心跳
    this.stopAutoRetry()  // 已连上，停止重建重试
    this.stopKeepAlive()  // ★ 保底探活必须停，否则与 20s 心跳重复发包
    this.state = STATE.CONNECTED
    this.mock = false
    this.lastError = ''
    // ★ 唯一收敛点：恢复态字段必须在此全部清零，否则 _recovering 会永久为 true，
    //   下一次掉线的 enterRecovering 会被去重挡掉、再也不会恢复
    this._recovering = false
    this.phase = 'connected'
    this.lastLostAt = 0
    this._failCount = 0
    this.probeCount = 0
    this.retryCount = 0
    this.noPongCount = 0
    this.startHeartbeat()
    this.emitState()
    if (was !== STATE.CONNECTED) {
      this.sendRaw(protocol.encode(protocol.CMD.PING, this.seq, ''))
      logger.log('标记已连接（' + source + '），已发出握手帧')
    }
    // ② P4：连接收敛点之后的会话级同步钩子（如补发 CURSOR_OFF）
    this.flushPostConnect()
  }

  startHeartbeat() {
    this.stopHeartbeat()
    // 每 20s 一次心跳，维持链路活性
    this.heartbeatTimer = setInterval(() => {
      if (this.isOnline()) {
        this.send(protocol.CMD.PING, '')
      }
    }, 20000)
  }

  stopHeartbeat() {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer)
      this.heartbeatTimer = null
    }
  }

  /**
   * ⑤ 链路中断的薄壳入口：统一收敛到恢复状态机。
   *
   * ★ 本方法**只做「落状态 + 转交」**，不再自行停心跳 / 广播 ——
   *   历史上「发一帧失败就标断开」会让一次粘包 fail 把好好的通道打断，
   *   而 enterRecovering 有去重与冷却，能吸收掉抖动。
   * ★★ 必须先自己把 state 从 CONNECTED 落下：enterRecovering 的
   *   `state === CONNECTED → return` 守卫是给「迟到回调」用的，
   *   真实掉线时 state 仍是 CONNECTED（只有 PONG / onopen 才会置位），
   *   若直接转交，真实掉线会被当成迟到回调挡掉 —— 表现为「一直显示已连接、
   *   永远不恢复」，这是比「卡连接中」更隐蔽的死法。
   * ★ 精确原因（`发送失败 args=[...]` 等）由调用点先写入 diag.msg，这里不覆盖。
   */
  onLinkLost(reason) {
    this.state = STATE.DISCONNECTED
    this.enterRecovering(reason || '链路中断')
  }

  /**
   * 进入本地模拟模式
   */
  enterMock(reason) {
    // ★ mock 全停：四类定时器及延迟诊断一个都不能留
    this._clearDiagTimer()
    this.stopAutoRetry()
    this.stopProbing()
    this.stopKeepAlive()
    this.stopHeartbeat()
    this.mock = true
    this.state = STATE.DISCONNECTED
    this.phase = 'mock'
    this._recovering = false
    this.lastError = reason || ''
    logger.warn('进入本地模拟模式，原因：', reason)
    this.emitState()
  }

  /**
   * 手动重连（页面「重新连接」按钮调用）
   */
  reconnect() {
    this.release()
    this.mock = false
    this.init()
  }
}

// 单例导出
export default new Transport()
