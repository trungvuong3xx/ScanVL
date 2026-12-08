#include "image_ops.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <thread>
#include <vector>

namespace scanvl {

namespace {

inline int clamp255(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

template <typename Fn>
inline void parallelRows(int height, Fn&& fn) {
    const int hw = static_cast<int>(std::thread::hardware_concurrency());
    int threads = std::min(4, std::max(1, hw));
    if (threads <= 1 || height < 128) {
        fn(0, height);
        return;
    }
    std::thread workers[3];
    int chunk = (height + threads - 1) / threads;
    int launched = 0;
    for (int t = 1; t < threads; ++t) {
        int y0 = t * chunk;
        int y1 = std::min(height, y0 + chunk);
        if (y0 >= y1) break;
        workers[launched++] = std::thread([y0, y1, &fn]() { fn(y0, y1); });
    }
    fn(0, std::min(height, chunk));
    for (int t = 0; t < launched; ++t) workers[t].join();
}

// Masked separable dilation: only propagates from valid paper pixels (mask[i] != 0)
void maskedDilate(float* data, const uint8_t* mask, float* tmp, uint8_t* tmpMask, int w, int h, int radius) {
    for (int y = 0; y < h; ++y) {
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            float m = -1.0f;
            int x0 = std::max(0, x - radius);
            int x1 = std::min(w - 1, x + radius);
            for (int k = x0; k <= x1; ++k) {
                if (mask[row + k] && data[row + k] > m) m = data[row + k];
            }
            if (m >= 0.0f) {
                tmp[row + x] = m;
                tmpMask[row + x] = 1;
            } else {
                tmp[row + x] = data[row + x];
                tmpMask[row + x] = 0;
            }
        }
    }
    for (int y = 0; y < h; ++y) {
        int y0 = std::max(0, y - radius);
        int y1 = std::min(h - 1, y + radius);
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            if (!mask[row + x]) continue; // Never overwrite non-paper cell; inpainting handles it
            float m = -1.0f;
            for (int k = y0; k <= y1; ++k) {
                int idx = k * w + x;
                if (tmpMask[idx] && tmp[idx] > m) m = tmp[idx];
            }
            if (m >= 0.0f) data[row + x] = m;
        }
    }
}

void maskedErode(float* data, const uint8_t* mask, float* tmp, uint8_t* tmpMask, int w, int h, int radius) {
    for (int y = 0; y < h; ++y) {
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            float m = 1e9f;
            int x0 = std::max(0, x - radius);
            int x1 = std::min(w - 1, x + radius);
            for (int k = x0; k <= x1; ++k) {
                if (mask[row + k] && data[row + k] < m) m = data[row + k];
            }
            if (m < 1e8f) {
                tmp[row + x] = m;
                tmpMask[row + x] = 1;
            } else {
                tmp[row + x] = data[row + x];
                tmpMask[row + x] = 0;
            }
        }
    }
    for (int y = 0; y < h; ++y) {
        int y0 = std::max(0, y - radius);
        int y1 = std::min(h - 1, y + radius);
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            if (!mask[row + x]) continue;
            float m = 1e9f;
            for (int k = y0; k <= y1; ++k) {
                int idx = k * w + x;
                if (tmpMask[idx] && tmp[idx] < m) m = tmp[idx];
            }
            if (m < 1e8f) data[row + x] = m;
        }
    }
}

void boxBlurSeparable(float* data, float* tmp, int w, int h, int radius) {
    for (int y = 0; y < h; ++y) {
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            int x0 = std::max(0, x - radius);
            int x1 = std::min(w - 1, x + radius);
            float sum = 0.0f;
            for (int k = x0; k <= x1; ++k) sum += data[row + k];
            tmp[row + x] = sum / static_cast<float>(x1 - x0 + 1);
        }
    }
    for (int y = 0; y < h; ++y) {
        int y0 = std::max(0, y - radius);
        int y1 = std::min(h - 1, y + radius);
        float inv = 1.0f / static_cast<float>(y1 - y0 + 1);
        int row = y * w;
        for (int x = 0; x < w; ++x) {
            float sum = 0.0f;
            for (int k = y0; k <= y1; ++k) sum += tmp[k * w + x];
            data[row + x] = sum * inv;
        }
    }
}

