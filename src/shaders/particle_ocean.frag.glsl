#version 450

layout(location = 1) in vec2 v_TexCoord;
layout(location = 0) out vec4 fragColor;

layout(push_constant) uniform PushConstants {
    vec4 u_Params; // Beat, gain, intensity, elapsed seconds
    uint mixLow, mixHigh;
};
vec3 paletteLight(vec3 c) {
    if(mixLow == 0u) return c;
    float value=max(c.r,max(c.g,c.b));
    vec3 a=unpackUnorm4x8(mixLow).bgr;
    vec3 b=unpackUnorm4x8(mixHigh).bgr;
    return value*mix(a,b,smoothstep(.04,.9,value));
}


layout(set = 0, binding = 0) readonly buffer SpectrumBuffer {
    float u_Spectrum[128];
};

void main() {
    vec3 color = vec3(0.005, 0.02, 0.06);
    for (int layer = 0; layer < 3; ++layer) {
        float depth = float(layer) * 0.5;
        vec2 pos = v_TexCoord * vec2(32.0, 20.0) * (1.0 - depth * 0.6);
        pos.y += u_Params.w * (0.3 + depth);
        vec2 cell = floor(pos);
        float seed = fract(sin(dot(cell, vec2(43.1, 17.7))) * 4375.0);
        int bin = clamp(int(seed * seed * 96.0), 0, 127);
        float energy = clamp(u_Spectrum[bin] * u_Params.y, 0.0, 1.0);
        vec2 center = 0.5 + 0.22 * sin(seed * vec2(31.0, 67.0) + u_Params.w);
        float radius = 0.09 + 0.11 * u_Params.z + 0.12 * energy + 0.05 * clamp(u_Params.x, 0.0, 1.0);
        float light = 1.0 - smoothstep(0.0, radius, length(fract(pos) - center));
        vec3 tint = mix(vec3(0.1, 0.9, 1.0), vec3(1.0, 0.75, 0.2), seed * depth);
        color += tint * light * (0.4 + energy + 0.5 * clamp(u_Params.z, 0.0, 1.0));
    }
    fragColor = vec4(paletteLight(clamp(color, 0.0, 1.0)), 1.0);
}
