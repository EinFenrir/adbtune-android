import type { PointerEvent as ReactPointerEvent } from 'react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { AppDialog } from './components/AppDialog';
import { AppsCard } from './components/AppsCard';
import { MenuDialogs } from './components/MenuDialogs';
import type { ModalPromptRequest } from './components/PromptDialog';
import { PromptDialog } from './components/PromptDialog';
import { RamCard } from './components/RamCard';
import { ScreenCard } from './components/ScreenCard';
import { Toast } from './components/Toast';
import { adbtuneEngine } from './lib/adbtuneCore';
import { adoptScreenValues, LIST_NAME_REGEX, maxShort, MIN_SHORT, RATIOS } from './lib/adbtuneMath';
import type {
  AppEntry,
  CardId,
  MenuDialogKind,
  NativeSettings,
  RamState,
  SavedList,
  ScreenProfile,
  ScreenState,
  SortMode,
  ToastState,
} from './types/adbtune';

const DEFAULT_ORDER: CardId[] = ['resCard', 'appsCard', 'ramCard'];

function readBoolStorage(key: string, fallback: boolean): boolean {
  try {
    const val = localStorage.getItem(key);
    if (val === null) return fallback;
    return val === '1';
  } catch {
    return fallback;
  }
}

function readOrder(): CardId[] {
  try {
    const saved = JSON.parse(localStorage.getItem('adbtune.order') || '[]') as unknown;
    if (Array.isArray(saved)) {
      const valid = saved.filter((id): id is CardId => DEFAULT_ORDER.includes(id as CardId));
      const merged = [...valid];
      for (const id of DEFAULT_ORDER) {
        if (!merged.includes(id)) merged.push(id);
      }
      return merged;
    }
  } catch {
    // ignore
  }
  return [...DEFAULT_ORDER];
}

function readProfiles(): ScreenProfile[] {
  try {
    const parsed = JSON.parse(localStorage.getItem('adbtune.profiles') || '[]') as unknown;
    return Array.isArray(parsed) ? (parsed as ScreenProfile[]) : [];
  } catch {
    return [];
  }
}

function readSavedSort(): SortMode {
  try {
    const val = localStorage.getItem('adbtune.sort');
    return val === 'used' ? 'used' : 'name';
  } catch {
    return 'name';
  }
}

