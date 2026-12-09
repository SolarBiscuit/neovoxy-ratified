//Vanilla -> LOD transition band (1.46.0), shared by the stencil/depth setup, the LOD terrain shaders and the composites.
#ifndef VOXY_BAND_GLSL
#define VOXY_BAND_GLSL

//Distance metric of the band: Sodium/Embeddium's section distance test (vanilla's cylindrical fog shape), so the band
// follows where vanilla terrain actually ends. A 3D sphere pulled the band inward over the ground as the camera climbed
// (a ring that moved with altitude) while vanilla still drew those sections out to the render distance.
float bandMetric(vec3 cameraRelative) {
    return max(length(cameraRelative.xz), abs(cameraRelative.y));
}

//LOD coverage across the band, one curve for land, water and the stencil handoff (squared smoothstep: slow start, so
// the first LOD pixels appear where vanilla and LOD are hardest to tell apart)
float bandCoverage(float metric, float fadeStart, float fadeEnd) {
    float coverage = smoothstep(fadeStart, fadeEnd, metric);
    return coverage * coverage;
}

#endif