// Multi-scale Push-Pull Inpainting: fills invalid (non-paper colored banner / photo) cells
// smoothly from surrounding valid paper illumination cells!
void pushPullInpaint(float* r, float* g, float* b, const uint8_t* validMask, int w, int h) {
    struct Level {
        int w, h;
        std::vector<float> r, g, b, wt;
    };
    std::vector<Level> pyr;
    Level base;
    base.w = w; base.h = h;
    base.r.assign(r, r + w * h);
    base.g.assign(g, g + w * h);
    base.b.assign(b, b + w * h);
    base.wt.resize(w * h);
    for (int i = 0; i < w * h; ++i) base.wt[i] = validMask[i] ? 1.0f : 0.0f;
    pyr.push_back(std::move(base));

    // Push down until coarsest level <= 4x4
    while (pyr.back().w > 4 || pyr.back().h > 4) {
        const Level& prev = pyr.back();
        Level nxt;
        nxt.w = std::max(1, (prev.w + 1) / 2);
        nxt.h = std::max(1, (prev.h + 1) / 2);
        const int n = nxt.w * nxt.h;
        nxt.r.assign(n, 0.0f);
        nxt.g.assign(n, 0.0f);
        nxt.b.assign(n, 0.0f);
        nxt.wt.assign(n, 0.0f);

        for (int y = 0; y < nxt.h; ++y) {
            for (int x = 0; x < nxt.w; ++x) {
                float sr = 0, sg = 0, sb = 0, sw = 0;
                for (int dy = 0; dy < 2; ++dy) {
                    int py = y * 2 + dy;
                    if (py >= prev.h) continue;
                    for (int dx = 0; dx < 2; ++dx) {
                        int px = x * 2 + dx;
                        if (px >= prev.w) continue;
                        int pi = py * prev.w + px;
                        float ww = prev.wt[pi];
                        if (ww > 0.0f) {
                            sr += prev.r[pi] * ww;
                            sg += prev.g[pi] * ww;
                            sb += prev.b[pi] * ww;
                            sw += ww;
                        }
                    }
                }
                int di = y * nxt.w + x;
                if (sw > 0.0f) {
                    nxt.r[di] = sr / sw;
                    nxt.g[di] = sg / sw;
                    nxt.b[di] = sb / sw;
                    nxt.wt[di] = 1.0f;
                }
            }
        }
        pyr.push_back(std::move(nxt));
    }

    // Ensure coarsest level has valid fallback values
    {
        Level& top = pyr.back();
        float sr = 0, sg = 0, sb = 0, cnt = 0;
        for (int i = 0; i < top.w * top.h; ++i) {
            if (top.wt[i] > 0.0f) { sr += top.r[i]; sg += top.g[i]; sb += top.b[i]; cnt += 1.0f; }
        }
        float fr = cnt > 0 ? sr / cnt : 220.0f;
        float fg = cnt > 0 ? sg / cnt : 220.0f;
        float fb = cnt > 0 ? sb / cnt : 220.0f;
        for (int i = 0; i < top.w * top.h; ++i) {
            if (top.wt[i] <= 0.0f) { top.r[i] = fr; top.g[i] = fg; top.b[i] = fb; top.wt[i] = 1.0f; }
        }
    }

    // Pull back up: bilinearly sample coarse level to fill missing cells
    for (int lv = static_cast<int>(pyr.size()) - 2; lv >= 0; --lv) {
        const Level& c = pyr[lv + 1];
        Level& f = pyr[lv];
        for (int y = 0; y < f.h; ++y) {
            float cy = (y + 0.5f) * 0.5f - 0.5f;
            cy = std::max(0.0f, std::min(static_cast<float>(c.h - 1), cy));
            int y0 = static_cast<int>(cy), y1 = std::min(y0 + 1, c.h - 1);
            float wy = cy - y0;
            for (int x = 0; x < f.w; ++x) {
                int fi = y * f.w + x;
                if (f.wt[fi] > 0.0f) continue;
                float cx = (x + 0.5f) * 0.5f - 0.5f;
                cx = std::max(0.0f, std::min(static_cast<float>(c.w - 1), cx));
                int x0 = static_cast<int>(cx), x1 = std::min(x0 + 1, c.w - 1);
                float wx = cx - x0;
                float w00 = (1 - wx) * (1 - wy), w10 = wx * (1 - wy), w01 = (1 - wx) * wy, w11 = wx * wy;
                int i00 = y0 * c.w + x0, i10 = y0 * c.w + x1, i01 = y1 * c.w + x0, i11 = y1 * c.w + x1;
                f.r[fi] = c.r[i00]*w00 + c.r[i10]*w10 + c.r[i01]*w01 + c.r[i11]*w11;
                f.g[fi] = c.g[i00]*w00 + c.g[i10]*w10 + c.g[i01]*w01 + c.g[i11]*w11;
                f.b[fi] = c.b[i00]*w00 + c.b[i10]*w10 + c.b[i01]*w01 + c.b[i11]*w11;
                f.wt[fi] = 1.0f;
            }
        }
    }

    // 4 iterations of masked Laplacian relaxation on invalid cells for seamless boundary transition
    Level& out = pyr[0];
    std::vector<float> nr(out.r), ng(out.g), nb(out.b);
    for (int it = 0; it < 4; ++it) {
        for (int y = 0; y < h; ++y) {
            int yU = std::max(0, y - 1), yD = std::min(h - 1, y + 1);
            for (int x = 0; x < w; ++x) {
                int idx = y * w + x;
                if (validMask[idx]) continue;
                int xL = std::max(0, x - 1), xR = std::min(w - 1, x + 1);
                int iU = yU * w + x, iD = yD * w + x, iL = y * w + xL, iR = y * w + xR;
                nr[idx] = 0.25f * (out.r[iU] + out.r[iD] + out.r[iL] + out.r[iR]);
                ng[idx] = 0.25f * (out.g[iU] + out.g[iD] + out.g[iL] + out.g[iR]);
                nb[idx] = 0.25f * (out.b[iU] + out.b[iD] + out.b[iL] + out.b[iR]);
            }
        }
        out.r.swap(nr); out.g.swap(ng); out.b.swap(nb);
    }

    std::memcpy(r, out.r.data(), w * h * sizeof(float));
    std::memcpy(g, out.g.data(), w * h * sizeof(float));
    std::memcpy(b, out.b.data(), w * h * sizeof(float));
}

void applyEdgeAwareUsmRgba(uint8_t* rgba, int w, int h, int strideBytes, float amount, int threshold) {
    if (w < 5 || h < 5 || amount <= 0.02f) return;

    // Separable 5-tap [1, 2, 2, 2, 1] / 8 blur (radius 2px -> matches real phone camera PSF blur!)
    std::vector<uint8_t> horiz(static_cast<size_t>(w) * h * 3);
    parallelRows(h, [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            const uint8_t* src = rgba + static_cast<size_t>(y) * strideBytes;
            uint8_t* dst = horiz.data() + static_cast<size_t>(y) * w * 3;
            for (int x = 0; x < w; ++x) {
                const int xm2 = std::max(0, x - 2) * 4;
                const int xm1 = std::max(0, x - 1) * 4;
                const int x0  = x * 4;
                const int xp1 = std::min(w - 1, x + 1) * 4;
                const int xp2 = std::min(w - 1, x + 2) * 4;
                const int o = x * 3;
                dst[o]     = static_cast<uint8_t>((src[xm2]     + (src[xm1]     + src[x0]     + src[xp1])     * 2 + src[xp2]     + 4) >> 3);
                dst[o + 1] = static_cast<uint8_t>((src[xm2 + 1] + (src[xm1 + 1] + src[x0 + 1] + src[xp1 + 1]) * 2 + src[xp2 + 1] + 4) >> 3);
                dst[o + 2] = static_cast<uint8_t>((src[xm2 + 2] + (src[xm1 + 2] + src[x0 + 2] + src[xp1 + 2]) * 2 + src[xp2 + 2] + 4) >> 3);
            }
        }
    });

    // Vertical 5-tap pass + Asymmetric Ink-Focused USM (crisp deep dark strokes, minimal white ringing halo)
    const float darkGain = amount * 1.30f;
    const float lightGain = amount * 0.55f;
    parallelRows(h, [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            const uint8_t* rm2 = horiz.data() + static_cast<size_t>(std::max(0, y - 2)) * w * 3;
            const uint8_t* rm1 = horiz.data() + static_cast<size_t>(std::max(0, y - 1)) * w * 3;
            const uint8_t* r0  = horiz.data() + static_cast<size_t>(y) * w * 3;
            const uint8_t* rp1 = horiz.data() + static_cast<size_t>(std::min(h - 1, y + 1)) * w * 3;
            const uint8_t* rp2 = horiz.data() + static_cast<size_t>(std::min(h - 1, y + 2)) * w * 3;
            uint8_t* dstRow = rgba + static_cast<size_t>(y) * strideBytes;

            for (int x = 0; x < w; ++x) {
                const int o4 = x * 4;
                const int r = dstRow[o4], g = dstRow[o4 + 1], b = dstRow[o4 + 2];
                const int o3 = x * 3;
                const int blurR = (rm2[o3]     + (rm1[o3]     + r0[o3]     + rp1[o3])     * 2 + rp2[o3]     + 4) >> 3;
                const int blurG = (rm2[o3 + 1] + (rm1[o3 + 1] + r0[o3 + 1] + rp1[o3 + 1]) * 2 + rp2[o3 + 1] + 4) >> 3;
                const int blurB = (rm2[o3 + 2] + (rm1[o3 + 2] + r0[o3 + 2] + rp1[o3 + 2]) * 2 + rp2[o3 + 2] + 4) >> 3;

                // Skip flat pure white background
                if (r >= 246 && g >= 246 && b >= 246 && blurR >= 244 && blurG >= 244 && blurB >= 244) continue;

                const int dr = r - blurR;
                const int dg = g - blurG;
                const int db = b - blurB;
                if (std::abs(dr) > threshold || std::abs(dg) > threshold || std::abs(db) > threshold) {
                    const float gr = (dr < 0) ? darkGain : lightGain;
                    const float gg = (dg < 0) ? darkGain : lightGain;
                    const float gb = (db < 0) ? darkGain : lightGain;
                    dstRow[o4]     = static_cast<uint8_t>(clamp255(r + static_cast<int>(std::lround(dr * gr))));
                    dstRow[o4 + 1] = static_cast<uint8_t>(clamp255(g + static_cast<int>(std::lround(dg * gg))));
                    dstRow[o4 + 2] = static_cast<uint8_t>(clamp255(b + static_cast<int>(std::lround(db * gb))));
                }
            }
        }
    });
}

