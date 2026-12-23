//1.48.0 (H4): an extension's fog (voxyExt_fog, which works on a plain colour) on NeoVoxy's premultiplied LOD colour.
// Fog is colour * transmittance + scattered light. On a premultiplied colour the scattered light counts by coverage
// only, and light that is there without coverage (a reflection over nothing, alpha 0) is dimmed by the transmittance.
// Dividing by alpha and multiplying again erased that light and was unstable near alpha 0. Fogging black gives the
// scattered light alone, so see-through pixels run the fog twice and need no division.
vec3 extensionFog(vec3 rgb, float alpha, vec3 point, inout float builtIn) {
    float dist = length(point);
    vec3 fogged = rgb;
    voxyExt_fog(fogged, point, dist, builtIn);
    if (alpha < 0.999) {
        vec3 scattered = vec3(0.0);
        float ignored = 1.0;
        voxyExt_fog(scattered, point, dist, ignored);
        fogged = max(fogged - scattered * (1.0 - alpha), vec3(0.0));
    }
    return fogged;
}
