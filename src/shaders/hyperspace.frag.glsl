#version 450
// Vulkan adaptations of Rovastar's Hyperspace and Rovastar + Geiss's kaleidoscope.
layout(location=1) in vec2 uv;
layout(location=0) out vec4 color;
layout(binding=2) uniform sampler2D history;
layout(push_constant) uniform Params {
    float stageId, q1, bass, time;
    uint mixLow, mixHigh;
};
vec3 paletteLight(vec3 c) {
    if(mixLow == 0u) return c;
    float value=max(c.r,max(c.g,c.b));
    vec3 a=unpackUnorm4x8(mixLow).bgr;
    vec3 b=unpackUnorm4x8(mixHigh).bgr;
    return value*mix(a,b,smoothstep(.04,.9,value));
}

vec3 wave() {
    vec3 c = .6 + vec3(.4,.1,.1) *
        (.6*sin(time*vec3(.933,.900,.910)) + .4*sin(time*vec3(1.045,.956,.920)));
    return c / max(c.r,max(c.g,c.b));
}
void main() {
    bool k = stageId >= 4.;
    int phase = int(stageId) % 4;
    vec2 size = vec2(textureSize(history,0));
    vec2 p = uv - .5;
    if (phase == 1) {
        color = vec4(wave(), .9);
        return;
    }
    if (phase == 2) {
        vec2 st = uv;
        if (k) {
            vec2 px = p*size;
            float a = dot(px,px)>0. ? atan(-px.y,px.x) : 0.;
            float theta = 6.2831853*.023*cos(8.*(a + time*.15707963));
            st = .5 + .75*length(px)*vec2(cos(theta),sin(theta))/size;
        }
        vec3 c = texture(history,st).rgb;
        color = vec4(paletteLight(k ? c : pow(min(2.*c,vec3(1)),vec3(2))),1);
        return;
    }
    float r = 2.*length(p*size)/length(size);
    vec2 st = .5 + p/(1.01 + .15*r*q1);
    if (k) st += .00016779*sin(time + 2.853*p.yx);
    vec3 trail = vec3(0);
    if (phase == 0) {
        trail = texture(history, st).rgb;
        trail = k ? max(trail-.008,vec3(0)) : trail*.973;
    }
    vec2 grid = vec2(64,48);
    float d = length((fract(uv*grid)-.5)*size/grid);
    trail = mix(trail,wave(),clamp(bass-1.2,0.,1.)*(1.-smoothstep(.5,1.5,d)));
    color = vec4(trail*smoothstep(0.,.035,r),1.);
}