int estimateNormalizedInkP2Rgba(
    const uint8_t* rgba, int width, int height, int strideBytes,
    const std::vector<float>& bgR, const std::vector<float>& bgG, const std::vector<float>& bgB,
    int bw, int bh, float invScaleX, float invScaleY
) {
    int hist[256] = {0};
    int total = 0;
    const int stepY = std::max(1, height / 72);
    const int stepX = std::max(1, width / 72);
    for (int y = stepY; y < height - stepY; y += stepY) {
        const int by = std::min(bh - 1, static_cast<int>(y * invScaleY));
        const int rowBg = by * bw;
        const uint8_t* row = rgba + static_cast<size_t>(y) * strideBytes;
        for (int x = stepX; x < width - stepX; x += stepX) {
            const int bx = std::min(bw - 1, static_cast<int>(x * invScaleX));
            const float bgY = std::max(36.0f, 0.299f * bgR[rowBg + bx] + 0.587f * bgG[rowBg + bx] + 0.114f * bgB[rowBg + bx]);
            const uint8_t* p = row + x * 4;
            const float lum = 0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2];
            const int v = clamp255(static_cast<int>(std::lround(lum * 252.0f / bgY)));
            hist[v]++;
            total++;
        }
    }
    if (total < 64) return 40;
    const int target = std::max(1, (total * 2) / 100);
    int acc = 0;
    for (int v = 0; v < 256; ++v) {
        acc += hist[v];
        if (acc >= target) return v;
    }
    return 40;
}

void applyBrightnessContrastRgba(
    uint8_t* rgba, int width, int height, int strideBytes, int brightness, int contrast
) {
    if (brightness == 0 && contrast == 0) return;
    const float bOff = brightness * 1.45f; // -72..+72
    const float cFactor = (contrast >= 0)
        ? (1.0f + contrast * 0.016f)       // 1.0..1.8
        : (1.0f + contrast * 0.010f);      // 0.5..1.0
    uint8_t lut[256];
    for (int v = 0; v < 256; ++v) {
        float x = (static_cast<float>(v) - 128.0f) * cFactor + 128.0f + bOff;
        lut[v] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(x))));
    }
    parallelRows(height, [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            uint8_t* row = rgba + static_cast<size_t>(y) * strideBytes;
            for (int x = 0; x < width; ++x) {
                uint8_t* p = row + x * 4;
                p[0] = lut[p[0]];
                p[1] = lut[p[1]];
                p[2] = lut[p[2]];
            }
        }
    });
}

} // namespace

