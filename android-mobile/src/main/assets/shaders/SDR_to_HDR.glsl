// Copyright (C) 2027 Pilipala. SPDX-License-Identifier: GPL-3.0-only
//
// Perceptual SDR-to-HDR Inverse Tone-Mapping & Wide-Gamut Vibrancy Shader for libmpv.
// Pure GLSL ES compatible with both vo=gpu and vo=gpu-next. Lifts specular highlights with smooth
// shoulder roll-off, deepens micro-contrast without crushing shadow detail, and expands gamut
// saturation while protecting natural human skin tones.

//!DESC MarcoMovie-SDR-to-HDR
//!HOOK MAIN
//!BIND HOOKED

vec4 hook() {
    vec4 texel = HOOKED_mul * vec4(texture(HOOKED_raw, HOOKED_pos));
    vec3 sdr = clamp(texel.rgb, 0.0, 1.0);

    // 1. Decode gamma-encoded SDR to linear light (1e-6 floor avoids pow(0, y) NaN on Mali GPUs).
    vec3 lin = pow(max(sdr, vec3(1e-6)), vec3(2.2));
    float Y = dot(lin, vec3(0.2126, 0.7152, 0.0722));

    // 2. Perceptual inverse tone-mapping: crisp shadow micro-contrast + specular highlight lift
    // with smooth rational shoulder so bright whites never hard-clip.
    float shadowLift = Y + 0.045 * Y * (1.0 - Y);
    float hi = smoothstep(0.30, 0.96, shadowLift);
    float boostedY = shadowLift * (1.0 + 0.42 * hi - 0.10 * (1.0 - hi) * (1.0 - shadowLift));
    float mappedY = boostedY / (1.0 + 0.26 * max(boostedY - 0.62, 0.0));
    float gain = Y > 1e-6 ? (mappedY / Y) : 1.0;
    vec3 hdrLin = lin * gain;

    // 3. Skin-tone-protected wide-gamut vibrancy expansion.
    float lum = dot(hdrLin, vec3(0.2126, 0.7152, 0.0722));
    vec3 chroma = hdrLin - vec3(lum);
    float maxC = max(hdrLin.r, max(hdrLin.g, hdrLin.b));
    float minC = min(hdrLin.r, min(hdrLin.g, hdrLin.b));
    float sat = maxC > 1e-5 ? (maxC - minC) / maxC : 0.0;
    // Detect warm flesh-tone ratios (R > G > B with moderate saturation) to avoid orange faces.
    float warmSkin =
            step(hdrLin.g, hdrLin.r)
                    * step(hdrLin.b, hdrLin.g)
                    * (1.0 - smoothstep(0.18, 0.62, abs(sat - 0.36)));
    float satBoost = mix(1.18, 1.05, warmSkin) * (1.0 - 0.22 * smoothstep(0.75, 1.0, mappedY));
    vec3 outLin = clamp(vec3(lum) + chroma * satBoost, 0.0, 1.0);

    return vec4(pow(max(outLin, vec3(1e-6)), vec3(1.0 / 2.2)), texel.a);
}
