#version 330 core

in vec2 varying_uv;

out vec4 colour;

uniform sampler2D tex;

// Sharp bilinear filtering (see ViewLayer): the texture's linearly filtered,
// but each texel's sampled at its centre, except within half a screen pixel
// of its edges, where it blends into the next one. So each texel's a square
// of screen pixels, all the same size, with soft edges no wider than a pixel.
void main() {
    vec2 size = vec2(textureSize(tex, 0));
    vec2 texel = varying_uv * size;
    // How many screen pixels each texel is drawn over
    vec2 scale = max(1.0 / fwidth(texel), vec2(1.0));

    vec2 fromCentre = fract(texel) - 0.5;
    vec2 plateau = 0.5 - 0.5 / scale;
    vec2 f = (fromCentre - clamp(fromCentre, -plateau, plateau)) * scale + 0.5;

    // Already multiplied by its alpha (see ViewLayer.begin)
    colour = texture(tex, (floor(texel) + f) / size);
}