void enhanceRgbaInPlace(
    uint8_t* rgba, int width, int height, int strideBytes,
    int filterMode, int brightness, int contrast, int detail
) {
    if (!rgba || width <= 4 || height <= 4) return;
    const int clampedBright = std::max(-50, std::min(50, brightness));
    const int clampedContrast = std::max(-50, std::min(50, contrast));
    const int clampedDetail = std::max(0, std::min(100, detail));

    if (filterMode == FILTER_ORIGINAL) {
        applyBrightnessContrastRgba(rgba, width, height, strideBytes, clampedBright, clampedContrast);
        const float origUsm = (clampedDetail > 0) ? (0.35f * (clampedDetail / 50.0f)) : 0.0f;
        if (origUsm > 0.05f) {
            applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, origUsm, 5);
        }
        return;
    }

    // 1. Chroma-Protected Illumination Surface Grid (~160px long edge)
    const int bgMaxDim = 160;
    const float scale = static_cast<float>(bgMaxDim) / static_cast<float>(std::max(width, height));
    const int bw = std::max(16, std::min(bgMaxDim, static_cast<int>(std::lround(width * scale))));
    const int bh = std::max(16, std::min(bgMaxDim, static_cast<int>(std::lround(height * scale))));
    const int bgSize = bw * bh;

    std::vector<float> bgR(bgSize), bgG(bgSize), bgB(bgSize);
    std::vector<float> cellSat(bgSize), cellU(bgSize), cellV(bgSize), cellLum(bgSize);
    std::vector<uint8_t> paperMask(bgSize, 0);

    // Pick brightest LOW-CHROMA pixel inside each grid cell (avoids dark ink AND colored headers!)
    int neutralCount = 0;
    for (int by = 0; by < bh; ++by) {
        const int sy0 = (by * height) / bh;
        const int sy1 = std::min(height - 1, ((by + 1) * height) / bh);
        const int syM = (sy0 + sy1) >> 1;
        const int ys[3] = {sy0, syM, sy1};

        for (int bx = 0; bx < bw; ++bx) {
            const int sx0 = (bx * width) / bw;
            const int sx1 = std::min(width - 1, ((bx + 1) * width) / bw);
            const int sxM = (sx0 + sx1) >> 1;
            const int xs[3] = {sx0, sxM, sx1};

            int bestR = 0, bestG = 0, bestB = 0;
            float bestScore = -1e9f;
            float bestSat = 1.0f;
            int bestLum = 0;

            for (int iy = 0; iy < 3; ++iy) {
                const uint8_t* row = rgba + static_cast<size_t>(ys[iy]) * strideBytes;
                for (int ix = 0; ix < 3; ++ix) {
                    const uint8_t* p = row + xs[ix] * 4;
                    int r = p[0], g = p[1], b = p[2];
                    int lum = (77 * r + 150 * g + 29 * b) >> 8;
                    int mx = std::max(r, std::max(g, b));
                    int mn = std::min(r, std::min(g, b));
                    float sat = mx > 0 ? static_cast<float>(mx - mn) / static_cast<float>(mx) : 0.0f;
                    // Prefer bright neutral pixels over saturated banners/stamps
                    float sc = static_cast<float>(lum) - sat * 160.0f;
                    if (sc > bestScore) {
                        bestScore = sc;
                        bestR = r; bestG = g; bestB = b;
                        bestSat = sat; bestLum = lum;
                    }
                }
            }

            const int idx = by * bw + bx;
            bgR[idx] = static_cast<float>(bestR);
            bgG[idx] = static_cast<float>(bestG);
            bgB[idx] = static_cast<float>(bestB);
            cellSat[idx] = bestSat;
            cellLum[idx] = static_cast<float>(bestLum);
            cellU[idx] = -0.169f * bestR - 0.331f * bestG + 0.500f * bestB;
            cellV[idx] =  0.500f * bestR - 0.419f * bestG - 0.081f * bestB;

            // Neutral paper cell: low saturation (even under warm yellow lamp/shadow) and not solid black
            if (bestSat < 0.24f && bestLum > 38) {
                paperMask[idx] = 1;
                neutralCount++;
            }
        }
    }

    // Fallback for uniformly tinted/yellow receipts (< 30% neutral cells): use distance from median page chroma
    if (neutralCount < (bgSize * 3) / 10) {
        std::vector<float> uCopy = cellU, vCopy = cellV;
        std::nth_element(uCopy.begin(), uCopy.begin() + bgSize / 2, uCopy.end());
        std::nth_element(vCopy.begin(), vCopy.begin() + bgSize / 2, vCopy.end());
        float medU = uCopy[bgSize / 2];
        float medV = vCopy[bgSize / 2];
        neutralCount = 0;
        for (int i = 0; i < bgSize; ++i) {
            if (std::abs(cellU[i] - medU) + std::abs(cellV[i] - medV) < 28.0f && cellLum[i] > 38.0f) {
                paperMask[i] = 1;
                neutralCount++;
            } else {
                paperMask[i] = 0;
            }
        }
    }
    if (neutralCount < bgSize / 20) {
        std::fill(paperMask.begin(), paperMask.end(), 1);
    }

    // 2. Masked Closing (r=2) ONLY on valid paper cells -> removes ink while tracking sharp shadow edges cleanly!
    std::vector<float> tmp(bgSize);
    std::vector<uint8_t> tmpMask(bgSize);
    maskedDilate(bgR.data(), paperMask.data(), tmp.data(), tmpMask.data(), bw, bh, 2);
    maskedErode(bgR.data(), paperMask.data(), tmp.data(), tmpMask.data(), bw, bh, 2);
    maskedDilate(bgG.data(), paperMask.data(), tmp.data(), tmpMask.data(), bw, bh, 2);
    maskedErode(bgG.data(), paperMask.data(), tmp.data(), tmpMask.data(), bw, bh, 2);
    maskedDilate(bgB.data(), paperMask.data(), tmp.data(), tmpMask.data(), bw, bh, 2);
    maskedErode(bgB.data(), paperMask.data(), tmp.data(), tmpMask.data(), bw, bh, 2);

    // 3. Multi-Scale Push-Pull Inpainting fills colored banners/graphics smoothly from surrounding paper illumination!
    if (neutralCount < bgSize) {
        pushPullInpaint(bgR.data(), bgG.data(), bgB.data(), paperMask.data(), bw, bh);
    }

    // 4. Gentle 3x3 smoothing to eliminate grid quantization without smearing sharp shadow boundaries
    boxBlurSeparable(bgR.data(), tmp.data(), bw, bh, 1);
    boxBlurSeparable(bgG.data(), tmp.data(), bw, bh, 1);
    boxBlurSeparable(bgB.data(), tmp.data(), bw, bh, 1);

    const float invScaleX = static_cast<float>(bw - 1) / static_cast<float>(std::max(1, width - 1));
    const float invScaleY = static_cast<float>(bh - 1) / static_cast<float>(std::max(1, height - 1));
    const float detailMul = clampedDetail / 50.0f; // 0.0 .. 2.0 (1.0 at default 50)
    const int inkP2 = estimateNormalizedInkP2Rgba(rgba, width, height, strideBytes, bgR, bgG, bgB, bw, bh, invScaleX, invScaleY);

    if (filterMode == FILTER_DOCUMENT || filterMode == FILTER_SUPER) {
        const bool isSuper = (filterMode == FILTER_SUPER);
        const int baseBlack = isSuper ? 64 : 44;
        const int adaptiveLift = (inkP2 > 42 && inkP2 < 175)
            ? static_cast<int>(std::lround((inkP2 - 42) * (isSuper ? 0.68f : 0.58f)))
            : 0;
        const int blackPt = std::min(isSuper ? 96 : 74, baseBlack + adaptiveLift);
        const int whitePt = isSuper ? 212 : 222;
        const float darkSlope = isSuper ? 0.20f : 0.28f;
        const float midT = isSuper ? 0.66f : 0.58f;
        const float powLow = isSuper ? 1.80f : 1.56f;
        const float powHigh = isSuper ? 1.38f : 1.40f;
        const float satBoost = isSuper ? 1.30f : 1.25f;
        const float normGain = isSuper ? 254.0f : 252.0f;

        uint8_t lut[256];
        for (int v = 0; v < 256; ++v) {
            if (v >= whitePt) {
                lut[v] = 255;
            } else if (v <= blackPt) {
                lut[v] = static_cast<uint8_t>(std::lround(v * darkSlope));
            } else {
                float t = static_cast<float>(v - blackPt) / static_cast<float>(whitePt - blackPt);
                float curved = (t < midT)
                    ? 0.5f * std::pow(t / midT, powLow)
                    : 1.0f - 0.5f * std::pow((1.0f - t) / (1.0f - midT), powHigh);
                lut[v] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(curved * 255.0f))));
            }
        }

        parallelRows(height, [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                const float fy = y * invScaleY;
                const int y0 = static_cast<int>(fy);
                const int y1 = std::min(y0 + 1, bh - 1);
                const float wy = fy - y0;
                const int r0 = y0 * bw;
                const int r1 = y1 * bw;
                uint8_t* row = rgba + static_cast<size_t>(y) * strideBytes;

                for (int x = 0; x < width; ++x) {
                    const float fx = x * invScaleX;
                    const int x0 = static_cast<int>(fx);
                    const int x1 = std::min(x0 + 1, bw - 1);
                    const float wx = fx - x0;

                    const float w00 = (1.0f - wx) * (1.0f - wy);
                    const float w10 = wx * (1.0f - wy);
                    const float w01 = (1.0f - wx) * wy;
                    const float w11 = wx * wy;

                    const float bR = std::max(36.0f, bgR[r0+x0]*w00 + bgR[r0+x1]*w10 + bgR[r1+x0]*w01 + bgR[r1+x1]*w11);
                    const float bG = std::max(36.0f, bgG[r0+x0]*w00 + bgG[r0+x1]*w10 + bgG[r1+x0]*w01 + bgG[r1+x1]*w11);
                    const float bB = std::max(36.0f, bgB[r0+x0]*w00 + bgB[r0+x1]*w10 + bgB[r1+x0]*w01 + bgB[r1+x1]*w11);

                    uint8_t* p = row + x * 4;
                    int nr = clamp255(static_cast<int>(std::lround((p[0] * normGain) / bR)));
                    int ng = clamp255(static_cast<int>(std::lround((p[1] * normGain) / bG)));
                    int nb = clamp255(static_cast<int>(std::lround((p[2] * normGain) / bB)));

                    int lr = lut[nr], lg = lut[ng], lb = lut[nb];
                    int mx = std::max(lr, std::max(lg, lb));
                    int mn = std::min(lr, std::min(lg, lb));
                    if (mx - mn > 22 && mx < 252) {
                        float mean = (lr + lg + lb) * (1.0f / 3.0f);
                        lr = clamp255(static_cast<int>(std::lround(mean + (lr - mean) * satBoost)));
                        lg = clamp255(static_cast<int>(std::lround(mean + (lg - mean) * satBoost)));
                        lb = clamp255(static_cast<int>(std::lround(mean + (lb - mean) * satBoost)));
                    }
                    p[0] = static_cast<uint8_t>(lr);
                    p[1] = static_cast<uint8_t>(lg);
                    p[2] = static_cast<uint8_t>(lb);
                    p[3] = 255;
                }
            }
        });

        applyBrightnessContrastRgba(rgba, width, height, strideBytes, clampedBright, clampedContrast);
        const float baseUsm = isSuper ? 1.85f : 1.40f;
        const int usmThresh = 3;
        const float usmAmt = baseUsm * detailMul;
        if (usmAmt > 0.05f) {
            applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, usmAmt, usmThresh);
        }
    } else if (filterMode == FILTER_LIGHTEN) {
        // Crisp natural illumination leveling + gentle black-point anchor (ideal for CCCD/ID cards, passports, colored certificates)
        uint8_t lightLut[256];
        for (int v = 0; v < 256; ++v) {
            if (v >= 242) lightLut[v] = 255;
            else if (v <= 16) lightLut[v] = static_cast<uint8_t>(std::lround(v * 0.55f));
            else {
                float t = static_cast<float>(v - 16) / (242.0f - 16.0f);
                float curved = (t < 0.5f)
                    ? 0.5f * std::pow(2.0f * t, 1.22f)
                    : 1.0f - 0.5f * std::pow(2.0f * (1.0f - t), 1.16f);
                lightLut[v] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(curved * 255.0f))));
            }
        }
        parallelRows(height, [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                const float fy = y * invScaleY;
                const int y0 = static_cast<int>(fy);
                const int y1 = std::min(y0 + 1, bh - 1);
                const float wy = fy - y0;
                const int r0 = y0 * bw;
                const int r1 = y1 * bw;
                uint8_t* row = rgba + static_cast<size_t>(y) * strideBytes;

                for (int x = 0; x < width; ++x) {
                    const float fx = x * invScaleX;
                    const int x0 = static_cast<int>(fx);
                    const int x1 = std::min(x0 + 1, bw - 1);
                    const float wx = fx - x0;
                    const float w00 = (1.0f - wx) * (1.0f - wy), w10 = wx * (1.0f - wy);
                    const float w01 = (1.0f - wx) * wy, w11 = wx * wy;
                    const float bR = std::max(44.0f, bgR[r0+x0]*w00 + bgR[r0+x1]*w10 + bgR[r1+x0]*w01 + bgR[r1+x1]*w11);
                    const float bG = std::max(44.0f, bgG[r0+x0]*w00 + bgG[r0+x1]*w10 + bgG[r1+x0]*w01 + bgG[r1+x1]*w11);
                    const float bB = std::max(44.0f, bgB[r0+x0]*w00 + bgB[r0+x1]*w10 + bgB[r1+x0]*w01 + bgB[r1+x1]*w11);

                    uint8_t* p = row + x * 4;
                    float nr = std::min(255.0f, (p[0] * 248.0f) / bR);
                    float ng = std::min(255.0f, (p[1] * 248.0f) / bG);
                    float nb = std::min(255.0f, (p[2] * 248.0f) / bB);
                    int mr = clamp255(static_cast<int>(std::lround(nr * 0.68f + p[0] * 0.32f)));
                    int mg = clamp255(static_cast<int>(std::lround(ng * 0.68f + p[1] * 0.32f)));
                    int mb = clamp255(static_cast<int>(std::lround(nb * 0.68f + p[2] * 0.32f)));
                    int lr = lightLut[mr], lg = lightLut[mg], lb = lightLut[mb];
                    int mx = std::max(lr, std::max(lg, lb)), mn = std::min(lr, std::min(lg, lb));
                    if (mx - mn > 18 && mx < 252) {
                        float mean = (lr + lg + lb) * (1.0f / 3.0f);
                        lr = clamp255(static_cast<int>(std::lround(mean + (lr - mean) * 1.14f)));
                        lg = clamp255(static_cast<int>(std::lround(mean + (lg - mean) * 1.14f)));
                        lb = clamp255(static_cast<int>(std::lround(mean + (lb - mean) * 1.14f)));
                    }
                    p[0] = static_cast<uint8_t>(lr);
                    p[1] = static_cast<uint8_t>(lg);
                    p[2] = static_cast<uint8_t>(lb);
                    p[3] = 255;
                }
            }
        });
        applyBrightnessContrastRgba(rgba, width, height, strideBytes, clampedBright, clampedContrast);
        const float usmAmt = 1.05f * detailMul;
        if (usmAmt > 0.05f) {
            applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, usmAmt, 3);
        }
    } else if (filterMode == FILTER_GRAYSCALE) {
        const int gLift = (inkP2 > 42 && inkP2 < 175) ? static_cast<int>(std::lround((inkP2 - 42) * 0.50f)) : 0;
        const int gBlack = std::min(68, 38 + gLift);
        const int gWhite = 224;
        uint8_t gLut[256];
        for (int v = 0; v < 256; ++v) {
            if (v >= gWhite) gLut[v] = 255;
            else if (v <= gBlack) gLut[v] = static_cast<uint8_t>(std::lround(v * 0.28f));
            else {
                float t = static_cast<float>(v - gBlack) / static_cast<float>(gWhite - gBlack);
                float curved = (t < 0.56f)
                    ? 0.5f * std::pow(t / 0.56f, 1.48f)
                    : 1.0f - 0.5f * std::pow((1.0f - t) / 0.44f, 1.35f);
                gLut[v] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(curved * 255.0f))));
            }
        }
        parallelRows(height, [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                const float fy = y * invScaleY;
                const int y0 = static_cast<int>(fy);
                const int y1 = std::min(y0 + 1, bh - 1);
                const float wy = fy - y0;
                const int r0 = y0 * bw;
                const int r1 = y1 * bw;
                uint8_t* row = rgba + static_cast<size_t>(y) * strideBytes;

                for (int x = 0; x < width; ++x) {
                    const float fx = x * invScaleX;
                    const int x0 = static_cast<int>(fx);
                    const int x1 = std::min(x0 + 1, bw - 1);
                    const float wx = fx - x0;
                    const float w00 = (1.0f - wx) * (1.0f - wy), w10 = wx * (1.0f - wy);
                    const float w01 = (1.0f - wx) * wy, w11 = wx * wy;
                    const float bR = bgR[r0+x0]*w00 + bgR[r0+x1]*w10 + bgR[r1+x0]*w01 + bgR[r1+x1]*w11;
                    const float bG = bgG[r0+x0]*w00 + bgG[r0+x1]*w10 + bgG[r1+x0]*w01 + bgG[r1+x1]*w11;
                    const float bB = bgB[r0+x0]*w00 + bgB[r0+x1]*w10 + bgB[r1+x0]*w01 + bgB[r1+x1]*w11;
                    const float bgY = std::max(36.0f, 0.299f * bR + 0.587f * bG + 0.114f * bB);

                    uint8_t* p = row + x * 4;
                    float lum = 0.2126f * p[0] + 0.7152f * p[1] + 0.0722f * p[2];
                    int norm = clamp255(static_cast<int>(std::lround(lum * 252.0f / bgY)));
                    uint8_t gv = gLut[norm];
                    p[0] = gv; p[1] = gv; p[2] = gv; p[3] = 255;
                }
            }
        });
        applyBrightnessContrastRgba(rgba, width, height, strideBytes, clampedBright, clampedContrast);
        const float grayUsm = 1.25f * detailMul;
        if (grayUsm > 0.05f) {
            applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, grayUsm, 3);
        }
    } else if (filterMode == FILTER_BW) {
        // Sharpen fine edges first so thin text strokes don't break during smooth thresholding
        applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, 1.15f * detailMul, 4);
        const float threshShift = -clampedBright * 0.65f;
        const float bandHalf = std::max(12.0f, 28.0f - clampedContrast * 0.45f);
        const float mid = std::max(95.0f, std::min(228.0f, 184.0f + threshShift));
        const float loT = mid - bandHalf;
        const float hiT = mid + bandHalf;

        parallelRows(height, [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                const float fy = y * invScaleY;
                const int y0 = static_cast<int>(fy);
                const int y1 = std::min(y0 + 1, bh - 1);
                const float wy = fy - y0;
                const int r0 = y0 * bw;
                const int r1 = y1 * bw;
                uint8_t* row = rgba + static_cast<size_t>(y) * strideBytes;

                for (int x = 0; x < width; ++x) {
                    const float fx = x * invScaleX;
                    const int x0 = static_cast<int>(fx);
                    const int x1 = std::min(x0 + 1, bw - 1);
                    const float wx = fx - x0;
                    const float w00 = (1.0f - wx) * (1.0f - wy), w10 = wx * (1.0f - wy);
                    const float w01 = (1.0f - wx) * wy, w11 = wx * wy;
                    const float bR = bgR[r0+x0]*w00 + bgR[r0+x1]*w10 + bgR[r1+x0]*w01 + bgR[r1+x1]*w11;
                    const float bG = bgG[r0+x0]*w00 + bgG[r0+x1]*w10 + bgG[r1+x0]*w01 + bgG[r1+x1]*w11;
                    const float bB = bgB[r0+x0]*w00 + bgB[r0+x1]*w10 + bgB[r1+x0]*w01 + bgB[r1+x1]*w11;
                    const float bgY = std::max(36.0f, 0.299f * bR + 0.587f * bG + 0.114f * bB);

                    uint8_t* p = row + x * 4;
                    float lum = 0.299f * p[0] + 0.587f * p[1] + 0.114f * p[2];
                    float norm = std::min(255.0f, std::max(0.0f, lum * 255.0f / bgY));
                    int out;
                    if (norm >= hiT) out = 255;
                    else if (norm <= loT) out = std::min(20, std::max(0, static_cast<int>(std::lround(norm * 0.12f))));
                    else {
                        float t = (norm - loT) / std::max(1.0f, hiT - loT);
                        float smooth = t * t * (3.0f - 2.0f * t);
                        out = clamp255(static_cast<int>(std::lround(14.0f + smooth * 241.0f)));
                    }
                    uint8_t bv = static_cast<uint8_t>(out);
                    p[0] = bv; p[1] = bv; p[2] = bv; p[3] = 255;
                }
            }
        });
    }
}

