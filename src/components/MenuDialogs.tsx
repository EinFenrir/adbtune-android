import { useEffect, useRef, useState } from 'react';
import type { MenuDialogKind, NativeSettings } from '../types/adbtune';
import { AppLog } from '../lib/adbtuneLog';

const IDLE_CHOICES: Array<{ seconds: number; label: string }> = [
  { seconds: 10, label: 'After 10 seconds' },
  { seconds: 15, label: 'After 15 seconds' },
  { seconds: 30, label: 'After 30 seconds' },
  { seconds: 60, label: 'After 1 minute' },
  { seconds: 300, label: 'After 5 minutes' },
  { seconds: 900, label: 'After 15 minutes' },
  { seconds: 0, label: 'Never' },
];

interface MenuDialogsProps {
  active: MenuDialogKind;
  settings: NativeSettings;
  onSelectKind: (kind: MenuDialogKind) => void;
  onToggleWifi: () => void;
  onSelectIdle: (seconds: number) => void;
  onToggleNotifAccess: () => void;
  onPairSubmit: (code: string) => { ok: boolean; message: string };
  onToast: (text: string, ok: boolean) => void;
}

export function MenuDialogs({
  active,
  settings,
  onSelectKind,
  onToggleWifi,
  onSelectIdle,
  onToggleNotifAccess,
  onPairSubmit,
  onToast,
}: MenuDialogsProps) {
  const ref = useRef<HTMLDialogElement>(null);
  const logRef = useRef<HTMLPreElement>(null);
  const [pairCode, setPairCode] = useState('');
  const [pairMsg, setPairMsg] = useState<{ text: string; ok: boolean } | null>(null);
  const [logText, setLogText] = useState('');

  useEffect(() => {
    const dlg = ref.current;
    if (!dlg) return;
    if (active) {
      if (active === 'pair') {
        setPairCode('');
        setPairMsg(null);
      }
      if (active === 'log') {
        setLogText(AppLog.tail(16000));
        window.setTimeout(() => {
          if (logRef.current) logRef.current.scrollTop = logRef.current.scrollHeight;
        }, 0);
      }
      if (!dlg.open) dlg.showModal();
    } else if (dlg.open) {
      dlg.close();
    }
  }, [active]);

  const close = () => onSelectKind(null);

  const handleCopyLog = async () => {
    try {
      await navigator.clipboard.writeText(logText);
      onToast('Copied log', true);
    } catch {
      onToast('Could not copy log', false);
    }
  };

  const handleClearLog = () => {
    AppLog.clear();
    setLogText(AppLog.tail(16000));
    onToast('Log cleared', true);
  };

  const setupStatus = settings.connected
    ? 'Connected.'
    : `Not connected.${settings.lastError ? `\n${settings.lastError}` : ''}`;

  return (
    <dialog
      ref={ref}
      onCancel={(e) => {
        e.preventDefault();
        close();
      }}
      onClick={(e) => {
        if (e.target === ref.current) close();
      }}
    >
      {active === 'menu' && (
        <>
          <div className="dlgHead">
            <b>adbtune</b>
            <button type="button" className="icon" aria-label="Close" onClick={close}>
              &times;
            </button>
          </div>
          <div className="menuList">
            <button type="button" className="menuItem" onClick={() => onSelectKind('setup')}>
              Setup
            </button>
            <button type="button" className="menuItem" onClick={() => onSelectKind('wifi')}>
              Wi-Fi access
            </button>
            <button type="button" className="menuItem" onClick={() => onSelectKind('autoclose')}>
              Auto-close
            </button>
            <button type="button" className="menuItem" onClick={() => onSelectKind('log')}>
              Log
            </button>
          </div>
        </>
      )}

      {active === 'setup' && (
        <>
          <div className="dlgHead">
            <b>Setup</b>
            <button type="button" className="icon" aria-label="Close" onClick={close}>
              &times;
            </button>
          </div>
          <p className="modalText">
            {setupStatus}
            {settings.paired ? '\nPaired.' : ''}
            {'\n\nPair: tap Pair, then type the code from Wireless debugging into the notification.\nMobile data: run adb tcpip 5555 (e.g. in LADB) first, then tap Allow once.'}
          </p>
          <p className="muted small" style={{ marginTop: 10, marginBottom: 0 }}>
            Notification access: {settings.notifAccess ? 'Allowed' : 'Off'}
          </p>
          <div className="dlgFooter">
            <button type="button" onClick={close}>
              Close
            </button>
            <button type="button" onClick={onToggleNotifAccess}>
              Notification access
            </button>
            <button type="button" className="primary" onClick={() => onSelectKind('pair')}>
              Pair
            </button>
          </div>
        </>
      )}

      {active === 'pair' && (
        <form
          onSubmit={(e) => {
            e.preventDefault();
            const res = onPairSubmit(pairCode);
            setPairMsg({ text: res.message, ok: res.ok });
            if (res.ok) onToast(res.message, true);
          }}
        >
          <div className="dlgHead">
            <b>Pair adbtune</b>
            <button type="button" className="icon" aria-label="Close" onClick={close}>
              &times;
            </button>
          </div>
          <p className="modalText">Type the 6-digit pairing code from Wireless debugging.</p>
          <div style={{ marginTop: 12 }}>
            <input
              type="text"
              inputMode="numeric"
              maxLength={6}
              placeholder="6-digit pairing code"
              value={pairCode}
              onChange={(e) => setPairCode(e.target.value.replace(/\D/g, '').slice(0, 6))}
              aria-label="6-digit pairing code"
            />
          </div>
          {pairMsg && (
            <div className={`msg ${pairMsg.ok ? 'good' : 'bad'}`} style={{ marginTop: 10 }}>
              {pairMsg.text}
            </div>
          )}
          <div className="dlgFooter">
            <button type="button" onClick={() => onSelectKind('setup')}>
              Back
            </button>
            <button type="submit" className="primary">
              Enter code
            </button>
          </div>
        </form>
      )}

      {active === 'wifi' && (
        <>
          <div className="dlgHead">
            <b>Wi-Fi access: {settings.wifi ? 'on' : 'off'}</b>
            <button type="button" className="icon" aria-label="Close" onClick={close}>
              &times;
            </button>
          </div>
          <p className="modalText">
            http://{settings.wifiIp}:{settings.port}/{'\n'}No password.
          </p>
          <div className="dlgFooter">
            <button type="button" onClick={close}>
              Close
            </button>
            <button type="button" className="primary" onClick={onToggleWifi}>
              {settings.wifi ? 'Turn off' : 'Turn on'}
            </button>
          </div>
        </>
      )}

      {active === 'autoclose' && (
        <>
          <div className="dlgHead">
            <b>Auto-close after use</b>
            <button type="button" className="icon" aria-label="Close" onClick={close}>
              &times;
            </button>
          </div>
          <div className="menuList">
            {IDLE_CHOICES.map((c) => (
              <label key={c.seconds} className="radioRow">
                <input
                  type="radio"
                  name="idleSec"
                  checked={settings.idleSec === c.seconds}
                  onChange={() => {
                    onSelectIdle(c.seconds);
                    close();
                  }}
                />
                <span>{c.label}</span>
              </label>
            ))}
          </div>
          <div className="dlgFooter">
            <button type="button" onClick={close}>
              Close
            </button>
          </div>
        </>
      )}

      {active === 'log' && (
        <>
          <div className="dlgHead">
            <b>adbtune log (v1.4.2)</b>
            <button type="button" className="icon" aria-label="Close" onClick={close}>
              &times;
            </button>
          </div>
          <pre ref={logRef} className="logBox">
            {logText}
          </pre>
          <div className="dlgFooter">
            <button type="button" onClick={close}>
              Close
            </button>
            <button type="button" onClick={handleClearLog}>
              Clear
            </button>
            <button type="button" className="primary" onClick={handleCopyLog}>
              Copy
            </button>
          </div>
        </>
      )}
    </dialog>
  );
}
