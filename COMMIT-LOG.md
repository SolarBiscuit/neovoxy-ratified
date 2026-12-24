# Commit log

One commit message per built version, newest first, ready to paste. Nothing here is committed automatically.

## 2026-12-24

```
1.50.0-alpha: version and changelog
```

- `9650b7d8` 1.50.0-alpha: README names, links and build section
- `a399a0b8` 1.50.0-alpha: the Visus API comes with the repository, checks run on other JDKs (M30)
- `b2334df2` 1.50.0-alpha: both language files have the same keys, checked (H26)
- `599d9ff2` 1.50.0-alpha: Create kinetics in one draw, contraption meshes off the heap (M25)
- `75f75ed1` 1.50.0-alpha: edits in chunks that stay loaded out of view reach the LODs (NVX-020)
- `050a2019` 1.50.0-alpha: the extended chunk request is loaded, and a check that finds such gaps (L8)

```
1.49.0-alpha: version and changelog
```

- `adc5209a` 1.49.0-alpha: tests for the extension fog, section reports and Visus versions
- `93caf0f8` 1.49.0-alpha: Visus path fixes (M20)
- `af871971` 1.49.0-alpha: api.glsl names the extension API the code has (L2)
- `a270efa0` 1.49.0-alpha: extension fog as transmittance and scattered light
- `d83f8e4f` 1.49.0-alpha: extensions learn that a world was closed
- `90cc0ac5` 1.49.0-alpha: sections report to extensions again without a remesh (NV-5)

## 2026-12-23

```
1.48.0-alpha: version and changelog
```

- `1d0306dd` 1.48.0-alpha: optional TLS and login for the Redis storage
- `34ec7362` 1.48.0-alpha: Distant Horizons import with a connection per worker (H23)
- `9623d99d` 1.48.0-alpha: map tiles are built outside World Map's locks (H21)
- `40a8a670` 1.48.0-alpha: one renderer reload per Apply (L4)
- `aa80e0bd` 1.48.0-alpha: commands say why they did nothing (L3)
- `a8b451f1` 1.48.0-alpha: Create LODs: less work per tick, no freeze on dimension changes (M25)
- `e6810ccb` 1.48.0-alpha: the block atlas copy goes with the session (M15)
- `97969ff2` 1.48.0-alpha: biome blending from summed-area tables (M13)
- `275db63a` 1.48.0-alpha: biome colours are sampled over several frames (M12)
- `b6e6317a` 1.48.0-alpha: no hash clashes between tints, safer lookups (M29)
- `80f8d8e2` 1.48.0-alpha: no saving on the game's threads, idle worlds close outside the lock (M14)
- `94489a2c` 1.48.0-alpha: chunk generation copies each section once (M11)
- `ce313fae` 1.48.0-alpha: locks are released when something throws (M8)
- `cfdaa662` 1.48.0-alpha: small leaks and stale values (L7)
- `268839eb` 1.48.0-alpha: nothing leaks when the LOD renderer cannot be created (M16)
- `e4579d44` 1.48.0-alpha: lighter tracked objects, smaller array cache on small heaps (M28)
- `f315810b` 1.48.0-alpha: leaf rotations are uploaded once, two barriers less (M6)
- `9ba2c94b` 1.48.0-alpha: texture unit 6 and the active unit are put back (M7)
- `f9eb32d5` 1.48.0-alpha: the water blend restores from GlStateManager's cache (M2)
- `4498d024` 1.48.0-alpha: compatibility renderers set the pipeline state, no read back (M26)
- `a9a7ff0e` 1.48.0-alpha: SSAO uses the depth texture it is given (M3)
- `956065ab` 1.48.0-alpha: buffer bindings are not read back every frame (M1)
- `88a412bc` 1.48.0-alpha: section keys and normals at the edges (M27)
- `d5d4aa07` 1.48.0-alpha: the LODs' own fog fades back in after weather fog (H9)
- `7539faae` 1.48.0-alpha: one decision about band water for both passes (H5)
- `f42adcbf` 1.48.0-alpha: fog no longer erases additive light on LODs (H4)
- `695e09c2` 1.48.0-alpha: fewer depth reads in the HiZ test and behind leaves (M5)
- `38ddf218` 1.48.0-alpha: one framebuffer per HiZ level (M4)
- `310a2af8` 1.48.0-alpha: HiZ culling keeps what stands against the sky (C2)

```
1.47.8-alpha: version and changelog
```

- `d13fa5f9` 1.47.8-alpha: shoreline fix on by default (H12)
- `17eb8823` 1.47.8-alpha: nothing of a left world stays in memory (L5)
- `bfcca0ce` 1.47.8-alpha: servers without the mod are no longer marked incompatible
- `d83921b5` 1.47.8-alpha: Windows taskbar close is safe (L6)
- `eb9e86c3` 1.47.8-alpha: importer parsers split out and fuzzed (H23 rest)
- `5688cf2a` 1.47.8-alpha: weak context map releases every value once

## 2026-12-22

```
Add CHANGELOG.md and COMMIT-LOG.md
```

## History (from git log when this file was started)

- 2026-12-13 `11893eda` Attempt #8 at fixing the LOD render ring, VSS fixes, land transparency issue fixed, GLSL fixes.
- 2026-12-09 `de69a488` 1.46.0-alpha: seamless vanilla-to-LOD handoff
- 2026-12-08 `dabbd66e` 1.45.3-alpha: extension getters on the render thread only (crash fix)
- 2026-12-08 `55c97f92` NeoVoxy 1.45.1-alpha (Forge 1.20.1): Atmosphera compatibility and performance audit; repository trimmed to the 1.20.1 edition
