import { useEffect, useRef, useState } from 'react';
import type { ActionResult, AppEntry } from '../types/adbtune';
import { adbtuneEngine } from '../lib/adbtuneCore';
import { formatPerfText } from '../lib/adbtuneMath';

const DEFAULT_SCALES = ['0.9', '0.8', '0.7', '0.6', '0.5'];
const DEFAULT_FPS = ['30', '45', '60', '90', '120'];

interface AppDialogProps {
  app: AppEntry | null;
  onClose: () => void;
  onConfirm: (message: string, danger?: boolean) => Promise<boolean>;
  onAppsChanged: (pkg: string) => AppEntry | null;
}

export function AppDialog({ app, onClose, onConfirm, onAppsChanged }: AppDialogProps) {
  const ref = useRef<HTMLDialogElement>(null);
  const reqIdRef = useRef(0);
  const [notice, setNotice] = useState<{ text: string; ok: boolean | null } | null>(null);
  const [perfLoading, setPerfLoading] = useState(false);
  const [perfUnknown, setPerfUnknown] = useState(false);
  const [dlgBusy, setDlgBusy] = useState(false);
  const [scale, setScale] = useState('');
  const [fps, setFps] = useState('');
  const [appliedScale, setAppliedScale] = useState('');
  const [appliedFps, setAppliedFps] = useState('');

  useEffect(() => {
    const dlg = ref.current;
    if (!dlg) return;
    if (app) {
      setNotice(null);
      setScale('');
      setFps('');
      setAppliedScale('');
      setAppliedFps('');
      setPerfUnknown(false);
      setDlgBusy(false);
      setPerfLoading(true);
      if (!dlg.open) dlg.showModal();

      const req = ++reqIdRef.current;
      window.setTimeout(() => {
        if (req !== reqIdRef.current) return;
        const info = adbtuneEngine.getGameInfo(app.pkg);
        if (info.ok) {
          const s = info.scale || '';
          const f = info.fps || '';
          setScale(s);
          setFps(f);
          setAppliedScale(s);
          setAppliedFps(f);
          setPerfUnknown(false);
        } else {
          setPerfUnknown(true);
        }
        setPerfLoading(false);
      }, 60);
    } else if (dlg.open) {
      reqIdRef.current++;
      dlg.close();
    }
  }, [app]);

  const runAction = async (action: string) => {
    if (!app) return;
    if (action === 'stop' || action === 'disable') {
      const ok = await onConfirm(`${action === 'stop' ? 'Force stop ' : 'Disable '}${app.name}?`, action === 'disable');
      if (!ok) return;
    }
    setDlgBusy(true);
    setNotice({ text: 'Working…', ok: null });
    try {
      const r: ActionResult = await adbtuneEngine.act({
        action,
        pkg: app.pkg,
        scale,
        fps,
      });
      setNotice({
        text: r.ok ? `Done.${r.output ? ` ${r.output}` : ''}` : `Failed: ${r.output || 'unknown error'}`,
        ok: r.ok,
      });
      if (r.ok && action === 'game') {
        setAppliedScale(scale);
        setAppliedFps(fps);
        setPerfUnknown(false);
      }
      if (r.ok && action === 'game_reset') {
        setScale('');
        setFps('');
        setAppliedScale('');
        setAppliedFps('');
        setPerfUnknown(false);
      }
      if (r.ok && (action === 'disable' || action === 'enable' || action === 'launch' || action === 'stop')) {
        onAppsChanged(app.pkg);
      }
    } catch (err) {
      setNotice({ text: err instanceof Error ? err.message : 'Request failed', ok: false });
    } finally {
      setDlgBusy(false);
    }
  };

  const hasLabel = Boolean(app && app.name && app.name !== app.pkg);
  const scaleOptions = scale && !DEFAULT_SCALES.includes(scale) ? [...DEFAULT_SCALES, scale] : DEFAULT_SCALES;
  const fpsOptions = fps && !DEFAULT_FPS.includes(fps) ? [...DEFAULT_FPS, fps] : DEFAULT_FPS;
  const perfNowText = perfLoading
    ? 'Current: reading…'
    : perfUnknown
      ? 'Current: unknown'
      : `Current: ${formatPerfText(appliedScale, appliedFps)}`;

  return (
    <dialog
      ref={ref}
      id="dlg"
      onCancel={(e) => {
        e.preventDefault();
        onClose();
      }}
      onClick={(e) => {
        if (e.target === ref.current) onClose();
      }}
    >
      {app && (
        <>
          <div className="dlgHead">
            <div>
              <b id="appName">{hasLabel ? app.name : app.pkg}</b>
              <div className="muted mono" id="appPkg" style={{ marginTop: 2 }} hidden={!hasLabel}>
                {hasLabel ? app.pkg : ''}
              </div>
            </div>
            <button type="button" className="icon" id="closeX" aria-label="Close" onClick={onClose}>
              &times;
            </button>
          </div>

          <div
            id="notice"
            className={`msg${notice?.ok === false ? ' bad' : notice?.ok === true ? ' good' : ''}`}
            hidden={!notice}
          >
            {notice?.text ?? ''}
          </div>

          <div className="group">
            <div className="groupTitle">Open / close</div>
            <div className="btnGrid">
              <button type="button" className="primary" disabled={dlgBusy} onClick={() => runAction('launch')}>
                Open
              </button>
              <button type="button" className="warn" disabled={dlgBusy} onClick={() => runAction('stop')}>
                Force stop
              </button>
              <button
                type="button"
                id="disableBtn"
                className="danger"
                hidden={app.disabled}
                disabled={dlgBusy}
                onClick={() => runAction('disable')}
              >
                Disable
              </button>
              <button
                type="button"
                id="enableBtn"
                className="good"
                hidden={!app.disabled}
                disabled={dlgBusy}
                onClick={() => runAction('enable')}
              >
                Enable
              </button>
            </div>
          </div>

          <div className="group">
            <div className="groupTitle">Performance</div>
            <div className="muted small" id="perfNow" style={{ margin: '-2px 0 8px' }}>
              {perfNowText}
            </div>
            <div className="grid2">
              <label>
                Render scale
                <select
                  id="scale"
                  value={scale}
                  disabled={dlgBusy || perfLoading}
                  onChange={(e) => setScale(e.target.value)}
                >
                  <option value="">Default</option>
                  {scaleOptions.map((v) => (
                    <option key={v} value={v}>
                      {Math.round(parseFloat(v) * 100)}%
                    </option>
                  ))}
                </select>
              </label>
              <label>
                FPS cap
                <select
                  id="fps"
                  value={fps}
                  disabled={dlgBusy || perfLoading}
                  onChange={(e) => setFps(e.target.value)}
                >
                  <option value="">Default</option>
                  {fpsOptions.map((v) => (
                    <option key={v} value={v}>
                      {v} FPS
                    </option>
                  ))}
                </select>
              </label>
            </div>
            <div className="btnGrid">
              <button
                type="button"
                className="primary"
                disabled={dlgBusy || perfLoading}
                onClick={() => runAction('game')}
              >
                Apply
              </button>
              <button
                type="button"
                disabled={dlgBusy || perfLoading}
                onClick={() => runAction('game_reset')}
              >
                Reset
              </button>
            </div>
          </div>

          <div className="group">
            <div className="groupTitle">Background and storage</div>
            <div className="btnGrid">
              <button type="button" disabled={dlgBusy} onClick={() => runAction('restrict')}>
                Limit background
              </button>
              <button type="button" disabled={dlgBusy} onClick={() => runAction('unrestrict')}>
                Allow background
              </button>
              <button type="button" disabled={dlgBusy} onClick={() => runAction('compile')}>
                Compile for speed
              </button>
              <button type="button" disabled={dlgBusy} onClick={() => runAction('compile_reset')}>
                Undo compile
              </button>
            </div>
          </div>
        </>
      )}
    </dialog>
  );
}