export default function App() {
  const wrapRef = useRef<HTMLDivElement>(null);
  const toastTimerRef = useRef<number>(0);
  const toastIdRef = useRef(0);
  const wasOpenRef = useRef<Record<CardId, boolean> | null>(null);
  const screenInitRef = useRef(false);
  const prevScreenRef = useRef<ScreenState | null>(null);

  const [screen, setScreen] = useState<ScreenState | null>(null);
  const [screenError, setScreenError] = useState('');
  const [shortSide, setShortSide] = useState(1080);
  const [ratioName, setRatioName] = useState('Default');
  const [ratio, setRatio] = useState(0);
  const [hz, setHz] = useState(false);
  const [screenBusy, setScreenBusy] = useState(false);
  const [profiles, setProfiles] = useState<ScreenProfile[]>(() => readProfiles());

  const [apps, setApps] = useState<AppEntry[]>([]);
  const [appsLoading, setAppsLoading] = useState(true);
  const [appsError, setAppsError] = useState('');
  const [sort, setSort] = useState<SortMode>(() => readSavedSort());
  const [savedSort, setSavedSort] = useState<SortMode>(() => readSavedSort());
  const [selectedApp, setSelectedApp] = useState<AppEntry | null>(null);

  const [ram, setRam] = useState<RamState | null>(null);
  const [ramError, setRamError] = useState('');
  const [ramBusy, setRamBusy] = useState(false);
  const [ramClosing, setRamClosing] = useState(false);
  const [ramSelected, setRamSelected] = useState<Set<string>>(() => new Set());
  const ramVersionRef = useRef(-1);

  const [cardOrder, setCardOrder] = useState<CardId[]>(() => readOrder());
  const [cardOpen, setCardOpen] = useState<Record<CardId, boolean>>(() => ({
    resCard: readBoolStorage('adbtune.resCard.open', true),
    appsCard: readBoolStorage('adbtune.appsCard.open', true),
    ramCard: readBoolStorage('adbtune.ramCard.open', true),
  }));
  const [editing, setEditing] = useState(false);

  const [menuKind, setMenuKind] = useState<MenuDialogKind>(null);
  const [nativeSettings, setNativeSettings] = useState<NativeSettings>(() => adbtuneEngine.getNativeSettings());

  const [toast, setToast] = useState<ToastState | null>(null);
  const [toastVisible, setToastVisible] = useState(false);
  const [modalPrompt, setModalPrompt] = useState<ModalPromptRequest | null>(null);

  const showToast = useCallback((text: string, ok = true) => {
    const id = ++toastIdRef.current;
    setToast({ id, text, ok });
    setToastVisible(true);
    window.clearTimeout(toastTimerRef.current);
    toastTimerRef.current = window.setTimeout(() => {
      setToastVisible(false);
    }, 4500);
  }, []);

  const askConfirm = useCallback((message: string, danger = false): Promise<boolean> => {
    return new Promise((resolve) => {
      setModalPrompt({
        kind: 'confirm',
        message,
        danger,
        confirmLabel: 'OK',
        onResolve: (accepted) => {
          setModalPrompt(null);
          resolve(accepted);
        },
      });
    });
  }, []);

  const askPrompt = useCallback((message: string, defaultValue = ''): Promise<string | null> => {
    return new Promise((resolve) => {
      setModalPrompt({
        kind: 'prompt',
        message,
        defaultValue,
        confirmLabel: 'OK',
        onResolve: (val) => {
          setModalPrompt(null);
          resolve(val);
        },
      });
    });
  }, []);

  const adoptFromScreen = useCallback((d: ScreenState) => {
    const adopted = adoptScreenValues(d.w, d.h, d.now);
    const max = maxShort(d.w, d.h, adopted.ratio, adopted.hz);
    setRatioName(adopted.ratioName);
    setRatio(adopted.ratio);
    setHz(adopted.hz);
    setShortSide(Math.max(MIN_SHORT, Math.min(max, adopted.shortSide)));
  }, []);

  const refreshScreen = useCallback(() => {
    try {
      const d = adbtuneEngine.getScreenState();
      const prev = prevScreenRef.current;
      const wasWaiting = Boolean(prev && prev.left > 0);
      const waiting = d.left > 0;
      if (!screenInitRef.current) {
        screenInitRef.current = true;
        adoptFromScreen(d);
      } else if (!waiting && prev && (wasWaiting || prev.now !== d.now || prev.nowDpi !== d.nowDpi)) {
        adoptFromScreen(d);
      }
      prevScreenRef.current = d;
      setScreen(d);
      setScreenError('');
    } catch (err) {
      setScreenError(err instanceof Error ? err.message : 'Unavailable');
    }
  }, [adoptFromScreen]);

  const loadApps = useCallback((): AppEntry[] => {
    try {
      const list = adbtuneEngine.listApps();
      setApps(list);
      setAppsError('');
      setAppsLoading(false);
      return list;
    } catch (err) {
      setAppsError(err instanceof Error ? err.message : 'Failed to load apps');
      setAppsLoading(false);
      return [];
    }
  }, []);

  const loadRam = useCallback(() => {
    try {
      const d = adbtuneEngine.getRamState();
      setRam(d);
      setRamError('');
      setRamClosing(d.closing);
      ramVersionRef.current = d.version;
      const runSet = new Set(d.running.map((a) => a.pkg));
      setRamSelected((prev) => {
        const next = new Set<string>();
        for (const p of prev) {
          if (runSet.has(p)) next.add(p);
        }
        return next;
      });
    } catch (err) {
      setRamError(err instanceof Error ? err.message : 'Not available');
    }
  }, []);

  useEffect(() => {
    refreshScreen();
    loadApps();
    loadRam();
  }, [refreshScreen, loadApps, loadRam]);

  // Poll screen countdown every 1s when unconfirmed, otherwise every 10s.
  useEffect(() => {
    const ms = screen && screen.left > 0 ? 1000 : 10000;
    const timer = window.setTimeout(() => {
      if (!document.hidden) refreshScreen();
    }, ms);
    return () => window.clearTimeout(timer);
  }, [screen, refreshScreen]);

  // Poll lightweight RAM status every 3s (matches page.html setInterval(pollStatus, 3000)).
  useEffect(() => {
    const id = window.setInterval(() => {
      if (document.hidden || ramBusy) return;
      const status = adbtuneEngine.getRamStatus();
      setRamClosing(status.closing);
      if (status.version !== ramVersionRef.current) {
        loadRam();
      } else {
        setRam((prev) => (prev ? { ...prev, available: status.available, total: status.total } : prev));
      }
    }, 3000);
    return () => window.clearInterval(id);
  }, [ramBusy, loadRam]);

  const handleCardToggle = (id: CardId, isOpen: boolean) => {
    if (editing) return;
    setCardOpen((prev) => {
      const next = { ...prev, [id]: isOpen };
      try {
        localStorage.setItem(`adbtune.${id}.open`, isOpen ? '1' : '0');
      } catch {
        // ignore
      }
      return next;
    });
    if (id === 'ramCard' && isOpen && !ramBusy) {
      loadRam();
    }
  };

  const handleToggleEdit = () => {
    if (!editing) {
      wasOpenRef.current = { ...cardOpen };
      setEditing(true);
      setCardOpen({ resCard: false, appsCard: false, ramCard: false });
    } else {
      try {
        localStorage.setItem('adbtune.order', JSON.stringify(cardOrder));
      } catch {
        // ignore
      }
      setEditing(false);
      if (wasOpenRef.current) {
        setCardOpen(wasOpenRef.current);
      }
    }
  };

  const handleGripPointerDown = (cardId: CardId) => (e: ReactPointerEvent<HTMLSpanElement>) => {
    e.preventDefault();
    const onMove = (ev: PointerEvent) => {
      const wrap = wrapRef.current;
      if (!wrap) return;
      const cardEls = cardOrder
        .filter((id) => id !== cardId)
        .map((id) => ({ id, el: document.getElementById(id) }))
        .filter((x): x is { id: CardId; el: HTMLElement } => Boolean(x.el));
      const target = cardEls.find((x) => {
        const rect = x.el.getBoundingClientRect();
        return ev.clientY < rect.top + rect.height / 2;
      });
      setCardOrder((prev) => {
        const rest = prev.filter((id) => id !== cardId);
        if (!target) return [...rest, cardId];
        const idx = rest.indexOf(target.id);
        if (idx < 0) return prev;
        const next = [...rest];
        next.splice(idx, 0, cardId);
        return next;
      });
    };
    const onUp = () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
      window.removeEventListener('pointercancel', onUp);
    };
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
    window.addEventListener('pointercancel', onUp);
  };

  const handleRatioChange = (nextName: string) => {
    const found = RATIOS.find((r) => r.name === nextName) ?? RATIOS[0];
    setRatioName(found.name);
    setRatio(found.value);
    if (screen) {
      const max = maxShort(screen.w, screen.h, found.value, hz);
      setShortSide((prev) => Math.max(MIN_SHORT, Math.min(max, prev)));
    }
  };

  const handleHzChange = (nextHz: boolean) => {
    setHz(nextHz);
    if (screen) {
      const max = maxShort(screen.w, screen.h, ratio, nextHz);
      setShortSide((prev) => Math.max(MIN_SHORT, Math.min(max, prev)));
    }
  };

  const screenAction = async (action: string, value = '', label?: string) => {
    const urgent = action === 'screen_keep' || action === 'screen_undo';
    if (!urgent && screenBusy) {
      showToast('Still waiting on the previous screen change…', false);
      return;
    }
    if (!urgent) {
      setScreenBusy(true);
      if (label) showToast(label, true);
    }
    try {
      const r = await adbtuneEngine.act({ action, value });
      showToast(r.ok ? r.output || 'Done.' : `Failed: ${r.output || 'unknown error'}`, r.ok);
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'Request failed', false);
    } finally {
      if (!urgent) setScreenBusy(false);
      refreshScreen();
    }
  };

  const saveProfiles = (list: ScreenProfile[]) => {
    setProfiles(list);
    try {
      localStorage.setItem('adbtune.profiles', JSON.stringify(list));
    } catch {
      // ignore
    }
  };

  const handleSaveProfile = async () => {
    if (!screen) return;
    const size = screen.now;
    const dpi = screen.nowDpi;
    const name = ((await askPrompt('Profile name:', `${size} · ${dpi} DPI`)) || '').trim();
    if (name) {
      saveProfiles([...profiles.filter((p) => p.name !== name), { name, size, dpi }]);
    }
  };

  const handleDeleteProfile = async (index: number, profile: ScreenProfile) => {
    const ok = await askConfirm(`Delete profile "${profile.name}"?`, true);
    if (ok) saveProfiles(profiles.filter((_, j) => j !== index));
  };

  const ramAction = async (action: string, extra?: { pkgs?: string[]; pkg?: string; name?: string }) => {
    if (ramBusy || ramClosing) return;
    setRamBusy(true);
    let text = '';
    let ok = false;
    try {
      const r = await adbtuneEngine.act({ action, ...extra });
      text = r.ok ? r.output || 'Done.' : `Failed: ${r.output || 'unknown error'}`;
      ok = r.ok;
    } catch (err) {
      text = err instanceof Error ? err.message : 'Request failed';
      ok = false;
    }
    setRamBusy(false);
    loadRam();
    showToast(text, ok);
  };

  const handleSaveList = async () => {
    if (!ramSelected.size) return;
    const name = ((await askPrompt('List name:')) || '').trim();
    if (!name) return;
    if (!LIST_NAME_REGEX.test(name)) {
      showToast('Use letters, digits, - or _ for the list name.', false);
      return;
    }
    const exists = (ram?.lists ?? []).some((l) => l.name === name);
    if (exists) {
      const ok = await askConfirm(`Overwrite the list "${name}"?`, false);
      if (!ok) return;
    }
    await ramAction('ram_list_save', { name, pkgs: [...ramSelected] });
  };

  const handleSelectList = (list: SavedList) => {
    const run = new Set((ram?.running ?? []).map((a) => a.pkg));
    let n = 0;
    const next = new Set(ramSelected);
    for (const p of list.pkgs) {
      if (run.has(p)) {
        next.add(p);
        n++;
      }
    }
    if (!n) {
      showToast(`None of the apps in "${list.name}" are running right now.`, false);
      return;
    }
    setRamSelected(next);
    showToast(`Selected ${n} app${n === 1 ? '' : 's'} from "${list.name}".`, true);
  };

  const handleToggleSort = () => {
    setSort((prev) => (prev === 'used' ? 'name' : 'used'));
    loadApps();
  };

  const handleRememberSort = () => {
    try {
      localStorage.setItem('adbtune.sort', sort);
    } catch {
      // ignore
    }
    setSavedSort(sort);
  };

  const renderCard = (id: CardId) => {
    if (id === 'resCard') {
      return (
        <ScreenCard
          key={id}
          state={screen}
          errorText={screenError}
          open={cardOpen.resCard}
          editing={editing}
          busy={screenBusy}
          shortSide={shortSide}
          ratioName={ratioName}
          ratio={ratio}
          hz={hz}
          profiles={profiles}
          onToggle={(isOpen) => handleCardToggle('resCard', isOpen)}
          onGripPointerDown={handleGripPointerDown('resCard')}
          onShortSideChange={setShortSide}
          onRatioChange={handleRatioChange}
          onHzChange={handleHzChange}
          onApply={() => screenAction('screen_apply', `${shortSide}:${ratio}${hz ? ':h' : ''}`, 'Applying resolution…')}
          onReset={async () => {
            if (await askConfirm("Reset to the phone's default resolution and DPI?", false)) {
              screenAction('screen_reset', '', 'Resetting screen…');
            }
          }}
          onKeep={() => screenAction('screen_keep')}
          onUndo={() => screenAction('screen_undo', '', 'Reverting resolution…')}
          onDensitySet={(v) => {
            const trimmed = v.trim();
            if (!/^\d+$/.test(trimmed)) {
              showToast('Enter a DPI number from 120 to 640.', false);
              return;
            }
            screenAction('screen_density', trimmed, 'Setting density…');
          }}
          onAnimSet={(v) => screenAction('screen_anim', v, 'Setting animation speed…')}
          onProfileApply={(p) => screenAction('screen_profile', `${p.size}:${p.dpi}`, `Applying profile "${p.name}"…`)}
          onProfileDelete={handleDeleteProfile}
          onSaveProfile={handleSaveProfile}
        />
      );
    }

    if (id === 'appsCard') {
      return (
        <AppsCard
          key={id}
          apps={apps}
          loading={appsLoading}
          errorText={appsError}
          open={cardOpen.appsCard}
          editing={editing}
          sort={sort}
          showRememberPrompt={sort !== savedSort}
          onToggle={(isOpen) => handleCardToggle('appsCard', isOpen)}
          onGripPointerDown={handleGripPointerDown('appsCard')}
          onToggleSort={handleToggleSort}
          onRememberSort={handleRememberSort}
          onOpenApp={setSelectedApp}
        />
      );
    }

    return (
      <RamCard
        key={id}
        ram={ram}
        errorText={ramError}
        open={cardOpen.ramCard}
        editing={editing}
        busy={ramBusy}
        closing={ramClosing}
        selected={ramSelected}
        onToggle={(isOpen) => handleCardToggle('ramCard', isOpen)}
        onGripPointerDown={handleGripPointerDown('ramCard')}
        onToggleSelect={(pkg, checked) => {
          setRamSelected((prev) => {
            const next = new Set(prev);
            if (checked) next.add(pkg);
            else next.delete(pkg);
            return next;
          });
        }}
        onCloseSelected={async () => {
          const n = ramSelected.size;
          if (!n) return;
          if (await askConfirm(`Force stop ${n} selected app${n === 1 ? '' : 's'}?`, true)) {
            ramAction('ram_close', { pkgs: [...ramSelected] });
          }
        }}
        onCloseAll={async () => {
          const n = ram?.running.length ?? 0;
          if (!n) return;
          if (await askConfirm(`Force stop all ${n} running app${n === 1 ? '' : 's'}?`, true)) {
            ramAction('ram_close', {});
          }
        }}
        onKeepSelected={() => {
          if (ramSelected.size) ramAction('ram_keep', { pkgs: [...ramSelected] });
        }}
        onSaveSelected={handleSaveList}
        onRefresh={loadRam}
        onUnkeep={async (pkg, name) => {
          if (await askConfirm(`Stop keeping ${name}?`, true)) {
            ramAction('ram_unkeep', { pkg });
          }
        }}
        onSelectList={handleSelectList}
        onCloseList={async (l) => {
          if (await askConfirm(`Force stop the ${l.count} app${l.count === 1 ? '' : 's'} in "${l.name}"?`, true)) {
            ramAction('ram_close', { pkgs: l.pkgs });
          }
        }}
        onDeleteList={async (l) => {
          if (await askConfirm(`Delete the list "${l.name}"?`, true)) {
            ramAction('ram_list_delete', { name: l.name });
          }
        }}
      />
    );
  };

  const dotClass = screen ? 'dot ok' : screenError ? 'dot bad' : 'dot';
  const statusText = screen ? 'Connected' : screenError ? 'Not connected' : 'Connecting…';

  return (
    <>
      <div className={`wrap${editing ? ' editing' : ''}`} ref={wrapRef}>
        <header>
          <button
            type="button"
            className="icon"
            id="menuBtn"
            aria-label="Menu"
            onClick={() => setMenuKind('menu')}
          >
            <svg
              viewBox="0 0 24 24"
              width="18"
              height="18"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M4 6h16M4 12h16M4 18h16" />
            </svg>
          </button>
          <h1>adbtune</h1>
          <span className={dotClass} id="dot" title="Connection status" />
          <span className="muted small" id="status">
            {statusText}
          </span>
          <button
            type="button"
            className="icon"
            id="editBtn"
            style={{ marginLeft: 'auto' }}
            aria-label="Arrange sections"
            onClick={handleToggleEdit}
          >
            {editing ? (
              'Save'
            ) : (
              <svg
                viewBox="0 0 24 24"
                width="18"
                height="18"
                fill="none"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <path d="M4 20h4L19 9l-4-4L4 16z" />
              </svg>
            )}
          </button>
        </header>

        {cardOrder.map(renderCard)}
      </div>

      <AppDialog
        app={selectedApp}
        onClose={() => setSelectedApp(null)}
        onConfirm={askConfirm}
        onAppsChanged={(pkg) => {
          const updated = loadApps();
          loadRam();
          const found = updated.find((a) => a.pkg === pkg) ?? null;
          setSelectedApp(found);
          return found;
        }}
      />

      <MenuDialogs
        active={menuKind}
        settings={nativeSettings}
        onSelectKind={setMenuKind}
        onToggleWifi={() => {
          const next = adbtuneEngine.setWifi(!nativeSettings.wifi);
          setNativeSettings(next);
        }}
        onSelectIdle={(sec) => {
          const next = adbtuneEngine.setIdleSeconds(sec);
          setNativeSettings(next);
        }}
        onToggleNotifAccess={() => {
          const next = adbtuneEngine.toggleNotifAccess();
          setNativeSettings(next);
          showToast(`Notification access ${next.notifAccess ? 'enabled' : 'disabled'}.`, true);
        }}
        onPairSubmit={(code) => {
          const res = adbtuneEngine.pairWithCode(code);
          setNativeSettings(res.settings);
          return { ok: res.ok, message: res.message };
        }}
        onToast={showToast}
      />

      <PromptDialog request={modalPrompt} />
      <Toast toast={toast} visible={toastVisible} />
    </>
  );
}
