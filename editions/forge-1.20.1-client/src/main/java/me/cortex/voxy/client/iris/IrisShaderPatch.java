package me.cortex.voxy.client.iris;

import com.google.gson.*;
import com.google.gson.annotations.JsonAdapter;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import me.cortex.voxy.common.Logger;
import org.lwjgl.opengl.ARBDrawBuffersBlend;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntSupplier;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL33.*;

/** 1.20.1 Forge 的 Iris 扩展补丁解析器。 */
public class IrisShaderPatch {
    public static final int VERSION = ((IntSupplier) () -> 1).getAsInt();
    public static final int SHADER_DEFINE_VERSION = 2;
    /** The files a pack may ship for NeoVoxy, in its shaders folder, a dimension folder or program/. */
    public static final List<String> PATCH_SOURCE_NAMES = List.of("voxy.json", "voxy_opaque.glsl", "voxy_translucent.glsl", "voxy_taa.glsl");
    public static volatile boolean CURRENT_PACK_HAS_PATCH;
    private static final ThreadLocal<Set<String>> UNIFORMS_BEING_BUILT = new ThreadLocal<>();


    private static final class SSBODeserializer implements JsonDeserializer<Int2ObjectOpenHashMap<String>> {
        @Override
        public Int2ObjectOpenHashMap<String> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            Int2ObjectOpenHashMap<String> ret = new Int2ObjectOpenHashMap<>();
            if (json==null) return null;
            try {
                for (var entry : json.getAsJsonObject().entrySet()) {
                    ret.put(Integer.parseInt(entry.getKey()), entry.getValue().getAsString());
                }
            } catch (Exception e) {
                Logger.error(e);
            }
            return ret;
        }
    }
    private static final class SamplerDeserializer implements JsonDeserializer<Object2ObjectLinkedOpenHashMap<String, String>> {
        @Override
        public Object2ObjectLinkedOpenHashMap<String, String> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            Object2ObjectLinkedOpenHashMap<String, String> ret = new Object2ObjectLinkedOpenHashMap<>();
            if (json==null) return null;
            try {
                if (json.isJsonArray()) {
                    for (var entry : json.getAsJsonArray()) {
                        var name = entry.getAsString();
                        var type = "sampler2D";
                        if (name.matches("shadowtex")) {
                            type = "sampler2DShadow";
                        }
                        ret.put(name, type);
                    }
                } else {
                    for (var entry : json.getAsJsonObject().entrySet()) {
                        String type = "sampler2D";
                        if (entry.getValue().isJsonNull()) {
                            if (entry.getKey().matches("shadowtex")) {
                                type = "sampler2DShadow";
                            }
                        } else {
                            type = entry.getValue().getAsString();
                        }
                        ret.put(entry.getKey(), type);
                    }
                }
            } catch (Exception e) {
                Logger.error(e);
            }
            return ret;
        }
    }

    public record BlendState(int buffer, boolean off, int sRGB, int dRGB, int sA, int dA) {
        public static BlendState ALL_OFF = new BlendState(-1, true, 0,0,0,0);
    }


    private static final class BlendStateDeserializer implements JsonDeserializer<Int2ObjectMap<BlendState>> {
        private static int parseType(String type) {
            type = type.toUpperCase();
            if (!type.startsWith("GL_")) {
                type = "GL_"+type;
            }
            return switch (type) {
                case "GL_ZERO" -> GL_ZERO;
                case "GL_ONE" -> GL_ONE;
                case "GL_SRC_COLOR" -> GL_SRC_COLOR;
                case "GL_ONE_MINUS_SRC_COLOR" -> GL_ONE_MINUS_SRC_COLOR;
                case "GL_SRC_ALPHA" -> GL_SRC_ALPHA;
                case "GL_ONE_MINUS_SRC_ALPHA" -> GL_ONE_MINUS_SRC_ALPHA;
                case "GL_DST_ALPHA" -> GL_DST_ALPHA;
                case "GL_ONE_MINUS_DST_ALPHA" -> GL_ONE_MINUS_DST_ALPHA;
                case "GL_DST_COLOR" -> GL_DST_COLOR;
                case "GL_ONE_MINUS_DST_COLOR" -> GL_ONE_MINUS_DST_COLOR;
                case "GL_SRC_ALPHA_SATURATE" -> GL_SRC_ALPHA_SATURATE;
                case "GL_SRC1_COLOR" -> GL_SRC1_COLOR;
                case "GL_ONE_MINUS_SRC1_COLOR" -> GL_ONE_MINUS_SRC1_COLOR;
                case "GL_SRC1_ALPHA" -> GL_SRC1_ALPHA;//1.47.5: was missing (the other three dual-source factors were there)
                case "GL_ONE_MINUS_SRC1_ALPHA" -> GL_ONE_MINUS_SRC1_ALPHA;
                default -> {
                    Logger.error("Unknown blend option " + type);
                    yield -1;
                }
            };
        }
        @Override
        public Int2ObjectMap<BlendState> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            if (json==null) return null;
            Int2ObjectMap<BlendState> ret = new Int2ObjectOpenHashMap<>();
            try {
                if (json.isJsonPrimitive()) {
                    if (json.getAsString().equalsIgnoreCase("off")) {
                        ret.put(-1, BlendState.ALL_OFF);
                        return ret;
                    }
                } else if (json.isJsonObject()) {
                    for (var entry : json.getAsJsonObject().entrySet()) {
                        int buffer = Integer.parseInt(entry.getKey());
                        BlendState state = null;
                        var val = entry.getValue();
                        List<String> bs = null;
                        if (val.isJsonArray()) {
                            bs = val.getAsJsonArray().asList().stream().map(JsonElement::getAsString).toList();
                        } else if (val.isJsonPrimitive()) {
                            var str = val.getAsString();
                            if (str.equalsIgnoreCase("off")) {
                                state = new BlendState(buffer, true, 0,0,0,0);
                            } else {
                                var parts = str.split(" ");
                                if (parts.length < 4) {
                                    state = new BlendState(buffer, true, -1, -1, -1, -1);
                                } else {
                                    bs = List.of(parts);
                                }
                            }
                        } else {
                            Logger.error("Unknown blend state "+val);
                            state = null;
                        }
                        if (bs != null) {
                            if (bs.size() < 4) {//1.47.5: v[3] threw on a short array; treated like a short string
                                state = new BlendState(buffer, true, -1, -1, -1, -1);
                            } else {
                                int[] v = bs.stream().mapToInt(BlendStateDeserializer::parseType).toArray();
                                state = new BlendState(buffer, false, v[0], v[1], v[2], v[3]);
                            }
                        }
                        if (state != null) {//1.47.5: a null entry made checkValid throw (state.buffer)
                            ret.put(buffer, state);
                        }
                    }
                    return ret;
                }
            } catch (Exception e) {
                Logger.error(e);
            }
            Logger.error("Failed to parse blend state: " + json);
            return ret;
        }
    }

    private static class PatchGson {
        public int version;//TODO maybe replace with semver?
        public int[] opaqueDrawBuffers;
        public int[] translucentDrawBuffers;
        public String[] uniforms;
        @JsonAdapter(SamplerDeserializer.class)
        public Object2ObjectLinkedOpenHashMap<String, String> samplers;
        public String opaquePatchData;
        public String translucentPatchData;
        @JsonAdapter(SSBODeserializer.class)
        public Int2ObjectOpenHashMap<String> ssbos;
        @JsonAdapter(BlendStateDeserializer.class)
        public Int2ObjectOpenHashMap<BlendState> blending;
        public String taaOffset;
        public boolean excludeLodsFromVanillaDepth;
        public float[] renderScale;
        public Boolean useViewportDims;
        public boolean skipShaderDepthHackFix;
        //public boolean deferTranslucentRendering;
        public String checkValid() {
            if (this.blending != null && this.translucentDrawBuffers != null) {//1.47.5: null read .length below
                int i = 0;
                for (BlendState state : this.blending.values()) {
                    if (state.buffer != -1 && (state.buffer<0||this.translucentDrawBuffers.length<=state.buffer)) {
                        if (state.buffer<0) {
                            return "Blending buffer is <0 at index: " + i;
                        } else {
                            return "Blending buffer index out of bounds at "+i+" was "+state.buffer+" maximum is " +(this.translucentDrawBuffers.length-1);
                        }
                    }
                    i++;
                }
            }
            if (this.opaquePatchData == null) {
                return "Opaque patch data is null";
            }
            if (this.uniforms == null) {
                return "Uniforms are null";
            }
            if (this.opaqueDrawBuffers == null) {
                return "Opaque draw buffers are null";
            }
            if (this.translucentDrawBuffers == null) {
                return "Translucent draw buffers are null";
            }
            return null;
        }
    }



    private final PatchGson patchData;
    private final Int2ObjectMap<String> ssbos;
    private IrisShaderPatch(PatchGson patchData) {
        this.patchData = patchData;

        if (patchData.ssbos == null) {
            this.ssbos = new Int2ObjectOpenHashMap<>();
        } else {
            this.ssbos = patchData.ssbos;
        }
    }

    public boolean useViewportDims() {
        // Missing voxy.json fields match upstream (false). Photon relies on this
        // so the depth copy uses the live viewport instead of the window size.
        return Boolean.TRUE.equals(this.patchData.useViewportDims);
    }

    public static boolean impersonateDistantHorizons() {
        return me.cortex.voxy.client.config.VoxyConfig.CONFIG.impersonateDistantHorizons;
    }

    /**
     * @param read reads a source file of the program set by its path relative to the program set's directory
     *             ({@code voxy.json}, {@code program/voxy.json}), or returns null when the pack has no such file
     */
    public static void detectPackPatch(Function<String, String> read) {
        detectPackPatch(read, false);
    }

    public static void detectPackPatch(Function<String, String> read, boolean confirmed) {
        String data = read.apply("voxy.json");
        if (data == null) {
            data = read.apply("program/voxy.json");
        }
        boolean found = data != null && !data.isBlank();
        if (found) {
            CURRENT_PACK_HAS_PATCH = true;
            ShaderCompatStatus.setPatched();
            return;
        }
        if (!confirmed) {
            // Early ProgramSet probe can miss voxy.json. Assume patched until makePatch confirms.
            CURRENT_PACK_HAS_PATCH = true;
            return;
        }
        CURRENT_PACK_HAS_PATCH = false;
        if (impersonateDistantHorizons()) {
            ShaderCompatStatus.setDhImpersonation();
        } else {
            ShaderCompatStatus.setUnpatchedFallback();
        }
    }

    public boolean skipShaderDepthHackFix() { return this.patchData.skipShaderDepthHackFix; }
    public Int2ObjectMap<String> getSSBOs() {
        return new Int2ObjectLinkedOpenHashMap<>(this.ssbos);
    }
    public String getPatchOpaqueSource() {
        return this.patchData.opaquePatchData;
    }
    public String getPatchTranslucentSource() {
        return this.patchData.translucentPatchData;
    }
    public String getTAAShift() {
        return this.patchData.taaOffset;// == null?"{return vec2(0.0);}":this.patchData.taaOffset;
    }

    /** Supplied by VoxyUniforms.addUniforms while impersonating Distant Horizons. */
    private static final String[] DH_UNIFORMS = {"dhNearPlane", "dhFarPlane", "dhRenderDistance", "dhProjection",
            "dhProjectionInverse", "dhPreviousProjection"};
    private String[] dhUniformList;

    /**
     * The uniforms the LOD programs get in their uniform block: the patch's own list, plus (1.47.7) while impersonating
     * Distant Horizons the dh* uniforms its code uses but neither lists nor declares. DISTANT_HORIZONS is defined then,
     * so a pack's DH branches compile into the LOD patch (Solas 3.7's raytracer.glsl reads dhProjectionInverse), and
     * they failed with "undefined variable" while dhDepthTex1 was already supplied.
     */
    public String[] getUniformList() {
        if (!impersonateDistantHorizons()) {
            return this.patchData.uniforms;
        }
        if (this.dhUniformList == null) {
            this.dhUniformList = withDhUniforms(this.patchData.uniforms, this.patchData.opaquePatchData,
                    this.patchData.translucentPatchData);
        }
        return this.dhUniformList;
    }

    static String[] withDhUniforms(String[] listed, String... sources) {
        List<String> out = new ArrayList<>(List.of(listed));
        for (String name : DH_UNIFORMS) {
            if (out.contains(name)) continue;
            var used = java.util.regex.Pattern.compile("\\b" + name + "\\b");
            var declared = java.util.regex.Pattern.compile("\\buniform\\s+\\w+\\s+" + name + "\\s*[;\\[]");
            boolean isUsed = false;
            boolean isDeclared = false;
            for (String src : sources) {
                if (src == null) continue;
                isUsed |= used.matcher(src).find();
                isDeclared |= declared.matcher(src).find();
            }
            if (isUsed && !isDeclared) out.add(name);
        }
        return out.size() == listed.length ? listed : out.toArray(new String[0]);
    }

    public static void beginUniformRetention(IrisShaderPatch patch) {
        if (patch == null) {
            UNIFORMS_BEING_BUILT.remove();
            return;
        }
        UNIFORMS_BEING_BUILT.set(Collections.unmodifiableSet(new HashSet<>(List.of(patch.getUniformList()))));
    }

    public static Set<String> uniformsBeingBuilt() {
        Set<String> uniforms = UNIFORMS_BEING_BUILT.get();
        return uniforms == null ? Collections.emptySet() : uniforms;
    }

    public static void endUniformRetention() {
        UNIFORMS_BEING_BUILT.remove();
    }
    public Object2ObjectLinkedOpenHashMap<String, String> getSamplerSet() {
        return this.patchData.samplers;
    }


    public int[] getOpqaueTargets() {
        return this.patchData.opaqueDrawBuffers;
    }

    public int[] getTranslucentTargets() {
        return this.patchData.translucentDrawBuffers;
    }

    public boolean emitToVanillaDepth() {
        return !this.patchData.excludeLodsFromVanillaDepth;
    }

    public float[] getRenderScale() {
        if (this.patchData.renderScale == null || this.patchData.renderScale.length==0) {
            return new float[]{1,1};
        }
        if (this.patchData.renderScale.length == 1) {
            return new float[]{this.patchData.renderScale[0],this.patchData.renderScale[0]};
        }
        return new float[]{Math.max(0.01f,this.patchData.renderScale[0]),Math.max(0.01f,this.patchData.renderScale[1])};
    }

    public boolean deferedTranslucentRendering() {
        return false;//this.patchData.deferTranslucentRendering;
    }

    /** Per-draw-buffer blend state, for callers that must not issue raw GL (the Visus path routes it through its GL scope). */
    public interface IndexedBlend {
        void enable(int buffer);

        void disable(int buffer);

        void funcSeparate(int buffer, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha);
    }

    public Runnable createBlendSetup() {
        return this.createBlendSetup(null);
    }

    /** @param indexed receives the per-buffer blend calls; null issues them as raw GL, as plain Oculus always did */
    public Runnable createBlendSetup(IndexedBlend indexed) {
        if (this.patchData.blending == null || this.patchData.blending.isEmpty()) {
            return ()->{};//No blending change
        }
        return ()->{
            final var BS = this.patchData.blending;
            //Set inital state
            var init = BS.getOrDefault(-1, null);
            if (init != null) {
                if (init.off) {
                    glDisable(GL_BLEND);
                } else {
                    glEnable(GL_BLEND);
                    glBlendFuncSeparate(init.sRGB, init.dRGB, init.sA, init.dA);
                }
            }
            for (var entry:BS.int2ObjectEntrySet()) {
                if (entry.getIntKey() == -1) continue;
                final var s = entry.getValue();
                if (indexed != null) {
                    if (s.off) {
                        indexed.disable(s.buffer);
                    } else {
                        indexed.enable(s.buffer);
                        indexed.funcSeparate(s.buffer, s.sRGB, s.dRGB, s.sA, s.dA);
                    }
                } else if (s.off) {
                    glDisablei(GL_BLEND, s.buffer);
                } else {
                    glEnablei(GL_BLEND, s.buffer);
                    //_sigh_ thanks nvidia
                    ARBDrawBuffersBlend.glBlendFuncSeparateiARB(s.buffer, s.sRGB, s.dRGB, s.sA, s.dA);
                }
            }
        };
    }

    private static final Gson GSON = new GsonBuilder()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
            .setLenient()
            .create();

    /**
     * @param read reads a source file of the program set by its path relative to the program set's directory, or returns
     *             null when the pack has no such file
     */
    public static IrisShaderPatch makePatch(Function<String, String> read) {
        String patchDirectory = "";
        String voxyPatchData = read.apply("voxy.json");
        if (voxyPatchData == null) {
            // Newer packs commonly keep auxiliary programs below shaders/program.
            // Oculus 1.20.1 does not redirect this lookup for Voxy itself.
            patchDirectory = "program/";
            voxyPatchData = read.apply("program/voxy.json");
            if (voxyPatchData != null) {
                Logger.info("Using Voxy shader patch from the program directory");
            }
        }
        if (voxyPatchData == null) {//No voxy patch data in shaderpack
            detectPackPatch(read, true);
            Logger.warn("Shader pack has no voxy.json; LODs use "
                    + (impersonateDistantHorizons() ? "DH impersonation and" : "")
                    + " the unpatched post-composite fallback. Complementary / Fantasy / Lumina need a voxy.json for full gbuffer support.");
            return null;
        }

        //A more graceful exit on blank string
        if (voxyPatchData.isBlank()) {
            detectPackPatch(read, true);
            return null;
        }
        CURRENT_PACK_HAS_PATCH = true;

        //Escape things
        voxyPatchData = voxyPatchData.replace("\\", "\\\\");

        PatchGson patchData = null;
        try {
            //TODO: basicly find any "commented out" quotation marks and escape them (if the line, when stripped starts with a // or /* then escape all quotation marks in that line)
            {
                StringBuilder builder = new StringBuilder(voxyPatchData.length());
                //Rebuild the patch, replacing commented out " with \"
                for (var line : voxyPatchData.split("\n")) {
                    int idx = line.indexOf("//");
                    if (idx != -1) {
                        builder.append(line, 0, idx);
                        builder.append(line.substring(idx).replace("\"","\\\""));
                    } else {
                        builder.append(line);
                    }
                    builder.append("\n");
                }
                voxyPatchData = builder.toString();
            }

            //Stupid chunk fade in patch (should probably just breaks
            voxyPatchData = voxyPatchData.replaceAll("void _cfi_ignoreMarker\\(\\) \\{\\}", "");

            patchData = GSON.fromJson(voxyPatchData, PatchGson.class);
            if (patchData == null) {
                throw new IllegalStateException("Voxy patch json returned null, this is most likely due to malformed json file");
            }

            {//Inject data from the auxilery files if they are present
                var opaque = read.apply(patchDirectory + "voxy_opaque.glsl");
                if (opaque != null) {
                    Logger.info("External opaque shader patch applied");
                    patchData.opaquePatchData = opaque;
                }
                var translucent = read.apply(patchDirectory + "voxy_translucent.glsl");
                if (translucent != null) {
                    Logger.info("External translucent shader patch applied");
                    patchData.translucentPatchData = translucent;
                }
                //This might be ok? not.. sure if is nice or not
                var taa = read.apply(patchDirectory + "voxy_taa.glsl");
                if (taa != null) {
                    Logger.info("External taa shader patch applied");
                    patchData.taaOffset = taa;
                }
            }

            var invalidPatchDataReason = patchData.checkValid();
            if (invalidPatchDataReason!=null) {
                throw new IllegalStateException("voxy json patch not valid: " + invalidPatchDataReason);
            }
        } catch (Exception e) {
            patchData = null;
            Logger.error("Failed to parse patch data gson, dumping json",e);
            try {
                //1.47.5: into logs/ beside the game log, not the working directory
                Files.createDirectories(Path.of("logs"));
                Files.writeString(Path.of("logs", "voxy-patch-dump.json"), voxyPatchData);
            } catch (IOException j) {
                Logger.error("Failed to dump voxy patch json", j);
            }
            throw new ShaderLoadError("Failed to parse patch data gson, dumping json",e);
        }
        if (patchData == null) {
            return null;
        }
        if (patchData.version != VERSION) {
            Logger.error("Shader has voxy patch data, but patch version is incorrect. expected " + VERSION + " got "+patchData.version);
            throw new ShaderLoadError("Shader version mismatch expected " + VERSION + " got "+patchData.version);
        }
        return new IrisShaderPatch(patchData);
    }
}
