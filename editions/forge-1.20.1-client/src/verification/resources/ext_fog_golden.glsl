// ---- LOD shader extension fog ----
layout(location = 40) uniform vec4 voxyExt_fogData[8];
void voxyExt_fog0(inout vec3 colour, vec3 position, float dist, inout float builtIn) {
    {// old
colour = mix(colour, voxyExt_fogData[0].rgb, clamp(dist * voxyExt_fogData[0].w, 0.0, 1.0)); builtIn *= 0.5;
    }
}
void voxyExt_fog2(vec3 position, float dist, inout vec3 transmittance, inout vec3 scattered, inout float builtIn) {
    {// new
float a = clamp(position.y * voxyExt_fogData[4].w, 0.0, 1.0); transmittance = vec3(1.0 - a); scattered = voxyExt_fogData[4].rgb * a; builtIn = 0.0;
    }
}
void voxyExt_fog3(inout vec3 colour, vec3 position, float dist, inout float builtIn) {
    {// old2
colour = mix(colour, voxyExt_fogData[0].rgb, clamp(dist * voxyExt_fogData[0].w, 0.0, 1.0)); builtIn *= 0.5;
    }
}
vec3 voxyExt_fogAll(vec3 rgb, float alpha, vec3 position, float dist, inout float builtIn) {
    {
        float before = builtIn;
        voxyExt_fog0(rgb, position, dist, builtIn);
        if (alpha < 0.999) {
            vec3 scattered = vec3(0.0);
            voxyExt_fog0(scattered, position, dist, before);
            rgb = max(rgb - scattered * (1.0 - alpha), vec3(0.0));
        }
    }
    {
        vec3 transmittance = vec3(1.0);
        vec3 scattered = vec3(0.0);
        voxyExt_fog2(position, dist, transmittance, scattered, builtIn);
        rgb = max(rgb * transmittance + scattered * alpha, vec3(0.0));
    }
    {
        float before = builtIn;
        voxyExt_fog3(rgb, position, dist, builtIn);
        if (alpha < 0.999) {
            vec3 scattered = vec3(0.0);
            voxyExt_fog3(scattered, position, dist, before);
            rgb = max(rgb - scattered * (1.0 - alpha), vec3(0.0));
        }
    }
    return rgb;
}
// ---- /LOD shader extension fog ----