void inpaintMaskRgba(
    uint8_t* rgba, int width, int height, int strideBytes,
    const uint8_t* mask, int maskW, int maskH
) {
    if (!rgba || !mask || width < 8 || height < 8 || maskW < 4 || maskH < 4) return;

    // 1. Find bounding box of masked pixels in mask coordinates
    int mMinX = maskW, mMinY = maskH, mMaxX = -1, mMaxY = -1;
    for (int y = 0; y < maskH; ++y) {
        const uint8_t* mRow = mask + y * maskW;
        for (int x = 0; x < maskW; ++x) {
            if (mRow[x] != 0) {
                if (x < mMinX) mMinX = x;
                if (x > mMaxX) mMaxX = x;
                if (y < mMinY) mMinY = y;
                if (y > mMaxY) mMaxY = y;
            }
        }
    }
    if (mMaxX < mMinX || mMaxY < mMinY) return;

    // Expand ROI by 24px context border on each side for clean background estimation
    const float sxToImg = static_cast<float>(width) / static_cast<float>(maskW);
    const float syToImg = static_cast<float>(height) / static_cast<float>(maskH);
    const int pad = std::max(24, std::min(width, height) / 24);
    const int rx0 = std::max(0, static_cast<int>(std::floor(mMinX * sxToImg)) - pad);
    const int ry0 = std::max(0, static_cast<int>(std::floor(mMinY * syToImg)) - pad);
    const int rx1 = std::min(width - 1, static_cast<int>(std::ceil((mMaxX + 1) * sxToImg)) + pad);
    const int ry1 = std::min(height - 1, static_cast<int>(std::ceil((mMaxY + 1) * syToImg)) + pad);
    const int roiW = rx1 - rx0 + 1;
    const int roiH = ry1 - ry0 + 1;
    if (roiW < 4 || roiH < 4) return;

    // Work on an efficient bounded grid <= 512px for instant push-pull inpainting (< 20ms)
    const float workScale = std::min(1.0f, 512.0f / static_cast<float>(std::max(roiW, roiH)));
    const int ww = std::max(8, static_cast<int>(std::lround(roiW * workScale)));
    const int wh = std::max(8, static_cast<int>(std::lround(roiH * workScale)));
    const int wn = ww * wh;

    std::vector<float> rBuf(wn), gBuf(wn), bBuf(wn);
    std::vector<uint8_t> valid(wn, 1);

    for (int wy = 0; wy < wh; ++wy) {
        const int iy = ry0 + (wy * roiH) / wh;
        const int my = std::min(maskH - 1, (iy * maskH) / height);
        const uint8_t* imgRow = rgba + static_cast<size_t>(iy) * strideBytes;
        const uint8_t* mRow = mask + my * maskW;
        for (int wx = 0; wx < ww; ++wx) {
            const int ix = rx0 + (wx * roiW) / ww;
            const int mx = std::min(maskW - 1, (ix * maskW) / width);
            const int idx = wy * ww + wx;
            const uint8_t* p = imgRow + ix * 4;
            rBuf[idx] = static_cast<float>(p[0]);
            gBuf[idx] = static_cast<float>(p[1]);
            bBuf[idx] = static_cast<float>(p[2]);
            // Mark erased stroke pixels (and 1px dilation) as invalid holes to fill
            if (mRow[mx] != 0) valid[idx] = 0;
        }
    }

    // Dilate mask by 1 cell to avoid dark halo bleed from erased stroke edges
    std::vector<uint8_t> validDil = valid;
    for (int y = 1; y < wh - 1; ++y) {
        for (int x = 1; x < ww - 1; ++x) {
            const int i = y * ww + x;
            if (!valid[i - 1] || !valid[i + 1] || !valid[i - ww] || !valid[i + ww]) {
                validDil[i] = 0;
            }
        }
    }

    // Multi-Scale Push-Pull Pyramid Inpainting fills every masked pixel smoothly from surrounding paper!
    pushPullInpaint(rBuf.data(), gBuf.data(), bBuf.data(), validDil.data(), ww, wh);
    std::vector<float> tmp(wn);
    boxBlurSeparable(rBuf.data(), tmp.data(), ww, wh, 1);
    boxBlurSeparable(gBuf.data(), tmp.data(), ww, wh, 1);
    boxBlurSeparable(bBuf.data(), tmp.data(), ww, wh, 1);

    // Composite reconstructed fill smoothly back onto original RGBA pixels where mask != 0
    const float invRoiX = static_cast<float>(ww - 1) / static_cast<float>(std::max(1, roiW - 1));
    const float invRoiY = static_cast<float>(wh - 1) / static_cast<float>(std::max(1, roiH - 1));

    parallelRows(roiH, [&](int dyStart, int dyEnd) {
        for (int dy = dyStart; dy < dyEnd; ++dy) {
            const int iy = ry0 + dy;
            const int my = std::min(maskH - 1, (iy * maskH) / height);
            const uint8_t* mRow = mask + my * maskW;
            uint8_t* imgRow = rgba + static_cast<size_t>(iy) * strideBytes;

            const float fy = dy * invRoiY;
            const int y0 = static_cast<int>(fy);
            const int y1 = std::min(y0 + 1, wh - 1);
            const float ty = fy - y0;

            for (int dx = 0; dx < roiW; ++dx) {
                const int ix = rx0 + dx;
                const int mx = std::min(maskW - 1, (ix * maskW) / width);
                const uint8_t mv = mRow[mx];
                if (mv == 0) continue;

                const float fx = dx * invRoiX;
                const int x0 = static_cast<int>(fx);
                const int x1 = std::min(x0 + 1, ww - 1);
                const float tx = fx - x0;
                const float w00 = (1.0f - tx) * (1.0f - ty), w10 = tx * (1.0f - ty);
                const float w01 = (1.0f - tx) * ty, w11 = tx * ty;

                const int i00 = y0 * ww + x0, i10 = y0 * ww + x1;
                const int i01 = y1 * ww + x0, i11 = y1 * ww + x1;
                const float fr = rBuf[i00]*w00 + rBuf[i10]*w10 + rBuf[i01]*w01 + rBuf[i11]*w11;
                const float fg = gBuf[i00]*w00 + gBuf[i10]*w10 + gBuf[i01]*w01 + gBuf[i11]*w11;
                const float fb = bBuf[i00]*w00 + bBuf[i10]*w10 + bBuf[i01]*w01 + bBuf[i11]*w11;

                // Soft feather alpha if mask stores 1..255 (255 = full replace)
                const float alpha = (mv >= 250) ? 1.0f : (static_cast<float>(mv) / 255.0f);
                uint8_t* p = imgRow + ix * 4;
                p[0] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(p[0] * (1.0f - alpha) + fr * alpha))));
                p[1] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(p[1] * (1.0f - alpha) + fg * alpha))));
                p[2] = static_cast<uint8_t>(clamp255(static_cast<int>(std::lround(p[2] * (1.0f - alpha) + fb * alpha))));
            }
        }
    });
}

