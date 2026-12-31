/**
 * Mi Band 10 (212x520) Optimized Gesture Detector
 * - Asymmetric swipe thresholds: 24px horizontal (narrow 212px screen) vs 34px vertical
 * - 1.35x dominant-axis lock to prevent diagonal thumb arc misfires
 * - Snappier 520ms LONG_PRESS_DURATION (synced automatically with remote.ux DRAG_ARM_MS)
 * - Clean 18px DRAG arming distance & zero dead-zone tap/swipe handoff
 */

export const MIN_DISTANCE = 28
export const MIN_DISTANCE_X = 24
export const MIN_DISTANCE_Y = 34
export const TAP_DISTANCE = 18
export const TAP_DURATION = 360
export const LONG_PRESS_DURATION = 520

class GestureDetector {
  constructor() {
    this.reset()
  }

  reset() {
    this.startX = 0
    this.startY = 0
    this.lastX = 0
    this.lastY = 0
    this.reportedX = 0
    this.reportedY = 0
    this.startTime = 0
    this.tracking = false
    this.swipeIntentLocked = false
    this.peakX = 0
    this.peakY = 0
    this.peakDist = 0
  }

  isSwipeIntent() {
    return this.swipeIntentLocked === true
  }

  dirFrom(p) {
    const dx = p.x - this.startX
    const dy = p.y - this.startY
    const absX = Math.abs(dx)
    const absY = Math.abs(dy)
    // Dominant-axis 1.35x lock with slight horizontal weight for narrow 212px Mi Band 10 screen
    if (absY >= absX * 1.35) {
      return dy < 0 ? 'SWIPE_UP' : 'SWIPE_DOWN'
    }
    if (absX * 1.15 >= absY) {
      return dx < 0 ? 'SWIPE_LEFT' : 'SWIPE_RIGHT'
    }
    return dy < 0 ? 'SWIPE_UP' : 'SWIPE_DOWN'
  }

  onStart(x, y) {
    this.startX = x
    this.startY = y
    this.lastX = x
    this.lastY = y
    this.reportedX = x
    this.reportedY = y
    this.startTime = Date.now()
    this.tracking = true
    this.swipeIntentLocked = false
    this.peakX = x
    this.peakY = y
    this.peakDist = 0
  }

  onMove(x, y) {
    if (!this.tracking) {
      return
    }
    this.lastX = x
    this.lastY = y
    const dx = x - this.startX
    const dy = y - this.startY
    const absX = Math.abs(dx)
    const absY = Math.abs(dy)
    const d = Math.sqrt(dx * dx + dy * dy)
    const inWindow = (Date.now() - this.startTime) < LONG_PRESS_DURATION
    const crossedThreshold = (absX >= MIN_DISTANCE_X && absX >= absY * 0.9) || (absY >= MIN_DISTANCE_Y)
    if (inWindow && crossedThreshold) {
      this.swipeIntentLocked = true
      if (d > this.peakDist) {
        this.peakDist = d
        this.peakX = x
        this.peakY = y
      }
    }
  }

  onEnd(x, y) {
    const none = () => ({
      type: 'NONE', dx: 0, dy: 0, duration: 0,
      armed: false, swipeLocked: false, distance: 0,
      startPoint: { x: 0, y: 0 }, endPoint: { x: 0, y: 0 }, peakPoint: { x: 0, y: 0 }
    })
    if (!this.tracking) {
      return none()
    }
    const endX = (x === undefined || x === null) ? this.lastX : x
    const endY = (y === undefined || y === null) ? this.lastY : y
    const dx = endX - this.startX
    const dy = endY - this.startY
    const absX = Math.abs(dx)
    const absY = Math.abs(dy)
    const duration = Date.now() - this.startTime
    const distance = Math.sqrt(dx * dx + dy * dy)

    const startPoint = { x: this.startX, y: this.startY }
    const endPoint = { x: endX, y: endY }
    const peakPoint = { x: this.peakX, y: this.peakY }

    const locked = this.swipeIntentLocked
    const armed = (duration >= LONG_PRESS_DURATION) && !locked
    const isSwipeDist = (absX >= MIN_DISTANCE_X && absX >= absY * 0.9) || (absY >= MIN_DISTANCE_Y)

    let type
    if (locked) {
      type = this.dirFrom(peakPoint)
    } else if (armed && distance >= TAP_DISTANCE) {
      type = 'LONG_PRESS'
    } else if (armed && distance < TAP_DISTANCE) {
      type = 'LONG_PRESS'
    } else if (!armed && !locked && !isSwipeDist && duration < TAP_DURATION) {
      type = 'TAP'
    } else if (!armed && !locked && !isSwipeDist) {
      type = 'TAP'
    } else {
      type = this.dirFrom(endPoint)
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

  getPendingDelta() {
    return {
      dx: this.lastX - this.reportedX,
      dy: this.lastY - this.reportedY
    }
  }

  advanceReported(dx, dy) {
    this.reportedX += dx
    this.reportedY += dy
  }
}

export default GestureDetector
