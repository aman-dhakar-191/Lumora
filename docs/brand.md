# Lumora brand

## Brand direction
Lumora is a calm, premium, local-first photo gallery. The app mark, Stacked memories, shows two tilted photo cards (lilac behind, violet in front) with a gold sun and white hills, on a soft lilac background.

## Primary palette
| Token | Hex | Use |
|---|---|---|
| Ink | #10091F | Primary dark background |
| Plum | #24103F | Elevated surfaces |
| Violet | #7838D6 | Strong accent |
| Lavender | #C58AFF | Primary accent |
| Mist | #F0D9FF | Highlights and light text |
| Icon lilac | #F4EFFF | Launcher icon background |
| Icon violet | #6C4CF5 | Front card in the mark |
| Icon lavender | #B9A2FF | Back card in the mark |
| Sun | #FFD166 | Sun in the mark |

## Logo
- `../assets/brand/lumora-mark.svg` is the scalable primary app mark.
- Keep the mark centered and preserve its square proportions.
- Use on light or neutral backgrounds; do not add outlines, bevels, or extra effects.
- Android adaptive icon layers live in `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` and `app/src/main/res/drawable/ic_lumora_foreground.xml`, with `ic_lumora_monochrome.xml` for themed icons and `ic_launcher_round.xml` as the round icon. The mark is scaled to 0.8 so it stays inside the 66dp safe zone.
- Do not bake the word “Lumora” into the launcher icon.

## Product voice
Quiet, clear, private, and human. Prefer short labels and useful feedback over decorative copy.

## Asset checklist
- [x] Scalable primary mark (SVG)
- [x] Android adaptive launcher icon and manifest wiring
- [x] Core color palette and usage guidance
- [ ] Play Store feature graphic and screenshots
- [ ] App wordmark lockup for website and README
