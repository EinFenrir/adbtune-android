import type {
  ActionResult,
  AppEntry,
  DeviceAppRecord,
  GameInfo,
  NativeSettings,
  PersistedDeviceState,
  RamState,
  RamStatus,
  SavedList,
  ScreenState,
} from '../types/adbtune';
import { AppLog } from './adbtuneLog';
import { isPkg, LIST_NAME_REGEX, MAX_RATIO, MIN_SHORT, UNDO_SECONDS } from './adbtuneMath';
import { CORE_PROTECTED_PACKAGES, createInitialDeviceState } from './adbtuneSeed';

const DEVICE_STATE_KEY = 'adbtune.device.v1';

interface PendingUndo {
  prevSize: string | null;
  prevDpi: number | null;
  until: number;
}

export interface ActPayload {
  action: string;
  value?: string;
  pkg?: string;
  pkgs?: string[];
  scale?: string;
  fps?: string;
  name?: string;
}

function parseNumber(value: string, low: number, high: number): number {
  const n = Number(String(value).trim());
  if (!Number.isFinite(n) || n < low || n > high) {
    throw new Error(`Value must be between ${low} and ${high}.`);
  }
  return n;
}

function fmt(d: number): string {
  return d === Math.round(d) ? String(Math.round(d)) : String(d);
}

class AdbtuneEngine {
  private state: PersistedDeviceState;
  private pendingUndo: PendingUndo | null = null;
  private undoTimer: number | null = null;
  private closingFlag = false;
  private ramVersion = 0;

  constructor() {
    this.state = this.loadState();
    AppLog.i('App.onCreate v1.4.2 web-runtime ready');
    AppLog.i(`startWeb: listening on ${this.state.native.wifi ? '0.0.0.0' : '127.0.0.1'}:${this.state.native.port}`);
    AppLog.i('Adb: connected (browser simulation)');
  }