void warpPerspectiveRgba(
    const uint8_t* src, int srcW, int srcH, int srcStride,
    uint8_t* dst, int dstW, int dstH, int dstStride,
    const double hMat[9]
) {
    const double h00 = hMat[0], h01 = hMat[1], h02 = hMat[2];
    const double h10 = hMat[3], h11 = hMat[4], h12 = hMat[5];
    const double h20 = hMat[6], h21 = hMat[7], h22 = hMat[8];
    const float maxX = static_cast<float>(srcW - 1);
    const float maxY = static_cast<float>(srcH - 1);

    parallelRows(dstH, [&](int yStart, int yEnd) {
        for (int v = yStart; v < yEnd; ++v) {
            const double baseX = h01 * v + h02;
            const double baseY = h11 * v + h12;
            const double baseW = h21 * v + h22;
            uint8_t* dRow = dst + static_cast<size_t>(v) * dstStride;
            for (int u = 0; u < dstW; ++u) {
                const double denom = h20 * u + baseW;
                const float sx = std::max(0.0f, std::min(maxX, static_cast<float>((h00 * u + baseX) / denom)));
                const float sy = std::max(0.0f, std::min(maxY, static_cast<float>((h10 * u + baseY) / denom)));
                const int x0 = static_cast<int>(sx), y0 = static_cast<int>(sy);
                const int x1 = std::min(x0 + 1, srcW - 1), y1 = std::min(y0 + 1, srcH - 1);
                const float fx = sx - x0, fy = sy - y0;
                const float w00 = (1.0f - fx) * (1.0f - fy);
                const float w10 = fx * (1.0f - fy);
                const float w01 = (1.0f - fx) * fy;
                const float w11 = fx * fy;

                const uint8_t* r0 = src + static_cast<size_t>(y0) * srcStride;
                const uint8_t* r1 = src + static_cast<size_t>(y1) * srcStride;
                const uint8_t* p00 = r0 + x0 * 4;
                const uint8_t* p10 = r0 + x1 * 4;
                const uint8_t* p01 = r1 + x0 * 4;
                const uint8_t* p11 = r1 + x1 * 4;

                uint8_t* o = dRow + u * 4;
                o[0] = static_cast<uint8_t>(clamp255(static_cast<int>(p00[0]*w00 + p10[0]*w10 + p01[0]*w01 + p11[0]*w11 + 0.5f)));
                o[1] = static_cast<uint8_t>(clamp255(static_cast<int>(p00[1]*w00 + p10[1]*w10 + p01[1]*w01 + p11[1]*w11 + 0.5f)));
                o[2] = static_cast<uint8_t>(clamp255(static_cast<int>(p00[2]*w00 + p10[2]*w10 + p01[2]*w01 + p11[2]*w11 + 0.5f)));
                o[3] = 255;
            }
        }
    });
}

