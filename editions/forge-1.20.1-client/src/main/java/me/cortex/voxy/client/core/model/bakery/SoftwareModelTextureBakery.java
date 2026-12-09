package me.cortex.voxy.client.core.model.bakery;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.model.LodTintCache;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.UnsafeUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.client.model.data.ModelData;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.opengl.ARBDirectStateAccess.glGetTextureImage;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL11C.GL_RGBA;
import static org.lwjgl.opengl.GL12.GL_PACK_IMAGE_HEIGHT;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER;
import static org.lwjgl.opengl.GL30C.glBindFramebuffer;

/** 1.20.1 Forge 的离线模型投影器；输出布局与渲染器读取顺序保持一致。 */
public class SoftwareModelTextureBakery {
    public static final int FLAG_CENTERED_GROUND_CROSS = 1 << 4;
    public static final int FLAG_OVERFLOW_LEAF = 1 << 5;
    /** Geometry reaches outside the block (figures, statues): the cut-off model is a sparse shape, not a box. */
    public static final int FLAG_OVERSIZED = 1 << 6;
    // Note: the first bit of metadata is if alpha discard is enabled
    private static final Matrix4f[] VIEWS = new Matrix4f[6];
    private static final Matrix4f[] OVERFLOW_VIEWS = new Matrix4f[6];
    private static final Direction[] BAKE_DIRECTIONS = {
            Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, null
    };

    private final ReuseVertexConsumer opaqueVC = new ReuseVertexConsumer();
    // Translucent cube faces must keep normal culling/blending semantics. Marking
    // every translucent quad as alpha-cutout makes front/back/edge layers fold
    // into dark cards during the six-direction offline projection.
    private final ReuseVertexConsumer translucentVC = new ReuseVertexConsumer();
    private final SoftwareRasterizer rasterizer = new SoftwareRasterizer(ModelFactory.MODEL_TEXTURE_SIZE);
    private int lastAtlasId = -1;
    private Object lastAtlasUpload;
    private int lastSnapshotGeneration = -1;

    // One atlas snapshot for every bakery. Each renderer rebuild (every shader toggle) used to read the whole atlas
    // again, 512 MB for a 16384x8192 pack atlas, which ran big packs out of memory and stopped the LODs. It is read
    // again only when the atlas is re-uploaded (resource reload) or invalidateAtlasSnapshot() asks for it
    private static final Object SNAPSHOT_LOCK = new Object();
    private static SoftwareRasterizer.Sampler sharedSnapshot;
    private static int sharedAtlasId = -1;
    //The atlas's missing sprite at snapshot time: every upload stitches new sprites, so a new one means new contents
    private static Object sharedAtlasUpload;
    private static int sharedSnapshotGeneration = -1;
    private static volatile int snapshotGeneration;


    private static final Set<String> STAMP_FAIL_LOGGED = ConcurrentHashMap.newKeySet();

    private static final int BUSHY_CUTOUT_ALPHA = 26;
    private static final int BUSHY_DARK_RGB = 8;
    private static final int BUSHY_MIN_STAMP_PIXELS = 32;
    private static final int BUSHY_ATLAS_SIZE = 32;

    public SoftwareModelTextureBakery() {
    }

    public static void invalidateAtlasSnapshot() {
        synchronized (SNAPSHOT_LOCK) {
            snapshotGeneration++;
        }
    }

    public void setupTexture() {
        var texture = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        int textureId = texture.getId();
        Object upload = texture instanceof TextureAtlas atlas ? atlas.getSprite(MissingTextureAtlasSprite.getLocation()) : null;
        int generation = snapshotGeneration;
        if (textureId == this.lastAtlasId && upload == this.lastAtlasUpload && generation == this.lastSnapshotGeneration) {
            return;
        }

        if (!RenderSystem.isOnRenderThread()) {
            CompletableFuture<Void> future = new CompletableFuture<>();

            RenderSystem.recordRenderCall(() -> {
                try {
                    doSetupTexture(textureId, upload, generation);
                    future.complete(null);
                } catch (Throwable e) {
                    future.completeExceptionally(e);
                }
            });

            future.join();
        } else {
            doSetupTexture(textureId, upload, generation);
        }
    }

    public SoftwareRasterizer debugRasterizer() {
        return this.rasterizer;
    }

    public int debugSnapshotAtlasId() {
        return this.lastAtlasId;
    }

    /** 在读取图集前清空像素缓冲绑定，完成后恢复 OpenGL 状态。 */
    private void doSetupTexture(int glId, Object upload, int generation) {
        synchronized (SNAPSHOT_LOCK) {
            if (sharedSnapshot == null || sharedAtlasId != glId || sharedAtlasUpload != upload
                    || sharedSnapshotGeneration != generation) {
                //Drop the stale copy first so the GC can reclaim it if the new read needs the room
                sharedSnapshot = null;
                this.rasterizer.setSampler(null);
                sharedSnapshot = readAtlas(glId);
                sharedAtlasId = glId;
                sharedAtlasUpload = upload;
                sharedSnapshotGeneration = generation;
            }
            this.rasterizer.setSampler(sharedSnapshot);
        }
        this.lastAtlasId = glId;
        this.lastAtlasUpload = upload;
        this.lastSnapshotGeneration = generation;
    }

