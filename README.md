# adbtune (React Web Rewrite)

A React + TypeScript + Vite rewrite of **adbtune for Android**, preserving the original dark UI, layout, controls, and core tuning logic.

## Features

- **Screen Resolution**
  - Aspect ratio picker (`Default`, `16:9`–`5:4`) with Horizontal toggle and exact dimension/DPI math
  - Resolution slider (`320p` to computed max) and preset selector
  - Saved screen profiles (persisted in `localStorage`)
  - 15-second confirmation window with automatic rollback (`Keep` / `Undo`)
  - Advanced settings: display density (`120`–`640` DPI) and animation speed (`0`–`2×`)
- **Apps**
  - Searchable installed app list with system-app toggle, active/disabled badges, and `A–Z` / `Last used` sorting with remember prompt
  - Per-app detail dialog: Open, Force stop, Disable/Enable, Render scale & FPS cap overrides, Limit/Allow background, Compile for speed / Undo compile
- **RAM**
  - Live available/total RAM readout and battery line
  - Running apps multi-select list (automatically excludes protected system and kept apps)
  - Close selected, Close all, Keep selected, Save as list, Refresh
  - Kept app chips (click to unkeep) and saved lists (`Select`, `Close`, `Delete`)
- **Section Reordering & Menu**
  - Drag-and-drop card arrangement saved to `localStorage`
  - Menu dialogs: **Setup**, **Pair** (6-digit code validation), **Wi-Fi access** toggle, **Auto-close** timer selection, and rolling **Log** viewer (`Copy` / `Clear`)

## Development

```bash
npm install
npm run dev
```

Runs on `http://0.0.0.0:3000`.

## Build & Type Check

```bash
npm run lint
npm run build
```

## Notes on Browser Runtime

Because web browsers cannot connect directly to an Android device's local ADB daemon (`127.0.0.1:5555` / Wireless debugging TLS mDNS) or invoke `PackageManager`, `UsageStatsManager`, or `NotificationListenerService`, this rewrite includes a self-contained client-side simulation engine (`src/lib/adbtuneCore.ts`) seeded with sample device data (`src/lib/adbtuneSeed.ts`) and persisted in `localStorage`. All UI calculations, validation rules, confirmation timers, and state transitions mirror the original Java implementation.
