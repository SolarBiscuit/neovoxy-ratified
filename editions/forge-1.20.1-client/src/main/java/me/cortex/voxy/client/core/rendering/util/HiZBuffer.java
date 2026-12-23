package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlFramebuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;

import static org.lwjgl.opengl.ARBDirectStateAccess.*;
import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL33.glGenSamplers;
import static org.lwjgl.opengl.GL33C.glDeleteSamplers;
import static org.lwjgl.opengl.GL33C.glSamplerParameteri;
import static org.lwjgl.opengl.GL45C.glTextureBarrier;

public class HiZBuffer {
    private final Shader hiz;
    //1.48.0 (M4): one framebuffer per level. One that changed its attachment between draws was validated again each time
    private GlFramebuffer[] levelFbs = new GlFramebuffer[0];
    private final int sampler = glGenSamplers();
    private final int type;
    private GlTexture texture;
    private int levels;
    private int width;//Level 0 size: half the source, see buildMipChain
    private int height;
    private int srcWidth;
    private int srcHeight;
    private final RenderProperties properties;

    public HiZBuffer(RenderProperties properties) {
        this(properties, GL_DEPTH24_STENCIL8);
    }
    public HiZBuffer(RenderProperties properties, int type) {
        this.type = type;
        this.hiz = Shader.make()
                .apply(properties::apply)
                .add(ShaderType.VERTEX, "voxy:hiz/blit.vsh")
                .add(ShaderType.FRAGMENT, "voxy:hiz/blit.fsh")
                .define("EXPLICIT_LEVEL")
                .compile()
                .name("HiZ Builder");
        this.properties = properties;
    }

    private void alloc(int width, int height) {
        this.levels = Math.max(1, (int)Math.ceil(Math.log(Math.max(width, height))/Math.log(2)));
        //We dont care about e.g. 1x1 size texture since you dont get meshlets that big to cover such a large area
        //this.levels -= 1;//Arbitrary size, shinks the max level by alot and saves a significant amount of processing time
        // (could probably increase it to be defined by a max meshlet coverage computation thing)

        //GL_DEPTH_COMPONENT32F //Cant use this as it does not match the depth format of the provided depth buffer
        this.texture = new GlTexture().store(this.type, this.levels, width, height).name("HiZ");
        glTextureParameteri(this.texture.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
        glTextureParameteri(this.texture.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTextureParameteri(this.texture.id, GL_TEXTURE_COMPARE_MODE, GL_NONE);
        glTextureParameteri(this.texture.id, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTextureParameteri(this.texture.id, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        glSamplerParameteri(this.sampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST_MIPMAP_NEAREST);
        glSamplerParameteri(this.sampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(this.sampler, GL_TEXTURE_COMPARE_MODE, GL_NONE);
        glSamplerParameteri(this.sampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glSamplerParameteri(this.sampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        this.width  = width;
        this.height = height;

        this.levelFbs = new GlFramebuffer[this.levels];
        for (int i = 0; i < this.levels; i++) {
            this.levelFbs[i] = new GlFramebuffer().name("HiZ level " + i);
            glNamedFramebufferDrawBuffer(this.levelFbs[i].id, GL_NONE);
            this.levelFbs[i].bind(GL_DEPTH_ATTACHMENT, this.texture, i);
        }
        this.levelFbs[0].verify();
    }

    private void freeTexture() {
        for (var fb : this.levelFbs) {
            if (fb != null) fb.free();
        }
        this.levelFbs = new GlFramebuffer[0];
        if (this.texture != null) {
            this.texture.free();
            this.texture = null;
        }
    }

    /** Leaves {@code restoreFb} bound (the pipeline's LOD framebuffer; the raster occlusion test draws into it next). */
    public void buildMipChain(int srcDepthTex, int width, int height, int restoreFb) {
        //Level 0 is exactly half the source (1.45.1), not the next lower power of two: with a non-2:1 ratio a texel's
        // footprint can span 3 source texels and a 2x2 reduction misses some, so geometry slivers were culled.
        // hiz/blit.fsh makes every level an exact 2:1 reduction, odd sizes included.
        if (this.texture == null || this.srcWidth != width || this.srcHeight != height) {
            this.freeTexture();
            this.srcWidth = width;
            this.srcHeight = height;
            this.alloc(Math.max(1, width>>1), Math.max(1, height>>1));
        }
        glBindVertexArray(GlVertexArray.STATIC_VAO);
        this.hiz.bind();

        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);


        glBindTextureUnit(0, srcDepthTex);
        glBindSampler(0, this.sampler);
        glUniform1i(0, 0);
        //Each level reads the previous one with texelFetch at an explicit level: no base/max level changes (two texture
        // state changes per level made the driver revalidate the texture every draw)
        glUniform1i(1, -1);
        glUniform2i(2, width, height);
        int cw = this.width;
        int ch = this.height;
        for (int i = 0; i < this.levels; i++) {
            glBindFramebuffer(GL_FRAMEBUFFER, this.levelFbs[i].id);
            glViewport(0, 0, cw, ch); cw = Math.max(cw/2, 1); ch = Math.max(ch/2, 1);
            glDrawArrays(GL_TRIANGLE_FAN, 0, 4);
            //The next level reads this one while the same texture is attached. (glMemoryBarrier is for shader image and
            // buffer writes; there are none here)
            glTextureBarrier();
            if (i==0) {
                glBindTextureUnit(0, this.texture.id);
            }
            glUniform1i(1, i);
        }

        glDepthFunc(this.properties.closerEqualDepthCompare());
        glDisable(GL_DEPTH_TEST);
        glBindFramebuffer(GL_FRAMEBUFFER, restoreFb);
        glViewport(0, 0, width, height);
        glBindVertexArray(0);
    }

    public void free() {
        this.freeTexture();
        glDeleteSamplers(this.sampler);
        this.hiz.free();
    }

    public int getHizTextureId() {
        return this.texture.id;
    }

    /** The source (scene depth) size: screenspace.glsl derives each level's texel footprint from it. */
    public int getPackedLevels() {
        return (this.srcWidth<<16)|this.srcHeight;
    }
}
