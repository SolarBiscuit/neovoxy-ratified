float getFragDistance(int fogShape, vec3 position) {
    return fogShape == 0 ? length(position)
            : max(length(position.xz), abs(position.y));
}

//How much of the fog colour a surface at dist gets: linear like vanilla's fog, or NeoVoxy's smooth optional one
float fogAmount(float dist, vec2 startEnd, float density, bool linear) {
    float amount = clamp((dist - startEnd.x) / max(startEnd.y - startEnd.x, 0.0001), 0.0, 1.0);
    if (!linear) amount = smoothstep(0.0, 1.0, amount);
    if (density > 0.0) {
        amount = (exp(density * amount) - 1.0) / (exp(density) - 1.0);
    }
    return amount;
}
