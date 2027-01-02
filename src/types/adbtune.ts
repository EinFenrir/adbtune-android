export type CardId = 'resCard' | 'appsCard' | 'ramCard';

export type SortMode = 'name' | 'used';

export interface RatioOption {
  name: string;
  value: number;
}

export interface ScreenState {
  w: number;
  h: number;
  dpi: number;
  now: string;
  nowDpi: number;
  left: number;
  undoSeconds: number;
  minShort: number;
  animScale?: number;
}

export interface ScreenProfile {
  name: string;
  size: string;
  dpi: number;
}

export interface AppEntry {
  pkg: string;
  name: string;
  user: boolean;
  disabled: boolean;
  active: boolean;
  used: number;
}

export interface GameInfo {
  ok: boolean;
  scale?: string;
  fps?: string;
  error?: string;
}

export interface BatteryInfo {
  level?: number;
  status?: string;
  temp?: number;
  voltage?: number;
}

export interface RamAppRef {
  pkg: string;
  name: string;
}

export interface SavedList {
  name: string;
  count: number;
  pkgs: string[];
}

export interface RamState {
  available: number;
  total: number;
  battery: BatteryInfo;
  running: RamAppRef[];
  kept: RamAppRef[];
  lists: SavedList[];
  version: number;
  closing: boolean;
}

export interface RamStatus {
  available: number;
  total: number;
  version: number;
  closing: boolean;
}

export interface ActionResult {
  ok: boolean;
  output: string;
}

export interface ToastState {
  id: number;
  text: string;
  ok: boolean;
}

export interface NativeSettings {
  paired: boolean;
  notifAccess: boolean;
  connected: boolean;
  lastError: string;
  wifi: boolean;
  wifiIp: string;
  port: number;
  idleSec: number;
}

export type MenuDialogKind = null | 'menu' | 'setup' | 'pair' | 'wifi' | 'autoclose' | 'log';

export interface DeviceAppRecord {
  pkg: string;
  name: string;
  user: boolean;
  disabled: boolean;
  stopped: boolean;
  launchable: boolean;
  running: boolean;
  used: number;
  memMb: number;
  restricted: boolean;
  compiled: boolean;
  scale: string;
  fps: string;
  protected?: boolean;
}

export interface PersistedDeviceState {
  w: number;
  h: number;
  dpi: number;
  overrideSize: string | null;
  overrideDpi: number | null;
  animScale: number;
  totalRamMb: number;
  baseUsedRamMb: number;
  battery: BatteryInfo;
  kept: string[];
  lists: Record<string, string[]>;
  apps: DeviceAppRecord[];
  lastCloseResult: string | null;
  native: NativeSettings;
}
