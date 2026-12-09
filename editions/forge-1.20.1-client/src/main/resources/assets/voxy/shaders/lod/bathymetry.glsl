#ifndef BATHYMETRY_GLSL
#define BATHYMETRY_GLSL

#ifdef BATHYMETRY_DRAW_BINDING
#ifdef BATHYMETRY_DRAW_WRITE
layout(binding = BATHYMETRY_DRAW_BINDING, std430) writeonly restrict buffer BathymetryDrawBuffer {
#else
layout(binding = BATHYMETRY_DRAW_BINDING, std430) readonly restrict buffer BathymetryDrawBuffer {
#endif
    uint bathymetryDrawBase[];
};
#endif

#ifdef BATHYMETRY_SECTION_BINDING
layout(binding = BATHYMETRY_SECTION_BINDING, std430) readonly restrict buffer BathymetrySectionPtrBuffer {
    uint bathymetrySectionPtr[];
};
#endif

#ifndef BATHYMETRY_DRAW_WRITE
struct BathymetrySettings {
    float enabled;
    float intensity;
    float shallowDepth;
    float deepDepth;
    vec3 shallowTint;
    vec3 deepTint;
};

#ifndef BATHYMETRY_SETTINGS_DECL
BathymetrySettings bathymetrySettings;
#endif

float bathymetryRampFromThickness(float thickness) {
    if (thickness <= 0.0) return 0.0;
    float shallow = bathymetrySettings.shallowDepth;
    float deep = max(bathymetrySettings.deepDepth, shallow + 1.0);
    float t = (thickness - shallow) / (deep - shallow);
    if (t <= 0.0) return 0.0;
    if (t >= 1.0) return 1.0;
    return t * t * (3.0 - 2.0 * t);
}

float bathymetryChannelFactor(float ramp, float channelShallow, float channelDeep) {
    float target = channelShallow + (channelDeep - channelShallow) * ramp;
    float mixed = 1.0 + (target - 1.0) * bathymetrySettings.intensity;
    return clamp(mixed, 0.0, 1.0);
}

vec4 bathymetryTintColourRamp(vec4 colour, float ramp) {
    if (bathymetrySettings.enabled < 0.5) return colour;
    if (ramp <= 0.0) return colour;
    vec3 shallow = bathymetrySettings.shallowTint;
    vec3 deep = bathymetrySettings.deepTint;
    colour.r *= bathymetryChannelFactor(ramp, shallow.r, deep.r);
    colour.g *= bathymetryChannelFactor(ramp, shallow.g, deep.g);
    colour.b *= bathymetryChannelFactor(ramp, shallow.b, deep.b);
    return colour;
}

#ifdef BATHYMETRY_POOL_BINDING
layout(binding = BATHYMETRY_POOL_BINDING, std430) readonly restrict buffer BathymetryRampPool {
    uint bathymetryRampPacked[];
};

//33x33 corner grid of water thickness in quarter blocks (see LodWaterColumnSampler)
float bathymetryLoadThickness(uint poolByteOffset, ivec2 corner) {
    uint byteIndex = poolByteOffset + uint(corner.x + corner.y * 33);
    //Not "packed": that is a reserved word in GLSL, and NVIDIA's compiler rejects it (every LOD program failed there)
    uint packedBytes = bathymetryRampPacked[byteIndex >> 2u];
    return float((packedBytes >> ((byteIndex & 3u) * 8u)) & 0xFFu) * 0.25;
}

//Like Bathymetry: ramp at each corner, interpolated across the cell (vanilla interpolates vertex colours)
float bathymetrySampleRamp(uint poolByteOffset, vec2 localXZ) {
    if (poolByteOffset == 0u) return 0.0;
    vec2 p = clamp(localXZ, vec2(0.0), vec2(32.0));
    ivec2 c0 = ivec2(min(floor(p), vec2(31.0)));
    vec2 f = p - vec2(c0);
    float r00 = bathymetryRampFromThickness(bathymetryLoadThickness(poolByteOffset, c0));
    float r10 = bathymetryRampFromThickness(bathymetryLoadThickness(poolByteOffset, c0 + ivec2(1, 0)));
    float r01 = bathymetryRampFromThickness(bathymetryLoadThickness(poolByteOffset, c0 + ivec2(0, 1)));
    float r11 = bathymetryRampFromThickness(bathymetryLoadThickness(poolByteOffset, c0 + ivec2(1, 1)));
    return mix(mix(r00, r10, f.x), mix(r01, r11, f.x), f.y);
}
#endif
#endif

#endif
