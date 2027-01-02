import type { PointerEvent as ReactPointerEvent } from 'react';
import { useEffect, useState } from 'react';
import type { ScreenProfile, ScreenState } from '../types/adbtune';
import {
  buildPresetChips,
  calcResolution,
  flipRatioLabel,
  formatRatioText,
  maxShort,
  MIN_SHORT,
  RATIOS,
  UNDO_SECONDS,
} from '../lib/adbtuneMath';

interface ScreenCardProps {
  state: ScreenState | null;
  errorText: string;
  open: boolean;
  editing: boolean;
  busy: boolean;
  shortSide: number;
  ratioName: string;
  ratio: number;
  hz: boolean;
  profiles: ScreenProfile[];
  onToggle: (open: boolean) => void;
  onGripPointerDown: (e: ReactPointerEvent<HTMLSpanElement>) => void;
  onShortSideChange: (value: number) => void;
  onRatioChange: (ratioName: string) => void;
  onHzChange: (hz: boolean) => void;
  onApply: () => void;
  onReset: () => void;
  onKeep: () => void;
  onUndo: () => void;
  onDensitySet: (dpi: string) => void;
  onAnimSet: (anim: string) => void;
  onProfileApply: (profile: ScreenProfile) => void;
  onProfileDelete: (index: number, profile: ScreenProfile) => void;
  onSaveProfile: () => void;
}

