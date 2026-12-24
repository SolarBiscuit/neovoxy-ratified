# NeoVoxy changelog

Bump `mod_version` before each jar rebuild: +0.0.1 per change, +0.1.0 for 500+ changed lines.

## 1.50.0-alpha (Forge 1.20.1 edition, 2026-12-24)
- Fixed: "Extended chunk request" did nothing. Its mixins were in the jar, but Forge was never told to load them (L8). The
  option stays off by default.
- Fixed: blocks changed in a chunk that stays loaded beyond the render distance were missing from the LODs until it unloaded
  (NVX-020). That happens with the extended chunk request, and on servers with a larger view distance than yours.
- Changed: distant Create shafts and cogwheels are drawn with one call instead of one each (M25).
- Changed: the meshes of distant Create contraptions and trains no longer stay in memory a second time while they are drawn (M25).
- Fixed: the Chinese translation lacked 2 texts and had 20 that are no longer used.
- Build: `check` finds mixin configs that Forge would not load, mixin classes in no config, and language files that differ.
  `-PverifyJava=21` or `25` runs the checks on that JDK (M30).
- Build: the repository now has the Visus API it compiles against, so it builds without a copy of Visus.

## 1.49.0-alpha (Forge 1.20.1 edition, 2026-12-24)
LOD shader extension API 7, for AtmospheraLib 0.20.0 and later. Extensions written for API 1 to 6 work unchanged.
- New: an extension can ask for section reports again without remeshing (`requestSectionReport`, NV-5). After a join this
  replaces rebuilding the mesh of every loaded LOD section.
- New: extensions are told when a world is closed (`onWorldClosed`).
- New: extension fog as transmittance and scattered light (`glslFogSplit`): exact on translucent LODs, and evaluated once
  per pixel instead of twice.
- Fixed: `api.glsl` said API 5; the build now checks it against the code (L2).
- Fixed: Visus versions with a Minecraft prefix (`1.20.1-0.4.0`) were read as Visus 1.20; a pack's LOD patch could outlive
  the pack; a failed Visus pipeline without a running renderer could throw (M20). Visus 0.5 and later stay supported.

## 1.48.0-alpha (Forge 1.20.1 edition, 2026-12-23)
25 to 40 % fewer LOD sections are drawn, 5 to 10 driver queries a frame instead of about 85, and about 60 % less garbage.
The frame rate on the test PC (RTX 2080 Ti, small views) did not change measurably.
- Fixed: LODs with only sky behind them (floating islands, tall builds, everything for a moment after a teleport or a
  renderer reload) were culled (C2).
- Fixed: fog wiped out additive light on LODs (H4), band water was dithered with one option combination (H5), and the
  LODs' own fog popped in after weather fog (H9).
- Changed: far fewer driver queries, uploads and barriers per frame (M1-M7, M26); smaller GPU buffers (M16).
- Changed: biome blending and biome colour updates no longer cause spikes (M12, M13); saving never runs on the render or
  server thread (M14); Create LODs load, capture and bake within a time budget (M25).
- Changed: less memory: section arrays scale with the heap (M28), the block atlas copy goes with the session (M15), and a
  renderer that fails to start frees what it had made (M16).
- Fixed: an exception could leave a lock held and stop LOD building (M8); two tints could get mixed up (M29).
- Fixed: commands that did nothing now say why (L3); Apply reloads the renderer once (L4).
- Changed: Xaero sync holds World Map's locks for less time (H21); Distant Horizons imports read in parallel (H23).
- New: optional TLS and login for the Redis storage, off by default.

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
