//1.48.0 (H4): the extensions' fog on NeoVoxy's premultiplied LOD colour. voxyExt_fogAll is generated in front of this
// (LodShaderExtensions.fogCode).
// Fog is colour * transmittance + scattered light. On a premultiplied colour the scattered light counts by coverage
// only, and light that is there without coverage (a reflection over nothing, alpha 0) is dimmed by the transmittance.
// Dividing by alpha and multiplying again erased that light and was unstable near alpha 0.
//1.49.0: an API 7 extension gives transmittance and scattered light itself (glslFogSplit). glslFog works on a plain
// colour: fogging black gives its scattered light alone, so see-through pixels run it twice and need no division.
vec3 extensionFog(vec3 rgb, float alpha, vec3 point, inout float builtIn) {
    return voxyExt_fogAll(rgb, alpha, point, length(point), builtIn);
}
