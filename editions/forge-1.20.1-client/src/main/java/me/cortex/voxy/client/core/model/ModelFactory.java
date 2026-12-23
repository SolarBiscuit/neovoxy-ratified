package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.compat.LodGroundShapes;
import me.cortex.voxy.client.compat.polytone.PolytoneFoliageCompat;
import me.cortex.voxy.client.config.VoxyConfig;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColor;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

//? if forge
import net.minecraftforge.registries.ForgeRegistries;

import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

import static me.cortex.voxy.client.core.model.ModelStore.MODEL_SIZE;
import static org.lwjgl.opengl.ARBDirectStateAccess.nglTextureSubImage2D;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.GL_UNPACK_IMAGE_HEIGHT;
import static org.lwjgl.opengl.GL12.GL_UNPACK_SKIP_IMAGES;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER_BINDING;

/** 管理 1.20.1 的模型状态、六面纹理和供建面器读取的元数据缓存。 */
public class ModelFactory {
    public static final int MODEL_TEXTURE_SIZE = 16;
    public static final int LAYERS = Integer.numberOfTrailingZeros(MODEL_TEXTURE_SIZE);

    // 模型去重键的字段顺序与 GPU 元数据写入顺序保持一致。
    // Light emission and the Iris custom block id are part of the key: e.g. lit/unlit redstone ore share
    // textures, and whichever baked first used to decide glow and shader material for both.
    // The LodGroundShapes bits too: rail shapes whose top textures match (ascending north/south) must stay apart.
    // extMaterial (LOD shader extensions) too: two states with the same textures can sway differently.
    private record ModelEntry(ColourDepthTextureData down, ColourDepthTextureData up, ColourDepthTextureData north, ColourDepthTextureData south, ColourDepthTextureData west, ColourDepthTextureData east, int fluidBlockStateId, int tintingColour, boolean leafModel, boolean trackModel, int lightEmission, int customId, int lodShape, int extMaterial) {
        public ModelEntry(ColourDepthTextureData[] textures, int fluidBlockStateId, int tintingColour, boolean leafModel, boolean trackModel, int lightEmission, int customId, int lodShape, int extMaterial) {
            this(textures[0], textures[1], textures[2], textures[3], textures[4], textures[5], fluidBlockStateId, tintingColour, leafModel, trackModel, lightEmission, customId, lodShape, extMaterial);
        }
    }

    //Model ids index 1<<16 entry caches (metadata/fluid LUTs) and a 256x256 cell texture atlas
    private static final int MAX_MODEL_COUNT = 1<<16;
    //Biome colour rows start after the blend palette in the model colour buffer
    private static final int BIOME_ROW_BASE = BiomeBlendPalette.PALETTE_CAPACITY;
    private static final Set<Block> LOGGED_BAKE_FAILURES = ConcurrentHashMap.newKeySet();
    private static final Set<Block> LOGGED_TINT_FAILURES = ConcurrentHashMap.newKeySet();
    private static volatile boolean loggedModelIdOverflow;

    private final Biome DEFAULT_BIOME = Minecraft.getInstance().level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value();

    public final SoftwareModelTextureBakery bakery2;
    private final long bakeScratchBuffer = MemoryUtil.nmemAlloc(MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*8*6);


    //Model data might also contain a constant colour if the colour resolver produces a constant colour, this saves space in the
    // section buffer reverse indexing

    //model data also contains if a face should be randomly rotated,flipped etc to get rid of moire effect
    // this would be done in the fragment shader

    //The Meta-cache contains critical information needed for meshing, colour provider bit, per-face = is empty, has alpha, is solid, full width, full height
    // alpha means that some pixels have alpha values and belong in the translucent rendering layer,
    // is empty means that the face is air/shouldent be rendered as there is nothing there
    // is solid means that every pixel is fully opaque
    // full width, height, is if the blockmodel dimentions occupy a full block, e.g. comparator, some faces do some dont and some only in a specific axis

    //FIXME: the issue is e.g. leaves are translucent but the alpha value is used to colour the leaves, so a block can have alpha but still be only made up of transparent or opaque pixels
    // will need to find a way to send this info to the shader via the material, if it is in the opaque phase render as transparent with blending shiz

    //TODO: ADD an occlusion mask that can be queried (16x16 pixels takes up 4 longs) this mask shows what pixels are exactly occluded at the edge of the block
    // so that full block occlusion can work nicely


    //TODO: what might work maybe, is that all the transparent pixels should be set to the average of the other pixels
    // that way the block is always "fully occluding" (if the block model doesnt cover the entire thing), maybe
    // this has some issues with quad merging
    //TODO: ACTUALLY, full out all the transparent pixels that are _within_ the bounding box of the model
    // this will mean that when quad merging and rendering, the transparent pixels of the block where there shouldent be
    // might still work???

    // this has an issue with scaffolding i believe tho, so maybe make it a probability to render??? idk
    private final long[] metadataCache;
    private final int[] fluidStateLUT;
    private final byte[] vanillaFluidKinds;
    //LodGroundShapes bits per model (rails, slabs, Twigs floor items), read by the mesher
    private final byte[] lodShapes;
    //LOD shader extension material word per model (api.ext), read by the mesher (unmerged foliage)
    private final int[] extMaterials;

    //Provides a map from id -> model id as multiple ids might have the same internal model id
    private final int[] idMappings;
    private final Object2IntOpenHashMap<ModelEntry> modelTexture2id = new Object2IntOpenHashMap<>();

    //Contains the set of all block ids that are currently inflight/being baked
    // this is required due to "async" nature of gpu feedback
    private final IntOpenHashSet blockStatesInFlight = new IntOpenHashSet();
    private final ReentrantLock blockStatesInFlightLock = new ReentrantLock();

    private final List<Biome> biomes = new ArrayList<>();
    private final List<Pair<Integer, BlockState>> modelsRequiringBiomeColours = new ArrayList<>();

    private static final ObjectSet<BlockState> LOGGED_SELF_CULLING_WARNING = new ObjectOpenHashSet<>();

    private final Mapper mapper;
    private final ModelStore storage;
    private final BiomeBlendPalette blendPalette = new BiomeBlendPalette();

    public BiomeBlendPalette blendPalette() { return this.blendPalette; }
    //1.44.3: blended LOD water colours (the colours are sampled from blendPalette's row mirror)
    private final BiomeBlendPalette waterBlendPalette = new BiomeBlendPalette(BiomeBlendPalette.WATER_BASE, BiomeBlendPalette.WATER_CAPACITY);

    public BiomeBlendPalette waterBlendPalette() { return this.waterBlendPalette; }

    private final ConcurrentLinkedDeque<BlockBake> bakeQueue = new ConcurrentLinkedDeque<>();

    private final ConcurrentLinkedDeque<ResultUploader> uploadResults = new ConcurrentLinkedDeque<>();
    //Model ids whose model data and texture reached the GPU (set on the render thread after the upload). The id mapping
    // is published on the bake thread earlier, so meshers wait for this or they emit faces with zeroed model data
    private final java.util.concurrent.atomic.AtomicLongArray uploadedModels = new java.util.concurrent.atomic.AtomicLongArray((1 << 16) >> 6);

    public boolean isModelUploaded(int modelId) {
        if (modelId <= 0) return true;//0 is the empty model, never uploaded
        int word = modelId >>> 6;
        return word >= this.uploadedModels.length() || (this.uploadedModels.get(word) & (1L << (modelId & 63))) != 0;
    }

    private void markModelUploaded(int modelId) {
        if (modelId <= 0) return;
        int word = modelId >>> 6;
        if (word >= this.uploadedModels.length()) return;
        long bit = 1L << (modelId & 63);
        this.uploadedModels.getAndUpdate(word, v -> v | bit);
    }

    private Object2IntMap<BlockState> customBlockStateIdMapping;

    //TODO: NOTE!!! is it worth even uploading as a 16x16 texture, since automatic lod selection... doing 8x8 textures might be perfectly ok!!!
    // this _quarters_ the memory requirements for the texture atlas!!! WHICH IS HUGE saving
    public ModelFactory(Mapper mapper, ModelStore storage) {
        this.mapper = mapper;
        this.storage = storage;
        //Reuses the shared atlas snapshot unless the atlas was re-uploaded since it was taken
        this.bakery2 = new SoftwareModelTextureBakery();
        try {
            this.bakery2.setupTexture();
        } catch (Throwable e) {
            this.bakery2.free();
            throw e;
        }

        this.metadataCache = new long[1<<16];
        this.fluidStateLUT = new int[1<<16];
        this.vanillaFluidKinds = new byte[1<<16];
        this.lodShapes = new byte[1<<16];
        this.extMaterials = new int[1<<16];
        this.idMappings = new int[1<<20];//Max of 1 million blockstates mapping to 65k model states
        Arrays.fill(this.idMappings, -1);
        Arrays.fill(this.fluidStateLUT, -1);

        this.modelTexture2id.defaultReturnValue(-1);
        this.addEntry(0);//Add air as the first entry
    }

    public void setCustomBlockStateMapping(Object2IntMap<BlockState> mapping) {
        this.customBlockStateIdMapping = mapping;
    }

