package me.cortex.voxy.client.core.rendering.post;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;

import java.util.function.Consumer;
import java.util.function.Function;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL15C.GL_ELEMENT_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL45C.glCreateVertexArrays;

public class FullscreenBlit {
    private static final int EMPTY_VAO = glCreateVertexArrays();

    private final Shader shader;
    public FullscreenBlit(RenderProperties properties, String fragId) {
        this(properties, fragId, b->{});
    }

    public FullscreenBlit(RenderProperties properties, String vertId, String fragId) {
        this(properties, vertId, fragId, b->{});
    }

    public <T extends Shader> FullscreenBlit(RenderProperties properties, String fragId, Consumer<Shader.Builder<T>> applyer) {
        this(properties, "voxy:post/fullscreen.vert", fragId, applyer);
    }

    public <T extends Shader> FullscreenBlit(RenderProperties properties, String vertId, String fragId, Consumer<Shader.Builder<T>> applyer) {
        this.shader = ((Shader.Builder<T>)Shader.make())
                .apply(properties::apply)
                .add(ShaderType.VERTEX, vertId)
                .add(ShaderType.FRAGMENT, fragId)
                .apply(applyer)
                .compile();
    }

    public void bind() {
        this.shader.bind();
    }

    //Explicit uniform locations the linked program kept (the compiler drops unused uniforms, and setting a dropped
    // location is GL_INVALID_OPERATION), read once
    private java.util.BitSet activeUniforms;

    /** Whether the program has an active uniform at this explicit location. */
    public boolean hasUniform(int location) {
        if (this.activeUniforms == null) {
            var active = new java.util.BitSet();
            int program = this.shader.id();
            int count = org.lwjgl.opengl.GL43C.glGetProgramInterfacei(program, org.lwjgl.opengl.GL43C.GL_UNIFORM, org.lwjgl.opengl.GL43C.GL_ACTIVE_RESOURCES);
            for (int i = 0; i < count; i++) {
                String name = org.lwjgl.opengl.GL43C.glGetProgramResourceName(program, org.lwjgl.opengl.GL43C.GL_UNIFORM, i);
                int found = org.lwjgl.opengl.GL43C.glGetProgramResourceLocation(program, org.lwjgl.opengl.GL43C.GL_UNIFORM, name);
                if (found >= 0) active.set(found);
            }
            this.activeUniforms = active;
        }
        return this.activeUniforms.get(location);
    }

    public void blit() {
        glBindVertexArray(EMPTY_VAO);
        this.shader.bind();
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE_BYTE.id());
        glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_BYTE, 0);
        glBindVertexArray(0);
    }

    public void delete() {
        this.shader.free();
    }
}
