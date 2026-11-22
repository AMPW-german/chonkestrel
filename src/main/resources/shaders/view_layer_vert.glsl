#version 330 core

// Already in normalised device coordinates (see ViewLayer.composite)
in vec2 pos;
in vec2 uv;

out vec2 varying_uv;

void main() {
    gl_Position = vec4(pos, 0, 1);
    varying_uv = uv;
}
