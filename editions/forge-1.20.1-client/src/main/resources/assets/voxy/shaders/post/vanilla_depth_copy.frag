#version 450 core

//Vanilla depth -> R32F copy at the same size, so the ownership composite can read vanilla depth while writing it
layout(binding = 0) uniform sampler2D depthTex;

layout(location = 0) out float outDepth;

void main() {
    outDepth = texelFetch(depthTex, ivec2(gl_FragCoord.xy), 0).r;
}
