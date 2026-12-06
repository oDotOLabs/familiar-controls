# Familiar Controls

A Fabric mod for Minecraft 26.2 that restores familiar control semantics: **left click drives the main hand**, **right click drives the off hand only** (no cross-hand fallback).

## Controls

- **Left click**
  - Entity/air (on press): scene interaction → item action → attack.
  - Block (short release): scene interaction → placement → item action if the earlier steps pass; with no interaction, a normal attack/swing instead.
  - Block (hold): mine/break.
  - Items with a use duration (bow, food, etc.) start using on press and release on let go.
  - Melee-capable chargeable items (trident, spear, detected via data components rather than item IDs): short release performs the melee attack; holding past the threshold starts the timed use.
- **Right click**
  - Off hand only; never falls back to the main hand.
- **Sneak / crouch**
  - Match vanilla's `suppressUsingBlock`: while sneaking, left click (main hand) only places, destroys and attacks.
  - Block interactions (chests, levers, etc.), entity interactions and item-use actions are suppressed; no cross-hand fallback is introduced.
- **Sprint**
  - Shift-to-sprint is self-managed and gated by the vanilla sprint binding, so bind sprint to Left/Right Shift.
  - Crouch remains on the vanilla C key; this mod does not remap it.

## Known quirk

- **Taming an untamed wolf with a bone in the main hand also lands one hit.** Vanilla's bone-taming branch is server-only (`Wolf.mobInteract` checks `!level.isClientSide()`), so the client-side interact result is `PASS` and this mod falls back to its attack fallback while the server still tames the wolf. Workaround: put the bone in the **off hand** and use right click. This is intentionally left unfixed rather than adding a per-item/per-entity special case that would complicate the general left/main-hand use-first rule.

## Command

`/famctrl <true|false>` toggles all mod features at runtime. The state is session-only and resets to on when the game restarts.

## Build

Requires JDK 25.

```sh
./gradlew build
```

The distributable jar is `build/libs/familiar-controls-<version>.jar`. Put it in `mods/` alongside Fabric Loader 0.19.5+ and Fabric API 0.161.0+26.2.

## Releases

A single rolling `nightly` prerelease is published by `.github/workflows/nightly-release.yml` at 18:00 UTC (02:00 Asia/Taipei) and on manual dispatch. Each run replaces the previous one and cleans up older `nightly-*` releases; a scheduled run with no new commits since the last nightly is skipped, while manual dispatch forces a rebuild. The workflow uses the `LUICL_TOKEN` repository secret so releases are created under the luicl identity.

## License

CC0-1.0. See [LICENSE](LICENSE).