  private loadState(): PersistedDeviceState {
    try {
      const raw = localStorage.getItem(DEVICE_STATE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw) as PersistedDeviceState;
        if (parsed && Array.isArray(parsed.apps) && typeof parsed.w === 'number') {
          return parsed;
        }
      }
    } catch {
      // fall through to seed state
    }
    const seed = createInitialDeviceState();
    this.saveState(seed);
    return seed;
  }

  private saveState(next: PersistedDeviceState = this.state): void {
    try {
      localStorage.setItem(DEVICE_STATE_KEY, JSON.stringify(next));
    } catch {
      // ignore quota errors
    }
  }

  private isProtected(app: DeviceAppRecord): boolean {
    return Boolean(app.protected || CORE_PROTECTED_PACKAGES.has(app.pkg));
  }

  private memory(): [number, number] {
    const appRam = this.state.apps
      .filter((a) => a.running && !a.disabled)
      .reduce((sum, a) => sum + a.memMb, 0);
    const used = Math.min(this.state.totalRamMb - 256, this.state.baseUsedRamMb + appRam);
    const avail = Math.max(0, this.state.totalRamMb - used);
    return [avail, this.state.totalRamMb];
  }

  private currentScreenNow(): { now: string; nowDpi: number } {
    const now = this.state.overrideSize ?? `${this.state.w}x${this.state.h}`;
    const nowDpi = this.state.overrideDpi ?? this.state.dpi;
    return { now, nowDpi };
  }

  private clearUndoTimer(): void {
    if (this.undoTimer !== null) {
      window.clearTimeout(this.undoTimer);
      this.undoTimer = null;
    }
  }

  private scheduleUndo(until: number): void {
    this.clearUndoTimer();
    const delay = Math.max(0, until - Date.now());
    this.undoTimer = window.setTimeout(() => {
      if (this.pendingUndo) {
        this.restoreUndo();
      }
    }, delay);
  }

  private restoreUndo(): ActionResult {
    const undo = this.pendingUndo;
    this.clearUndoTimer();
    this.pendingUndo = null;
    if (!undo) return { ok: true, output: 'Nothing to undo.' };
    this.state.overrideSize = undo.prevSize;
    this.state.overrideDpi = undo.prevDpi;
    this.saveState();
    AppLog.d('Core.undo: ok');
    return { ok: true, output: 'Changed back.' };
  }

  private changeScreen(size: string, dpi: number): ActionResult {
    const cur = this.currentScreenNow();
    if (!this.pendingUndo && size === cur.now && dpi === cur.nowDpi) {
      AppLog.d(`Core.change: already ${size} @${dpi}, skipping`);
      return { ok: true, output: `Already ${size} at ${dpi} DPI.` };
    }
    const undo: PendingUndo = this.pendingUndo ?? {
      prevSize: this.state.overrideSize,
      prevDpi: this.state.overrideDpi,
      until: 0,
    };
    this.state.overrideSize = size;
    this.state.overrideDpi = dpi;
    undo.until = Date.now() + UNDO_SECONDS * 1000;
    this.pendingUndo = undo;
    this.scheduleUndo(undo.until);
    this.saveState();
    AppLog.d(`Core.change: applying ${size} @${dpi}`);
    return { ok: true, output: `${size} at ${dpi} DPI` };
  }

  private applyRatio(shortSide: number, ratio: number, wide: boolean): ActionResult {
    const { w, h, dpi } = this.state;
    const sp = Math.min(w, h);
    const lp = Math.max(w, h);
    const r = ratio === 0 ? lp / sp : ratio;
    if (!(r >= 1 && r <= MAX_RATIO)) {
      return { ok: false, output: 'Aspect ratio must be between 1:1 and 2.4:1.' };
    }
    let limit = Math.min(sp, Math.floor((lp / r + 1e-6) / 2) * 2);
    if (wide) {
      limit = Math.min(limit, Math.floor(sp / r + 1e-6) * 2);
    }
    if (shortSide < MIN_SHORT || shortSide > limit) {
      return {
        ok: false,
        output: `Resolution must be between ${MIN_SHORT} and ${limit} at this aspect ratio.`,
      };
    }
    const longSide = Math.floor((shortSide * r) / 2 + 0.5) * 2;
    const nextDpi = Math.floor((dpi * shortSide) / sp + 0.5);
    const size = !wide && w < h ? `${shortSide}x${longSide}` : `${longSide}x${shortSide}`;
    return this.changeScreen(size, nextDpi);
  }

  private screenAction(action: string, value: string): ActionResult {
    switch (action) {
      case 'screen_apply': {
        const parts = value.split(':');
        const shortSide = Number.parseInt(parts[0], 10);
        const ratio = parts.length < 2 || parts[1] === '' ? 0 : Number.parseFloat(parts[1]);
        const wide = parts.length > 2;
        if (!Number.isFinite(shortSide) || !Number.isFinite(ratio)) {
          return { ok: false, output: 'Invalid resolution request.' };
        }
        return this.applyRatio(shortSide, ratio, wide);
      }
      case 'screen_profile': {
        const parts = value.split(':');
        if (parts.length !== 2 || !/^\d{3,4}x\d{3,4}$/.test(parts[0])) {
          return { ok: false, output: 'Invalid profile.' };
        }
        const dpi = Math.round(parseNumber(parts[1], 72, 640));
        return this.changeScreen(parts[0], dpi);
      }
      case 'screen_keep':
        this.clearUndoTimer();
        this.pendingUndo = null;
        AppLog.d('Core.forget: resolution kept, undo cleared');
        return { ok: true, output: 'Resolution kept.' };
      case 'screen_undo':
        return this.restoreUndo();
      case 'screen_reset':
        this.clearUndoTimer();
        this.pendingUndo = null;
        this.state.overrideSize = null;
        this.state.overrideDpi = null;
        this.saveState();
        AppLog.d('Core.screen_reset: resetting to default');
        return { ok: true, output: "Resolution and DPI reset to the phone's defaults." };
      case 'screen_density': {
        const dpi = Math.round(parseNumber(value, 120, 640));
        this.state.overrideDpi = dpi;
        this.saveState();
        AppLog.d(`Core.screen_density: ${dpi}`);
        return { ok: true, output: `Density set to ${dpi} DPI.` };
      }
      case 'screen_anim': {
        const scale = parseNumber(value, 0, 2);
        this.state.animScale = scale;
        this.saveState();
        const t = fmt(scale);
        AppLog.d(`Core.screen_anim: ${t}`);
        return { ok: true, output: `Animation speed set to ${t}.` };
      }
      default:
        return { ok: false, output: 'Unknown action.' };
    }
  }

  private pkgList(items?: string[]): string[] {
    if (!items || !Array.isArray(items)) throw new Error('No apps picked.');
    const out = new Set<string>();
    for (const p of items) {
      if (!isPkg(p)) throw new Error('Bad package name.');
      out.add(p);
    }
    return [...out];
  }

  private async closeApps(items: string[] | null): Promise<ActionResult> {
    if (this.closingFlag) return { ok: true, output: 'Already closing apps…' };
    this.closingFlag = true;
    try {
      const keptSet = new Set(this.state.kept);
      const targets =
        items === null
          ? this.state.apps
              .filter(
                (a) =>
                  a.running &&
                  !a.disabled &&
                  (a.user || a.launchable) &&
                  !this.isProtected(a) &&
                  !keptSet.has(a.pkg)
              )
              .map((a) => a.pkg)
          : items.filter((p) => {
              if (!isPkg(p) || keptSet.has(p)) return false;
              const rec = this.state.apps.find((a) => a.pkg === p);
              return rec ? !this.isProtected(rec) : true;
            });

      if (targets.length === 0) return { ok: true, output: 'Nothing to close.' };

      await new Promise((resolve) => window.setTimeout(resolve, 420));

      let closed = 0;
      const failed: string[] = [];
      for (const pkg of targets) {
        const app = this.state.apps.find((a) => a.pkg === pkg);
        if (!app) {
          failed.push(pkg);
          continue;
        }
        if (app.running) {
          app.running = false;
          app.stopped = true;
          closed++;
        } else {
          app.stopped = true;
          closed++;
        }
      }

      this.saveState();
      let msg = closed > 0 ? 'Done.' : 'Could not close apps';
      if (failed.length > 0) {
        msg += `\nFailed: ${failed.slice(0, 5).join(', ')}${failed.length > 5 ? ` and ${failed.length - 5} more` : ''}`;
      }
      this.state.lastCloseResult = msg;
      this.saveState();
      AppLog.d(`Core.close: ${msg.replace(/\n/g, ' ')}`);
      return { ok: closed > 0 || failed.length === 0, output: msg };
    } finally {
      this.closingFlag = false;
      this.ramVersion++;
    }
  }

  private async ramAction(action: string, payload: ActPayload): Promise<ActionResult> {
    if (action === 'ram_close') {
      return this.closeApps(payload.pkgs ? this.pkgList(payload.pkgs) : null);
    }
    const name = (payload.name || '').trim();
    const pkg = payload.pkg || '';
    switch (action) {
      case 'ram_keep': {
        const set = new Set(this.state.kept);
        const before = set.size;
        for (const p of this.pkgList(payload.pkgs)) set.add(p);
        this.state.kept = [...set].sort();
        this.ramVersion++;
        this.saveState();
        const added = set.size - before;
        return { ok: true, output: added > 0 ? `Kept ${added} app(s).` : 'Already kept.' };
      }
      case 'ram_unkeep': {
        this.state.kept = this.state.kept.filter((p) => p !== pkg);
        this.ramVersion++;
        this.saveState();
        return { ok: true, output: 'Removed from kept apps.' };
      }
      case 'ram_list_save': {
        if (!LIST_NAME_REGEX.test(name)) {
          return { ok: false, output: 'Use letters, digits, - or _ for the list name.' };
        }
        const pkgs = this.pkgList(payload.pkgs);
        if (pkgs.length === 0) return { ok: false, output: 'Pick at least one app first.' };
        this.state.lists[name] = pkgs;
        this.ramVersion++;
        this.saveState();
        return { ok: true, output: `Saved '${name}' with ${pkgs.length} app(s).` };
      }
      case 'ram_list_delete': {
        if (!LIST_NAME_REGEX.test(name) || !this.state.lists[name]) {
          return { ok: false, output: 'That list does not exist.' };
        }
        delete this.state.lists[name];
        this.ramVersion++;
        this.saveState();
        return { ok: true, output: `Deleted '${name}'.` };
      }
      default:
        return { ok: false, output: 'Unknown action.' };
    }
  }

  public getScreenState(): ScreenState {
    const { now, nowDpi } = this.currentScreenNow();
    const left = this.pendingUndo
      ? Math.max(0, Math.round((this.pendingUndo.until - Date.now()) / 1000))
      : 0;
    if (this.pendingUndo && left === 0) {
      this.restoreUndo();
      const restored = this.currentScreenNow();
      return {
        w: this.state.w,
        h: this.state.h,
        dpi: this.state.dpi,
        now: restored.now,
        nowDpi: restored.nowDpi,
        left: 0,
        undoSeconds: UNDO_SECONDS,
        minShort: MIN_SHORT,
        animScale: this.state.animScale,
      };
    }
    return {
      w: this.state.w,
      h: this.state.h,
      dpi: this.state.dpi,
      now,
      nowDpi,
      left,
      undoSeconds: UNDO_SECONDS,
      minShort: MIN_SHORT,
      animScale: this.state.animScale,
    };
  }

  public listApps(): AppEntry[] {
    return [...this.state.apps]
      .sort((a, b) => {
        const cmp = a.name.toLowerCase().localeCompare(b.name.toLowerCase());
        return cmp !== 0 ? cmp : a.pkg.localeCompare(b.pkg);
      })
      .map((a) => ({
        pkg: a.pkg,
        name: a.name,
        user: a.user,
        disabled: a.disabled,
        active: !a.stopped && a.running && !a.disabled,
        used: a.used,
      }));
  }

  public getGameInfo(pkg: string): GameInfo {
    if (!isPkg(pkg)) return { ok: false, error: 'Bad package name.' };
    const app = this.state.apps.find((a) => a.pkg === pkg);
    if (!app) return { ok: false, error: 'App not found.' };
    return { ok: true, scale: app.scale, fps: app.fps };
  }

  public getRamStatus(): RamStatus {
    const [available, total] = this.memory();
    return {
      available,
      total,
      version: this.ramVersion,
      closing: this.closingFlag,
    };
  }

  public getRamState(): RamState {
    const keptSet = new Set(this.state.kept);
    const names = new Map(this.state.apps.map((a) => [a.pkg, a.name]));
    const running = this.state.apps
      .filter(
        (a) =>
          a.running &&
          !a.disabled &&
          (a.user || a.launchable) &&
          !this.isProtected(a) &&
          !keptSet.has(a.pkg)
      )
      .sort((a, b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase()))
      .map((a) => ({ pkg: a.pkg, name: a.name }));

    const kept = [...this.state.kept]
      .sort()
      .map((pkg) => ({ pkg, name: names.get(pkg) || pkg }));

    const lists: SavedList[] = Object.keys(this.state.lists)
      .sort()
      .map((name) => ({
        name,
        count: this.state.lists[name].length,
        pkgs: [...this.state.lists[name]],
      }));

    const [available, total] = this.memory();
    return {
      available,
      total,
      battery: { ...this.state.battery },
      running,
      kept,
      lists,
      version: this.ramVersion,
      closing: this.closingFlag,
    };
  }

  public async act(payload: ActPayload): Promise<ActionResult> {
    const { action, pkg = '', value = '' } = payload;
    try {
      if (action.startsWith('screen_')) {
        return this.screenAction(action, value);
      }
      if (action.startsWith('ram_')) {
        return await this.ramAction(action, payload);
      }
      if (!isPkg(pkg)) return { ok: false, output: 'Bad package name.' };
      const app = this.state.apps.find((a) => a.pkg === pkg);
      if (!app) return { ok: false, output: 'Package not found.' };

      if ((action === 'stop' || action === 'disable' || action === 'restrict') && this.isProtected(app)) {
        return { ok: false, output: 'Protected app, not touching it.' };
      }

      switch (action) {
        case 'launch':
          app.disabled = false;
          app.stopped = false;
          app.running = true;
          app.used = Date.now();
          this.ramVersion++;
          this.saveState();
          AppLog.d(`Web POST /api/act launch ${pkg}`);
          return { ok: true, output: `Events injected: 1` };
        case 'stop':
          app.running = false;
          app.stopped = true;
          this.ramVersion++;
          this.saveState();
          AppLog.d(`Web POST /api/act stop ${pkg}`);
          return { ok: true, output: '' };
        case 'disable':
          app.disabled = true;
          app.running = false;
          app.stopped = true;
          this.ramVersion++;
          this.saveState();
          AppLog.d(`Web POST /api/act disable ${pkg}`);
          return { ok: true, output: `Package ${pkg} new state: disabled-user` };
        case 'enable':
          app.disabled = false;
          this.ramVersion++;
          this.saveState();
          AppLog.d(`Web POST /api/act enable ${pkg}`);
          return { ok: true, output: `Package ${pkg} new state: enabled` };
        case 'restrict':
          app.restricted = true;
          this.saveState();
          AppLog.d(`Web POST /api/act restrict ${pkg}`);
          return { ok: true, output: 'RUN_ANY_IN_BACKGROUND set to ignore.' };
        case 'unrestrict':
          app.restricted = false;
          this.saveState();
          AppLog.d(`Web POST /api/act unrestrict ${pkg}`);
          return { ok: true, output: 'RUN_ANY_IN_BACKGROUND set to allow.' };
        case 'compile':
          await new Promise((resolve) => window.setTimeout(resolve, 450));
          app.compiled = true;
          this.saveState();
          AppLog.d(`Web POST /api/act compile ${pkg}`);
          return { ok: true, output: 'Success' };
        case 'compile_reset':
          await new Promise((resolve) => window.setTimeout(resolve, 350));
          app.compiled = false;
          this.saveState();
          AppLog.d(`Web POST /api/act compile_reset ${pkg}`);
          return { ok: true, output: 'Success' };
        case 'game': {
          const scale = payload.scale ? fmt(parseNumber(payload.scale, 0.3, 0.9)) : '';
          const fps = payload.fps ? String(Math.round(parseNumber(payload.fps, 20, 144))) : '';
          if (!scale && !fps) {
            return { ok: false, output: 'Choose a scale or an FPS value first.' };
          }
          app.scale = scale;
          app.fps = fps;
          this.saveState();
          AppLog.d(`Web POST /api/act game ${pkg} scale=${scale || 'disable'} fps=${fps || 'default'}`);
          return {
            ok: true,
            output: `Game config updated (${scale ? `${Math.round(Number(scale) * 100)}%` : 'default scale'}${fps ? `, ${fps} FPS` : ''}).`,
          };
        }
        case 'game_reset':
          app.scale = '';
          app.fps = '';
          this.saveState();
          AppLog.d(`Web POST /api/act game_reset ${pkg}`);
          return { ok: true, output: 'Game config reset.' };
        default:
          return { ok: false, output: 'Unknown action.' };
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Unknown error';
      return { ok: false, output: msg };
    }
  }

  public getNativeSettings(): NativeSettings {
    return { ...this.state.native };
  }

  public setWifi(on: boolean): NativeSettings {
    this.state.native.wifi = on;
    this.saveState();
    AppLog.i(`startWeb: listening on ${on ? '0.0.0.0' : '127.0.0.1'}:${this.state.native.port}`);
    return this.getNativeSettings();
  }

  public setIdleSeconds(sec: number): NativeSettings {
    this.state.native.idleSec = sec;
    this.saveState();
    const label = sec === 0 ? 'never' : sec < 60 ? `${sec}s` : `${sec / 60}m`;
    AppLog.i(`Auto-close set to ${label}`);
    return this.getNativeSettings();
  }

  public toggleNotifAccess(): NativeSettings {
    this.state.native.notifAccess = !this.state.native.notifAccess;
    this.saveState();
    AppLog.i(`Notification access: ${this.state.native.notifAccess ? 'allowed' : 'off'}`);
    return this.getNativeSettings();
  }

  public pairWithCode(code: string): { ok: boolean; message: string; settings: NativeSettings } {
    AppLog.i('Pairing.pair started');
    const trimmed = code.trim();
    if (!/^\d{6}$/.test(trimmed)) {
      AppLog.w(`Pairing: invalid code length=${trimmed.length}`);
      return {
        ok: false,
        message: 'Code must be 6 digits. Try again.',
        settings: this.getNativeSettings(),
      };
    }
    this.state.native.paired = true;
    this.state.native.connected = true;
    this.state.native.lastError = '';
    this.saveState();
    AppLog.i('Pairing: grantAll error=null');
    return {
      ok: true,
      message: 'Done. adbtune is ready.',
      settings: this.getNativeSettings(),
    };
  }
}

export const adbtuneEngine = new AdbtuneEngine();
