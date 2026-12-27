# DroidPod Design System

## Direction

Make the phone’s status and emergency controls readable at arm’s length.
Guide first-time users through one blocking step at a time. Use the same colors,
type hierarchy and device identity on Android and browser consent screens.
See [product principles](PRODUCT.md#product-principles).

## Color Tokens

| Role | Token | Hex | Usage |
| --- | --- | --- | --- |
| Ground | `bg` | `#141619` | Root activity window, OAuth page body, input field interiors |
| Surface | `surface` | `#1C2026` | Primary cards (`Connect`, `Access & Protection`, `Network`, `Managed Browser`, `Updates`, `Scripts`, `Display`, `Notification webhook`, OAuth card) |
| Surface Alt | `surfaceAlt` | `#1E2227` | Top segmented tab track (`Home \| Settings`) |
| Stroke | `stroke` | `#2A3038` | `1dp` / `1px` card borders and hairline dividers |
| Control Fill | `button` | `#262C34` | Secondary buttons (`Pause`, `Save`, `Send Test`, `Open App Info`) |
| Control Stroke | `buttonStroke` | `#353D47` | Secondary button and text input borders |
| Text Primary | `text` | `#F1F3F5` | Headings, pairing code, active values |
| Text Secondary | `textDim` | `#9AA4B0` | Body copy, descriptions, field labels (≥6.4:1 on `#1C2026`) |
| Text Hint | `hint` | `#8B96A3` | Input hints, footer caption (≥4.5:1 WCAG AA on `#1C2026`) |
| Primary Action | `greenPrimary` | `#1F7A31` | Primary setup CTAs, active `Public Funnel` / `Tailnet Only` toggle, OAuth `Approve and connect` (`#196829` hover) |
| Live Accent | `green` / `greenText` | `#3FB950` / `#56D364` | Live status indicator dot, live banner title, OAuth input focus ring, switch thumb |
| Live Surface | `greenSurface` / `greenStroke` | `#16281E` / `#274835` | Tinted `Live` hero status banner |
| Floating browser preview | `BLUE` / `LIVE` | `#1F6FEB` / `#3888FF` | Idle and active borders on `#0B1220` with `#DBE8FF` host text |
| Caution / Paused | `amberText` / `amberSurface` / `amberStroke` | `#F0B072` / `#292014` / `#543D1D` | `Paused` banner, Android 13+ restricted-settings guide, OAuth inline error alert |
| Inline Link | `blue` | `#6CB6FF` | Inline card actions (`Copy`, `New`, `Share`) |
| Destructive | `red` | `#F87171` | `Revoke All` button label |

## Typography

- **UI Sans:** System sans (`Roboto` on Android, system sans stack on OAuth web) with `sans-serif-medium` for headings, tabs, buttons, and row titles.
- **Data / Monospace:** System monospace (`Typeface.MONOSPACE` on Android, `ui-monospace` stack with `font-variant-numeric: tabular-nums` on OAuth web) reserved strictly for the 6-digit pairing code, MCP URL, hostname/webhook inputs, and OAuth metadata values.
- **Scale:** App title `20sp`, section headings `16–18sp`, primary status `16sp`, body/controls `13–14sp`, helper captions `12sp`, pairing code `32sp` bold (`26px` on OAuth input).

## Layout, Spacing & Native Ergonomics

- **Information Architecture:**
  - **First-run setup.** Collapse completed checks and expand the next step. Place Android’s restricted settings instructions next to the affected permission. Show missing checks on Home when the owner continues early.
  - **Home.** Lead with status and Pause or Resume. Group pairing details, connected clients and protection controls so the owner can review access quickly.
  - **Settings.** Group controls by task. Keep diagnostics near network settings and make system checks easy to reopen.
- **Android Platform Guarantees:** Edge-to-edge `WindowInsets` (status bar, cutout, gesture bar, IME keyboard reveal), `600dp` centered `maxWidth` container for tablets and landscape viewports, aligned `16dp` vertical rail across Setup steps, multi-stage Let's Encrypt certificate provisioning progress indicator with elapsed seconds, `OnBackInvokedCallback` (API 33+) + `onBackPressed` fallback returning from `Settings` to `Home`, `44–48dp` touch targets, and `sp` scaling verified at `font_scale=1.3`.
- **Dialogs:** every `AlertDialog` takes `R.style.Dialog` (`res/values/styles.xml`) from the app theme: `surface` fill, `16dp` corners, `18sp` medium title, sentence-case `blue` text buttons, `green` for a checked choice. A question whose yes takes something away goes through `MainActivity.askDanger`, which makes that button `red`.
- **[Website](docs/index.html).** Pair the agent conversation with the Android screen in the demos. Show example tools in the simulator and keep installation steps next to the copyable prompts. Use [localized copy](TRANSLATING.md) with English as the fallback.

## Brand & Iconography

- **Master App Icon:** Satin-3D matte emerald Android dome head with dark circular eyes seated directly above a brushed off-white server deck bar (emerald LED left, dual recessed slots right) on deep charcoal (`#161A1E`), cropped to maximize legibility at `48dp` while clearing Circle and Squircle adaptive masks.
- **Assets:**
  - Adaptive Icon: `android-app/res/mipmap-anydpi-v26/ic_launcher.xml` & `ic_launcher_round.xml` (`ic_launcher_background.xml` + `mipmap-*/ic_launcher_foreground.png` + Android 13+ `ic_launcher_monochrome.xml`).
  - Legacy Launcher Icons: `android-app/res/mipmap-*/ic_launcher.png` & `ic_launcher_round.png`.
  - DroidPod Browser: `android-app/res/mipmap-anydpi-v26/ic_browser.xml` uses `ic_browser_globe` for the foreground and monochrome layers.
  - Ongoing Notification Status Icon: `android-app/res/drawable/ic_stat_droidpod.xml` (`24dp` monochrome vector).
  - Browser OAuth Mark: Self-contained inline SVG in `tsfunnel/authorize.go` (`consentBrandMark`).
  - README Mark: `docs/assets/droidpod-icon.png` (`512×512`).

## Security UI Invariants

- Pairing code `TextView` retains `IMPORTANT_FOR_ACCESSIBILITY_NO` in addition to `PhoneAccessibilityService.ownSafe` redaction.
- `setRecentsScreenshotEnabled(false)` remains active on API 33+.
- Webhook URL (`TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`) and Signing Secret (`TYPE_TEXT_VARIATION_PASSWORD`) retain password-type masking and redaction.
