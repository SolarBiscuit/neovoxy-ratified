# NeoVoxy changelog

Bump `mod_version` before each jar rebuild: +0.0.1 per change, +0.1.0 for 500+ changed lines.

## 1.47.8-alpha (Forge 1.20.1 edition, 2026-12-23)
- Changed: coarse LODs keep the coast's land edge and forests keep their trees at a distance (H12). Applies to LODs built
  from now on; delete a world's `voxy` folder to rebuild the old ones.
- Fixed: leaving a world with Create and a shader pack kept its render pipeline and chunk generation session in memory (L5).
- Fixed: a corrupt Distant Horizons row could free native memory twice; region and DH parsers are fuzz tested (H23).
- Fixed: a race in the per-thread context map could leave a value that was never released.
- Fixed: the server list no longer marks servers without NeoVoxy as incompatible.
- Fixed: closing the Windows taskbar progress twice, or after an error, is safe (L6; not run on Windows).

## 0.5.0-alpha.6
- _Current version when this changelog was started (2026-12-17); earlier history not recorded._