    private static final record BlockBake(int blockId, BlockState state) {
    }

    // ---- 模型登记与异步上传 -------------------------------------------

    public boolean addEntry(int blockId) {
        if (this.idMappings[blockId] != -1) {
            return false;
        }



        var blockState = this.mapper.getBlockStateFromBlockId(blockId);
        if (blockState.getBlock() instanceof StairBlock sb) {
                /*
                if (sb.baseState.hasProperty(BlockStateProperties.WATERLOGGED)) {
                    blockState = sb.baseState.setValue(BlockStateProperties.WATERLOGGED, blockState.getValue(BlockStateProperties.WATERLOGGED));
                } else {
                    blockState = sb.baseState;
                }*/
            blockState = sb.baseState.getBlock().withPropertiesOf(blockState);
        }

        //We do this first so that it is always guarenteed that fluid models are ordered before the block models

        //Before we enqueue the baking of this blockstate, we must check if it has a fluid state associated with it
        // if it does, we must ensure that it is (effectivly) baked BEFORE we bake this blockstate
        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        if ((!isFluid) && (!blockState.getFluidState().isEmpty())) {
            //Insert into the fluid LUT
            var fluidState = blockState.getFluidState().createLegacyBlock();

            int fluidStateId = this.mapper.getIdForBlockState(fluidState);

            if (this.idMappings[fluidStateId] == -1) {
                //Dont have to check for inflight as that is done recursively :p

                //This is a hack but does work :tm: due to how the download stream is setup
                // it should enforce that the fluid state is processed before our blockstate
                addEntry(fluidStateId);
            }
        }

        //We are (probably) going to be baking the block id
        // check that it is currently not inflight, if it is, return as its already being baked
        // else add it to the flight as it is going to be baked
        this.blockStatesInFlightLock.lock();
        try {
            if (!this.blockStatesInFlight.add(blockId)) {
                //Block baking is already in-flight
                return false;
            }

            VarHandle.loadLoadFence();

            //We must do this in here as otherwise there is a race condition, the order in which blocks are added to the
            // blockStatesInFlight must be the the oder they are added to the bake queue

            //We need to get it twice cause of threading
            if (this.idMappings[blockId] != -1) {
                //Published between the first check and our add: undo the add, or the id stays "in flight" forever
                // (the bake thread then spins at 100% and the queues never report empty)
                this.blockStatesInFlight.remove(blockId);
                return false;
            }
            this.bakeQueue.add(new BlockBake(blockId, blockState));
            return true;

        } finally {
            this.blockStatesInFlightLock.unlock();
        }
    }

    private boolean processModelResult() {
        var bake = this.bakeQueue.poll();
        if (bake == null) return false;
        try {
            this.processBake(bake);
        } catch (Throwable t) {
            //A throwing modded model (getQuads, skipRendering, emissiveRendering, a sprite closed by F3+T, ...)
            // used to kill the processing thread, leaving the id in flight forever and crashing the game.
            this.handleFailedBake(bake, t);
        }
        return !this.bakeQueue.isEmpty();
    }

    /** Maps a block whose bake threw to the empty (air) model so meshing can proceed; it renders as nothing. */
    private void handleFailedBake(BlockBake bake, Throwable t) {
        if (LOGGED_BAKE_FAILURES.add(bake.state.getBlock())) {
            Logger.error("Failed to bake LOD model for " + bake.state + "; it will render empty in LODs", t);
        }
        this.mapToEmptyModel(bake.blockId);
    }

    /** A block that could not even be queued for baking ({@link #addEntry} threw). Any thread. */
    void handleFailedEntry(int blockId, Throwable t) {
        Logger.error("Failed to queue the LOD model bake of block id " + blockId + "; it will render empty in LODs", t);
        this.mapToEmptyModel(blockId);
    }

    private void mapToEmptyModel(int blockId) {
        this.blockStatesInFlightLock.lock();
        try {
            this.blockStatesInFlight.remove(blockId);
            if (this.idMappings[blockId] == -1) {
                VarHandle.releaseFence();
                this.idMappings[blockId] = 0;//Air/empty model
            }
        } finally {
            this.blockStatesInFlightLock.unlock();
        }
        this.modelReady(blockId);
    }

    //Told about every block id that got its model (from the thread that published it), see ModelWaitList
    private volatile java.util.function.IntConsumer modelReadyListener;

    public void setModelReadyListener(java.util.function.IntConsumer listener) {
        this.modelReadyListener = listener;
    }

    private void modelReady(int blockId) {
        var listener = this.modelReadyListener;
        if (listener != null) listener.accept(blockId);
    }

    private void processBake(BlockBake bake) {
        ColourDepthTextureData[] textureData = new ColourDepthTextureData[6];

        int flags = this.bakery2.renderToOutput(bake.state, this.bakeScratchBuffer);


        {//Create texture data
            long ptr = this.bakeScratchBuffer;
            //long ptr = result.rawData.address;
            final int FACE_SIZE = MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
            for (int face = 0; face < 6; face++) {
                long faceDataPtr = ptr + (FACE_SIZE * 4) * face * 2;
                int[] colour = new int[FACE_SIZE];
                int[] depth = new int[FACE_SIZE];

                //Copy out colour
                for (int i = 0; i < FACE_SIZE; i++) {
                    ////De-interpolate results
                    //colour[i] = MemoryUtil.memGetInt(faceDataPtr + (i * 4 * 2));
                    //depth[i] = MemoryUtil.memGetInt(faceDataPtr + (i * 4 * 2) + 4);

                    long value = MemoryUtil.memGetLong(faceDataPtr+i*8);
                    colour[i] = (int)value;
                    depth[i] = (int) (value>>>32);
                }
                textureData[face] = new ColourDepthTextureData(colour, depth, MODEL_TEXTURE_SIZE, MODEL_TEXTURE_SIZE);
            }
        }


        boolean hasDarkenedTextures = (flags&2)!=0;
        boolean isShaded = (flags&1)!=0;
        RenderType layer = null;
        if (layer==null && (flags&4)!=0) {
            // Overlay types can still leak translucent flags; occupancy comes from
            // the base solid/cutout layer, not "any extra pass existed".
            boolean anyTranslucent = false;
            boolean solidBase = true;
            for (var face : textureData) {
                anyTranslucent|=TextureUtils.hasTranslucentPixel(face);
                solidBase&=TextureUtils.isSolidWhereDrawn(face);
                if (anyTranslucent && !solidBase) break;
            }
            if (anyTranslucent && !solidBase) {
                layer = RenderType.translucent();
            } else if (solidBase) {
                layer = RenderType.solid();
            } else {
                layer = RenderType.cutout();
            }
        }
        if (layer==null && (flags&8)!=0) {
            layer = RenderType.cutout();
        }
        if (layer == null) {
            layer = RenderType.solid();
        }


        boolean centeredGroundCross = (flags & SoftwareModelTextureBakery.FLAG_CENTERED_GROUND_CROSS) != 0;
        boolean overflowLeaf = (flags & SoftwareModelTextureBakery.FLAG_OVERFLOW_LEAF) != 0;
        boolean oversized = (flags & SoftwareModelTextureBakery.FLAG_OVERSIZED) != 0;
        var bakeResult = this.processTextureBakeResult(bake.blockId, bake.state, textureData,
                isShaded, hasDarkenedTextures, layer, centeredGroundCross, overflowLeaf, oversized);
        if (bakeResult!=null) {
            this.uploadResults.add(bakeResult);
        }
    }

    private final ConcurrentLinkedDeque<Mapper.BiomeEntry> biomeQueue = new ConcurrentLinkedDeque<>();

    // ---- 生物群系颜色变更检测 -----------------------------------------
    // Polytone applies biome modifiers (e.g. Environmental Water's per-biome water colours) after
    // the world is joined, i.e. after Voxy sampled and cached the vanilla colours. Watch each known
    // biome's colours and re-sample everything once they change.
    private volatile List<Biome> biomeView = List.of();
    private final java.util.IdentityHashMap<Biome, Integer> biomeColourHashes = new java.util.IdentityHashMap<>();
    private long nextBiomeColourCheck;
    private volatile boolean colourRefreshRequested;
    private volatile boolean remeshRequested;

    /** Render thread. Returns true when a colour refresh was requested (the processing thread must be woken). */
    public boolean pollBiomeColourChange() {
        long now = System.nanoTime();
        if (now < this.nextBiomeColourCheck) return false;
        this.nextBiomeColourCheck = now + 1_000_000_000L;
        boolean changed = false;
        for (Biome biome : this.biomeView) {
            if (biome == null) continue;
            int hash = biome.getWaterColor() * 31 + biome.getGrassColor(0, 0) * 17 + biome.getFoliageColor();
            Integer previous = this.biomeColourHashes.put(biome, hash);
            changed |= previous != null && previous != hash;
        }
        if (!changed) return false;
        Logger.info("Biome colours changed (resource pack / Polytone reload); refreshing LOD tints");
        LodTintCache.clear();
        this.colourRefreshRequested = true;
        return true;
    }