void warpMeshRgba(
    const uint8_t* src, int srcW, int srcH, int srcStride,
    uint8_t* dst, int dstW, int dstH, int dstStride,
    const float* gridX, const float* gridY, int gridCols, int gridRows
) {
    const int strideG = gridCols + 1;
    const float maxX = static_cast<float>(srcW - 1);
    const float maxY = static_cast<float>(srcH - 1);
    const float invW = static_cast<float>(gridCols) / static_cast<float>(std::max(1, dstW - 1));
    const float invH = static_cast<float>(gridRows) / static_cast<float>(std::max(1, dstH - 1));

    parallelRows(dstH, [&](int yStart, int yEnd) {
        for (int v = yStart; v < yEnd; ++v) {
            const float gv = v * invH;
            const int gy = std::min(gridRows - 1, static_cast<int>(gv));
            const float ty = gv - gy;
            const int gRow0 = gy * strideG;
            const int gRow1 = (gy + 1) * strideG;
            uint8_t* dRow = dst + static_cast<size_t>(v) * dstStride;

            for (int u = 0; u < dstW; ++u) {
                const float gu = u * invW;
                const int gx = std::min(gridCols - 1, static_cast<int>(gu));
                const float tx = gu - gx;

                const float gw00 = (1.0f - tx) * (1.0f - ty);
                const float gw10 = tx * (1.0f - ty);
                const float gw01 = (1.0f - tx) * ty;
                const float gw11 = tx * ty;

                const int i00 = gRow0 + gx, i10 = gRow0 + gx + 1;
                const int i01 = gRow1 + gx, i11 = gRow1 + gx + 1;

                const float sx = std::max(0.0f, std::min(maxX,
                    gridX[i00]*gw00 + gridX[i10]*gw10 + gridX[i01]*gw01 + gridX[i11]*gw11));
                const float sy = std::max(0.0f, std::min(maxY,
                    gridY[i00]*gw00 + gridY[i10]*gw10 + gridY[i01]*gw01 + gridY[i11]*gw11));

                const int x0 = static_cast<int>(sx), y0 = static_cast<int>(sy);
                const int x1 = std::min(x0 + 1, srcW - 1), y1 = std::min(y0 + 1, srcH - 1);
                const float fx = sx - x0, fy = sy - y0;
                const float w00 = (1.0f - fx) * (1.0f - fy);
                const float w10 = fx * (1.0f - fy);
                const float w01 = (1.0f - fx) * fy;
                const float w11 = fx * fy;

                const uint8_t* r0 = src + static_cast<size_t>(y0) * srcStride;
                const uint8_t* r1 = src + static_cast<size_t>(y1) * srcStride;
                const uint8_t* p00 = r0 + x0 * 4;
                const uint8_t* p10 = r0 + x1 * 4;
                const uint8_t* p01 = r1 + x0 * 4;
                const uint8_t* p11 = r1 + x1 * 4;

                uint8_t* o = dRow + u * 4;
                o[0] = static_cast<uint8_t>(clamp255(static_cast<int>(p00[0]*w00 + p10[0]*w10 + p01[0]*w01 + p11[0]*w11 + 0.5f)));
                o[1] = static_cast<uint8_t>(clamp255(static_cast<int>(p00[1]*w00 + p10[1]*w10 + p01[1]*w01 + p11[1]*w11 + 0.5f)));
                o[2] = static_cast<uint8_t>(clamp255(static_cast<int>(p00[2]*w00 + p10[2]*w10 + p01[2]*w01 + p11[2]*w11 + 0.5f)));
                o[3] = 255;
            }
        }
    });
}

