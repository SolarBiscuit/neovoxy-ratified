package me.cortex.voxy.client.core;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.rendering.util.VramBudget;

import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.ThreadUtils;
import me.cortex.voxy.common.util.TrackedObject;
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.util.ArrayList;

import static org.lwjgl.opengl.ARBSparseBuffer.GL_SPARSE_STORAGE_BIT_ARB;
import static org.lwjgl.opengl.GL11.GL_RGBA8;
import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL11C.GL_NO_ERROR;

//System to allow reuse/recycling of render buffer/texture allocations
// specfically the geometry buffer and texture atlas allocation
public class RenderResourceReuse {
    private static final ArrayList<GlTexture> MODEL_TEXTURE_CACHE = new ArrayList<>();
    private static final ArrayList<GlBuffer> GEOMETRY_BUFFER_CACHE = new ArrayList<>();

    //Clears and frees any cached resources (used when the entire instance is shutdown)
    public static void clearResources() {
        MODEL_TEXTURE_CACHE.forEach(TrackedObject::free);
        GEOMETRY_BUFFER_CACHE.forEach(TrackedObject::free);
        MODEL_TEXTURE_CACHE.clear();
        GEOMETRY_BUFFER_CACHE.clear();
    }


    public static final int ATLAS_MAX_ROWS = 256;//256 rows of 256 models = 65536 model ids

    public static int atlasRowHeight() {
        return ModelFactory.MODEL_TEXTURE_SIZE*2;
    }

    //The atlas holds 256 models per row and grows by rows as models bake (ModelStore.ensureAtlasRows): the full
    // 65536-model atlas is ~536MB with mips, while packs typically use a few thousand models
    public static GlTexture getOrCreateModelStoreTextureAtlas() {
        GlTexture atlas = null;
        if (!MODEL_TEXTURE_CACHE.isEmpty()) {
            atlas = MODEL_TEXTURE_CACHE.remove(0).zero();
        } else {
            atlas = createModelStoreTextureAtlas(VramBudget.initialAtlasRows());
        }
        return atlas;
    }

    public static GlTexture createModelStoreTextureAtlas(int rows) {
        return new GlTexture().store(GL_RGBA8,
                    Integer.numberOfTrailingZeros(ModelFactory.MODEL_TEXTURE_SIZE),
                    ModelFactory.MODEL_TEXTURE_SIZE*3*256,
                    atlasRowHeight()*Math.max(1, Math.min(ATLAS_MAX_ROWS, rows)))
                .name("ModelTextures")
                .zero();//Fresh storage is uninitialized VRAM; a cell that is never uploaded must read as empty, not garbage
    }
    public static void giveBackModelStoreTextureAtlas(GlTexture texture) {
        MODEL_TEXTURE_CACHE.add(texture);
    }

    private static long cachedGeometryBudgetKey = Long.MIN_VALUE;

    static GlBuffer getOrCreateGeometryBuffer() {
        GlBuffer buffer = null;
        //Compared instead of the size: the cached buffer itself lowers the free VRAM, so a recomputed size never matches
        long budgetKey = VoxyConfig.CONFIG.lodMemoryBudgetMb;
        if (!GEOMETRY_BUFFER_CACHE.isEmpty()) {
            buffer = GEOMETRY_BUFFER_CACHE.remove(0);
            if (budgetKey != cachedGeometryBudgetKey) {
                //LOD memory settings changed since it was allocated: free first so the new size sees the real free VRAM
                buffer.free();
                buffer = null;
            }
        }
        if (buffer == null) {
            long capacity = getGeometryBufferSize();
            cachedGeometryBudgetKey = budgetKey;
            long driverMemory = -1;
            if (Capabilities.INSTANCE.canQueryGpuMemory) {
                driverMemory = Capabilities.INSTANCE.getFreeDedicatedGpuMemory();
            }

            glGetError();//Clear any errors
            if (!(Capabilities.INSTANCE.isNvidia&& ThreadUtils.isWindows&&Capabilities.INSTANCE.sparseBuffer)) {//This hack makes it so it doesnt crash on renderdoc
                buffer = new GlBuffer(capacity, false);//Only do this if we are not on nvidia
                //TODO: FIXME: TEST, see if the issue is that we are trying to zero the entire buffer, try only zeroing increments
                // or dont zero it at all
            } else {
                Logger.info("Running on nvidia, using workaround sparse buffer allocation");
            }
            int error = glGetError();
            if (error != GL_NO_ERROR || buffer == null) {
                if ((buffer == null || error == GL_OUT_OF_MEMORY) && Capabilities.INSTANCE.sparseBuffer) {
                    if (buffer != null) {
                        Logger.error("Failed to allocate geometry buffer, attempting workaround with sparse buffers");
                        buffer.free();
                    }
                    buffer = new GlBuffer(capacity, GL_SPARSE_STORAGE_BIT_ARB);
                    //buffer.zero();
                    error = glGetError();
                    if (error != GL_NO_ERROR) {
                        buffer.free();
                        throw new IllegalStateException("Unable to allocate geometry buffer using workaround, got gl error " + error);
                    }
                } else {
                    throw new IllegalStateException("Unable to allocate geometry buffer, got gl error " + error);
                }
            }
            String extra = ", VRAM tier " + VramBudget.tier() + ", max SSBO block " + (Capabilities.INSTANCE.ssboMaxSize/(1024*1024)) + "Mb";
            if (driverMemory != -1) {
                extra += ", driver stated " + (driverMemory/(1024*1024)) + "Mb of free memory";
            }
            Logger.info("Allocated new geometry buffer: " + buffer.size() + ", isSparse: " + buffer.isSparse() + extra);
        }
        return buffer;
    }