    private static SoftwareRasterizer.Sampler readAtlas(int glId) {
        int previousTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int previousPackBuffer = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int previousRowLength = glGetInteger(GL_PACK_ROW_LENGTH);
        int previousImageHeight = glGetInteger(GL_PACK_IMAGE_HEIGHT);
        int previousSkipRows = glGetInteger(GL_PACK_SKIP_ROWS);
        int previousSkipPixels = glGetInteger(GL_PACK_SKIP_PIXELS);
        int previousAlignment = glGetInteger(GL_PACK_ALIGNMENT);

        int width;
        int height;
        ByteBuffer pixels;
        try {
            glBindTexture(GL_TEXTURE_2D, glId);
            width = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
            height = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
            long bytes = 4L * width * height;
            if (bytes > Integer.MAX_VALUE) {
                throw new IllegalStateException("Block atlas " + width + "x" + height + " is too large to snapshot for LOD baking");
            }

            // A pixel-pack buffer left bound redirects this readback into that buffer instead of the
            // Java array; stale row/skip state similarly corrupts the copied atlas.
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_IMAGE_HEIGHT, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0);
            glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_PACK_ALIGNMENT, 4);
            pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        } finally {
            glPixelStorei(GL_PACK_ROW_LENGTH, previousRowLength);
            glPixelStorei(GL_PACK_IMAGE_HEIGHT, previousImageHeight);
            glPixelStorei(GL_PACK_SKIP_ROWS, previousSkipRows);
            glPixelStorei(GL_PACK_SKIP_PIXELS, previousSkipPixels);
            glPixelStorei(GL_PACK_ALIGNMENT, previousAlignment);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, previousPackBuffer);
            glBindTexture(GL_TEXTURE_2D, previousTexture);
        }

        return new SoftwareRasterizer.Sampler(pixels.asIntBuffer(), width, height);
    }

    private int bakeBlockModel(BlockState state) {
        // Blacklisted blocks bake to an empty model, exactly like invisible blocks (barriers, light)
        if (state.getRenderShape() == RenderShape.INVISIBLE || me.cortex.voxy.client.config.LodBlockBlacklist.isBlacklisted(state)) {
            return 0;
        }
        var model = Minecraft.getInstance()
                .getModelManager()
                .getBlockModelShaper()
                .getBlockModel(state);

        boolean leaf = ModelFactory.isLeafBlockState(state);
        // Fast leaf LODs are always the cheap opaque cubes, also with Rainbow's Foliage cards enabled
        boolean wantOverflow = leaf
                && VoxyConfig.CONFIG.applyResourcePackLeaves
                && VoxyConfig.CONFIG.getLeafLodMode() != VoxyConfig.LeafLodMode.FAST
                && Minecraft.useFancyGraphics();
        // Fancy pack leaves always overflow. Quad-sprite hunting misses acacia
        // (and others) when Embeddium reports the 16px all/particle texture.
        boolean overflowLeaf = wantOverflow;
        // Only FAST intentionally turns leaf cards into opaque geometry.  The
        // previous 1.20.1 path forced every leaf mode solid here, disabling
        // alpha discard and baking the black RGB hidden in transparent texels
        // into the LOD atlas for some modded leaf textures. Overflowing bushy
        // planes must keep cutout or they become 2x2 solid cubes.
        boolean forceSolidLeaf = leaf
                && !overflowLeaf
                && VoxyConfig.CONFIG.getLeafLodMode() == VoxyConfig.LeafLodMode.FAST;
        boolean crossCandidate = true;
        int diagonalFamilies = 0;
        int unculledQuads = 0;
        boolean oversized = false;
        var random = new SingleThreadedRandomSource(42L);
        Set<Integer> seenQuads = new HashSet<>();
        for (RenderType layer : resolveBakeLayers(model, state, random)) {
            RenderType quadLayer = layer == null ? RenderType.cutout() : layer;
            for (Direction direction : BAKE_DIRECTIONS) {
                random.setSeed(42L);
                var quads = model.getQuads(state, direction, random, ModelData.EMPTY, layer);
                if (direction != null && !quads.isEmpty()) crossCandidate = false;
                for (var quad : quads) {
                    if (!seenQuads.add(Arrays.hashCode(quad.getVertices()))) {
                        continue;
                    }
                    oversized |= !leaf && quadOverflowsUnitCube(quad.getVertices());
                    if (direction == null && crossCandidate) {
                        int family = classifyGroundCrossQuad(quad.getVertices());
                        if (family == 0) crossCandidate = false;
                        else {
                            diagonalFamilies |= family;
                            unculledQuads++;
                        }
                    }
                    (layer == RenderType.translucent() ? this.translucentVC : this.opaqueVC)
                            .quad(quad, forceSolidLeaf, quadLayer);
                }
            }
        }
        int flags = 0;
        if (crossCandidate && unculledQuads >= 2 && diagonalFamilies == 0b11) {
            flags |= FLAG_CENTERED_GROUND_CROSS;
        }
        if (overflowLeaf) {
            flags |= FLAG_OVERFLOW_LEAF;
        }
        if (oversized) {
            flags |= FLAG_OVERSIZED;
        }
        return flags;
    }

    private static boolean isMissingSprite(TextureAtlasSprite sprite) {
        if (sprite == null) {
            return true;
        }
        ResourceLocation name = sprite.contents().name();
        return name == null || name.equals(MissingTextureAtlasSprite.getLocation());
    }

    /**
     * Polytone already baked the leaf blockstate onto {@code *_bushy} quads.
     * Prefer that sprite; otherwise take the largest cutout on overflowing quads
     * (Embeddium's getSprite() name is not always {@code *_bushy}).
     */
    private static BushySpritePick findBushySpriteOnModel(BakedModel model, BlockState state) {
        TextureAtlasSprite best = null;
        boolean bestTinted = false;
        int bestScore = Integer.MIN_VALUE;
        var random = new SingleThreadedRandomSource(42L);
        for (RenderType layer : resolveBakeLayers(model, state, random)) {
            for (Direction direction : BAKE_DIRECTIONS) {
                random.setSeed(42L);
                for (var quad : model.getQuads(state, direction, random, ModelData.EMPTY, layer)) {
                    TextureAtlasSprite sprite = quad.getSprite();
                    if (isMissingSprite(sprite) || sprite.contents().width() <= 0 || sprite.contents().height() <= 0) {
                        continue;
                    }
                    int score = scoreBushySprite(sprite, quadOverflowsUnitCube(quad.getVertices()));
                    if (score > bestScore) {
                        best = sprite;
                        bestScore = score;
                        bestTinted = quad.isTinted();
                    } else if (score == bestScore && best != null
                            && sprite.contents().name().equals(best.contents().name())
                            && quad.isTinted()) {
                        bestTinted = true;
                    }
                }
            }
        }
        return best != null && bestScore >= 400 ? new BushySpritePick(best, bestTinted) : null;
    }

    /**
     * Decoration drawn over a leaf model that the bushy card must keep: Rainbow's template_leaves_overlay
     * {@code #overlay} (flowering oak, blooming leaves) and untinted layers other mods put on leaves, such as
     * Croptopia's fruit/flower {@code #crop} planes on its fruit-tree leaves. The leaf texture itself (the model's
     * particle sprite, the picked card sprite, or the sprite the card is the {@code _bushy} version of) is skipped.
     */
    private static List<BushySpritePick> findOverlaySpritesOnModel(BakedModel model, BlockState state, TextureAtlasSprite base) {
        var particle = model.getParticleIcon(ModelData.EMPTY);
        ResourceLocation particleName = isMissingSprite(particle) ? null : particle.contents().name();
        ResourceLocation baseName = base.contents().name();
        var found = new java.util.LinkedHashMap<ResourceLocation, BushySpritePick>();
        var random = new SingleThreadedRandomSource(42L);
        for (RenderType layer : resolveBakeLayers(model, state, random)) {
            for (Direction direction : BAKE_DIRECTIONS) {
                random.setSeed(42L);
                for (var quad : model.getQuads(state, direction, random, ModelData.EMPTY, layer)) {
                    TextureAtlasSprite sprite = quad.getSprite();
                    if (isMissingSprite(sprite) || sprite == base) {
                        continue;
                    }
                    ResourceLocation name = sprite.contents().name();
                    if (name.equals(particleName) || name.equals(baseName)
                            || baseName.getPath().equals(name.getPath() + "_bushy")) {
                        continue;
                    }
                    boolean namedOverlay = name.getPath().contains("_overlay");
                    if (namedOverlay || !quad.isTinted()) {
                        found.putIfAbsent(name, new BushySpritePick(sprite, quad.isTinted()));
                    }
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    /** Rainbow's {@code <texture>_bushy} for the model's own leaf texture (Croptopia fruit trees reuse oak_leaves). */
    private static BushySpritePick findBushySpriteForBaseTexture(BakedModel model) {
        TextureAtlasSprite particle = model.getParticleIcon(ModelData.EMPTY);
        if (isMissingSprite(particle)) {
            return null;
        }
        ResourceLocation name = particle.contents().name();
        if (name.getPath().endsWith("_bushy")) {
            return null;
        }
        TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
        TextureAtlasSprite sprite = atlasSpriteOrNull(atlas, name.getNamespace(), name.getPath() + "_bushy");
        return sprite == null ? null : new BushySpritePick(sprite, true);
    }

    private static int scoreBushySprite(TextureAtlasSprite sprite, boolean overflowingQuad) {
        String path = sprite.contents().name().getPath();
        int w = sprite.contents().width();
        int h = sprite.contents().height();
        int score = w * h;
        if (path.endsWith("_overlay_bushy") || path.contains("_overlay_")) {
            score += 400;
        } else if (path.endsWith("_bushy")) {
            score += 1000;
        } else if (overflowingQuad && Math.max(w, h) >= 32) {
            score += 600;
        } else if (overflowingQuad) {
            score += 50;
        } else if (!path.endsWith("_bushy")) {
            return Integer.MIN_VALUE / 4;
        }
        return score;
    }

    /**
     * Native bushy PNG into the model's 48x32 atlas cell as a 32x32 (2x2 of 16px
     * tiles: faces 0,2 / 1,3). Shader maps 0-1 UV across that 32x32. Returns false
     * if the sprite is missing so the 3D overflow raster can run instead.
     */
    private boolean stampBushyLeafFaces(BlockState state, long outputBuffer) {
        var model = Minecraft.getInstance().getModelManager().getBlockModelShaper().getBlockModel(state);
        BushySpritePick[] picks = new BushySpritePick[] {
                findBushySpriteOnModel(model, state),
                findBushySpriteOnAtlas(state),
                findBushySpriteForBaseTexture(model),
                particleSpritePick(model)
        };
        for (BushySpritePick pick : picks) {
            if (pick == null) {
                continue;
            }
            int[] tile = this.downsampleBushySprite(pick.sprite, BUSHY_ATLAS_SIZE, BUSHY_MIN_STAMP_PIXELS);
            if (tile == null) {
                continue;
            }
            boolean[] tinted = new boolean[tile.length];
            Arrays.fill(tinted, pick.tinted);
            // Untinted decoration on the same leaves (Rainbow's #overlay flowers, Croptopia fruit, ...):
            // composite it so LOD fruit and flowers keep their colour instead of being dropped.
            for (BushySpritePick overlay : findOverlaySpritesOnModel(model, state, pick.sprite)) {
                int[] over = this.downsampleBushySprite(overlay.sprite, BUSHY_ATLAS_SIZE, 1);
                if (over == null) {
                    continue;
                }
                for (int i = 0; i < tile.length; i++) {
                    if (over[i] != 0) {
                        tile[i] = over[i];
                        tinted[i] = overlay.tinted;
                    }
                }
            }
            int half = ModelFactory.MODEL_TEXTURE_SIZE;
            this.writeStampedQuadrant(outputBuffer, 0, tile, 0, 0, tinted);
            this.writeStampedQuadrant(outputBuffer, 2, tile, half, 0, tinted);
            this.writeStampedQuadrant(outputBuffer, 1, tile, 0, half, tinted);
            this.writeStampedQuadrant(outputBuffer, 3, tile, half, half, tinted);
            this.writeStampedNearest16(outputBuffer, 4, tile, tinted);
            this.writeStampedNearest16(outputBuffer, 5, tile, tinted);
            return true;
        }
        logStampFail(state, "no usable bushy/atlas/particle sprite");
        return false;
    }

    private static BushySpritePick findBushySpriteOnAtlas(BlockState state) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) {
            return null;
        }
        TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
        String path = id.getPath();
        TextureAtlasSprite sprite = atlasSpriteOrNull(atlas, id.getNamespace(), "block/" + path + "_bushy");
        if (sprite == null && !"minecraft".equals(id.getNamespace())) {
            sprite = atlasSpriteOrNull(atlas, "minecraft", "block/" + path + "_bushy");
        }
        return sprite == null ? null : new BushySpritePick(sprite, true);
    }

    private static TextureAtlasSprite atlasSpriteOrNull(TextureAtlas atlas, String namespace, String path) {
        TextureAtlasSprite sprite = atlas.getSprite(new ResourceLocation(namespace, path));
        if (isMissingSprite(sprite) || sprite.contents().width() <= 0 || sprite.contents().height() <= 0) {
            return null;
        }
        return sprite;
    }

    private static BushySpritePick particleSpritePick(BakedModel model) {
        TextureAtlasSprite sprite = model.getParticleIcon(ModelData.EMPTY);
        if (isMissingSprite(sprite) || sprite.contents().width() <= 0 || sprite.contents().height() <= 0) {
            return null;
        }
        return new BushySpritePick(sprite, true);
    }

    private static boolean isDarkCutoutTexel(int px) {
        int a = (px >>> 24) & 0xFF;
        if (a <= BUSHY_CUTOUT_ALPHA) {
            return true;
        }
        int r = px & 0xFF;
        int g = (px >>> 8) & 0xFF;
        int b = (px >>> 16) & 0xFF;
        return Math.max(r, Math.max(g, b)) < BUSHY_DARK_RGB;
    }

    private static void logStampFail(BlockState state, String reason) {
        String key = String.valueOf(state.getBlock());
        if (STAMP_FAIL_LOGGED.add(key)) {
            Logger.warn("Overflow leaf stamp skipped for " + key + " (" + reason + ")");
        }
    }

    private record BushySpritePick(TextureAtlasSprite sprite, boolean tinted) {
    }

    private int[] downsampleBushySprite(TextureAtlasSprite sprite, int dst, int minPixels) {
        int[] fromImage = downsampleNativeImage(sprite, dst, minPixels);
        if (fromImage != null) {
            return fromImage;
        }
        return downsampleFromAtlasUvs(sprite, dst, minPixels);
    }

    private static NativeImage originalSpriteImage(TextureAtlasSprite sprite) {
        Object contents = sprite.contents();
        Class<?> clz = contents.getClass();
        while (clz != null && clz != Object.class) {
            for (String name : new String[] {"originalImage", "image", "mainImage"}) {
                try {
                    Field field = clz.getDeclaredField(name);
                    field.setAccessible(true);
                    Object value = field.get(contents);
                    if (value instanceof NativeImage image && image.getWidth() > 0 && image.getHeight() > 0) {
                        return image;
                    }
                } catch (Throwable ignored) {
                }
            }
            clz = clz.getSuperclass();
        }
        return null;
    }

    private static int[] downsampleNativeImage(TextureAtlasSprite sprite, int dst, int minPixels) {
        NativeImage image = originalSpriteImage(sprite);
        if (image == null) {
            return null;
        }
        int srcW = Math.min(sprite.contents().width(), image.getWidth());
        int srcH = Math.min(sprite.contents().height(), image.getHeight());
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }
        int[] out = new int[dst * dst];
        int written = 0;
        // A 16px leaf sprite covers one block; the card is 2x2 blocks, so repeat it like vanilla instead of stretching
        boolean repeat = srcW * 2 <= dst && srcH * 2 <= dst;
        for (int y = 0; y < dst; y++) {
            int sy = repeat ? y % srcH : Math.min(srcH - 1, (int) ((y + 0.5f) * srcH / dst));
            int cy = Math.max(0, Math.min(image.getHeight() - 1, sy));
            for (int x = 0; x < dst; x++) {
                int sx = repeat ? x % srcW : Math.min(srcW - 1, (int) ((x + 0.5f) * srcW / dst));
                int cx = Math.max(0, Math.min(image.getWidth() - 1, sx));
                int px = image.getPixelRGBA(cx, cy);
                if (isDarkCutoutTexel(px)) {
                    out[y * dst + x] = 0;
                    continue;
                }
                out[y * dst + x] = px;
                written++;
            }
        }
        return written >= minPixels ? out : null;
    }

    private int[] downsampleFromAtlasUvs(TextureAtlasSprite sprite, int dst, int minPixels) {
        if (this.rasterizer.getSamplerTexture() == null) {
            return null;
        }
        float u0 = sprite.getU0();
        float u1 = sprite.getU1();
        float v0 = sprite.getV0();
        float v1 = sprite.getV1();
        int srcW = Math.max(1, sprite.contents().width());
        int srcH = Math.max(1, sprite.contents().height());
        boolean repeat = srcW * 2 <= dst && srcH * 2 <= dst;
        int[] out = new int[dst * dst];
        int written = 0;
        for (int y = 0; y < dst; y++) {
            for (int x = 0; x < dst; x++) {
                float fx = repeat ? ((x % srcW) + 0.5f) / srcW : (x + 0.5f) / dst;
                float fy = repeat ? ((y % srcH) + 0.5f) / srcH : (y + 0.5f) / dst;
                float u = u0 + (u1 - u0) * fx;
                float v = v0 + (v1 - v0) * fy;
                int px = this.rasterizer.sampleAtlas(u, v);
                if (isDarkCutoutTexel(px)) {
                    out[y * dst + x] = 0;
                    continue;
                }
                out[y * dst + x] = px;
                written++;
            }
        }
        return written >= minPixels ? out : null;
    }

    private void writeStampedQuadrant(long outputBuffer, int face, int[] tile32, int srcX, int srcY, boolean[] tinted) {
        int n = ModelFactory.MODEL_TEXTURE_SIZE;
        int srcN = BUSHY_ATLAS_SIZE;
        long dest = outputBuffer + SINGLE_FACE_OUTPUT_SIZE * face;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                int colour = tile32[(srcY + y) * srcN + (srcX + x)];
                long packed = 0;
                if (!isDarkCutoutTexel(colour)) {
                    packed = Integer.toUnsignedLong(colour);
                    packed |= 1L << 32;
                    if (tinted[(srcY + y) * srcN + (srcX + x)]) {
                        packed |= 1L << 39;
                    }
                    packed |= (1L << 23) << 40;
                }
                MemoryUtil.memPutLong(dest + (y * n + x) * 8L, packed);
            }
        }
    }

    private void writeStampedNearest16(long outputBuffer, int face, int[] tile32, boolean[] tinted) {
        int n = ModelFactory.MODEL_TEXTURE_SIZE;
        int srcN = BUSHY_ATLAS_SIZE;
        long dest = outputBuffer + SINGLE_FACE_OUTPUT_SIZE * face;
        for (int y = 0; y < n; y++) {
            int sy = Math.min(srcN - 1, (int) ((y + 0.5f) * srcN / n));
            for (int x = 0; x < n; x++) {
                int sx = Math.min(srcN - 1, (int) ((x + 0.5f) * srcN / n));
                int colour = tile32[sy * srcN + sx];
                long packed = 0;
                if (!isDarkCutoutTexel(colour)) {
                    packed = Integer.toUnsignedLong(colour);
                    packed |= 1L << 32;
                    if (tinted[sy * srcN + sx]) {
                        packed |= 1L << 39;
                    }
                    packed |= (1L << 23) << 40;
                }
                MemoryUtil.memPutLong(dest + (y * n + x) * 8L, packed);
            }
        }
    }

    private static boolean modelOverflowsUnitCube(BakedModel model, BlockState state) {
        var random = new SingleThreadedRandomSource(42L);
        for (RenderType layer : resolveBakeLayers(model, state, random)) {
            for (Direction direction : BAKE_DIRECTIONS) {
                random.setSeed(42L);
                for (var quad : model.getQuads(state, direction, random, ModelData.EMPTY, layer)) {
                    if (quadOverflowsUnitCube(quad.getVertices())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean quadOverflowsUnitCube(int[] vertices) {
        if (vertices == null || vertices.length < 16 || (vertices.length & 3) != 0) {
            return false;
        }
        int stride = vertices.length / 4;
        for (int i = 0; i < 4; i++) {
            float x = Float.intBitsToFloat(vertices[i * stride]);
            float y = Float.intBitsToFloat(vertices[i * stride + 1]);
            float z = Float.intBitsToFloat(vertices[i * stride + 2]);
            if (x < -0.01f || x > 1.01f || y < -0.01f || y > 1.01f || z < -0.01f || z > 1.01f) {
                return true;
            }
        }
        return false;
    }

    private static List<RenderType> resolveBakeLayers(BakedModel model, BlockState state, SingleThreadedRandomSource random) {
        List<RenderType> chunkLayers = new ArrayList<>();
        List<RenderType> extraLayers = new ArrayList<>();
        try {
            random.setSeed(42L);
            for (RenderType type : model.getRenderTypes(state, random, ModelData.EMPTY)) {
                if (type == null) {
                    continue;
                }
                if (isChunkBakeLayer(type)) {
                    if (!chunkLayers.contains(type)) {
                        chunkLayers.add(type);
                    }
                } else if (!extraLayers.contains(type)) {
                    extraLayers.add(type);
                }
            }
        } catch (Throwable ignored) {
        }
        List<RenderType> layers = !chunkLayers.isEmpty() ? chunkLayers : extraLayers;
        layers.sort(Comparator.comparingInt(SoftwareModelTextureBakery::layerOrder));
        if (layers.isEmpty()) {
            // Forge returns every quad when the render-type argument is null.
            layers.add(null);
        }
        return layers;
    }

    private static boolean isChunkBakeLayer(RenderType type) {
        return type == RenderType.solid()
                || type == RenderType.cutoutMipped()
                || type == RenderType.cutout()
                || type == RenderType.translucent();
    }

    private static int layerOrder(RenderType layer) {
        if (layer == RenderType.solid()) return 0;
        if (layer == RenderType.cutoutMipped()) return 1;
        if (layer == RenderType.cutout()) return 2;
        if (layer == RenderType.tripwire()) return 3;
        if (layer == RenderType.translucent()) return 4;
        return 5;
    }

    private static int classifyGroundCrossQuad(int[] vertices) {
        if (vertices.length < 16 || (vertices.length & 3) != 0) return 0;
        int stride = vertices.length / 4;
        float x0 = Float.intBitsToFloat(vertices[0]);
        float y0 = Float.intBitsToFloat(vertices[1]);
        float z0 = Float.intBitsToFloat(vertices[2]);
        float x1 = Float.intBitsToFloat(vertices[stride]);
        float y1 = Float.intBitsToFloat(vertices[stride + 1]);
        float z1 = Float.intBitsToFloat(vertices[stride + 2]);
        float x2 = Float.intBitsToFloat(vertices[stride * 2]);
        float y2 = Float.intBitsToFloat(vertices[stride * 2 + 1]);
        float z2 = Float.intBitsToFloat(vertices[stride * 2 + 2]);
        float x3 = Float.intBitsToFloat(vertices[stride * 3]);
        float y3 = Float.intBitsToFloat(vertices[stride * 3 + 1]);
        float z3 = Float.intBitsToFloat(vertices[stride * 3 + 2]);

        float ax = x1 - x0, ay = y1 - y0, az = z1 - z0;
        float bx = x2 - x0, by = y2 - y0, bz = z2 - z0;
        float nx = ay * bz - az * by;
        float ny = az * bx - ax * bz;
        float nz = ax * by - ay * bx;
        float lengthSq = nx * nx + ny * ny + nz * nz;
        if (lengthSq < 1.0e-8f) return 0;
        float length = (float) Math.sqrt(lengthSq);
        float absX = Math.abs(nx), absY = Math.abs(ny), absZ = Math.abs(nz);
        if (absY > length * 0.12f) return 0;
        float major = Math.max(absX, absZ), minor = Math.min(absX, absZ);
        if (major < 1.0e-5f || minor < major * 0.55f) return 0;

        float centerX = (x0 + x1 + x2 + x3) * 0.25f - 0.5f;
        float centerY = (y0 + y1 + y2 + y3) * 0.25f - 0.5f;
        float centerZ = (z0 + z1 + z2 + z3) * 0.25f - 0.5f;
        float planeDistance = Math.abs(nx * centerX + ny * centerY + nz * centerZ) / length;
        if (planeDistance > 0.0625f) return 0;
        return nx * nz >= 0.0f ? 0b01 : 0b10;
    }

    private void bakeFluidState(BlockState state, int face, RenderType layer) {
        BlockAndTintGetter getter = new BlockAndTintGetter() {
            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }
            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                //This is such a stupid and bad hack, we can inject tinting state here since this is called
                // before the quad is added
                //TODO: need to make a quad once tinting thing
                translucentVC.setDefaultMeta(translucentVC.getDefaultMeta()|4);//Tinting
                opaqueVC.setDefaultMeta(opaqueVC.getDefaultMeta()|4);//Tinting
                translucentVC.setVertexAlphaOnly(true);
                opaqueVC.setVertexAlphaOnly(true);
                // Bakery thread must not evaluate Polytone resolvers. GPU biome colours
                // are filled on the render thread via LodTintCache / BlockColors.
                return LodTintCache.blockTint(colorResolver, null, state);
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                if (shouldReturnAirForFluid(pos, face)) {
                    return Blocks.AIR.defaultBlockState();
                }

                //Fixme:
                // This makes it so that the top face of water is always air, if this is commented out
                //  the up block will be a liquid state which makes the sides full
                // if this is uncommented, that issue is fixed but e.g. stacking water layers ontop of eachother
                //  doesnt fill the side of the block

                //if (pos.getY() == 1) {
                //    return Blocks.AIR.getDefaultState();
                //}
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                if (shouldReturnAirForFluid(pos, face)) {
                    return Blocks.AIR.defaultBlockState().getFluidState();
                }

                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }

            @Override
            public float getShade(Direction direction, boolean bl) {
                return getVanillaLikeFluidShade(direction);
            }
        
        };
        
        VertexConsumer vc = this.opaqueVC;;

        if (layer == RenderType.translucent()) vc = this.translucentVC;
        if (layer == RenderType.cutout()) {
            this.opaqueVC.setDefaultMeta(this.opaqueVC.getDefaultMeta()|1);//set discard
        } else {
            this.opaqueVC.setDefaultMeta(this.opaqueVC.getDefaultMeta()&~1);//remove discard
        }
        try {
            Minecraft.getInstance().getBlockRenderer().renderLiquid(BlockPos.ZERO, getter, vc, state, state.getFluidState());
        } finally {
            this.translucentVC.setVertexAlphaOnly(false);
            this.opaqueVC.setVertexAlphaOnly(false);
            this.translucentVC.setDefaultMeta(0);//Reset default meta
            this.opaqueVC.setDefaultMeta(0);//Reset default meta
        }
    }

    private static float getVanillaLikeFluidShade(Direction direction) {
        if (direction == null) {
            return 1.0f;
        }
        return switch (direction) {
            case DOWN -> 0.5f;
            case UP -> 1.0f;
            case NORTH, SOUTH -> 0.8f;
            case WEST, EAST -> 0.6f;
        };
    }

    private static boolean shouldReturnAirForFluid(BlockPos pos, int face) {
        var fv = Direction.from3DDataValue(face).getNormal();
        int dot = fv.getX() * pos.getX() + fv.getY() * pos.getY() + fv.getZ() * pos.getZ();
        return dot >= 1;
    }

    public void free() {
        this.opaqueVC.free();
        this.translucentVC.free();
    }

    private static final long SINGLE_FACE_OUTPUT_SIZE = (ModelFactory.MODEL_TEXTURE_SIZE
            * ModelFactory.MODEL_TEXTURE_SIZE) * 8;
    // The outputBuffer layout is different from the non software rasterized
    // ModelTextureBakery
    // in this version the values are simply appended
    // (0,0),(1,0),(2,0),(0,1),(1,1),(2,1)

    public int renderToOutput(BlockState state, long outputBuffer) {
        MemoryUtil.memSet(outputBuffer, 0, 16 * 16 * 8 * 6);

        boolean isBlock = true;
        if (state.getBlock() instanceof LiquidBlock) {
            isBlock = false;
        }

        RenderType blockRenderLayer = isBlock
                ? null
                : ItemBlockRenderTypes.getRenderLayer(state.getFluidState());

        // TODO: support block model entities
        // BakedBlockEntityModel bbem = null;
        if (state.hasBlockEntity()) {
            // bbem = BakedBlockEntityModel.bake(state);
        }

        boolean isAnyShaded = false;
        boolean isAnyDarkend = false;
        boolean anyTranslucent = false;
        boolean anyDiscard = false;
        int bakeFlags = 0;
        if (isBlock) {
            this.opaqueVC.reset();
            this.translucentVC.reset();
            bakeFlags = this.bakeBlockModel(state);
            isAnyShaded |= this.opaqueVC.anyShaded | this.translucentVC.anyShaded;
            isAnyDarkend |= this.opaqueVC.anyDarkendTex | this.translucentVC.anyDarkendTex;
            anyTranslucent |= !this.translucentVC.isEmpty();
            anyDiscard |= this.opaqueVC.anyDiscard;
            boolean stampedBushy = (bakeFlags & FLAG_OVERFLOW_LEAF) != 0
                    && this.stampBushyLeafFaces(state, outputBuffer);
            if (stampedBushy) {
                anyDiscard = true;
                isAnyShaded = false;
            } else {
                Matrix4f[] views = (bakeFlags & FLAG_OVERFLOW_LEAF) != 0 ? OVERFLOW_VIEWS : VIEWS;
                if (!(this.opaqueVC.isEmpty() && this.translucentVC.isEmpty())) {
                    for (int i = 0; i < views.length; i++) {
                        this.rasterizer.setFaceCull(i == 1 || i == 2 || i == 4);
                        this.rasterizer.clear();
                        this.rasterizer.setBlending(false);
                        this.rasterizer.raster(views[i], this.opaqueVC);
                        this.rasterizer.setBlending(true);
                        this.rasterizer.raster(views[i], this.translucentVC);
                        UnsafeUtil.memcpy(this.rasterizer.getRawFramebuffer(),
                                outputBuffer + (SINGLE_FACE_OUTPUT_SIZE * i));
                    }
                }
            }
        } else {// Is fluid, slow path :(

            if (!(state.getBlock() instanceof LiquidBlock))
                throw new IllegalStateException();
            for (int i = 0; i < VIEWS.length; i++) {
                this.opaqueVC.reset();
                this.translucentVC.reset();
                this.bakeFluidState(state, i, blockRenderLayer);
                if (this.opaqueVC.isEmpty() && this.translucentVC.isEmpty())
                    continue;
                isAnyShaded |= this.opaqueVC.anyShaded | this.translucentVC.anyShaded;
                isAnyDarkend |= this.opaqueVC.anyDarkendTex | this.translucentVC.anyDarkendTex;
                anyTranslucent |= !this.translucentVC.isEmpty();
                anyDiscard |= this.opaqueVC.anyDiscard;

                this.rasterizer.setFaceCull(i == 1 || i == 2 || i == 4);

                // The projection matrix
                this.rasterizer.clear();
                this.rasterizer.setBlending(false);
                this.rasterizer.raster(VIEWS[i], this.opaqueVC);
                this.rasterizer.setBlending(true);
                this.rasterizer.raster(VIEWS[i], this.translucentVC);
                UnsafeUtil.memcpy(this.rasterizer.getRawFramebuffer(), outputBuffer + (SINGLE_FACE_OUTPUT_SIZE * i));
            }
        }

        return (isAnyShaded ? 1 : 0) | (isAnyDarkend ? 2 : 0) | (anyTranslucent ? 4 : 0)
                | (anyDiscard ? 8 : 0) | bakeFlags;
    }

    static {
        // the face/direction is the face (e.g. down is the down face)
        addView(VIEWS, 0, -90, 0, 0, 0, false);// Direction.DOWN
        addView(VIEWS, 1, 90, 0, 0, 0b100, false);// Direction.UP
        addView(VIEWS, 2, 0, 180, 0, 0b001, false);// Direction.NORTH
        addView(VIEWS, 3, 0, 0, 0, 0, false);// Direction.SOUTH
        addView(VIEWS, 4, 0, 90, 270, 0b100, false);// Direction.WEST
        addView(VIEWS, 5, 0, 270, 270, 0, false);// Direction.EAST

        addView(OVERFLOW_VIEWS, 0, -90, 0, 0, 0, true);
        addView(OVERFLOW_VIEWS, 1, 90, 0, 0, 0b100, true);
        addView(OVERFLOW_VIEWS, 2, 0, 180, 0, 0b001, true);
        addView(OVERFLOW_VIEWS, 3, 0, 0, 0, 0, true);
        addView(OVERFLOW_VIEWS, 4, 0, 90, 270, 0b100, true);
        addView(OVERFLOW_VIEWS, 5, 0, 270, 270, 0, true);
    }

    private static void addView(Matrix4f[] dest, int i, float pitch, float yaw, float rotation, int flip, boolean overflow) {
        var stack = new PoseStack();
        stack.translate(0.5f, 0.5f, 0.5f);
        stack.mulPose(makeQuatFromAxisExact(new Vector3f(0, 0, 1), rotation));
        stack.mulPose(makeQuatFromAxisExact(new Vector3f(1, 0, 0), pitch));
        stack.mulPose(makeQuatFromAxisExact(new Vector3f(0, 1, 0), yaw));
        stack./*? if 1.20.1 { */mulPoseMatrix/*? } else { *//*mulPose*//*? } */(
            new Matrix4f().scale(
                1 - 2 * (flip & 1),
                1 - (flip & 2),
                1 - ((flip >> 1) & 2)
            )
        );
        stack.translate(-0.5f, -0.5f, -0.5f);
        var mat = new Matrix4f(stack.last().pose());

        // Unit cube: [0,1] -> NDC. Overflow bushy planes: [-0.5,1.5] -> NDC.
        mat = (overflow
                ? new Matrix4f().set(
                        1, 0, 0, 0,
                        0, 1, 0, 0,
                        0, 0, -1, 0,
                        -0.5f, -0.5f, 0.5f, 1)
                : new Matrix4f().set(
                        2, 0, 0, 0,
                        0, 2, 0, 0,
                        0, 0, -2, 0,
                        -1, -1, 1, 1))
                .mul(mat);
        dest[i] = mat;
    }

    private static Quaternionf makeQuatFromAxisExact(Vector3f vec, float angle) {
        angle = (float) Math.toRadians(angle);
        float hangle = angle / 2.0f;
        float sinAngle = (float) Math.sin(hangle);
        float invVLength = (float) (1 / Math.sqrt(vec.lengthSquared()));
        return new Quaternionf(vec.x * invVLength * sinAngle,
                vec.y * invVLength * sinAngle,
                vec.z * invVLength * sinAngle,
                Math.cos(hangle));
    }
}
