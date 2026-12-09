package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.RenderResourceReuse;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL11C.GL_NEAREST;
import static org.lwjgl.opengl.GL11C.GL_NEAREST_MIPMAP_LINEAR;
import static org.lwjgl.opengl.GL12C.GL_TEXTURE_MAX_LOD;
import static org.lwjgl.opengl.GL12C.GL_TEXTURE_MIN_LOD;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL45.glCopyNamedBufferSubData;
import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.opengl.GL33C.glSamplerParameteri;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL45.glBindTextureUnit;

public class ModelStore {
    public static final int MODEL_SIZE = 64;
    final GlBuffer modelBuffer;
    //Layout (uint entries): [0, BiomeBlendPalette.PALETTE_CAPACITY) blend palette, then the per-model biome colour rows.
    // Grows on the render thread (ensureColourCapacity), so it must be re-read on every use, never cached.
    GlBuffer modelColourBuffer;
    //Grows by rows on the render thread (ensureAtlasRows), so it must be re-read on every use, never cached
    GlTexture textures;
    public final int blockSampler = glGenSamplers();

    public ModelStore() {
        this.modelBuffer = new GlBuffer(MODEL_SIZE * (1<<16)).name("ModelData");
        this.modelColourBuffer = new GlBuffer(4 * (1<<16)).name("ModelColour");
        this.textures = RenderResourceReuse.getOrCreateModelStoreTextureAtlas();

        //Limit the mips of the texture to match that of the terrain atlas
        int mipLvl = ((TextureAtlas) Minecraft.getInstance().getTextureManager()
                .getTexture(new ResourceLocation("minecraft", "textures/atlas/blocks.png")))
                .mipLevel;

        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_LINEAR);
        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MIN_LOD, 0);
        glSamplerParameteri(this.blockSampler, GL_TEXTURE_MAX_LOD, mipLvl);//Integer.numberOfTrailingZeros(ModelFactory.MODEL_TEXTURE_SIZE)
    }


    /**
     * Render thread only. Grows the colour buffer (next power of two) so that {@code requiredBytes} fit,
     * preserving its contents. Pending UploadStream copies are committed first because they reference the
     * old buffer object.
     */
    void ensureColourCapacity(long requiredBytes) {
        GlBuffer old = this.modelColourBuffer;
        if (requiredBytes <= old.size()) return;
        long newSize = Math.max(old.size(), 4);
        while (newSize < requiredBytes) newSize <<= 1;
        UploadStream.INSTANCE.commit();
        GlBuffer grown = new GlBuffer(newSize).name("ModelColour");
        glCopyNamedBufferSubData(old.id, grown.id, 0, 0, old.size());
        this.modelColourBuffer = grown;
        old.free();
        Logger.info("Grew LOD model colour buffer to " + (newSize / 4) + " entries");
    }

    public int getAtlasRows() {
        return this.textures.getHeight() / me.cortex.voxy.client.core.RenderResourceReuse.atlasRowHeight();
    }

    /**
     * Render thread only. Grows the model atlas (doubling, up to 256 rows) so that {@code rows} rows of models fit,
     * copying every mip level of the existing rows. Shaders derive the row count from the texture height.
     */
    void ensureAtlasRows(int rows) {
        int current = this.getAtlasRows();
        if (rows <= current) return;
        int newRows = current;
        while (newRows < rows) newRows <<= 1;
        newRows = Math.min(me.cortex.voxy.client.core.RenderResourceReuse.ATLAS_MAX_ROWS, newRows);
        GlTexture old = this.textures;
        GlTexture grown = me.cortex.voxy.client.core.RenderResourceReuse.createModelStoreTextureAtlas(newRows);
        for (int lvl = 0; lvl < old.getLevels(); lvl++) {
            int w = Math.max(1, old.getWidth() >> lvl);
            int h = Math.max(1, old.getHeight() >> lvl);
            org.lwjgl.opengl.GL43C.glCopyImageSubData(old.id, org.lwjgl.opengl.GL11C.GL_TEXTURE_2D, lvl, 0, 0, 0,
                    grown.id, org.lwjgl.opengl.GL11C.GL_TEXTURE_2D, lvl, 0, 0, 0, w, h, 1);
        }
        this.textures = grown;
        old.free();
        Logger.info("Grew LOD model atlas to " + newRows + " rows (" + (newRows * 256) + " models)");
    }

    public void free() {
        this.modelBuffer.free();
        this.modelColourBuffer.free();
        RenderResourceReuse.giveBackModelStoreTextureAtlas(this.textures);
        glDeleteSamplers(this.blockSampler);
    }


    public void bind(int modelBindingIndex, int colourBindingIndex, int textureBindingIndex) {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, modelBindingIndex, this.modelBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, colourBindingIndex, this.modelColourBuffer.id);
        glBindTextureUnit(textureBindingIndex, this.textures.id);
        glBindSampler(textureBindingIndex, this.blockSampler);
    }
}