    public static void giveBackGeometryBuffer(GlBuffer geometryBuffer) {
        GEOMETRY_BUFFER_CACHE.add(geometryBuffer);
    }

    private static long getGeometryBufferSize() {
        long geometryCapacity = Math.min((1L<<(64-Long.numberOfLeadingZeros(Capabilities.INSTANCE.ssboMaxSize-1)))<<1, 1L<<32)-1024/*(1L<<32)-1024*/;
        if (Capabilities.INSTANCE.isIntel) {
            geometryCapacity = Math.max(geometryCapacity, 1L<<30);//intel moment, force min 1gb
        }
        if (Capabilities.INSTANCE.isNvidia && ThreadUtils.isLinux) {
            geometryCapacity = Math.min(geometryCapacity, 2000L*1024L*1024L);//nvidia linux moment, force max 2gb heap
        }


        if (!Capabilities.INSTANCE.canQueryGpuMemory) {
            long fallback = Capabilities.INSTANCE.isAmd || Capabilities.INSTANCE.isIntel
                    ? 1L * 1024L * 1024L * 1024L
                    : 2L * 1024L * 1024L * 1024L;
            geometryCapacity = Math.min(geometryCapacity, fallback);
        }

        long userBudget = VramBudget.configuredGeometryBudget();
        if (userBudget > 0) {
            //Explicit LOD memory budget, already clamped to what this GPU can address and hold (VramBudget.maxBudgetBytes)
            geometryCapacity = userBudget;
        } else {
            //AMD (memory now queryable through GL_ATI_meminfo) keeps the ~2GB it effectively had before, capped to the
            // driver's max shader storage block (VramBudget.addressableGeometryBytes)
            if (Capabilities.INSTANCE.isAmdVendor) {
                geometryCapacity = Math.min(geometryCapacity, VramBudget.addressableGeometryBytes());
            }
            geometryCapacity = Math.max(512*1024*1024, geometryCapacity);//min of 512 mb
            //Smaller cards: cap by VRAM tier so textures, Iris and the driver keep headroom
            geometryCapacity = Math.min(geometryCapacity, VramBudget.autoGeometryCap());

            //Limit to available dedicated memory if possible
            if (Capabilities.INSTANCE.canQueryGpuMemory) {
                //Keep 1.5gb (1gb on low VRAM cards, where 1.5gb would leave almost nothing) of the free VRAM for everything else
                long headroom = VramBudget.isLowVram() ? 1024L*1024L*1024L : (long)(1.5*1024*1024*1024);
                long limit = Capabilities.INSTANCE.getFreeDedicatedGpuMemory() - headroom;
                // Give a minimum of 384mb on low VRAM cards, 512mb otherwise
                limit = Math.max((VramBudget.isLowVram() ? 384L : 512L)*1024*1024, limit);

                geometryCapacity = Math.min(geometryCapacity, limit);
            }
        }
        geometryCapacity &= ~((1L<<20)-1);//Whole MB (also keeps the 8 byte quad alignment)
        //geometryCapacity = 1<<28;
        //geometryCapacity = 1<<30;//1GB test
        var override = System.getProperty("voxy.geometryBufferSizeOverrideMB", "");
        if (!override.isEmpty()) {
            geometryCapacity = Long.parseLong(override)*1024L*1024L;
        }
        return geometryCapacity;
    }
}
