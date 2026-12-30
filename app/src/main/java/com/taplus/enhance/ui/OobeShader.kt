// Adapted from YuKongA/AppMarket OOBE (GPL-3.0), https://github.com/YuKongA/AppMarket
package com.taplus.enhance.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.drawscope.DrawScope
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ShaderBrush

@Composable
internal fun rememberOobeShader(): (DrawScope.(Float, Float) -> Unit)? {
    if (Build.VERSION.SDK_INT < 33) return null
    val shader = remember { runCatching { RuntimeShader(Glow) }.getOrNull() } ?: return null
    val brush = remember(shader) { ShaderBrush(shader) }
    return { time, opacity ->
        shader.setFloatUniform("uTime", time)
        shader.setFloatUniform("uResolution", size.width, size.height)
        drawRect(brush, alpha = opacity)
    }
}

// Adapted from HyperCeiler library/provision/res/raw/glow.glsl and GlowPainter.java.
// Copyright (C) 2023-2026 HyperCeiler Contributions. SPDX-License-Identifier: AGPL-3.0-only
// https://github.com/ReChronoRain/HyperCeiler/tree/main/library/provision/src/main
private const val Glow = """
uniform float uTime;
uniform float2 uResolution;
float3 oklab_mix(float3 colA, float3 colB, float h)
{
    const float3x3 kCONEtoLMS = float3x3(
    0.4121656120, 0.2118591070, 0.0883097947,
    0.5362752080, 0.6807189584, 0.2818474174,
    0.0514575653, 0.1074065790, 0.6302613616);
    const float3x3 kLMStoCONE = float3x3(
    4.0767245293, -1.2681437731, -0.0041119885,
    -3.3072168827, 2.6093323231, -0.7034763098,
    0.2307590544, -0.3411344290, 1.7068625689);
    float3 lmsA = pow(kCONEtoLMS*colA, float3(1.0/3.0));
    float3 lmsB = pow(kCONEtoLMS*colB, float3(1.0/3.0));
    float3 lms = mix(lmsA, lmsB, h);
    lms *= 1.0+0.2*h*(1.0-h);
    return kLMStoCONE*(lms*lms*lms);
}
float3 pal(in float t, in float3 a, in float3 b, in float3 c, in float3 d)
{
    return a + b*cos(6.28318*(c*t+d));
}
float3 screenBlend(float3 base, float3 blend) {
    return 1.0 - (1.0 - base) * (1.0 - blend);
}
float3 getColor (float p){
    return pal(p, float3(0.5, 0.5, 0.5), float3(0.5, 0.5, 0.5), float3(1.0, 1.0, 1.0), float3(0.0, 0.1, 0.2));
}
float remap(float value, float min1, float max1, float min2, float max2) {
    float val = min2 + (value - min1) * (max2 - min2) / (max1 - min1);
    return min(max(val, min(min2, max2)), max(min2, max2));
}
float3 hash33(float3 p) {
    p = fract(p * float3(0.1031, 0.11369, 0.13787));
    p += dot(p, p.yxz + 19.19);
    return -1.0 + 2.0 * fract(float3(
    (p.x + p.y) * p.z,
    (p.x + p.z) * p.y,
    (p.y + p.z) * p.x
    ));
}
float simplex(float3 p) {
    const float K1 = 1.0/3.0, K2 = 1.0/6.0;
    float3 i = floor(p + dot(p, float3(K1)));
    float3 d0 = p - (i - dot(i, float3(K2)));
    float3 e = step(float3(0.0), d0 - d0.yzx);
    float3 i1 = e * (1.0 - e.zxy);
    float3 i2 = 1.0 - e.zxy * (1.0 - e);
    float3 d1 = d0 - i1 + K2;
    float3 d2 = d0 - i2 + 2.0*K2;
    float3 d3 = d0 - 1.0 + 3.0*K2;
    float4 h = max(0.6 - float4(dot(d0, d0), dot(d1, d1), dot(d2, d2), dot(d3, d3)), 0.0);
    float4 w = h * h * h * h;
    float4 n = w * float4(
    dot(d0, hash33(i)),
    dot(d1, hash33(i + i1)),
    dot(d2, hash33(i + i2)),
    dot(d3, hash33(i + 1.0))
    );
    return dot(n, float4(31.316));
}

half4 main(float2 coord) {
    float longest = max(uResolution.x, uResolution.y);
    float2 pos = coord / longest;
    float brightness = clamp(simplex(float3(pos, uTime * 0.4) * 1.3) * 0.5 + 0.5, 0.25, 1.0);
    float v = remap(simplex(float3(pos, uTime * 0.49) * 0.82) * 0.5 + 0.5, 0.3, 1.0, 0.3, 0.86);
    float3 mid = float3(0.604, 0.659, 0.961);
    float3 tint = v < 0.47 ? oklab_mix(float3(0.961, 0.157, 0.157), mid, v / 0.47)
                            : oklab_mix(mid, float3(0.302, 0.29, 0.843), (v - 0.47) / 0.53);
    float3 rgb = screenBlend(tint, float3(brightness));
    float dist = length((coord - float2(0.5, 0.4) * uResolution) / longest);
    float t = uTime * 0.9;
    if (t <= 1.0) {
        float gradient = clamp((t / (1.4 - 0.4 * t) - dist) / 0.4, 0.0, 1.0);
        float3 glow = getColor(gradient + 0.25) * pow(4.0 * gradient * (1.0 - gradient), 3.0);
        rgb = screenBlend(rgb, glow) + glow * 0.04;
    }
    float x = clamp(t - 0.3, 0.0, 1.0);
    float radius = x * (2.0 - x);
    float mask = 1.0 - smoothstep(radius - 0.3, radius + 0.3, dist);
    return half4(clamp(rgb, 0.0, 1.0) * mask, mask);
}
"""
