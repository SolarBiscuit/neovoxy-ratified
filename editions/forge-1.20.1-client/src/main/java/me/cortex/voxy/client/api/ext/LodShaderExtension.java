package me.cortex.voxy.client.api.ext;

import net.minecraft.world.level.block.state.BlockState;

/**
 * GLSL another mod adds to NeoVoxy's LOD terrain shaders ({@code lod/gl46/quads3.vert} / {@code quads.frag}), without
 * shader packs. Register with {@link LodShaderExtensions#register}. The full contract (struct fields, passes, blending)
 * is in {@code assets/voxy/shaders/lod/ext/api.glsl}.
 * <p>
 * Every method has a default, so later API versions can add methods without breaking older extensions. Code is
 * compiled once per renderer build; switch features on and off through your own uniforms, not by changing the text.
 */
public interface LodShaderExtension {
    /** Short unique id, used in logs and {@code /voxy debug ext}. */
    String id();

    /**
     * Material word for every LOD model of this block state; the shader reads it as {@code v.material} /
     * {@code f.material}. Words of all extensions are OR-ed, so extensions sharing NeoVoxy must agree on a bit layout
     * (AtmospheraLib allocates bits for the Atmosphera mods). Called on NeoVoxy's model bake thread: must be pure,
     * cheap and thread-safe. 0 = nothing.
     */
    default int materialBitsFor(BlockState state) {
        return 0;
    }

    /**
     * Global-scope GLSL emitted in both stages and both passes (uniform blocks, functions, constants). NeoVoxy reads one
     * member of each uniform block declared here in the hooks of every stage that declares it (an AMD driver crash
     * guard; see LodShaderExtensions). Like the other GLSL getters, {@link #requires} and {@link #targetApi}, called on
     * the render thread only.
     */
    default String glslCommon() {
        return "";
    }

    /**
     * Statements run inside {@code void voxyExt_vertex(inout VoxyExtVertex v)}, wrapped in their own block. May set
     * {@code v.offset} (blocks, added to the corner; clamped to {@link LodShaderExtensions#MAX_VERTEX_OFFSET}) and
     * {@code v.vary} (handed to the fragment stage). {@code VOXY_EXT_TRANSLUCENT} is defined in the translucent pass.
     */
    default String glslVertex() {
        return "";
    }

    /**
     * Statements run inside {@code void voxyExt_fragment(inout VoxyExtFragment f)}, after NeoVoxy computed the final
     * colour. May replace {@code f.colour}; in the translucent pass it may instead write a premultiplied colour plus
     * {@code f.keep} and set {@code f.premultiplied = true}.
     */
    default String glslFragment() {
        return "";
    }

    /**
     * API 3 ({@link LodShaderExtensions#CAP_SECTION_EMITTERS}, with {@link LodShaderExtensions#REQUIRE_SECTION_EMITTERS}
     * in {@link #requires()}): a word for a block state whose voxels {@link #sectionEmitters} should report, or 0 for
     * none (for example the light level and colour of a light-emitting block, at most 31 bits). Called on mesh build
     * threads, once per block state per world: pure, cheap and thread-safe. 1.47.3: and once more after each
     * {@link LodShaderExtensions#requestRendererRebuild}, {@link LodShaderExtensions#requestSectionRemesh} or (API 7)
     * {@link LodShaderExtensions#requestSectionReport} (by any extension), so an answer that changed (a colour known only later) reaches the sections reported after it.
     */
    default int emitterWordFor(BlockState state) {
        return 0;
    }

    /**
     * API 3: the voxels of one LOD section whose {@link #emitterWordFor} word is not 0, each time NeoVoxy builds that
     * section's mesh (also with {@code count} 0, so an earlier report of the same section can be dropped).
     * {@code emitters[i] = (long) word << 15 | (y << 10 | z << 5 | x)}, x, y, z the voxel inside the section (32 a side;
     * a voxel is {@code 1 << lodLevel} blocks). The section's origin in blocks is
     * {@code (sectionX << 5 << lodLevel, sectionY << 5 << lodLevel, sectionZ << 5 << lodLevel)}. At most
     * {@link LodShaderExtensions#MAX_SECTION_EMITTERS} entries (a lava lake reports its first ones). Called on
     * NeoVoxy's mesh build threads, concurrently and possibly more than once per section; copy what you keep.
     */
    default void sectionEmitters(int lodLevel, int sectionX, int sectionY, int sectionZ, long[] emitters, int count) {
    }

    /**
     * API 4 ({@link LodShaderExtensions#CAP_SECTION_COLUMNS}, with {@link LodShaderExtensions#REQUIRE_SECTION_COLUMNS} in
     * {@link #requires()}): per column of one LOD section, each time NeoVoxy builds that section's mesh, the highest
     * voxel that casts a shadow (opaque, or leaves) and the highest water voxel (water or waterlogged), in voxels inside
     * the section (0-31), -1 for none. {@code index = z << 5 | x}; the section's origin in blocks is
     * {@code (sectionX << 5 << lodLevel, sectionY << 5 << lodLevel, sectionZ << 5 << lodLevel)} and a voxel is
     * {@code 1 << lodLevel} blocks. Also called for sections with nothing in them (all -1), so an earlier report can be
     * dropped. Called on NeoVoxy's mesh build threads, concurrently and possibly more than once per section; the arrays
     * are reused afterwards, copy what you keep.
     */
    default void sectionColumns(int lodLevel, int sectionX, int sectionY, int sectionZ, short[] top, short[] water) {
    }

