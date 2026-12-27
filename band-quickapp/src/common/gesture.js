/**
 * ============================================================
 *  手势识别模块（手环端）
 * ============================================================
 *
 *  输入：touchstart / touchmove / touchend 的触点坐标
 *  输出：SWIPE_UP / SWIPE_DOWN / SWIPE_LEFT / SWIPE_RIGHT / TAP / LONG_PRESS
 *        ★ 枚举不含 DRAG：DRAG 是协议指令字，由 remote.ux handleDrag() 发出，
 *          本模块只回 type:'LONG_PRESS' + armed:true + startPoint/endPoint。
 *
 *  判定规则（review-v2，互斥且全覆盖，判定顺序固定）：
 *    - MIN_DISTANCE(36) 同时作点击域上界与滑动域下界，消除原 24~36px 死区
 *    - swipeIntentLocked 只在 T < LONG_PRESS_DURATION(800ms) 窗口内置位（不可逆）
 *    - armed = (T >= 800) && !swipeIntentLocked；DRAG 生效窗口 [24, +∞)
 *    - 序 3（locked）用 peakPoint 定向，序 8（T<800 且 D>=36）用 endPoint 定向
 *    - TAP_DURATION(450) 仅为序 6/7 分界，二者输出同为 TAP，不再产生 NONE 空洞
 *
 *  鼠标模式（CURSOR_MOVE）另用「增量上报」接口：
 *    getPendingDelta() 取「自上次上报以来」的位移，配合 advanceReported()
 *    推进上报基准点，保证滑动全程的位移一帧不漏、也不重复上报。
 */

// 触发滑动所需的最小位移（px）；同时作点击域上界与滑动域下界
export const MIN_DISTANCE = 36
// 已退出判定链，仅兼容旧引用（review-v2 改用 MIN_DISTANCE 作点击域上界）
export const TAP_DISTANCE = 24
// 点击 / 慢点击分界（ms），仅作序 6 / 序 7 分界，二者均输出 TAP
export const TAP_DURATION = 450
// 长按最短时长（ms）；= 滑动意图锁定窗口 = remote.ux DRAG_ARM_MS（必须恒等 800）
export const LONG_PRESS_DURATION = 800

class GestureDetector {
  constructor() {
    this.reset()
  }

  reset() {
    this.startX = 0
    this.startY = 0
    this.lastX = 0
    this.lastY = 0
    // 「已上报基准点」：鼠标模式下用于计算增量位移，避免同一段位移重复上报
    this.reportedX = 0
    this.reportedY = 0
    this.startTime = 0
    this.tracking = false
    // ① review-v2 新增状态：滑动意图锁 + 锁定窗口内的峰值点
    this.swipeIntentLocked = false
    this.peakX = 0
    this.peakY = 0
    this.peakDist = 0
  }

  /**
   * 供 remote.ux 查询「是否已锁定为滑动意图」，用于清长按定时器 / UI 守卫。
   * ★ 只读，不参与 onEnd 裁决（裁决只看 onEnd 现场计算的 armed / locked）。
   */
  isSwipeIntent() {
    return this.swipeIntentLocked === true
  }

  /**
   * 四向判定（既有逻辑参数化，本轮不动）：
   * 主轴 ≥1.2× 次轴优先，斜向按位移更大的一轴兜底。
   * @param {{x:number,y:number}} p 定向用的点（序 3 传 peakPoint，序 8 传 endPoint）
   */
  dirFrom(p) {
    const dx = p.x - this.startX
    const dy = p.y - this.startY
    const absX = Math.abs(dx)
    const absY = Math.abs(dy)
    if (absY >= absX * 1.2) {
      return dy < 0 ? 'SWIPE_UP' : 'SWIPE_DOWN'
    }
    if (absX >= absY * 1.2) {
      return dx < 0 ? 'SWIPE_LEFT' : 'SWIPE_RIGHT'
    }
    if (absY >= absX) {
      return dy < 0 ? 'SWIPE_UP' : 'SWIPE_DOWN'
    }
    return dx < 0 ? 'SWIPE_LEFT' : 'SWIPE_RIGHT'
  }

  /**
   * 手指按下
   */
  onStart(x, y) {
    this.startX = x
    this.startY = y
    this.lastX = x
    this.lastY = y
    this.reportedX = x
    this.reportedY = y
    this.startTime = Date.now()
    this.tracking = true
    // ★ review-v2：每趟手势重置「锁定窗口」状态，避免上一趟残留（reportedX/Y 三行不动）
    this.swipeIntentLocked = false
    this.peakX = x
    this.peakY = y
    this.peakDist = 0
  }

