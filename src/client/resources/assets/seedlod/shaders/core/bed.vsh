#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:dynamictransforms.glsl>

layout(location = 0) out vec2 texCoord;

void main() {
    texCoord = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    // Use the cleared reverse depth so the GPU can reject loaded terrain early.
    gl_Position = vec4(texCoord * 2.0 - 1.0, TextureMat[0].z, 1.0);
}
