# Changelog

## [Unreleased]

## [1.0.4] - 2026-12-11

- Calibrated multi-tier selective neon glow down one step across all tiers for sharper readability in dense code and JSON files.
- Added painted `#141A28` obsidian moat under glyph halos so syntax glow remains crisp over tinted diff and search backgrounds.
- Replaced amber search match highlights with Ultraviolet (`#332969` / `#7C4DFF`) for matches and Electric Magenta (`#911D5F` / `#FF2090`) for the active match.

## [1.0.3] - 2026-12-07

- Added editor-scoped native Display P3 rendering on macOS wide-gamut displays while keeping IDE chrome in sRGB and isolating macOS APIs on Linux/Windows.
- Balanced keyword syntax colors for JS/TS, PHP, C/C++, C#, and Ruby without overwriting semantic highlights, `#if 0` blocks, or erased identifiers.
- Updated the ANSI 0–15 terminal palette with warmer yellow (`#FFD088`), crisper cyan (`#1DB6BD`), and brighter accents.
- Cut plugin archive size by over 50% and sped up glow rendering, with thread-local dynamic-unload, blur-cache, and atlas-eviction fixes.

## [1.0.2] - 2026-12-03

- Updated plugin icon to enlarged crimson framing with wet-street neon reflection.

## [1.0.1] - 2026-12-03

- Updated plugin icon to full-bleed crimson framing for clearer recognition at small sizes.
- Removed the redundant glow tier column from the syntax palette table.

## [1.0.0] - 2026-12-03

- Initial release.