float computeBlurScoreYuv(
    const uint8_t* yData, int yLimit, int width, int height, int yRowStride, int yPixelStride
) {
    if (!yData || width < 16 || height < 16) return 100.0f;
    const int x0 = std::max(1, (width * 20) / 100);
    const int x1 = std::min(width - 2, (width * 80) / 100);
    const int y0 = std::max(1, (height * 20) / 100);
    const int y1 = std::min(height - 2, (height * 80) / 100);

    double sum = 0.0, sumSq = 0.0;
    int cnt = 0;
    for (int y = y0; y <= y1; y += 2) {
        const int rUp = (y - 1) * yRowStride;
        const int rMid = y * yRowStride;
        const int rDn = (y + 1) * yRowStride;
        if (rDn + (x1 + 1) * yPixelStride >= yLimit) break;
        for (int x = x0; x <= x1; x += 2) {
            const int xo = x * yPixelStride;
            const int lap = 4 * static_cast<int>(yData[rMid + xo])
                - static_cast<int>(yData[rMid + xo - yPixelStride])
                - static_cast<int>(yData[rMid + xo + yPixelStride])
                - static_cast<int>(yData[rUp + xo])
                - static_cast<int>(yData[rDn + xo]);
            sum += lap;
            sumSq += static_cast<double>(lap) * lap;
            cnt++;
        }
    }
    if (cnt <= 1) return 100.0f;
    const double mean = sum / cnt;
    const double var = std::max(0.0, sumSq / cnt - mean * mean);
    return static_cast<float>(std::sqrt(var));
}

} // namespace scanvl
