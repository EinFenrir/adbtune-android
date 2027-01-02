import type { RatioOption } from '../types/adbtune';

export const UNDO_SECONDS = 15;
export const MIN_SHORT = 320;
export const MAX_RATIO = 2.4;

export const RATIOS: RatioOption[] = [
  { name: 'Default', value: 0 },
  { name: '16:9', value: 16 / 9 },
  { name: '18:9', value: 2 },
  { name: '19.5:9', value: 13 / 6 },
  { name: '20:9', value: 20 / 9 },
  { name: '21:9', value: 7 / 3 },
  { name: '16:10', value: 16 / 10 },
  { name: '3:2', value: 3 / 2 },
  { name: '4:3', value: 4 / 3 },
  { name: '5:4', value: 5 / 4 },
];

export const PKG_REGEX = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)*$/;
export const LIST_NAME_REGEX = /^[A-Za-z0-9_-]+$/;

export function isPkg(value: string): boolean {
  return PKG_REGEX.test(value);
}

export function fmtNum(d: number): string {
  return Number.isInteger(d) ? String(d) : String(d);
}

export function gcd(a: number, b: number): number {
  let x = a;
  let y = b;
  while (y) {
    const t = x % y;
    x = y;
    y = t;
  }
  return x || 1;
}

export function dims(w: number, h: number): { sp: number; lp: number } {
  return { sp: Math.min(w, h), lp: Math.max(w, h) };
}

export function effectiveRatio(w: number, h: number, ratio: number): number {
  const { sp, lp } = dims(w, h);
  return ratio || lp / sp;
}

export function maxShort(w: number, h: number, ratio: number, hz: boolean): number {
  const { sp, lp } = dims(w, h);
  const r = effectiveRatio(w, h, ratio);
  let limit = Math.min(sp, Math.floor(lp / r / 2 + 1e-9) * 2);
  if (hz) {
    limit = Math.min(limit, Math.floor(sp / r + 1e-9) * 2);
  }
  return Math.max(MIN_SHORT, limit);
}

export function calcResolution(
  w: number,
  h: number,
  baseDpi: number,
  shortSide: number,
  ratio: number,
  hz: boolean
): { w: number; h: number; dpi: number } {
  const { sp } = dims(w, h);
  const r = effectiveRatio(w, h, ratio);
  const longSide = Math.floor((shortSide * r) / 2 + 0.5) * 2;
  const dpi = Math.floor((baseDpi * shortSide) / sp + 0.5);
  const portrait = !hz && w < h;
  return {
    w: portrait ? shortSide : longSide,
    h: portrait ? longSide : shortSide,
    dpi,
  };
}

export function flipRatioLabel(name: string, hz: boolean): string {
  return hz || !name.includes(':') ? name : name.split(':').reverse().join(':');
}

export function formatRatioText(
  w: number,
  h: number,
  ratioName: string,
  hz: boolean
): string {
  if (ratioName !== 'Default') {
    return flipRatioLabel(ratioName, hz);
  }
  const { sp, lp } = dims(w, h);
  const g = gcd(lp, sp);
  return flipRatioLabel(`${lp / g}:${sp / g}`, hz);
}

export function buildPresetChips(w: number, h: number): number[] {
  const sp = Math.min(w, h);
  const chips: number[] = [];
  for (const s of [sp, 1080, 900, 720, 540, 480, 360]) {
    if (s <= sp && !chips.includes(s)) {
      chips.push(s);
    }
  }
  return chips;
}

export function adoptScreenValues(
  w: number,
  h: number,
  now: string
): { shortSide: number; ratioName: string; ratio: number; hz: boolean } {
  const sp = Math.min(w, h);
  let startShort = sp;
  let startName = 'Default';
  let startRatio = 0;
  const m = /^(\d+)x(\d+)$/.exec(now);
  if (m) {
    const nw = Number(m[1]);
    const nh = Number(m[2]);
    const cs = Math.min(nw, nh);
    const cr = Math.max(nw, nh) / cs;
    if (cs >= MIN_SHORT && cs <= sp && !(nw === w && nh === h)) {
      const match = RATIOS.find((item) => item.value && Math.abs(item.value - cr) < 0.005);
      if (match) {
        startShort = cs;
        startName = match.name;
        startRatio = match.value;
      }
    }
  }
  const hz = Boolean(m && Number(m[1]) > Number(m[2]) && w < h);
  return { shortSide: startShort, ratioName: startName, ratio: startRatio, hz };
}

export function formatPerfText(scale?: string, fps?: string): string {
  const bits: string[] = [];
  if (scale) bits.push(`${Math.round(parseFloat(scale) * 100)}%`);
  if (fps) bits.push(`${fps} FPS`);
  return bits.length ? bits.join(' · ') : 'Default';
}
