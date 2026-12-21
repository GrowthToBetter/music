# LokalFM Design Direction

- **Product**: LokalFM, a 100% local personal music platform inspired by SyncFM (`music.illiyin.studio`) with Windows active-app integration and mobile background PWA playback.
- **Audience**: Single power-user running on Windows 11 desktop and streaming over local Wi-Fi to their phone.
- **Visual Language**: Editorial utility with crisp hairlines, generous breathing room, high contrast in both light and dark modes, and zero ornamental clutter.
- **Dial**: `ENERGY 2 / RHYTHM 2 / MOTION 1`

## Palette (Max 2 core neutrals + 1 accent)
- **Light Mode**:
  - Surface: `#ffffff`
  - Sidebar / Subtle panel: `#f7f7f5`
  - Card / Elevated: `#ffffff`
  - Border: `#e5e5e2`
  - Ink Primary: `#111110`
  - Ink Secondary: `#5c5c58`
- **Dark Mode**:
  - Surface: `#0d0d0c`
  - Sidebar / Subtle panel: `#141413`
  - Card / Elevated: `#1a1a18`
  - Border: `#282825`
  - Ink Primary: `#f5f5f3`
  - Ink Secondary: `#a1a19a`
- **Deliberate Accent**: Emerald `#10b981` (dark ink on accent `#042f2e`, high-contrast text accent `#047857` in light mode and `#34d399` in dark mode). Used only for active playback state, play CTA, live Windows connection indicator, and active lyric line.
- **Semantic Status**: Warm amber `#d97706` (caching/ducking), Rose `#e11d48` (error/delete).

## Typography
- **UI & Headings**: `Plus Jakarta Sans`, system-ui fallback. Chosen for crisp geometric legibility on dense tracklists and mobile screens.
- **Technical Metadata**: `JetBrains Mono`, monospace fallback. Used strictly for track durations, audio cache size, Windows process names (`Code.exe`), and LAN addresses.

## Layout & Responsive Breakpoints
- **Wide Desktop (>= 1120px)**: 3-pane workspace (Left sidebar 248px, Fluid main view, Right inspector drawer 340px toggleable for Queue / Lyrics / Windows Rules) + 84px fixed bottom playback bar.
- **Tablet / Compact Desktop (720px to 1119px)**: Collapsible left sidebar drawer + fluid main view + overlay right inspector + 84px bottom player bar.
- **Mobile (< 720px)**: Single-column scrollable canvas + 64px floating/docked Mini Player above 64px bottom tab bar + Full-Screen Now Playing sheet with swipe/button close, synced lyrics tab, queue tab, and >= 44x44px touch targets everywhere.