    /** Render thread: true once after a colour refresh reached the GPU, so blended LODs get remeshed. */
    public boolean consumeRemeshRequest() {
        if (!this.remeshRequested) return false;
        this.remeshRequested = false;
        return true;
    }
    public void addBiome(Mapper.BiomeEntry biome) {
        this.biomeQueue.add(biome);
    }

    /**
     * 在服务线程上推进模型和生物群系队列，返回是否仍有待处理工作。
     * {@code running} is polled between model bakes so shutdown does not wait for the whole queue.
     */
    public boolean processAllThings(BooleanSupplier running) {
        //Coalesce every queued biome into a single colour rebuild (the world-join burst queues them one by one)
        boolean biomesAdded = false;
        var biomeEntry = this.biomeQueue.poll();
        while (biomeEntry != null) {
            var biomeRegistry = Minecraft.getInstance().level.registryAccess().registryOrThrow(Registries.BIOME);
            var mcbiomeEntry = biomeRegistry.getOptional(ResourceLocation.tryParse(biomeEntry.biome));
            if (!mcbiomeEntry.isPresent()) {
                Logger.error("Could not find biome: " + biomeEntry.biome + " using default");
            }
            biomesAdded |= this.addBiome0(biomeEntry.id, mcbiomeEntry.orElse(DEFAULT_BIOME));
            biomeEntry = this.biomeQueue.poll();
        }

        boolean refresh = this.colourRefreshRequested;
        if (refresh) {
            this.colourRefreshRequested = false;
        }
        if (refresh || biomesAdded) {
            // Only a colour-change refresh must re-sample everything; a biome addition reuses the
            // colours already known for the existing biomes and samples just the new columns.
            var res = this.buildBiomeColourUpload(refresh);
            if (res != null) {
                if (refresh) {
                    res.onUploaded = () -> this.remeshRequested = true;
                }
                this.uploadResults.add(res);
            }
        }

        while (running.getAsBoolean() && this.processModelResult());
        return (this.blockStatesInFlight.size()!=0)||(!this.bakeQueue.isEmpty())||!this.biomeQueue.isEmpty();
    }

    public void drainBlendPalette() {
        boolean wrote = this.blendPalette.drainUploads(this.storage.modelColourBuffer);
        wrote |= this.waterBlendPalette.drainUploads(this.storage.modelColourBuffer);
        if (wrote) UploadStream.INSTANCE.commit();
    }

