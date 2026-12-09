#version 450 core

//Writes 1 into the translucent mask where the stencil test passes (NormalRenderPipeline.afterTranslucent)
layout(location = 0) out vec4 mask;

void main() {
    mask = vec4(1.0f);
}
