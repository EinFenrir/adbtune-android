import type { PointerEvent as ReactPointerEvent } from 'react';
import { useMemo, useState } from 'react';
import type { AppEntry, SortMode } from '../types/adbtune';

interface AppsCardProps {
  apps: AppEntry[];
  loading: boolean;
  errorText: string;
  open: boolean;
  editing: boolean;
  sort: SortMode;
  showRememberPrompt: boolean;
  onToggle: (open: boolean) => void;
  onGripPointerDown: (e: ReactPointerEvent<HTMLSpanElement>) => void;
  onToggleSort: () => void;
  onRememberSort: () => void;
  onOpenApp: (app: AppEntry) => void;
}

export function AppsCard({
  apps,
  loading,
  errorText,
  open,
  editing,
  sort,
  showRememberPrompt,
  onToggle,
  onGripPointerDown,
  onToggleSort,
  onRememberSort,
  onOpenApp,
}: AppsCardProps) {
  const [query, setQuery] = useState('');
  const [showSys, setShowSys] = useState(false);

  const userCount = useMemo(() => apps.filter((a) => a.user).length, [apps]);

  const visibleApps = useMemo(() => {
    const q = query.trim().toLowerCase();
    const list = sort === 'used' ? [...apps].sort((x, y) => y.used - x.used) : apps;
    return list.filter((a) => {
      if (!a.user && !showSys) return false;
      if (q && !(a.name + ' ' + a.pkg).toLowerCase().includes(q)) return false;
      return true;
    });
  }, [apps, query, showSys, sort]);

  return (
    <details
      className="card collapsible"
      id="appsCard"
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
        <h2>Apps</h2>
        <span className="pill" id="appCount">
          {apps.length ? `${userCount} user apps` : ''}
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
        <input
          id="q"
          type="search"
          placeholder="Search apps"
          autoComplete="off"
          aria-label="Search apps"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        <div className="row between">
          <label className="check">
            <input type="checkbox" id="sys" checked={showSys} onChange={(e) => setShowSys(e.target.checked)} />
            Show system apps
          </label>
          <button type="button" className="icon" id="sortBtn" onClick={onToggleSort}>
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
              <path d="M7 4v16M3 16l4 4 4-4M17 20V4M13 8l4-4 4 4" />
            </svg>
            <span id="sortName" className="small">
              {sort === 'used' ? 'Last used' : 'A–Z'}
            </span>
          </button>
        </div>
        <div className="small muted" id="remember" style={{ textAlign: 'right', marginBottom: 8 }} hidden={!showRememberPrompt}>
          Remember sort order?{' '}
          <button type="button" id="rememberYes" style={{ padding: '2px 10px' }} onClick={onRememberSort}>
            Yes
          </button>
        </div>
        <div id="appList" className="appList">
          {loading ? (
            <div className="muted empty">Loading apps…</div>
          ) : errorText ? (
            <div className="muted empty">{errorText}</div>
          ) : visibleApps.length === 0 ? (
            <div className="muted empty">{apps.length ? 'No apps match your search.' : 'No apps found.'}</div>
          ) : (
            visibleApps.map((a) => {
              const hasLabel = Boolean(a.name && a.name !== a.pkg);
              return (
                <button key={a.pkg} type="button" className="app" onClick={() => onOpenApp(a)}>
                  <span className={`appName${hasLabel ? '' : ' pkgName'}`}>
                    {hasLabel ? a.name : a.pkg}
                    {a.active && <span className="badge act">Active</span>}
                    {a.disabled && (
                      <>
                        {' '}
                        <span className="badge">disabled</span>
                      </>
                    )}
                  </span>
                  {hasLabel && <span className="pkg">{a.pkg}</span>}
                </button>
              );
            })
          )}
        </div>
      </div>
    </details>
  );
}