  /**
   * 手指移动：全程更新 lastX/lastY（供 DRAG 终点用），仅在 T<800ms 窗口内置位滑动意图锁。
   * ★ T>=800ms 后即使位移 >36 也不置位 locked、不更新 peakPoint（时序决定意图）。
   */
  onMove(x, y) {
    if (!this.tracking) {
      return
    }
    this.lastX = x
    this.lastY = y
    const dx = x - this.startX
    const dy = y - this.startY
    const d = Math.sqrt(dx * dx + dy * dy)
    const inWindow = (Date.now() - this.startTime) < LONG_PRESS_DURATION
    if (inWindow && d >= MIN_DISTANCE) {
      this.swipeIntentLocked = true
      // 峰值点只取「锁定窗口内」历史最远点，回拉（d 变小）不覆盖
      if (d > this.peakDist) {
        this.peakDist = d
        this.peakX = x
        this.peakY = y
      }
    }
  }

  /**
   * 手指抬起，返回识别结果（review-v2 八行判定链，严格互斥且全覆盖）。
   * ★ type 枚举不含 'DRAG'：DRAG 是协议指令字，由 remote.ux 在 armed 时按起止点分流下发。
   * @returns {{type:string, dx:number, dy:number, duration:number, armed:boolean,
   *            swipeLocked:boolean, distance:number,
   *            startPoint:object, endPoint:object, peakPoint:object}}
   */
  onEnd(x, y) {
    const none = () => ({
      type: 'NONE', dx: 0, dy: 0, duration: 0,
      armed: false, swipeLocked: false, distance: 0,
      startPoint: { x: 0, y: 0 }, endPoint: { x: 0, y: 0 }, peakPoint: { x: 0, y: 0 }
    })
    if (!this.tracking) {
      return none()                                                             // 序 1：取消 / 未按直接抬
    }
    const endX = (x === undefined || x === null) ? this.lastX : x
    const endY = (y === undefined || y === null) ? this.lastY : y
    const dx = endX - this.startX
    const dy = endY - this.startY
    const duration = Date.now() - this.startTime
    const distance = Math.sqrt(dx * dx + dy * dy)

    const startPoint = { x: this.startX, y: this.startY }
    const endPoint = { x: endX, y: endY }
    const peakPoint = { x: this.peakX, y: this.peakY }

    const locked = this.swipeIntentLocked
    const armed = (duration >= LONG_PRESS_DURATION) && !locked
    let type
    if (locked) {
      type = this.dirFrom(peakPoint)                                            // 序 3：峰值点定向
    } else if (armed && distance >= 24) {
      type = 'LONG_PRESS'                                                       // 序 4：→ DRAG 分支
    } else if (armed && distance < 24) {
      type = 'LONG_PRESS'                                                       // 序 5：→ HOME 分支
    } else if (!armed && !locked && distance < MIN_DISTANCE && duration < TAP_DURATION) {
      type = 'TAP'                                                              // 序 6：原 24~36px 死区
    } else if (!armed && !locked && distance < MIN_DISTANCE) {
      type = 'TAP'                                                              // 序 7：原 450~800ms 死区
    } else {
      type = this.dirFrom(endPoint)                                             // 序 8：终点定向（稀疏采样兜底）
    }

    this.tracking = false
    return {
      type: type,
      dx: dx, dy: dy, duration: duration,
      armed: armed,
      swipeLocked: locked,
      distance: distance,
      startPoint: startPoint,
      endPoint: endPoint,
      peakPoint: peakPoint
    }
  }

  /**
   * 自上次上报以来、尚未上报的位移增量（鼠标模式使用）
   * 单位为手环手势区像素，可能为负；不足 1px 的余量会留到下次一并上报。
   * @returns {{dx:number, dy:number}}
   */
  getPendingDelta() {
    return {
      dx: this.lastX - this.reportedX,
      dy: this.lastY - this.reportedY
    }
  }

  /**
   * 已把「上报基准点」前移 (dx, dy)。
   * 调用方发送的是取整后的增量，因此这里按实际发送的整数前移，
   * 未被发送的小数余量自动留待下一次上报，位移不会丢失。
   */
  advanceReported(dx, dy) {
    this.reportedX += dx
    this.reportedY += dy
  }
}

export default GestureDetector
