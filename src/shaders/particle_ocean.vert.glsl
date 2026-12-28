#version 450

layout(location = 1) out vec2 v_TexCoord;

// Four-vertex triangle strip, firstVertex = 0.
void main() {
    v_TexCoord = vec2(gl_VertexIndex & 1, (gl_VertexIndex >> 1) & 1);
    gl_Position = vec4(v_TexCoord * 2.0 - 1.0, 0.0, 1.0);
}
