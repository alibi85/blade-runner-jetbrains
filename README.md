<p align="center">
  <img src="assets/hero.png" alt="Blade Runner selective neon glow preview" width="100%">
</p>

A neon-noir theme with multi-tier selective syntactic glow inspired by *Blade Runner* (1982).

- **Native glow engine** — Renders directly through Java2D on macOS, Linux, and Windows with any font and HiDPI scaling.
- **Selective glow** — Functions, keywords, types, numbers, constants, operators, and brackets glow; variables, properties, strings, and comments stay crisp.
- **Display P3 & rainbow brackets** — Per-monitor Display P3 fidelity on macOS and built-in 6-color rainbow brackets that yield to third-party plugins.
- **Theme-locked** — Glow automatically turns off when switching to another theme or entering Power Save Mode.

## Neon Glow

<p align="center">
  <img src="assets/glow-compare.png" alt="Glow off vs Glow on comparison" width="100%">
</p>

<p align="center">
  <img src="assets/tier-strip.png" alt="5-tier glow scale: Widest, Strong, Balanced, Subtle, Shimmer" width="100%">
</p>

Functions, keywords, types, numbers, constants, operators, and brackets radiate with a calibrated optical halo and tight dark sharpening moat. Variables, properties, strings, and comments stay unblurred for long reading sessions.

`View → Appearance → Blade Runner Glow` toggles neon glow anytime.

## Get Started

1. Open **Settings → Plugins → Marketplace** (`Cmd+,` / `Ctrl+Alt+S`).
2. Search for **Blade Runner** and click **Install**.
3. Choose **Blade Runner** under **Settings → Appearance & Behavior → Theme**.

<!--
## Previews

| | |
| :---: | :---: |
| ![Full window](assets/preview-window.png) | ![Second language](assets/preview-lang.png) |
| ![Git diff](assets/preview-diff.png) | ![Markdown](assets/preview-markdown.png) |
-->

## Syntax Palette

| Scope | No glow / Glow | Hex | Glow tier |
| --- | :---: | --- | --- |
| Background | <img src="assets/palette/background.png" alt="Background #141A28" width="198" height="32"> | `#141A28` | — |
| Function / Method | <img src="assets/palette/function.png" alt="render() no glow vs glow" width="198" height="32"> | `#72E7CC` | Widest |
| Keyword | <img src="assets/palette/keyword.png" alt="return no glow vs glow" width="198" height="32"> | `#FF83A8` | Strong |
| Built-in Type | <img src="assets/palette/builtin.png" alt="string no glow vs glow" width="198" height="32"> | `#FF876D` | Strong |
| Number | <img src="assets/palette/number.png" alt="2019 no glow vs glow" width="198" height="32"> | `#FF5266` | Strong |
| Type / Interface | <img src="assets/palette/type.png" alt="Tyrell no glow vs glow" width="198" height="32"> | `#FFD088` | Balanced |
| Attribute / Escape | <img src="assets/palette/attribute.png" alt="@inline no glow vs glow" width="198" height="32"> | `#FEF998` | Subtle |
| Operator / Bracket | <img src="assets/palette/operator.png" alt=":= { } no glow vs glow" width="198" height="32"> | `#55A2FF` | Shimmer |
| String | <img src="assets/palette/string.png" alt="SELECT string" width="198" height="32"> | `#FCEEA8` | — (stays crisp) |
| Property / Field | <img src="assets/palette/property.png" alt=".nexus" width="198" height="32"> | `#AEE6FC` | — (stays crisp) |
| Foreground / Var | <img src="assets/palette/foreground.png" alt="deckard" width="198" height="32"> | `#E8EEF5` | — (stays crisp) |
| Comment | <img src="assets/palette/comment.png" alt="// note" width="198" height="32"> | `#606870` | — (stays crisp) |
| Link Text | <img src="assets/palette/link-text.png" alt="[docs]" width="198" height="32"> | `#FF6090` | — (stays crisp) |
| Link URI | <img src="assets/palette/link-uri.png" alt="tyrell.io no glow vs glow" width="198" height="32"> | `#20C8B0` | Widest |

## Notes & Compatibility

- Works on JetBrains IDEs **2025.3+** built on the Islands Dark UI theme (IntelliJ IDEA, GoLand, PyCharm, WebStorm, CLion, Rider, RustRover, DataGrip, PhpStorm, RubyMine, Android Studio).
- Automatically pauses glow in **Power Save Mode** and defers rainbow brackets when a third-party Rainbow Brackets plugin is enabled.

## Also Available For

[Neovim](https://github.com/alibi85/blade-runner.nvim) · [Zed](https://github.com/alibi85/blade-runner-zed) · [VS Code](https://github.com/alibi85/blade-runner-vscode)

Companion font: [Meslo Glow](https://github.com/alibi85/meslo-glow)

&nbsp;

<p align="center">
  <img src="assets/footer.png" alt="Blade Runner" width="600" height="68"><br>
  <a href="LICENSE"><picture><source media="(prefers-color-scheme: light)" srcset="assets/badge-mit-light.png"><img src="assets/badge-mit.png" alt="License: MIT" width="98" height="26"></picture></a>
</p>

<p align="center">
  <sub>Blade Runner is based on the <a href="https://github.com/AhmedAbdulrahman/aylin-vscode-theme">Aylin</a> theme.</sub>
</p>
