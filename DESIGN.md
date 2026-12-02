# Tessura PC — design notes

Source of the look: a dark AI-assistant shot the owner supplied (navy-black canvas, white
light rays from the top centre, pill tabs, centred greeting, rounded composer card with
chips, a row of small recent cards, underlined footer links), plus the "God Rays" family on
backgrounds.supply/gradient-lab. Mode: Operate (a tool people return to mid-task).

## Tokens (ui/styles.css `:root`)

| Role | Value |
|---|---|
| Canvas | `#05070d` → `#03050a` |
| Surface / chip / active pill | `#12141a` / `#181b22` / `#20242c` |
| Hairline / strong hairline | white 7.5% / 14% |
| Text / secondary / placeholder | `#eceef2` / `#a3a9b5` (7.7:1) / `#7d8493` (5.0:1) |
| Success / warning / danger | `#7fd3a8` / `#e9be72` / `#f19191`, each with a ~10% tint |
| Radii | pill 999px, card 14px, box 20px |
| Motion | `cubic-bezier(0.16,1,0.3,1)`, 160ms / 220ms |
| Type | Urbanist (variable, self-hosted); Cascadia Mono / Consolas only for hashes, sizes, paths |

## Rules

- One authored moment: the light rays (WebGL, `ui/rays.js`). They brighten while a transfer
  or extraction runs and render one still frame under reduced motion.
- Monochrome UI. Colour appears only for state (verified, broken, needs password).
- The headline always states the selected transfer's situation in plain words; emphasis is
  weight, never colour or gradient text.
- No eyebrow labels above headings, no glow shadows, no side-stripe borders.