    public void processUploads(long totalBudgetNanos) {
        this.bakery2.setupTexture();
        long deadline = System.nanoTime() + Math.max(0L, totalBudgetNanos);
        //1.48.0 (M12): a biome colour table is sampled over several frames (every tinted model times every biome, in one
        // frame that was a stutter whenever a new biome came in). Whatever was queued after it waits: its row numbers
        // assume the new table. Until it is complete the old table stays in use
        var partial = this.partialBiomeUpload;
        if (partial != null && !partial.sample(deadline)) return;
        var upload = partial != null ? partial : this.uploadResults.poll();
        if (upload==null) return;

        // Texture uploads read from client memory; a pixel-unpack buffer left bound by another mod
        // would turn cAddr into a buffer offset, so make sure none is bound.
        int previousUnpackBuffer = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (previousUnpackBuffer != 0) {
            if (!loggedStrayUnpackBuffer) {
                loggedStrayUnpackBuffer = true;
                Logger.warn("Pixel unpack buffer " + previousUnpackBuffer + " was left bound before LOD model texture upload; unbinding it for the upload");
            }
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        }
        try {
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_IMAGE_HEIGHT, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_IMAGES, 0);
            glPixelStorei(GL_UNPACK_SWAP_BYTES, GL_FALSE);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            // Check the budget BEFORE polling. Polling first and then breaking on the deadline
            // dropped that result: its model data and texture never reached the GPU, so those
            // blocks rendered black until a full renderer reload (world-join bake burst).
            while (true) {
                if (upload instanceof BiomeUploadResult biomeUpload && !biomeUpload.sampled()) {
                    this.partialBiomeUpload = biomeUpload;
                    if (!biomeUpload.sample(deadline)) break;
                }
                int uploadedModel = upload instanceof ModelBakeResultUpload modelUpload ? modelUpload.modelId : -1;
                try {
                    upload.upload(this.storage);
                    this.markModelUploaded(uploadedModel);
                } finally {
                    upload.free();//Never leak the native buffers, even if the upload throws
                    if (upload == this.partialBiomeUpload) this.partialBiomeUpload = null;
                }
                if (System.nanoTime() >= deadline) break;
                upload = this.uploadResults.poll();
                if (upload == null) break;
            }
            UploadStream.INSTANCE.commit();
        } finally {
            if (previousUnpackBuffer != 0) {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer);
            }
        }
    }

    private static boolean loggedStrayUnpackBuffer;
    //Polled from uploadResults but not uploaded yet. Set by the render thread; the queue checks read it from others
    private volatile BiomeUploadResult partialBiomeUpload;

    private interface ResultUploader {
        void upload(ModelStore store);
        void free();
    }

    private static final class ModelBakeResultUpload implements ResultUploader {
        private final MemoryBuffer model = new MemoryBuffer(MODEL_SIZE).zero();
        private final MemoryBuffer texture = new MemoryBuffer((2L*3*computeSizeWithMips(MODEL_TEXTURE_SIZE))*4);

        public int modelId = -1;

        //Row index relative to the biome row region (GPU entry = BIOME_ROW_BASE + biomeUploadIndex)
        public int biomeUploadIndex = -1;
        public int biomeStride;
        public @Nullable MemoryBuffer biomeUpload;
        public @Nullable BlockState tintState;
        public @Nullable List<Biome> tintBiomes;
        public @Nullable BiomeBlendPalette palette;

        public void upload(ModelStore store) {//Uploads and resets for reuse
            if (this.biomeUploadIndex != -1) {
                store.ensureColourCapacity((BIOME_ROW_BASE + (long) this.biomeUploadIndex) * 4L + this.biomeUpload.size);
            }
            if (this.modelId != -1) {
                store.ensureAtlasRows(((this.modelId >> 8) & 0xFF) + 1);
            }
            //Read the colour buffer and atlas only after a possible resize
            this.upload(store.modelBuffer, store.modelColourBuffer, store.textures);
        }

        public void upload(GlBuffer modelBuffer, GlBuffer colourBuffer, GlTexture atlas) {//Uploads and resets for reuse
            this.model.cpyTo(UploadStream.INSTANCE.upload(modelBuffer, (long) this.modelId * MODEL_SIZE, MODEL_SIZE));
            if (this.biomeUploadIndex != -1) {
                if (this.tintState != null && this.tintBiomes != null) {
                    LodTintCache.primePolytoneY();
                    fillBiomeColourBuffer(this.biomeUpload.address, this.tintState, this.tintBiomes, null, -1);
                }
                //Mirror for the mesher's biome blending only now that the row holds real colours
                if (this.palette != null) {
                    this.palette.mirrorRow(this.modelId, this.biomeUploadIndex, this.biomeUpload.address, (int) (this.biomeUpload.size / 4), this.biomeStride);
                }
                this.biomeUpload.cpyTo(UploadStream.INSTANCE.upload(colourBuffer, (BIOME_ROW_BASE + (long) this.biomeUploadIndex) * 4L, this.biomeUpload.size));
                this.biomeUploadIndex = -1;
                this.biomeUpload.free();
                this.biomeUpload = null;
                this.tintState = null;
                this.tintBiomes = null;
            }

            int X = (this.modelId&0xFF) * MODEL_TEXTURE_SIZE*3;
            int Y = ((this.modelId>>8)&0xFF) * MODEL_TEXTURE_SIZE*2;

            long cAddr = this.texture.address;
            for (int lvl = 0; lvl < LAYERS; lvl++) {
                nglTextureSubImage2D(atlas.id, lvl, X >> lvl, Y >> lvl, (MODEL_TEXTURE_SIZE*3) >> lvl, (MODEL_TEXTURE_SIZE*2) >> lvl, GL_RGBA, GL_UNSIGNED_BYTE, cAddr);
                cAddr += (MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*3*2*4)>>(lvl<<1);
            }

            this.modelId = -1;
        }

        public void free() {
            this.model.free();
            this.texture.free();
            if (this.biomeUpload != null) {
                this.biomeUpload.free();
            }
            this.tintState = null;
            this.tintBiomes = null;
        }
    }

    // ---- 纹理元数据与染色 ---------------------------------------------

    private ModelBakeResultUpload processTextureBakeResult(int blockId, BlockState blockState,
                                                            ColourDepthTextureData[] textureData,
                                                            boolean isShaded, boolean darkenedTinting,
                                                            RenderType layer, boolean centeredGroundCross,
                                                            boolean overflowLeaf, boolean oversized) {
        if (this.idMappings[blockId] != -1) {
            //This should be impossible to reach as it means that multiple bakes for the same blockId happened and where inflight at the same time!
            throw new IllegalStateException("Block id already added: " + blockId + " for state: " + blockState);
        }

        this.blockStatesInFlightLock.lock();
        if (!this.blockStatesInFlight.contains(blockId)) {
            this.blockStatesInFlightLock.unlock();
            throw new IllegalStateException("processing a texture bake result but the block state was not in flight!!");
        }
        this.blockStatesInFlightLock.unlock();

        //TODO: add thing for `blockState.hasEmissiveLighting()` and `blockState.getLuminance()`

        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        byte vanillaFluidKind = !isFluid ? 0
                : blockState.getFluidState().is(FluidTags.WATER) ? (byte) 1
                : blockState.getFluidState().is(FluidTags.LAVA) ? (byte) 2
                : 0;
        boolean leafModel = isLeafBlockState(blockState);
        boolean balancedLeaf = leafModel
                && VoxyConfig.CONFIG.getLeafLodMode() == VoxyConfig.LeafLodMode.BALANCED;
        int modelId = -1;


        int clientFluidStateId = -1;

        if ((!isFluid) && (!blockState.getFluidState().isEmpty())) {
            //Insert into the fluid LUT
            var fluidState = blockState.getFluidState().createLegacyBlock();

            int fluidStateId = this.mapper.getIdForBlockState(fluidState);

            clientFluidStateId = this.idMappings[fluidStateId];
            if (clientFluidStateId == -1) {
                throw new IllegalStateException("Block has a fluid state but fluid state is not already baked!!!");
            }
        }

        var colourProvider = getColourProvider(blockState.getBlock());

        //Only an actual water block is water-tinted itself; waterlogged blocks keep their fluid's biome
        // dependency through the clientFluidStateId OR further down
        boolean isBiomeColourDependent = isFluid && LodTintCache.isWaterTint(blockState);
        if (colourProvider != null) {
            try {
                isBiomeColourDependent |= isBiomeDependentColour(colourProvider, blockState);
            } catch (Throwable t) {
                Logger.warn("Failed to probe biome tint for " + blockState, t);
            }
        }
        if (leafModel && VoxyConfig.CONFIG.applyResourcePackLeaves && colourProvider != null) {
            isBiomeColourDependent = true;
        }

        //Everything that calls into (possibly modded) block code runs BEFORE a model id is registered, so a
        // throwing block cannot leave a registered model id behind that never gets uploaded.
        //block emission and Iris custom id (both part of the deduplication key)
        int lightEmission = getBlockLightEmission(blockState);
        var customMapping = this.customBlockStateIdMapping;
        int customId = (customMapping != null && customMapping.containsKey(blockState)) ? customMapping.getInt(blockState) : 0;
        int lodShape = LodGroundShapes.classify(blockState);
        int extMaterial = me.cortex.voxy.client.api.ext.LodShaderExtensions.materialBitsFor(blockState);
        boolean railModel = LodGroundShapes.isRail(lodShape);
        boolean floorItem = (lodShape & LodGroundShapes.FLOOR_ITEM) != 0;

        boolean cullsSame = false;

        {
            //TODO: Could also move this into the RenderDataFactory and do it on the actual blockstates instead of a guestimation
            boolean allTrue = true;
            boolean allFalse = true;
            //Guestimation test for if the block culls itself
            for (var dir : Direction.values()) {
                if (blockState.skipRendering(blockState, dir)) {
                    allFalse = false;
                } else {
                    allTrue = false;
                }
            }

            if (allFalse == allTrue) {//If only some sides where self culled then abort
                cullsSame = false;
                //if (LOGGED_SELF_CULLING_WARNING.add(blockState))
                //    Logger.info("Warning! blockstate: " + blockState + " only culled against its self some of the time");
            }

            if (allTrue) {
                cullsSame = true;
            }
        }
        if (balancedLeaf && !overflowLeaf) {
            cullsSame = true;
        }
        if (overflowLeaf) {
            cullsSame = false;
        }

        ModelEntry entry;
        {//Deduplicate same entries
            int constantTint = -1;
            if (!isBiomeColourDependent && colourProvider != null) {
                try {
                    constantTint = captureColourConstant(colourProvider, blockState, DEFAULT_BIOME) | 0xFF000000;
                } catch (Throwable t) {
                    Logger.warn("Failed to capture constant LOD tint for " + blockState, t);
                    constantTint = LodTintCache.vanillaTint(blockState, DEFAULT_BIOME) | 0xFF000000;
                }
            }
            entry = new ModelEntry(textureData, clientFluidStateId, isBiomeColourDependent||colourProvider==null?-1:constantTint, leafModel, me.cortex.voxy.client.compat.distant.TrackLodReplacement.isTrack(blockState), lightEmission, customId, lodShape, extMaterial);
            int possibleDuplicate;
            boolean idOverflow = false;
            synchronized (this.modelTexture2id) {
                possibleDuplicate = this.modelTexture2id.getInt(entry);
                if (possibleDuplicate == -1) {
                    int nextId = this.modelTexture2id.size();
                    if (nextId >= MAX_MODEL_COUNT) {
                        //Out of model ids (metadata/fluid caches and the atlas hold 1<<16): render as empty
                        possibleDuplicate = 0;
                        idOverflow = true;
                    } else {
                        modelId = nextId;
                        this.modelTexture2id.put(entry, modelId);
                    }
                }
            }
            if (idOverflow && !loggedModelIdOverflow) {
                loggedModelIdOverflow = true;
                Logger.error("Exceeded " + MAX_MODEL_COUNT + " unique LOD block models; further new models (e.g. " + blockState + ") render empty in LODs");
            }
            if (possibleDuplicate != -1) {//Duplicate found
                modelId = possibleDuplicate;
                if (vanillaFluidKind != 0 && modelId != 0) {//0 = air fallback (id overflow / failed bake)
                    this.vanillaFluidKinds[modelId] = vanillaFluidKind;
                }
                //Publish the caches written for this model before the mapping mesher threads read
                VarHandle.releaseFence();
                this.idMappings[blockId] = modelId;
                //Remove from flight
                this.blockStatesInFlightLock.lock();
                if (!this.blockStatesInFlight.remove(blockId)) {
                    this.blockStatesInFlightLock.unlock();
                    throw new IllegalStateException();
                }
                this.blockStatesInFlightLock.unlock();
                this.modelReady(blockId);
                return null;
            }
            //Not a duplicate: modelId was assigned above. NOTE: we set idMappings at the very end so that
            // race conditions with this and getMetadata dont occur
        }

        ModelBakeResultUpload uploadResult = null;
        try {
            if (isFluid) {
                this.fluidStateLUT[modelId] = modelId;
                this.vanillaFluidKinds[modelId] = vanillaFluidKind;
            } else if (clientFluidStateId != -1) {
                this.fluidStateLUT[modelId] = clientFluidStateId;
            }
            this.lodShapes[modelId] = (byte) lodShape;


            int checkMode = layer==RenderType.solid()?TextureUtils.WRITE_CHECK_STENCIL:TextureUtils.WRITE_CHECK_ALPHA;




            uploadResult = new ModelBakeResultUpload();
            uploadResult.modelId = modelId;
            long uploadPtr = uploadResult.model.address;

            //TODO: implement;
            // TODO: if it has a constant colour instead... idk why (apparently for things like spruce leaves)?? but premultiply the texture data by the constant colour

            //If it contains fluid but isnt a fluid
            if ((!isFluid) && (!blockState.getFluidState().isEmpty()) && clientFluidStateId != -1) {

                //Or it with the fluid state biome dependency
                isBiomeColourDependent |= ModelQueries.isBiomeColoured(this.getModelMetadataFromClientId(clientFluidStateId));
            }



            //TODO: special case stuff like vines and glow lichen, where it can be represented by a single double sided quad
            // since that would help alot with perf of lots of vines, can be done by having one of the faces just not exist and the other be in no occlusion mode

            //Each face is one plane at a single depth. At the nearest pixel (MIN) an oversized figure (e.g. RealmRPG
            // skeletons) becomes a block-sized box with its silhouette printed on every side; at the average depth
            // the planes cross through the bulk of the figure instead
            var depths = computeModelDepth(textureData, checkMode, layer!=RenderType.solid()&&!oversized?TextureUtils.DEPTH_MODE_MIN:TextureUtils.DEPTH_MODE_AVG);
            if (centeredGroundCross) {
                for (int face = 2; face < 6; face++) {
                    if (depths[face] > -0.1f) depths[face] = 0.5f;
                }
            }
            if (overflowLeaf) {
                // Rainbow's Foliage: one 2x2 plane per axis through the voxel center.
                // Cull is already off, so both sides draw without meshing the even faces.
                depths[0] = depths[2] = depths[4] = -1.0f;
                depths[1] = depths[3] = depths[5] = 0.5f;
            }

            //TODO: THIS, note this can be tested for in 2 ways, re render the model with quad culling disabled and see if the result
            // is the same, (if yes then needs double sided quads)
            // another way to test it is if e.g. up and down havent got anything rendered but the sides do (e.g. all plants etc)
            // Overflow midplanes must use the double-sided command bucket so cmdgen
            // does not skip UP/SOUTH/EAST when the section is above/beside the camera.
            boolean needsDoubleSidedQuads = overflowLeaf
                    || ((depths[0] < -0.1 && depths[1] < -0.1) || (depths[2] < -0.1 && depths[3] < -0.1) || (depths[4] < -0.1 && depths[5] < -0.1));
            if (railModel) {
                //The shader slopes and lowers the rail's top/bottom faces; side views of the slope would stand
                // as upright plates in the voxel, so rails keep only those two faces
                for (int face = 2; face < 6; face++) {
                    depths[face] = -1.0f;
                }
            }


            //Each face gets 1 byte, with the top 2 bytes being for whatever
            long metadata = 0;
            metadata |= isBiomeColourDependent?1:0;
            metadata |= layer == RenderType.translucent()?2:0;
            metadata |= needsDoubleSidedQuads?4:0;
            metadata |= ((!isFluid) && !blockState.getFluidState().isEmpty())?8:0;//Has a fluid state accosiacted with it and is not itself a fluid
            metadata |= isFluid?16:0;//Is a fluid

            metadata |= cullsSame?32:0;

            boolean fullyOpaque = true;

            //TODO: FIXME faces that have the same "alignment depth" e.g. (sizes[0]+sizes[1])~=1 can be merged into a double faced single quad

            //TODO: add a bunch of control config options for overriding/setting options of metadata for each face of each type
            for (int face = 5; face != -1; face--) {//In reverse order to make indexing into the metadata long easier
                long faceUploadPtr = uploadPtr + 4L * face;//Each face gets 4 bytes worth of data
                metadata <<= 8;
                float offset = depths[face];
                if (offset < -0.1) {//Face is empty, so ignore
                    metadata |= 0xFF;//Mark the face as non-existent
                    //Set to -1 as safepoint
                    MemoryUtil.memPutInt(faceUploadPtr, -1);

                    fullyOpaque = false;
                    continue;
                }
                var faceSize = TextureUtils.computeBounds(textureData[face], checkMode);
                int writeCount = TextureUtils.getWrittenPixelCount(textureData[face], checkMode);
                if (overflowLeaf && (face == 1 || face == 3 || face == 5)) {
                    faceSize = new int[] {0, MODEL_TEXTURE_SIZE - 1, 0, MODEL_TEXTURE_SIZE - 1};
                }
                if (floorItem && face == 1) {
                    //Floor items turn their top face about the voxel centre, which needs the whole face
                    faceSize = new int[] {0, MODEL_TEXTURE_SIZE - 1, 0, MODEL_TEXTURE_SIZE - 1};
                }

                boolean faceCoversFullBlock = faceSize[0] == 0 && faceSize[2] == 0 &&
                        faceSize[1] == (MODEL_TEXTURE_SIZE-1) && faceSize[3] == (MODEL_TEXTURE_SIZE-1);

                //TODO: use faceSize and the depths to compute if mesh can be correctly rendered

                metadata |= faceCoversFullBlock?2:0;

                //TODO: add alot of config options for the following
                boolean occludesFace = true;
                occludesFace &= layer != RenderType.translucent();//If its translucent, it doesnt occlude

                //TODO: make this an option, basicly if the face is really close, it occludes otherwise it doesnt
                occludesFace &= offset < 0.1;//If the face is rendered far away from the other face, then it doesnt occlude

                if (occludesFace) {
                    occludesFace &= ((float)writeCount)/(MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE) > 0.9;// only occlude if the face covers more than 90% of the face
                }
                occludesFace &= faceCoversFullBlock;
                metadata |= occludesFace?1:0;
                fullyOpaque &= occludesFace;



                boolean canBeOccluded = true;
                //TODO: make this an option on how far/close
                canBeOccluded &= offset < 0.3;//If the face is rendered far away from the other face, then it cant be occluded

                metadata |= canBeOccluded?4:0;

                //Face uses its own lighting if its not flat against the adjacent block & isnt traslucent
                metadata |= (offset > 0.01 || layer == RenderType.translucent())?0b1000:0;



                if (MODEL_TEXTURE_SIZE-1 != 15) {
                    //Scale face size from 0->this.modelTextureSize-1 to 0->15
                    for (int i = 0; i < 4; i++) {
                        faceSize[i] = Math.round((((float) faceSize[i]) / (MODEL_TEXTURE_SIZE - 1)) * 15);
                    }
                }

                int faceModelData = 0;
                faceModelData |= faceSize[0] | (faceSize[1]<<4) | (faceSize[2]<<8) | (faceSize[3]<<12);
                //Change the scale from 0->1 (ends inclusive)
                // this is cursed also warning stuff at 63 (i.e half a pixel from the end will be clamped to the end)
                int enc = Math.round(offset*64);
                faceModelData |= Math.min(enc,62)<<16;
                //Still have 11 bits free

                //Stuff like fences are solid, however they have extra side piece that mean it needs to have discard on
                int area = (faceSize[1]-faceSize[0]+1) * (faceSize[3]-faceSize[2]+1);
                boolean needsAlphaDiscard = ((float)writeCount)/area<0.9;//If the amount of area covered by written pixels is less than a threashold, disable discard as its not needed

                needsAlphaDiscard |= layer != RenderType.solid();
                needsAlphaDiscard &= layer != RenderType.translucent();//Translucent doesnt have alpha discard
                faceModelData |= needsAlphaDiscard?1<<22:0;

                faceModelData |= ((!faceCoversFullBlock)&&layer != RenderType.translucent())?1<<23:0;//Alpha discard override, translucency doesnt have alpha discard

                //Bits 24,25 are tint metadata
                if (colourProvider!=null) {//We have a colour provider
                    int tintState = TextureUtils.computeFaceTint(textureData[face], checkMode);
                    if (tintState == 2) {//Partial tint
                        faceModelData |= 1<<24;
                    } else if (tintState == 3) {//Full tint
                        faceModelData |= 2<<24;
                    }
                }

                MemoryUtil.memPutInt(faceUploadPtr, faceModelData);
            }

            metadata |= fullyOpaque?(1L<<(48+6)):0;
            //Leaf-card marker for the mesher (ModelQueries.overflowsLeaf), the same decision as the shader's flag bit 14:
            // bit 4 of the UP face byte (an existing face only uses bits 0-3)
            metadata |= overflowLeaf ? (ModelQueries.OVERFLOW_LEAF_BIT << 8) : 0;

            boolean canBeCorrectlyRendered = true;//This represents if a model can be correctly (perfectly) represented
            // i.e. no gaps

            //block emission
            metadata |= ((long)lightEmission)<<(48+7);
            FluidState fluidState = blockState.getFluidState();
            int fluidHeight = isFluid
                    ? Math.max(1, Math.min(9, Math.round(fluidState.getOwnHeight() * 9.0f)))
                    : 0;
            metadata |= ((long) fluidHeight) << 59;

            this.metadataCache[modelId] = metadata;
            //Only the non-opaque mesher path unmerges extension foliage; a fully opaque model (fast leaves) goes through
            // the merging opaque path, so it must not carry the flag the shader reads as "size bits are an anchor"
            if (ModelQueries.isFullyOpaque(metadata)) {
                extMaterial &= ~me.cortex.voxy.client.api.ext.LodShaderExtensions.MATERIAL_UNMERGED;
            }
            this.extMaterials[modelId] = extMaterial;

            uploadPtr += 4*6;
            //Have 40 bytes free for remaining model data
            // todo: put in like the render layer type ig? along with colour resolver info
            int modelFlags = 0;
            modelFlags |= colourProvider != null?1:0;
            //Basicly whether to use the next int as a colour or as a base index/id into a colour buffer for biome dependent colours.
            // Only with a provider: a provider-less waterlogged block (biome dependent via its fluid) has no colour row.
            modelFlags |= (colourProvider != null && isBiomeColourDependent)?2:0;
            modelFlags |= layer == RenderType.translucent()?4:0;//Is translucent


            //TODO: THIS
            modelFlags |= isShaded ? 8 : 0;//model has AO and shade
            modelFlags |= isFluid && blockState.getFluidState().is(FluidTags.WATER) ? 16 : 0;
            modelFlags |= balancedLeaf ? 32 : 0;
            modelFlags |= isFluid && blockState.getFluidState().is(FluidTags.LAVA) ? 64 : 0;
            modelFlags |= leafModel ? 128 : 0;
            modelFlags |= fluidHeight << 8;
            modelFlags |= me.cortex.voxy.client.compat.distant.TrackLodReplacement.isTrack(blockState) ? (1 << 13) : 0;
            modelFlags |= overflowLeaf ? (1 << 14) : 0;
            modelFlags |= LodGroundShapes.hasShapedQuads(lodShape) ? (1 << 15) : 0;//quad size bits carry a shape payload
            modelFlags |= railModel ? (1 << 16) : 0;

            //modelFlags |= blockRenderLayer == RenderLayer.getSolid()?0:1;// should discard alpha
            MemoryUtil.memPutInt(uploadPtr, modelFlags); uploadPtr += 4;


            //Temporary override to always be non biome specific
            if (colourProvider == null) {
                MemoryUtil.memPutInt(uploadPtr, -1);//Set the default to nothing so that its faster on the gpu
            } else if (!isBiomeColourDependent) {
                MemoryUtil.memPutInt(uploadPtr, entry.tintingColour);
            } else {
                //Populate the list of biomes for the model state. Rows use the padded stride of the current
                // layout and live after the blend palette in the colour buffer.
                int stride = this.biomeLayoutStride;
                int biomeIndex = this.modelsRequiringBiomeColours.size() * stride;
                MemoryUtil.memPutInt(uploadPtr, BIOME_ROW_BASE + biomeIndex);
                this.modelsRequiringBiomeColours.add(new Pair<>(modelId, blockState));
                if (!this.biomes.isEmpty()) {
                    uploadResult.biomeUploadIndex = biomeIndex;
                    uploadResult.biomeStride = stride;
                    uploadResult.biomeUpload = new MemoryBuffer(4L * this.biomes.size()).zero();
                    uploadResult.tintState = blockState;
                    uploadResult.tintBiomes = new ArrayList<>(this.biomes);
                    uploadResult.palette = this.blendPalette;
                }
            }
            uploadPtr += 4;

            //have 32 bytes of free space after here

            //install the custom mapping id if it exists (0 otherwise)
            MemoryUtil.memPutInt(uploadPtr, customId); uploadPtr += 4;
            //BlockModel._pad[0]: LOD shader extension material word (block_model.glsl modelExtMaterial)
            MemoryUtil.memPutInt(uploadPtr, extMaterial); uploadPtr += 4;


            //Note: if the layer isSolid then need to fill all the points in the texture where alpha == 0 with the average colour
            // of the surrounding blocks but only within the computed face size bounds

            //TODO callback to inject extra data into the model data


            // Cutout leaves (cards and cubes) mip like vanilla cutout_mipped: opaque texels only, so distant canopies
            // darken and close up instead of the solidified RGB filling holes with green
            MipGen.putTextures(darkenedTinting, textureData, uploadResult.texture,
                    overflowLeaf || (leafModel && layer != RenderType.solid()));

            //glGenerateTextureMipmap(this.textures.id);
        } catch (Throwable t) {
            //The model id is registered but will never be uploaded: free the partial upload and point the key
            // at the empty model so later identical states don't map to the unuploaded id (the map size, and
            // thus id allocation, is unchanged). The caller maps this block id to the empty model.
            if (uploadResult != null) {
                uploadResult.free();
            }
            synchronized (this.modelTexture2id) {
                this.modelTexture2id.put(entry, 0);
            }
            throw t;
        }

        //Set the mapping at the very end, after the metadata/fluid caches above are published
        VarHandle.releaseFence();
        this.idMappings[blockId] = modelId;

        this.blockStatesInFlightLock.lock();
        if (!this.blockStatesInFlight.remove(blockId)) {
            this.blockStatesInFlightLock.unlock();
            throw new IllegalStateException("processing a texture bake result but the block state was not in flight!!");
        }
        this.blockStatesInFlightLock.unlock();
        this.modelReady(blockId);

        return uploadResult;
    }

    private static int getBlockLightEmission(BlockState state) {
        boolean isEmissive = state.emissiveRendering(new BlockGetter() {
            @Override
            public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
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
        }, BlockPos.ZERO);
        if (isEmissive) {
            return 15;//full bright
        }
        return Math.max(0, Math.min(15, state.getLightEmission()));
    }

    private static final class BiomeUploadResult implements ResultUploader {
        private final MemoryBuffer biomeColourBuffer;
        private final MemoryBuffer modelBiomeIndexPairs;
        private final List<Biome> biomeSnapshot;
        private final List<Pair<Integer, BlockState>> modelSnapshot;
        private final int stride;
        //True when the row stride changed, so every model's colour base index must be rewritten
        private final boolean rewriteIndices;
        //True for a colour-change refresh: nothing already known may be reused
        private final boolean fullResample;
        private BiomeBlendPalette palette;
        private Runnable onUploaded;
        private BiomeUploadResult(int stride, int models, List<Biome> biomeSnapshot, List<Pair<Integer, BlockState>> modelSnapshot,
                                  boolean rewriteIndices, boolean fullResample) {
            this.biomeColourBuffer = new MemoryBuffer((long) stride*models*4);
            this.modelBiomeIndexPairs = new MemoryBuffer(models*8L);
            this.biomeSnapshot = biomeSnapshot;
            this.modelSnapshot = modelSnapshot;
            this.stride = stride;
            this.rewriteIndices = rewriteIndices;
            this.fullResample = fullResample;
        }

        private int sampledModels;
        private BiomeBlendPalette.Snapshot known;

        boolean sampled() {
            return this.sampledModels == this.modelSnapshot.size();
        }

        /** Render thread. Samples model rows until the deadline (at least one); true when all are done. */
        boolean sample(long deadline) {
            if (this.sampled()) return true;
            if (this.known == null && !this.fullResample && this.palette != null) this.known = this.palette.snapshot();
            LodTintCache.primePolytoneY();
            do {
                var entry = this.modelSnapshot.get(this.sampledModels);
                fillBiomeColourBuffer(this.biomeColourBuffer.address + (long) this.sampledModels * this.stride * 4L,
                        entry.right(), this.biomeSnapshot, this.known, entry.left());
                this.sampledModels++;
            } while (!this.sampled() && System.nanoTime() < deadline);
            return this.sampled();
        }

        public void upload(ModelStore store) {
            store.ensureColourCapacity(BIOME_ROW_BASE * 4L + this.biomeColourBuffer.size);
            //Read the colour buffer only after a possible resize
            this.upload(store.modelBuffer, store.modelColourBuffer);
        }

        public void upload(GlBuffer modelBuffer, GlBuffer modelColourBuffer) {
            if (this.palette != null) {
                this.palette.mirrorRebuild(this.modelBiomeIndexPairs.address, this.modelSnapshot.size(),
                        this.biomeColourBuffer.address, (int) (this.biomeColourBuffer.size / 4), this.stride);
            }
            if (this.onUploaded != null) {
                this.onUploaded.run();
            }
            this.biomeColourBuffer.cpyTo(UploadStream.INSTANCE.upload(modelColourBuffer, BIOME_ROW_BASE * 4L, this.biomeColourBuffer.size));

            //Model base indices only move when the padded stride grows (amortised doubling), so most biome
            // additions need no per-model rewrite at all
            if (this.rewriteIndices) {
                //TODO: optimize this to like a compute scatter update or something
                long ptr = this.modelBiomeIndexPairs.address;
                for (long offset = 0; offset < this.modelBiomeIndexPairs.size; offset += 8) {
                    long v = MemoryUtil.memGetLong(ptr);ptr += 8;
                    MemoryUtil.memPutInt(UploadStream.INSTANCE.upload(modelBuffer, (MODEL_SIZE*(v&((1L<<32)-1)))+ 4*6 + 4, 4), BIOME_ROW_BASE + (int) (v>>>32));
                }
            }
        }

        public void free() {
            if (!this.biomeColourBuffer.isFreed()) {
                this.biomeColourBuffer.free();
            }
            if (!this.modelBiomeIndexPairs.isFreed()) {
                this.modelBiomeIndexPairs.free();
            }
        }
    }

    //Padded row stride (power of two >= biome count) of the biome colour row layout. Processing thread only.
    private int biomeLayoutStride = 1;

    private static int strideFor(int biomeCount) {
        return biomeCount <= 1 ? 1 : Integer.highestOneBit(biomeCount - 1) << 1;
    }

    /** Returns true if a new biome was registered (a colour rebuild is then needed). */
    private boolean addBiome0(int id, Biome biome) {
        if (biome == null) {
            throw new IllegalStateException("Null biome");
        }
        for (int i = this.biomes.size(); i <= id; i++) {
            this.biomes.add(null);
        }
        var oldBiome = this.biomes.set(id, biome);

        if (oldBiome != null && oldBiome != biome) {
            throw new IllegalStateException("Biome was put in an id that was not null");
        }
        if (oldBiome == biome) {
            //Expected: the biome callback is registered before the initial snapshot, so ids can arrive twice
            return false;
        }

        this.biomeView = new ArrayList<>(this.biomes);
        return true;
    }

    /**
     * Lays out every biome-coloured model's colour row (colours are filled on the render thread). With
     * {@code fullResample} false, colours already known from earlier uploads are reused and only new biome
     * columns are sampled; a colour-change refresh passes true.
     */
    private BiomeUploadResult buildBiomeColourUpload(boolean fullResample) {
        int stride = Math.max(this.biomeLayoutStride, strideFor(this.biomes.size()));
        boolean rewriteIndices = stride != this.biomeLayoutStride;
        this.biomeLayoutStride = stride;
        if (this.modelsRequiringBiomeColours.isEmpty()) return null;

        var result = new BiomeUploadResult(stride, this.modelsRequiringBiomeColours.size(),
                new ArrayList<>(this.biomes), new ArrayList<>(this.modelsRequiringBiomeColours),
                rewriteIndices, fullResample);

        //Unsampled entries (row padding, null biome ids) stay white; real colours are filled on the render thread
        MemoryUtil.memSet(result.biomeColourBuffer.address, 0xFF, result.biomeColourBuffer.size);
        int i = 0;
        long modelUpPtr = result.modelBiomeIndexPairs.address;
        for (var entry : this.modelsRequiringBiomeColours) {
            //Relative row index; the GPU index adds BIOME_ROW_BASE
            int biomeIndex = (i++) * stride;
            MemoryUtil.memPutLong(modelUpPtr, Integer.toUnsignedLong(entry.left())|(Integer.toUnsignedLong(biomeIndex)<<32));modelUpPtr+=8;
        }

        result.palette = this.blendPalette;
        return result;
    }

    /** True when some mod/vanilla registered a BlockColor for this block (no provider = rendered untinted). */
    private static boolean hasRegisteredColour(Block block, BlockColors colors) {
        try {
            var map = ((me.cortex.voxy.client.mixin.minecraft.AccessorBlockColors) colors).voxy$getBlockColors();
            return map.get(ForgeRegistries.BLOCKS.getDelegateOrThrow(block)) != null;
        } catch (Throwable t) {
            return colors.getColor(block.defaultBlockState(), null, null, 0) != -1;
        }
    }

    /**
     * The provider's raw result (-1 = untinted) for a stub level whose biome lookups go through LodTintCache: a null
     * level makes Polytone colormaps evaluate their shared expression directly, which races Xenon meshing (POS_Y).
     */
    private int probeColour(BlockColors colors, BlockState state, int tintIndex) {
        Biome biome = this.DEFAULT_BIOME;
        var getter = new BlockAndTintGetter() {
            @Override
            public float getShade(Direction direction, boolean shaded) {
                return 1.0f;
            }

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 15;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                return LodTintCache.blockTint(colorResolver, biome, state);
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return LodTintCache.worldHeight();
            }

            @Override
            public int getMinBuildHeight() {
                return LodTintCache.worldMinY();
            }
        };
        return colors.getColor(state, getter, LodTintCache.samplePos(), tintIndex);
    }

    private BlockColor getColourProvider(Block block) {
        BlockState state = block.defaultBlockState();
        var colors = Minecraft.getInstance().getBlockColors();
        // Blocks without a registered BlockColor (or pack colormap) are untinted in vanilla: BlockColors
        // returns -1 for them. This also covers leaves (BOP jacaranda, cypress, maples, snowblossom, ...),
        // where forcing a foliage tint turned them green, and keeps waterlogged/water-containing blocks
        // from taking a biome colour row of their own (their fluid model carries the water tint).
        if (!(block instanceof LiquidBlock) && PolytoneFoliageCompat.colormapFor(block) == null && !hasRegisteredColour(block, colors)) {
            return null;
        }
        BlockColor provider = leafTintProvider(state, colors);
        try {
            if (LodTintCache.isWaterTint(state) || isLeafBlockState(state) || isBiomeDependentColour(provider, state)) {
                return provider;
            }
            //-1 (no handler / white) and 0 both mean "no tint"
            int colour = this.probeColour(colors, state, 0);
            if (colour == 0 || colour == -1) {
                colour = this.probeColour(colors, state, 1);
            }
            if (colour == 0 || colour == -1) {
                return null;
            }
            return provider;
        } catch (Exception ignored) {
            return (LodTintCache.isWaterTint(state) || isLeafBlockState(state)) ? provider : null;
        }
    }

    /**
     * Render thread. Writes one colour per biome id to {@code ptr}. When {@code known} is non-null, colours
     * already mirrored for {@code modelId} are reused and only the missing biomes are sampled. Callers prime
     * the Polytone Y once ({@link LodTintCache#primePolytoneY()}) before a batch.
     */
    private static void fillBiomeColourBuffer(long ptr, BlockState state, List<Biome> biomes,
                                              @Nullable BiomeBlendPalette.Snapshot known, int modelId) {
        var colors = Minecraft.getInstance().getBlockColors();
        BlockColor provider = leafTintProvider(state, colors);
        for (int i = 0; i < biomes.size(); i++) {
            Biome biome = biomes.get(i);
            int colour = 0xFFFFFFFF;
            if (biome != null) {
                int reused = known == null ? -1 : known.colourOf(modelId, i);
                if (reused != -1) {
                    colour = reused;//-1 means unknown (or white, which is simply re-sampled)
                } else {
                    try {
                        colour = captureColourConstant(provider, state, biome) | 0xFF000000;
                    } catch (Throwable t) {
                        colour = LodTintCache.vanillaTint(state, biome) | 0xFF000000;
                    }
                }
            }
            MemoryUtil.memPutInt(ptr + (i * 4L), colour);
        }
    }

    //TODO: add a method to detect biome dependent colours (can do by detecting if getColor is ever called)
    // if it is, need to add it to a list and mark it as biome colour dependent or something then the shader
    // will either use the uint as an index or a direct colour multiplier
    private static int captureColourConstant(BlockColor colorProvider, BlockState state, Biome biome) {
        var getter = new BlockAndTintGetter() {

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                // Never call ColorResolver.getColor from the bakery thread. Polytone's shared
                // exp4j Expression races Xenon water meshing and throws POS_Y on Java 25.
                return LodTintCache.blockTint(colorResolver, biome, state);
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return LodTintCache.worldHeight();
            }

            @Override
            public int getMinBuildHeight() {
                return LodTintCache.worldMinY();
            }

            @Override
            public float getShade(Direction direction, boolean bl) {
                var level = Minecraft.getInstance().level;
                return level != null ? level.getShade(direction, bl) : 1.0f;
            }
        };
        BlockPos sample = LodTintCache.samplePos();
        try {
            int c = colorProvider.getColor(state, getter, sample, 0);
            if (c == -1) {
                c = colorProvider.getColor(state, getter, sample, 1);
            }
            if (c == -1) {
                c = LodTintCache.vanillaTint(state, biome);
            }
            LodTintCache.rememberStateTint(state, biome, c);
            return c;
        } catch (Throwable t) {
            //Once per block, not once per model x biome (that flooded the log on every biome rebuild)
            if (LOGGED_TINT_FAILURES.add(state.getBlock())) {
                Logger.warn("LOD tint capture failed for " + state + " (further failures for this block are not logged)", t);
            }
            return LodTintCache.vanillaTint(state, biome);
        }
    }

    public static boolean isLeafBlockState(BlockState state) {
        return state.is(BlockTags.LEAVES) || state.getBlock() instanceof LeavesBlock;
    }

    private static BlockColor leafTintProvider(BlockState state, BlockColors colors) {
        BlockColor vanilla = colors::getColor;
        if (!isLeafBlockState(state)) {
            return vanilla;
        }
        if (!VoxyConfig.CONFIG.applyResourcePackLeaves) {
            return (s, getter, pos, tint) -> getter != null && pos != null
                    ? BiomeColors.getAverageFoliageColor(getter, pos)
                    : -1;
        }
        BlockColor pack = PolytoneFoliageCompat.colormapFor(state.getBlock());
        return pack != null ? pack : vanilla;
    }

    private static boolean isBiomeDependentColour(BlockColor colorProvider, BlockState state) {
        boolean[] biomeDependent = new boolean[1];
        var getter = new BlockAndTintGetter() {
            @Override
            public float getShade(Direction direction, boolean shaded) {
                return 0;
            }

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                biomeDependent[0] = true;
                return 0;
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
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
        };
        try {
            colorProvider.getColor(state, getter, LodTintCache.samplePos(), 0);
            colorProvider.getColor(state, getter, LodTintCache.samplePos(), 1);
        } catch (Throwable ignored) {
            return biomeDependent[0];
        }
        return biomeDependent[0];
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode) {
        return computeModelDepth(textures, checkMode, TextureUtils.DEPTH_MODE_AVG);
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode, int computeMode) {
        float[] res = new float[6];
        for (var dir : Direction.values()) {
            var data = textures[dir.get3DDataValue()];
            float fd = TextureUtils.computeDepth(data, computeMode, checkMode);//Compute the min float depth, smaller means closer to the camera, range 0-1
            //int depth = Math.round(fd * MODEL_TEXTURE_SIZE);
            //If fd is -1, it means that there was nothing rendered on that face and it should be discarded
            if (fd < -0.1) {
                res[dir.ordinal()] = -1;
            } else {
                res[dir.ordinal()] = fd;//((float) depth)/MODEL_TEXTURE_SIZE;
            }
        }
        return res;
    }

    // ---- 渲染热路径查询与资源释放 -------------------------------------

    // ---- 调试导出 ----------------------------------------------------

    /** Debug: per-model comparison of the CPU bake against the GPU mip0 cell. */
    private String debugCompareCpuGpu(java.nio.file.Path dir, int[] gpuMip0, int gpuW) throws java.io.IOException {
        java.util.List<Object2IntMap.Entry<ModelEntry>> entries;
        synchronized (this.modelTexture2id) {
            entries = new ArrayList<>(this.modelTexture2id.object2IntEntrySet());
        }
        var names = new HashMap<Integer, String>();
        int max = Math.min(this.idMappings.length, this.mapper.getBlockStateCount());
        for (int blockId = 0; blockId < max; blockId++) {
            int m = this.idMappings[blockId];
            if (m != -1) names.putIfAbsent(m, String.valueOf(this.mapper.getBlockStateFromBlockId(blockId)));
        }
        var lines = new ArrayList<String>();
        lines.add("# modelId\tcpuVisiblePx\tgpuVisiblePx\tstate");
        int cpuBlank = 0, gpuMissing = 0;
        for (var e : entries) {
            int modelId = e.getIntValue();
            if (modelId == 0) continue;
            var k = e.getKey();
            int cpuVisible = 0;
            for (var t : new ColourDepthTextureData[]{k.down(), k.up(), k.north(), k.south(), k.west(), k.east()}) {
                for (int c : t.colour()) if ((c >>> 24) != 0) cpuVisible++;
            }
            int gpuVisible = 0;
            int cx = (modelId&0xFF) * MODEL_TEXTURE_SIZE*3;
            int cy = ((modelId>>8)&0xFF) * MODEL_TEXTURE_SIZE*2;
            for (int yy = 0; yy < MODEL_TEXTURE_SIZE*2; yy++) {
                for (int xx = 0; xx < MODEL_TEXTURE_SIZE*3; xx++) {
                    int idx = (cy+yy)*gpuW + cx+xx;
                    if (idx < gpuMip0.length && (gpuMip0[idx] >>> 24) != 0) gpuVisible++;
                }
            }
            if (cpuVisible == 0) cpuBlank++;
            if (cpuVisible != 0 && gpuVisible == 0) gpuMissing++;
            if (cpuVisible == 0 || gpuVisible == 0) {
                lines.add(modelId + "\t" + cpuVisible + "\t" + gpuVisible + "\t" + names.getOrDefault(modelId, "?"));
            }
        }
        java.nio.file.Files.write(dir.resolve("cpu_vs_gpu.tsv"), lines);
        return "; CPU-blank models " + cpuBlank + ", CPU-ok but GPU-empty " + gpuMissing;
    }

    /**
     * Debug: dumps (a) every mip level of the LOD model atlas region in use, (b) the block-atlas
     * snapshot the bakery rasterizes from, and (c) a blockId -> modelId -> cell map. Also reports
     * how many snapshot pixels differ from the live block atlas. Render thread only.
     */
    public String debugDump(java.nio.file.Path dir) throws java.io.IOException {
        java.nio.file.Files.createDirectories(dir);
        int previousPack = glGetInteger(org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        glBindBuffer(org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER, 0);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
        glPixelStorei(GL_PACK_ALIGNMENT, 4);
        StringBuilder summary = new StringBuilder();
        try {
            int modelCount;
            synchronized (this.modelTexture2id) {
                modelCount = this.modelTexture2id.size();
            }
            int cols = Math.min(256, Math.max(1, modelCount));
            int rows = Math.min(this.storage.getAtlasRows(), Math.max(1, (modelCount + 255) / 256));
            int[] mip0 = null;
            int mip0W = 0;
            for (int lvl = 0; lvl < LAYERS; lvl++) {
                int w = (cols * MODEL_TEXTURE_SIZE * 3) >> lvl;
                int h = (rows * MODEL_TEXTURE_SIZE * 2) >> lvl;
                int[] px = new int[w * h];
                org.lwjgl.opengl.GL45C.glGetTextureSubImage(this.storage.textures.id, lvl, 0, 0, 0, w, h, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
                writePng(dir.resolve("lod_model_atlas_mip" + lvl + ".png"), px, w, h);
                if (lvl == 0) { mip0 = px; mip0W = w; }
            }
            summary.append(modelCount).append(" models").append(this.debugCompareCpuGpu(dir, mip0, mip0W)).append("; ");

            var sampler = this.bakery2.debugRasterizer().getSampler();//One consistent array/size snapshot
            int sw = sampler == null ? 0 : sampler.width();
            int sh = sampler == null ? 0 : sampler.height();
            if (sampler != null) {
                int[] snap = sampler.copyPixels();
                writePng(dir.resolve("bakery_block_atlas_snapshot.png"), snap, sw, sh);
                int atlasId = Minecraft.getInstance().getTextureManager()
                        .getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS).getId();
                int lw = org.lwjgl.opengl.GL45C.glGetTextureLevelParameteri(atlasId, 0, GL_TEXTURE_WIDTH);
                int lh = org.lwjgl.opengl.GL45C.glGetTextureLevelParameteri(atlasId, 0, GL_TEXTURE_HEIGHT);
                summary.append("snapshot ").append(sw).append('x').append(sh)
                        .append(" (gl ").append(this.bakery2.debugSnapshotAtlasId()).append("), live ")
                        .append(lw).append('x').append(lh).append(" (gl ").append(atlasId).append(")");
                if (lw == sw && lh == sh) {
                    int[] live = new int[lw * lh];
                    org.lwjgl.opengl.GL45C.glGetTextureImage(atlasId, 0, GL_RGBA, GL_UNSIGNED_BYTE, live);
                    int diff = 0;
                    for (int i = 0; i < live.length; i++) {
                        if (live[i] != snap[i]) diff++;
                    }
                    summary.append(", ").append(diff).append(" px differ");
                    if (diff != 0) {
                        writePng(dir.resolve("live_block_atlas.png"), live, lw, lh);
                    }
                }
            } else {
                summary.append("no bakery snapshot");
            }

            var lines = new ArrayList<String>();
            lines.add("# blockId\tmodelId\tcellX\tcellY\tstate");
            int max = Math.min(this.idMappings.length, this.mapper.getBlockStateCount());
            for (int blockId = 0; blockId < max; blockId++) {
                int modelId = this.idMappings[blockId];
                if (modelId == -1) continue;
                lines.add(blockId + "\t" + modelId + "\t" + ((modelId & 0xFF) * MODEL_TEXTURE_SIZE * 3) + "\t"
                        + (((modelId >> 8) & 0xFF) * MODEL_TEXTURE_SIZE * 2) + "\t" + this.mapper.getBlockStateFromBlockId(blockId));
            }
            java.nio.file.Files.write(dir.resolve("model_map.tsv"), lines);
        } finally {
            glBindBuffer(org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER, previousPack);
        }
        return summary.toString();
    }

    private static void writePng(java.nio.file.Path path, int[] rgba, int w, int h) throws java.io.IOException {
        // GL_RGBA/UNSIGNED_BYTE read as little-endian ints is ABGR, which is NativeImage's pixel layout.
        try (var img = new com.mojang.blaze3d.platform.NativeImage(w, h, false)) {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    img.setPixelRGBA(x, y, rgba[y * w + x]);
                }
            }
            img.writeToFile(path);
        }
    }

    /** Raw block id -> model id array. Readers must call {@link VarHandle#acquireFence()} after a load before reading model caches. */
    public int[] _unsafeRawAccess() {
        return this.idMappings;
    }

    public int getModelId(int blockId) {
        int map = this.idMappings[blockId];
        //Pairs with the releaseFence before the idMappings stores: metadata/fluid caches are visible
        VarHandle.acquireFence();
        if (map == -1) {
            throw new IdNotYetComputedException(blockId, true);
        }
        return map;
    }

    public boolean hasModelForBlockId(int blockId) {
        boolean has = this.idMappings[blockId] != -1;
        VarHandle.acquireFence();
        return has;
    }

    public int getFluidClientStateId(int clientBlockStateId) {
        int map = this.fluidStateLUT[clientBlockStateId];
        if (map == -1) {
            throw new IdNotYetComputedException(clientBlockStateId, false);
        }
        return map;
    }

    public int getVanillaFluidKind(int clientId) {
        return this.vanillaFluidKinds[clientId];
    }

    /** LOD shader extension material word of a model (0 = none). */
    public int getExtMaterial(int clientId) {
        return this.extMaterials[clientId];
    }

    /** LodGroundShapes bits of a model. */
    public int getLodShape(int clientId) {
        return this.lodShapes[clientId];
    }

    public final long getModelMetadataFromClientId(int clientId) {
        return this.metadataCache[clientId];
    }


    public void free() {
        this.bakery2.free();
        MemoryUtil.nmemFree(this.bakeScratchBuffer);
        //Shutdown may stop the processing thread mid-queue: drop the remaining (resource-free) bake/biome
        // requests and release every pending upload's native buffers
        this.bakeQueue.clear();
        this.biomeQueue.clear();
        ResultUploader upload;
        while ((upload = this.uploadResults.poll()) != null) {
            upload.free();
        }
        if (this.partialBiomeUpload != null) {
            this.partialBiomeUpload.free();
            this.partialBiomeUpload = null;
        }
    }

    public int getBakedCount() {
        return this.modelTexture2id.size();
    }

    /** Same as {@code getInflightCount() == 0} without counting the linked queues (each size() walks the whole queue). */
    public boolean areQueuesEmpty() {
        return this.blockStatesInFlight.isEmpty() && this.uploadResults.isEmpty() && this.partialBiomeUpload == null
                && this.biomeQueue.isEmpty() && this.bakeQueue.isEmpty();
    }

    public int getInflightCount() {
        //TODO replace all of this with an atomic?
        int size = this.blockStatesInFlight.size();
        size += this.uploadResults.size() + (this.partialBiomeUpload == null ? 0 : 1);
        size += this.biomeQueue.size();
        size += this.bakeQueue.size();
        return size;
    }


    private static int computeSizeWithMips(int size) {
        int total = 0;
        for (;size!=0;size>>=1) total += size*size;
        return total;
    }
}
