import type { PointerEvent as ReactPointerEvent } from 'react';
import type { RamState, SavedList } from '../types/adbtune';

interface RamCardProps {
  ram: RamState | null;
  errorText: string;
  open: boolean;
  editing: boolean;
  busy: boolean;
  closing: boolean;
  selected: Set<string>;
  onToggle: (open: boolean) => void;
  onGripPointerDown: (e: ReactPointerEvent<HTMLSpanElement>) => void;
  onToggleSelect: (pkg: string, checked: boolean) => void;
  onCloseSelected: () => void;
  onCloseAll: () => void;
  onKeepSelected: () => void;
  onSaveSelected: () => void;
  onRefresh: () => void;
  onUnkeep: (pkg: string, name: string) => void;
  onSelectList: (list: SavedList) => void;
  onCloseList: (list: SavedList) => void;
  onDeleteList: (list: SavedList) => void;
}

export function RamCard({
  ram,
  errorText,
  open,
  editing,
  busy,
  closing,
  selected,
  onToggle,
  onGripPointerDown,
  onToggleSelect,
  onCloseSelected,
  onCloseAll,
  onKeepSelected,
  onSaveSelected,
  onRefresh,
  onUnkeep,
  onSelectList,
  onCloseList,
  onDeleteList,
}: RamCardProps) {
  const avail = ram?.available ?? 0;
  const total = ram?.total ?? 0;
  const used = Math.max(0, total - avail);
  const blocked = busy || closing;
  const running = ram?.running ?? [];
  const keptApps = ram?.kept ?? [];
  const lists = ram?.lists ?? [];
  const selectedCount = selected.size;

  const pillText = (() => {
    if (closing) return 'Closing…';
    if (busy) return 'Working…';
    if (!ram) return errorText ? 'Not available' : 'Reading…';
    return total ? `${avail} MB free` : 'RAM unknown';
  })();

  const b = ram?.battery ?? {};
  const battBits: string[] = [];
  if (b.level != null) battBits.push(`Battery ${b.level}%`);
  if (b.status) battBits.push(b.status);
  if (b.temp != null) battBits.push(`${b.temp}°C`);
  if (b.voltage != null) battBits.push(`${b.voltage} V`);

  const fillWidth = total ? `${Math.max(2, Math.min(100, (avail / total) * 100))}%` : '0%';

  return (
    <details
      className="card collapsible"
      id="ramCard"
      open={open}
      onToggle={(e) => {
        if (!editing) onToggle((e.currentTarget as HTMLDetailsElement).open);
      }}
    >
      <summary
        onClick={(e) => {
          if (editing) e.preventDefault();
        }}
      >
        <h2>RAM</h2>
        <span className="pill" id="ramPill">
          {pillText}
        </span>
        <span className="grip" onPointerDown={onGripPointerDown}>
          <svg width="18" height="18" fill="currentColor">
            <circle cx="5" cy="5" r="2" />
            <circle cx="13" cy="5" r="2" />
            <circle cx="5" cy="13" r="2" />
            <circle cx="13" cy="13" r="2" />
          </svg>
        </span>
      </summary>
      <div className="cardBody">
        <div className="row between" style={{ alignItems: 'flex-end' }}>
          <div>
            <div className="big" id="ramBig">
              {!ram ? (errorText ? 'Unavailable' : '—') : total ? `${avail} MB available` : 'Unavailable'}
            </div>
            <div className="muted small" id="ramSub" style={{ marginTop: 3 }}>
              {!ram
                ? errorText
                : total
                  ? `of ${total} MB · ${used} MB in use (${Math.round((used / total) * 100)}%)`
                  : 'Could not read memory info.'}
            </div>
          </div>
        </div>
        <div className="bar">
          <div id="ramFill" style={{ width: fillWidth }} />
        </div>
        <div className="muted small" id="battLine" style={{ marginTop: 8 }}>
          {battBits.join(' · ')}
        </div>

        <div className="label">
          Running apps{' '}
          <span id="ramCount" className="muted" style={{ textTransform: 'none', letterSpacing: 0 }}>
            {running.length ? `(${running.length})` : ''}
          </span>
        </div>
        <div id="ramList" className="appList ramList">
          {!ram ? (
            <div className="muted empty">{errorText || 'Reading running apps…'}</div>
          ) : running.length === 0 ? (
            <div className="muted empty">No running apps.</div>
          ) : (
            running.map((a) => {
              const hasLabel = Boolean(a.name && a.name !== a.pkg);
              return (
                <label key={a.pkg} className="app ramApp">
                  <input
                    type="checkbox"
                    checked={selected.has(a.pkg)}
                    aria-label={`Select ${a.name || a.pkg}`}
                    onChange={(e) => onToggleSelect(a.pkg, e.target.checked)}
                  />
                  <span className="ramInfo">
                    <span className={`appName${hasLabel ? '' : ' pkgName'}`}>{hasLabel ? a.name : a.pkg}</span>
                    {hasLabel && <span className="pkg">{a.pkg}</span>}
                  </span>
                </label>
              );
            })
          )}
        </div>

        <div className="actions">
          <button
            type="button"
            className="warn"
            id="ramCloseSel"
            disabled={blocked || selectedCount === 0}
            onClick={onCloseSelected}
          >
            {selectedCount ? `Close selected (${selectedCount})` : 'Close selected'}
          </button>
          <button
            type="button"
            className="danger"
            id="ramCloseAll"
            disabled={blocked || running.length === 0}
            onClick={onCloseAll}
          >
            Close all
          </button>
          <button
            type="button"
            id="ramKeepSel"
            disabled={blocked || selectedCount === 0}
            onClick={onKeepSelected}
          >
            {selectedCount ? `Keep selected (${selectedCount})` : 'Keep selected'}
          </button>
          <button
            type="button"
            id="ramSaveSel"
            disabled={blocked || selectedCount === 0}
            onClick={onSaveSelected}
          >
            Save as list…
          </button>
          <button type="button" id="ramRefresh" disabled={blocked} onClick={onRefresh}>
            {blocked ? 'Working…' : 'Refresh'}
          </button>
        </div>

        <div className="label">Kept apps</div>
        <div className="chips" id="keptList">
          {keptApps.length === 0 ? (
            <span className="muted small">None.</span>
          ) : (
            keptApps.map((a) => {
              const shown = a.name && a.name !== a.pkg ? a.name : a.pkg;
              return (
                <button
                  key={a.pkg}
                  type="button"
                  className="keptChip"
                  title={`Remove ${shown} from kept apps`}
                  onClick={() => onUnkeep(a.pkg, shown)}
                >
                  <span>{shown}</span>
                  <b>×</b>
                </button>
              );
            })
          )}
        </div>

        <div className="label">Saved lists</div>
        <div id="listsWrap">
          {lists.length === 0 ? (
            <div className="muted small">None saved yet.</div>
          ) : (
            lists.map((l) => (
              <div key={l.name} className="listRow">
                <span>
                  <b>{l.name}</b>
                  <span className="muted small">
                    {' '}
                    · {l.count} app{l.count === 1 ? '' : 's'}
                  </span>
                </span>
                <span className="listBtns">
                  <button type="button" onClick={() => onSelectList(l)}>
                    Select
                  </button>
                  <button type="button" className="warn" disabled={!l.count} onClick={() => onCloseList(l)}>
                    Close
                  </button>
                  <button type="button" className="danger" onClick={() => onDeleteList(l)}>
                    Delete
                  </button>
                </span>
              </div>
            ))
          )}
        </div>
      </div>
    </details>
  );
}
