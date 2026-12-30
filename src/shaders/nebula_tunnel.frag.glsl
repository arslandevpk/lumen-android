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

layout(location = 1) in vec2 v_TexCoord;

void main() {
    vec2 uv = v_TexCoord * 2.0 - 1.0;
    uv.x *= fwidth(uv.y) / max(fwidth(uv.x), 1e-6);

    uv *= 1.0 - 0.23 * u_Params.z - 0.13 * u_Params.x;
    vec3 cameraPos = vec3(0.0, 0.0, -2.0);
    vec3 cameraDir = vec3(0.0, 0.0, 1.0);
    vec3 cameraUp = vec3(0.0, 1.0, 0.0);
    vec3 cameraRight = normalize(cross(cameraDir, cameraUp));

    vec3 ro = cameraPos;
    vec3 rd = normalize(cameraDir + uv.x * cameraRight + uv.y * cameraUp);

    vec3 col = vec3(0.0);
    float totalDist = 0.0;

    for (int i = 0; i < 48; i++) {
        vec3 p = ro + rd * totalDist;

        float dx = p.x, dy = p.y, dz = p.z;
        float angle = length(p.xy);

        // Interior distance to the tunnel wall: positive inside radius 1.0.
        float d = 1.0 - angle - sin(dz * 2.0 + angle - u_Params.w) * 0.3 + dz * 0.1;

        if (d < 0.001 || totalDist > 50.0) break;

        totalDist += d * 0.65;

        if (i % 3 == 0) {
            float speed = 0.5 + u_Params.y * 0.5;
            vec3 particleP = vec3(dx, dy, dz + totalDist * speed);
            float dist = length(particleP - ro);
            if (dist < 20.0) {
                float noise = 0.5 + 0.5 * sin(dist * 2.0 + totalDist * 5.0 - u_Params.w);
                vec3 tint = mix(vec3(0.2, 0.4, 1.0), vec3(1.0, 0.15, 0.6), noise);
                col += tint * noise * (0.16 + 0.25 * clamp(u_Spectrum[i] * u_Params.y, 0.0, 1.0)) / (1.0 + dist * 0.1);
            }
        }
    }

    float pulse = smoothstep(0.0, 1.0, u_Params.x);
    col = max(col, vec3(0.0)) * (1.0 + pulse * 0.45 + u_Params.z * 0.4);

    float vignette = max(1.0 - length(uv) * 0.5, 0.0);
    col *= vignette;

    col.b *= (1.0 + pulse * 0.05);

    fragColor = vec4(paletteLight(clamp(col, 0.0, 1.0)), 1.0);
}
