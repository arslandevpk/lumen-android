#version 450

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
layout(set = 0, binding = 1) uniform TimeUniform {
    float u_Time;
};

layout(location = 1) in vec2 v_TexCoord;

void main() {
    vec2 uv = v_TexCoord * 2.0 - 1.0;
    uv.x *= fwidth(uv.y) / max(fwidth(uv.x), 1e-6);

    vec3 cameraPos = vec3(0.0, 0.0, 5.0);
    vec3 cameraDir = normalize(vec3(0.0, 0.0, -1.0));
    vec3 cameraUp = vec3(0.0, 1.0, 0.0);
    vec3 cameraRight = normalize(cross(cameraDir, cameraUp));

    vec3 ro = cameraPos + vec3(0.0, 0.0, sin(u_Time) * 0.2);
    vec3 rd = normalize(cameraRight * uv.x + cameraUp * uv.y + cameraDir * 1.5);

    vec3 col = vec3(0.05, 0.02, 0.1);
    float t = 0.0;

    for (int i = 0; i < 64; i++) {
        vec3 p = ro + rd * t;

        float ripple = sin(p.x * 5.0 + u_Time) * sin(p.y * 5.0 - u_Time);
        float d = length(p) - 1.5 - 0.38 * u_Params.z - 0.18 * u_Params.x - ripple * (0.06 + 0.21 * clamp(u_Spectrum[3] * u_Params.y, 0.0, 1.0));

        if (t > 20.0) break;

        if (d < 0.005) {
            vec3 normal = p / max(length(p), 1e-6);

            float metal = 0.5 + 0.5 * sin(p.z * 8.0);
            vec3 color = vec3(0.2, 0.5, 0.8) + vec3(0.3, 0.0, 0.5) * metal;

            vec3 viewDir = -rd;
            float fresnel = pow(1.0 - clamp(dot(normal, viewDir), 0.0, 1.0), 4.0);
            color += fresnel * 0.3;

            vec3 lightDir = normalize(vec3(0.5, 2.0, 1.0));
            float diff = max(dot(normal, lightDir), 0.2);
            color *= diff;

            col += color;
            break;
        }

        t += d * 0.5;
    }

    col = max(col * (1.0 + u_Params.x * 0.5), vec3(0.0));

    float glow = 0.3 / (0.3 + length(uv) * 3.0);
    col += vec3(0.4, 0.1, 0.6) * glow * (1.0 + 1.6 * u_Params.z);

    col = pow(col, vec3(0.85));

    float vignette = max(1.0 - length(uv) * 0.6, 0.0);
    col *= vignette;

    fragColor = vec4(paletteLight(clamp(col, 0.0, 1.0)), 1.0);
}
