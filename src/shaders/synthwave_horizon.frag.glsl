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
    vec2 uv = vec2(v_TexCoord.x * 2.0 - 1.0, 0.5 - v_TexCoord.y);

    vec2 skyUV = uv * 1.5;
    float sx = skyUV.x;
    float sy = skyUV.y;

    vec3 skyCol = vec3(0.0);

    float aspect = fwidth(sy) / max(fwidth(sx), 1e-6);
    float sunDist = length(vec2(sx * aspect, sy - 0.48));
    float sunRadius = 0.19 + 0.07 * u_Params.z + 0.035 * u_Params.x;

    if (sunDist < sunRadius) {
        float sunIntensity = 1.0 - smoothstep(0.9 * sunRadius, sunRadius, sunDist);
        skyCol += vec3(1.0, 0.3, 0.2) * sunIntensity * (0.6 + 0.4 * clamp(u_Params.x, 0.0, 1.0));
        for (int band = 0; band < 4; band++) {
            float bandY = 0.35 + band * 0.045;
            float bandWidth = 0.012 - band * 0.002;
            if (abs(sy - bandY) < bandWidth) {
                skyCol *= 0.15;
            }
        }
    }

    float scanLine = sin(sy * 20.0) * 0.1 + 0.9;
    skyCol *= scanLine;

    vec3 horizonCol = vec3(0.0);

    float depth = 2.0 / max(0.2 - sy, 0.04);
    vec2 gridPos = vec2(sx * depth, depth - u_Params.w - 0.18 * u_Params.z);
    vec2 width = clamp(fwidth(gridPos), vec2(0.02), vec2(0.45));
    vec2 lines = 1.0 - smoothstep(vec2(0.0), width, abs(fract(gridPos + 0.5) - 0.5));
    horizonCol = vec3(1.0, 0.05, 1.0) * max(lines.x, lines.y) * (1.0 - smoothstep(0.0, 0.2, sy));

    float scanLineV = sin(sy * 30.0) * 0.1 + 0.9;
    horizonCol *= scanLineV;

    vec3 finalCol = mix(horizonCol, skyCol, smoothstep(0.14, 0.2, sy));

    float mountainHeight = 0.0;
    int spectrumIdx = int(pow(abs(uv.x), 2.0) * 65.0 + 0.5);
    if (spectrumIdx >= 0 && spectrumIdx < 128) {
        mountainHeight = clamp(u_Spectrum[spectrumIdx] * u_Params.y, 0.0, 1.0) * 0.3;
    }

    vec3 mountainCol = vec3(1.0, 0.2, 0.6);
    mountainCol *= (1.0 - uv.y * 0.5);

    if (sy < mountainHeight + 0.2 && sy > 0.2) {
        float denom = max(mountainHeight, 1e-6);
        float mountainGrad = 1.0 - (sy - 0.2) / denom;
        mountainGrad = clamp(mountainGrad, 0.0, 1.0);
        finalCol = mix(finalCol, mountainCol, mountainGrad * 0.9);
    }

    float beatPulse = u_Params.x;
    finalCol = max(finalCol + vec3(0.5, 0.0, 1.0) * beatPulse * 0.2, vec3(0.0));

    finalCol = finalCol / (finalCol + vec3(1.0));
    finalCol = pow(finalCol, vec3(1.0 / 2.2));

    float vignette = max(1.0 - length(uv) * 0.4, 0.0);
    finalCol *= vignette;

    finalCol += skyCol * 0.2;

    fragColor = vec4(paletteLight(clamp(finalCol, 0.0, 1.0)), 1.0);
}
