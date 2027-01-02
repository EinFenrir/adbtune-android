const LOG_KEY = 'adbtune.log';
const MAX_CHARS = 128 * 1024;
const PID = 4821;

function pad(n: number, width = 2): string {
  return String(n).padStart(width, '0');
}

function timestamp(): string {
  const d = new Date();
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`;
}

function readRaw(): string {
  try {
    return localStorage.getItem(LOG_KEY) || '';
  } catch {
    return '';
  }
}

function writeRaw(text: string): void {
  try {
    const trimmed = text.length > MAX_CHARS ? text.slice(text.length - MAX_CHARS) : text;
    localStorage.setItem(LOG_KEY, trimmed);
  } catch {
    // ignore storage quota errors
  }
}

function append(level: 'D' | 'I' | 'W' | 'E', message: string): void {
  const line = `${timestamp()} [p${PID}] ${level} ${message}\n`;
  writeRaw(readRaw() + line);
}

export const AppLog = {
  d: (msg: string) => append('D', msg),
  i: (msg: string) => append('I', msg),
  w: (msg: string) => append('W', msg),
  e: (msg: string) => append('E', msg),
  tail: (maxChars = 16000): string => {
    const raw = readRaw();
    if (!raw) return '(no log entries yet)';
    if (raw.length <= maxChars) return raw;
    const sliced = raw.slice(raw.length - maxChars);
    const nl = sliced.indexOf('\n');
    return nl >= 0 ? sliced.slice(nl + 1) : sliced;
  },
  clear: (): void => {
    try {
      localStorage.removeItem(LOG_KEY);
    } catch {
      // ignore
    }
  },
};