export function ScreenCard({
  state,
  errorText,
  open,
  editing,
  busy,
  shortSide,
  ratioName,
  ratio,
  hz,
  profiles,
  onToggle,
  onGripPointerDown,
  onShortSideChange,
  onRatioChange,
  onHzChange,
  onApply,
  onReset,
  onKeep,
  onUndo,
  onDensitySet,
  onAnimSet,
  onProfileApply,
  onProfileDelete,
  onSaveProfile,
}: ScreenCardProps) {
  const [dpiInput, setDpiInput] = useState('');
  const [animValue, setAnimValue] = useState('1');

  useEffect(() => {
    if (state?.animScale != null) {
      setAnimValue(String(state.animScale));
    }
  }, [state?.animScale]);

  const waiting = Boolean(state && state.left > 0);
  const max = state ? maxShort(state.w, state.h, ratio, hz) : 1080;
  const clampedShort = Math.max(MIN_SHORT, Math.min(max, shortSide));
  const previewCalc = state
    ? calcResolution(state.w, state.h, state.dpi, clampedShort, ratio, hz)
    : null;
  const presets = state ? buildPresetChips(state.w, state.h) : [];
  const selectedPreset = presets.includes(clampedShort) && clampedShort <= max ? String(clampedShort) : '';
  const totalUndo = state?.undoSeconds || UNDO_SECONDS;
  const barWidth = waiting && state ? `${Math.max(0, Math.min(100, (state.left / totalUndo) * 100))}%` : '100%';

  return (
    <details
      className="card collapsible"
      id="resCard"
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
        <h2>Screen Resolution</h2>
        <span className="pill" id="currentPill">
          {state ? `${state.now.replace('x', ' × ')} · ${state.nowDpi} DPI` : errorText ? 'Unavailable' : 'Reading…'}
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
        <div className="muted small" id="physical">
          {state ? `Phone: ${state.w} × ${state.h} · ${state.dpi} DPI` : errorText}
        </div>

        <div className="label">Aspect ratio</div>
        <div className="pick">
          <select
            id="ratios"
            aria-label="Aspect ratio"
            value={ratioName}
            onChange={(e) => onRatioChange(e.target.value)}
          >
            {RATIOS.map((r) => (
              <option key={r.name} value={r.name}>
                {flipRatioLabel(r.name, hz)}
              </option>
            ))}
          </select>
          <label className="check">
            <input type="checkbox" id="hz" checked={hz} onChange={(e) => onHzChange(e.target.checked)} />
            Horizontal
          </label>
        </div>

        <div className="preview">
          <div className="big" id="big">
            {previewCalc ? `${previewCalc.w} × ${previewCalc.h}` : '—'}
          </div>
          <div className="muted small" id="sub" style={{ marginTop: 3 }}>
            {state && previewCalc
              ? `${clampedShort}p · ${previewCalc.dpi} DPI · ${formatRatioText(state.w, state.h, ratioName, hz)}`
              : ''}
          </div>
        </div>

        <input
          type="range"
          id="slider"
          min={MIN_SHORT}
          max={max}
          step={2}
          value={clampedShort}
          aria-label="Resolution"
          onChange={(e) => onShortSideChange(Number(e.target.value))}
        />
        <div className="rangeEnds">
          <span id="rangeMin">320p</span>
          <span id="rangeMax">{state ? `${max}p` : ''}</span>
        </div>

        <div className="label">Resolution presets</div>
        <div className="pick">
          <select
            id="presets"
            aria-label="Resolution presets"
            value={selectedPreset}
            onChange={(e) => {
              if (e.target.value) onShortSideChange(Number(e.target.value));
            }}
          >
            <option value="">Choose a size…</option>
            {presets.map((s) => (
              <option key={s} value={String(s)} disabled={s > max}>
                {s}p
              </option>
            ))}
          </select>
        </div>

        <div className="label">Profiles</div>
        <div className="chips" id="profiles">
          {profiles.flatMap((p, i) => [
            <button
              key={`p-${p.name}-${i}`}
              type="button"
              disabled={busy}
              onClick={() => onProfileApply(p)}
            >
              {p.name}
            </button>,
            <button
              key={`x-${p.name}-${i}`}
              type="button"
              disabled={busy}
              aria-label={`Delete profile ${p.name}`}
              onClick={() => onProfileDelete(i, p)}
            >
              ×
            </button>,
          ])}
        </div>
        <button type="button" className="icon" id="saveProfile" onClick={onSaveProfile} style={{ marginTop: 8 }}>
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
            <path d="M5 3h12l4 4v14H3V3zM7 3v6h9V3M7 21v-7h10v7" />
          </svg>
          Save current screen
        </button>

        <div className="actions" id="idle" hidden={waiting}>
          <button type="button" className="primary" id="applyBtn" disabled={busy || !state} onClick={onApply}>
            Apply
          </button>
          <button type="button" id="resetBtn" disabled={busy || !state} onClick={onReset}>
            Reset to phone default
          </button>
        </div>

        <div className="confirm" id="confirm" hidden={!waiting}>
          <div className="row between">
            <strong>Keep this resolution?</strong>
            <span className="pill" id="countNum">
              {state ? `${state.left} s` : ''}
            </span>
          </div>
          <div className="bar">
            <div id="barFill" style={{ width: barWidth }} />
          </div>
          <div className="actions">
            <button type="button" className="primary" id="keepBtn" onClick={onKeep}>
              Keep
            </button>
            <button type="button" className="danger" id="undoBtn" onClick={onUndo}>
              Undo
            </button>
          </div>
        </div>

        <details className="adv">
          <summary>Advanced settings</summary>
          <div className="setting">
            <div>Density</div>
            <div className="inline">
              <input
                id="dpi"
                type="number"
                min={120}
                max={640}
                inputMode="numeric"
                placeholder="e.g. 240"
                aria-label="Density"
                value={dpiInput}
                onChange={(e) => setDpiInput(e.target.value)}
              />
              <button type="button" id="dpiBtn" disabled={busy} onClick={() => onDensitySet(dpiInput)}>
                Set
              </button>
            </div>
          </div>
          <div className="setting">
            <div>Animation speed</div>
            <div className="inline">
              <select
                id="anim"
                aria-label="Animation speed"
                value={animValue}
                onChange={(e) => setAnimValue(e.target.value)}
              >
                <option value="0">Off (0)</option>
                <option value="0.5">0.5×</option>
                <option value="1">1×</option>
                <option value="1.5">1.5×</option>
                <option value="2">2×</option>
              </select>
              <button type="button" id="animBtn" disabled={busy} onClick={() => onAnimSet(animValue)}>
                Set
              </button>
            </div>
          </div>
        </details>
      </div>
    </details>
  );
}