    /**
     * API 4 ({@link LodShaderExtensions#CAP_FOG}): statements run inside
     * {@code void voxyExt_fog(inout vec3 colour, vec3 position, float dist, inout float builtIn)} in the LOD composite,
     * for every LOD pixel, before NeoVoxy's own LOD fog. {@code colour} is the LOD colour (not premultiplied),
     * {@code position} the LOD point relative to the camera in blocks and {@code dist} its length. Set
     * {@code builtIn} (1 on entry) to scale NeoVoxy's own optional LOD fog for this pixel, 0 to replace it. Vanilla's
     * required fog (blindness, lava, under water) is applied regardless. Parameters come from {@link #fogData}, read in
     * the code as {@code voxyExt_fogData[0..7]}. Only the composite runs this, not the terrain shaders, so the common
     * code of {@link #glslCommon} is not available here.
     */
    default String glslFog() {
        return "";
    }

    /**
     * API 4: up to 8 vec4 of parameters for {@link #glslFog} ({@code voxyExt_fogData}), written into {@code out}
     * (32 floats, zeroed before the call) once per frame on the render thread. With more than one fog extension each
     * gets the whole array in turn; extensions sharing it must agree on a layout.
     */
    default void fogData(float[] out) {
    }

    /**
     * {@link LodShaderExtensions#REQUIRE_OPAQUE_DEPTH} etc. Read when the renderer or its shaders are built (and after
     * {@link LodShaderExtensions#requestShaderRebuild}), not per frame: request a rebuild when the answer changes.
     */
    default int requires() {
        return 0;
    }

    /**
     * Render thread, right before each LOD draw (bind your uniform buffers or textures here: textures on units
     * {@link LodShaderExtensions#EXTENSION_UNIT_FIRST}-{@link LodShaderExtensions#EXTENSION_UNIT_LAST}, buffers outside
     * NeoVoxy's uniform binding 0 and storage bindings 0-15). May run twice for the opaque pass in one frame (the
     * temporal draw). NeoVoxy rebinds its own program, vertex array and buffers afterwards.
     */
    default void beforeLodDraw(boolean translucent) {
    }

    /**
     * True while your shader code animates (time-dependent offsets or shading). The LOD image is then not reused while
     * the camera stands still (see the "LOD animation refresh" option).
     */
    default boolean animating() {
        return false;
    }

    // ---- API 5 --------------------------------------------------------------------------------------------------

    /**
     * API 5: the extension API version this extension was written against. An API 5 extension returns 5 or more;
     * NeoVoxy then trusts its {@link #requires()} for {@link LodShaderExtensions#REQUIRE_SHADES_WATER} instead of
     * guessing from {@link #glslFragment()}.
     */
    default int targetApi() {
        return 4;
    }

    /**
     * API 5 ({@link LodShaderExtensions#CAP_ANIMATION_RATE}): while {@link #animating()} is true, how often the LOD image
     * must be redrawn with a still camera, in frames a second. 0 means every frame (vertex motion such as foliage sway);
     * slow shading changes (sun angle, drifting cloud shadows, water waves seen from far) are fine at 15-30. NeoVoxy
     * uses the highest rate any animating extension asks for; the "LOD animation refresh" option still caps it.
     */
    default int animationRefreshHz() {
        return 0;
    }

    /**
     * API 5 ({@link LodShaderExtensions#CAP_PASS_CALLBACKS}): render thread, right after each LOD terrain draw (the
     * counterpart of {@link #beforeLodDraw}; for GPU timers or state the extension bound). Not called when this
     * extension's {@link #beforeLodDraw} threw for that draw.
     */
    default void afterLodDraw(boolean translucent) {
    }

    /** API 5: render thread, right before NeoVoxy composites the LOD image into the frame. */
    default void beforeComposite() {
    }

    /** API 5: render thread, right after the LOD composite. */
    default void afterComposite() {
    }

    // ---- API 7 --------------------------------------------------------------------------------------------------

    /**
     * API 7 ({@link LodShaderExtensions#CAP_FOG_SPLIT}): {@link #glslFog} written as its two parts, for fog that is a
     * share of the colour plus light of its own. Statements run inside
     * {@code void voxyExt_fogSplit(vec3 position, float dist, inout vec3 transmittance, inout vec3 scattered, inout float builtIn)}
     * with {@code transmittance} 1 and {@code scattered} 0 on entry: set the share of the LOD colour that comes through and
     * the light the fog adds in front of an opaque pixel (a {@code mix(colour, fog, a)} is {@code transmittance = vec3(1.0 - a);
     * scattered = fog * a;}). NeoVoxy scales the scattered light by the pixel's coverage, so light without coverage (a
     * reflection on water over nothing) is dimmed and nothing is added behind it. {@link #glslFog} cannot say which part
     * is which, so NeoVoxy runs it twice on see-through pixels, which is exact only for fog that is linear in the colour.
     * <p>
     * Used instead of {@link #glslFog} when this is not blank and {@link #targetApi} is 7 or more. Return the same fog
     * from {@link #glslFog} for older NeoVoxy. {@code position}, {@code dist}, {@code builtIn}, {@link #fogData} and the
     * limits on common code are the same.
     */
    default String glslFogSplit() {
        return "";
    }

    /**
     * API 7 ({@link LodShaderExtensions#CAP_WORLD_CLOSED}): render thread, once each time the client leaves a world or
     * server (not on a dimension change), after NeoVoxy stopped its LOD renderer. No {@link #sectionEmitters} or
     * {@link #sectionColumns} call for that world is running or follows, so this is the place to drop what they gave. The
     * client level is already gone or about to be: do not use it. Called for every registered extension that is not
     * disabled, also with a shader pack on or without any LOD renderer in that session.
     */
    default void onWorldClosed() {
    }
}
