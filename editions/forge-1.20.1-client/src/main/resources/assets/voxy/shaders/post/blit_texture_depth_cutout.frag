#version 450 core

layout(binding = 0) uniform sampler2D depthTex;
layout(location = 1) uniform mat4 invProjMat;
layout(location = 2) uniform mat4 projMat;
layout(location = 10) uniform int clipZeroToOne;
layout(location = 11) uniform float lodDepthBias;

#ifdef EMIT_COLOUR
layout(binding = 3) uniform sampler2D colourTex;
#ifdef USE_ENV_FOG
layout(location = 4) uniform vec2 fogParams;
layout(location = 5) uniform vec4 fogColour;
layout(location = 6) uniform int fogShape;
layout(location = 7) uniform float fogIntensity;
layout(location = 8) uniform float fogDensity;
layout(location = 9) uniform int linearFog;
//1.46.0: vanilla's own fog (required or closed in): true distance; otherwise NeoVoxy's optional fog at twice it
layout(location = 23) uniform int exactFog;
//1.48.0: NeoVoxy's optional fog while another mod's closed-in fog is being released: start, end, intensity, density
layout(location = 24) uniform vec4 fadingFog;
#endif
#endif

#import <voxy:util/depthutils.glsl>
#import <voxy:util/fog.glsl>

#if defined(EMIT_COLOUR) && defined(USE_ENV_FOG) && defined(VOXY_EXT_FOG)
//@VOXY_EXT_FOG
#import <voxy:post/ext_fog.glsl>
#else
#undef VOXY_EXT_FOG
#endif

out vec4 colour;
in vec2 UV;

//Window depth <-> NDC z for the current GL clip mode. 1.20.1 never enables glClipControl, so both the Voxy and the
// vanilla depth are 0.5*ndc+0.5 (USE_ZERO_ONE_DEPTH only describes the shape of the Voxy projection matrix)
float windowToNdcDepth(float depth) {
    return clipZeroToOne != 0 ? depth : depth * 2.0f - 1.0f;
}

float ndcToWindowDepth(float ndcDepth) {
    return clipZeroToOne != 0 ? ndcDepth : ndcDepth * 0.5f + 0.5f;
}

vec3 rev3dExact(vec2 uv, float depth) {
    vec4 view = invProjMat * vec4(uv * 2.0f - 1.0f, windowToNdcDepth(depth), 1.0f);
    return view.xyz/view.w;
}

float projDepth(vec3 pos) {
    vec4 view = projMat * vec4(pos, 1);
    return view.z/view.w;
}

void main() {
    float depth = texture(depthTex, UV.xy).r;
    if (depth == 0.0f || depth == 1.0f) {
        discard;
    }

    //Exact reprojection into the vanilla depth buffer (the old one only roughly cancelled two convention errors and put
    // LOD surfaces a few blocks too far for the vanilla depth test at the render distance)
    vec3 point = rev3dExact(UV.xy, depth);
    vec3 extPoint = point;
    if (lodDepthBias > 0.0f) {
        //Circular handoff: LOD surfaces sit a hair in front of the vanilla surface they replace, so vanilla water drawn
        // later is rejected wherever the LOD drew its own water (and still drawn over LOD terrain where it did not)
        float pointDistance = max(length(point), 1.0f);
        point *= max(1.0f - (lodDepthBias + 0.002f * pointDistance) / pointDistance, 0.0f);
    }
    depth = ndcToWindowDepth(projDepth(point));
    //TODO: HERE make an option/define to emit the output depth as something other then the input (i.e. if voxy is reverse z and vanilla isnt, transform and emit as not reverrse z)
    depth = REDUCTION2(FAR+CLOSER_SIGN*(2.0f/((1<<24)-1)), depth);

    depth = gl_DepthRange.diff * depth + gl_DepthRange.near;//TODO: dont think this is right at all so should fix this

    gl_FragDepth = depth;

    #ifdef EMIT_COLOUR
    colour = texture(colourTex, UV.xy);
    //1.48.0 (H4): light over nothing (rgb at alpha 0, a shaded water's reflection) is colour too, as in lodHasColour of
    // composite_common.glsl
    if (colour.a == 0.0 && max(colour.r, max(colour.g, colour.b)) == 0.0) {
        discard;
    }
    #ifdef USE_ENV_FOG
    float builtIn = 1.0;
    #ifdef VOXY_EXT_FOG
    colour.rgb = extensionFog(colour.rgb, colour.a, extPoint, builtIn);//API 4, on the exact LOD point
    #endif
    //Vanilla's own fog (linearFog 1: required, or closed in by another mod, 1.46.1) always applies; extensions only scale
    // the optional fog
    float intensity = linearFog != 0 ? fogIntensity : fogIntensity * clamp(builtIn, 0.0, 1.0);
    if (intensity > 0.0){
        //1.46.0: the exact point. NeoVoxy's optional fog keeps its legacy distance, which was the pre-1.40.3 reconstruction
        // (window depth read as zero-to-one NDC): exactly twice the true distance on 1.20.1, so its look is unchanged.
        // Vanilla's own fog (exactFog) now uses the true distance, like the vanilla terrain next to the LODs
        float dist = getFragDistance(fogShape, extPoint);
        if (fadingFog.z > 0.0) {
            float fading = fogAmount(dist * 2.0, fadingFog.xy, fadingFog.w, false) * fadingFog.z * clamp(builtIn, 0.0, 1.0);
            colour.rgb = mix(colour.rgb, fogColour.rgb * colour.a, clamp(fading, 0.0, 1.0));
        }
        float fogLerp = fogAmount(exactFog == 0 ? dist * 2.0 : dist, fogParams, fogDensity, linearFog != 0);
        //The LOD colour is premultiplied (translucents blended over a 0 clear) and composited that way: fog it so too
        colour.rgb = mix(colour.rgb, fogColour.rgb * colour.a, clamp(fogLerp * intensity, 0.0, 1.0));
    }
    #endif
    #else
    colour = vec4(0);
    #endif

}
