export const MAGIC = 'BR1'
export const SEP = '|'
export const EOL = '\n'

export const CMD = {
  SWIPE_UP: 'SWIPE_UP',
  SWIPE_DOWN: 'SWIPE_DOWN',
  SWIPE_LEFT: 'SWIPE_LEFT',
  SWIPE_RIGHT: 'SWIPE_RIGHT',
  BACK: 'BACK',
  HOME: 'HOME',
  RECENTS: 'RECENTS',
  LOCK: 'LOCK',
  VOLUME_UP: 'VOLUME_UP',
  VOLUME_DOWN: 'VOLUME_DOWN',
  VOLUME_MUTE: 'VOLUME_MUTE',
  CURSOR_ON: 'CURSOR_ON',
  CURSOR_OFF: 'CURSOR_OFF',
  CURSOR_MOVE: 'CURSOR_MOVE',
  CLICK: 'CLICK',
  DOUBLE_TAP: 'DOUBLE_TAP',
  DRAG: 'DRAG',
  APP_LAUNCH: 'APP_LAUNCH',
  NOTIFY_DISMISS: 'NOTIFY_DISMISS',
  QUICK_SETTINGS: 'QUICK_SETTINGS',
  TEXT: 'TEXT',
  KEY_ENTER: 'KEY_ENTER',
  KEY_BACKSPACE: 'KEY_BACKSPACE',
  BATTERY_REQ: 'BATTERY_REQ',
  BATTERY: 'BATTERY',
  PING: 'PING',
  PONG: 'PONG',
  ACK: 'ACK'
}

export const CMD_TEXT = {
  SWIPE_UP: 'Swipe Up',
  SWIPE_DOWN: 'Swipe Down',
  SWIPE_LEFT: 'Swipe Left',
  SWIPE_RIGHT: 'Swipe Right',
  BACK: 'Back',
  HOME: 'Home',
  RECENTS: 'Recents',
  LOCK: 'Lock Screen',
  VOLUME_UP: 'Vol +',
  VOLUME_DOWN: 'Vol -',
  VOLUME_MUTE: 'Mute',
  CURSOR_ON: 'Mouse ON',
  CURSOR_OFF: 'Mouse OFF',
  CURSOR_MOVE: 'Move Cursor',
  CLICK: 'Tap',
  DOUBLE_TAP: 'Double Tap',
  DRAG: 'Drag',
  APP_LAUNCH: 'Open App',
  NOTIFY_DISMISS: 'Notifications',
  QUICK_SETTINGS: 'Quick Settings',
  TEXT: 'Type Text',
  KEY_ENTER: 'Enter',
  KEY_BACKSPACE: 'Backspace',
  BATTERY_REQ: 'Phone Battery',
  BATTERY: 'Battery',
  PING: 'Ping',
  PONG: 'Pong',
  ACK: 'ACK'
}

export function encode(cmd, seq, arg) {
  const a = (arg === undefined || arg === null) ? '' : String(arg)
  return MAGIC + SEP + cmd + SEP + seq + SEP + a + EOL
}

export function decode(raw) {
  if (!raw || typeof raw !== 'string') return null
  const line = raw.replace(/[\r\n]+$/, '')
  const parts = line.split(SEP)
  if (parts.length < 3) return null
  if (parts[0] !== MAGIC) return null
  const cmd = parts[1]
  const seq = parseInt(parts[2], 10)
  const arg = parts.length > 3 ? parts.slice(3).join(SEP) : ''
  return {
    magic: parts[0],
    cmd: cmd,
    seq: isNaN(seq) ? 0 : seq,
    arg: arg,
    text: CMD_TEXT[cmd] || cmd
  }
}

export const NORMALIZED_PREFIX = 'n:'
export const NORMALIZED_DIGITS = 6

function clamp01(v) {
  const n = Number(v)
  if (isNaN(n)) return 0
  if (n < 0) return 0
  if (n > 1) return 1
  return n
}

export function encodeNormalizedPoint(nx, ny) {
  return NORMALIZED_PREFIX + clamp01(nx).toFixed(NORMALIZED_DIGITS) +
    ',' + clamp01(ny).toFixed(NORMALIZED_DIGITS)
}

export function decodePointArg(arg) {
  if (!arg || typeof arg !== 'string') return null
  const raw = arg.trim()
  if (!raw) return null
  const normalized = raw.slice(0, NORMALIZED_PREFIX.length).toLowerCase() === NORMALIZED_PREFIX
  const body = normalized ? raw.slice(NORMALIZED_PREFIX.length) : raw
  const parts = body.split(',')
  if (parts.length < 2) return null
  const x = parseFloat(parts[0])
  const y = parseFloat(parts[1])
  if (isNaN(x) || isNaN(y)) return null
  if (normalized && (x < 0 || x > 1 || y < 0 || y > 1)) return null
  if (!normalized && (x < 0 || y < 0)) return null
  return { normalized: normalized, x: x, y: y }
}

export const MAX_DELTA_STEP = 400

export function encodeDelta(dx, dy) {
  const ix = Math.round(Number(dx) || 0)
  const iy = Math.round(Number(dy) || 0)
  return ix + ',' + iy
}

export function decodeDelta(arg) {
  if (!arg || typeof arg !== 'string') return null
  const raw = arg.trim()
  if (!raw) return null
  const parts = raw.split(',')
  if (parts.length < 2) return null
  const dx = parseFloat(parts[0])
  const dy = parseFloat(parts[1])
  if (isNaN(dx) || isNaN(dy) || !isFinite(dx) || !isFinite(dy)) return null
  if (Math.abs(dx) > MAX_DELTA_STEP || Math.abs(dy) > MAX_DELTA_STEP) return null
  if (dx === 0 && dy === 0) return null
  return { dx: dx, dy: dy }
}

export function encodeDragArg(p1, p2) {
  const a = p1 || [0, 0]
  const b = p2 || [0, 0]
  const f = (v) => clamp01(v).toFixed(NORMALIZED_DIGITS)
  return NORMALIZED_PREFIX + f(a[0]) + ',' + f(a[1]) + ',' + f(b[0]) + ',' + f(b[1])
}

export function decodeDragArg(arg) {
  if (!arg || typeof arg !== 'string') return null
  const raw = arg.trim()
  if (raw.slice(0, NORMALIZED_PREFIX.length).toLowerCase() !== NORMALIZED_PREFIX) return null
  const parts = raw.slice(NORMALIZED_PREFIX.length).split(',')
  if (parts.length < 4) return null
  const v = []
  for (let i = 0; i < 4; i += 1) {
    const n = parseFloat(parts[i])
    if (isNaN(n) || n < 0 || n > 1) return null
    v.push(n)
  }
  return { x1: v[0], y1: v[1], x2: v[2], y2: v[3] }
}

export default {
  MAGIC,
  SEP,
  EOL,
  CMD,
  CMD_TEXT,
  NORMALIZED_PREFIX,
  NORMALIZED_DIGITS,
  MAX_DELTA_STEP,
  encode,
  decode,
  encodeNormalizedPoint,
  decodePointArg,
  encodeDragArg,
  decodeDragArg,
  encodeDelta,
  decodeDelta
}
