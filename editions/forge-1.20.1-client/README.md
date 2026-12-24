# Neo Voxy — Minecraft 1.20.1 Forge

Neo Voxy 的原生 Minecraft 1.20.1 Forge 移植分支。当前版本见 `gradle.properties` 中的 `mod_version`，
更新内容见仓库根目录 `dist/PATCHNOTES.txt`。

Native Minecraft 1.20.1 Forge port of Neo Voxy. The current version is `mod_version` in
`gradle.properties`; release notes are in `dist/PATCHNOTES.txt` at the repository root.

## 环境要求 / Requirements

| 组件 / Component | 要求 / Requirement |
| --- | --- |
| Minecraft | 1.20.1 |
| Forge | 47.3.0 或更高 / 47.3.0 or newer |
| Java | 17 to compile; **21 or 25 recommended to run** (ZGC). Java 17 still works. |
| Embeddium / Xenon | 0.3.31 或更高。Xenon 使用相同 `me.jellysquid.mods.sodium` 包名。 |
| Oculus | 1.8.0 或更高，可选 / 1.8.0 or newer, optional |
| VSS | 可选独立模组 [voxy-server-side-forge](https://github.com/wish131400/voxy-server-side-forge)（客户端+服务端）。不要改名 `me.cortex.voxy` 摄取 API。 |

这是原生 Forge 模组，不需要 Fabric API、Sinytra Connector、Sodium 或 Iris。

This is a native Forge mod. Fabric API, Sinytra Connector, Sodium, and Iris are
not required.

### Java 21 / 25 + ZGC (Prism JVM args)

Voxy uses `sun.misc.Unsafe` off-heap buffers. On Java 24+ add:

```
--sun-misc-unsafe-memory-access=allow
--enable-native-access=ALL-UNNAMED
-XX:+UseZGC
```

LOD tints are sampled on the client thread so Polytone colormaps (Rainbow's Foliage) apply without racing Xenon on Java 25.

`--enable-native-access=ALL-UNNAMED` covers only the unnamed module. RocksDB and LWJGL load their JNI libraries from
Forge's named module layers, so Java 24+ may still print a JEP 472 "restricted method" warning for them. It is
harmless. Nothing in NeoVoxy needs `--add-opens` or `jdk.incubator.vector`.

### LOD shader extensions (API 7)

Extensions (AtmospheraLib and its family) get texture units 8-15. NeoVoxy uses 0-7 during LOD draws and the
composite, and clears 8-15 at the end of the frame. Uniform binding 0 and storage bindings 0-15 are NeoVoxy's while it
draws. A failing extension is disabled after 3 errors, without taking the LODs down. `/voxy debug ext` shows each
extension's state. The full contract is in `assets/voxy/shaders/lod/ext/api.glsl`.

### Shaders

Packs that ship `shaders/voxy.json` (Solas, Karma, Photon) use the native Voxy pipeline. Packs without it (Complementary Unbound, Fantasy, Lumina Event Horizon) get Distant Horizons impersonation plus a post-composite LOD blit. Toggle **Impersonate Distant Horizons** under NeoVoxy: Integrations. F3 shows `Voxy shaders: patched / DH impersonation / unpatched fallback`.

### VSS

Keep `WorldEngine`, `VoxelIngestService.enqueueIngest` / `tryIngestChunk` / `rawIngest`, and `WorldUpdater.insertUpdate`. Client JAR + `vss-*-forge-1.20.1.jar`; dedicated server only needs VSS.

VSS 0.3.5 hooks Voxy internals through required mixins and shader patches: keep the queue insert inside `RenderGenerationService.enqueueTask(long)`, `geometryUpdateQueue` as the second `ConcurrentLinkedDeque.poll()` in `AsyncNodeManager.run()`, and LOD shader varying locations 8 and 9 free.

### Voxy SeedGen

The 0.3.0 Forge jar never loads its mixins (its mixin config is declared NeoForge-style in mods.toml, with no `MixinConfigs` manifest entry); use the RatPack `0.3.0-RatPatch` jar, which only adds that manifest entry. SeedGen writes coarse-only LOD sections, so NeoVoxy holds leaves without finer data at their current detail (`:H` in `/voxy debug probe`) instead of re-requesting them.

- Singleplayer with VSS: pick one source of distant terrain. Either SeedGen with VSS `enablePrediction=false` (client) and `enableChunkGeneration=false` (server), or VSS alone. Running both generators plus VSS prediction competes for CPU, and SeedGen can briefly overwrite a VSS column it raced.
- Dedicated server: NeoVoxy and SeedGen's Voxy side are client-only. VSS `enablePredictionSync` (default on) sends the world seed to every client, and so does SeedGen's `shareSeedWithClients` when enabled (no permission check). Turn both off to keep a seed private; SeedGen then has nothing to fill from.

发布构建仅保留 Windows x64 与 Linux x64 所需原生库，其他平台数据不会写入成品。
The release JAR only contains native libraries for Windows x64 and Linux x64.

## 当前范围 / Current scope

- 核心 Voxy LOD 生成、存储与渲染
- Embeddium 区块渲染兼容
- 可选 Oculus 光影接口兼容
- 第三方区块调色板的安全回退，避免单个未知调色板中断 LOD 摄取
- 删除世界前释放 Voxy 渲染器和数据库句柄，减少 Windows 缓存锁残留
- Java 17 兼容实现与稳定版本显示
- 七档“渲染精度”滑块（1024、768、512、256、123、64、28）与三档树叶滑块
- 精简发布构建，移除 RocksDB 中无关平台与 CPU 架构的数据

Create、Sable、Domum Ornamentum、节气等模组联动暂不包含在此测试版本中。

Create, Sable, Domum Ornamentum, seasonal rendering, and other mod integrations
are intentionally excluded from this alpha.

The settings page includes seven Render Precision levels (1024, 768, 512, 256,
123, 64, 28) and a three-level leaf rendering slider.

## 注意 / Notice

这是早期测试版本，请先备份存档。更新后若出现异常，请关闭游戏，删除 Neo Voxy
配置文件及存档中的 `voxy` 缓存后重试。

This is an early alpha. Back up worlds first. If an update causes problems,
close the game and remove the Neo Voxy config and the world's `voxy` cache
before retrying.

维护者 / Maintainer: JohnSnow  
仓库 / Repository: https://github.com/NHblock-Johnsnow/neo-voxy
