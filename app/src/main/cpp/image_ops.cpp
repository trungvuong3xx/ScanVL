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
    if (w < 3 || h < 3) return;
    std::vector<uint8_t> prevRow(w * 4);
    std::vector<uint8_t> curRow(w * 4);
    std::memcpy(prevRow.data(), rgba, w * 4);
    std::memcpy(curRow.data(), rgba + strideBytes, w * 4);

    for (int y = 1; y < h - 1; ++y) {
        uint8_t* dstRow = rgba + static_cast<size_t>(y) * strideBytes;
        const uint8_t* nextRow = rgba + static_cast<size_t>(y + 1) * strideBytes;
        for (int x = 1; x < w - 1; ++x) {
            const int o = x * 4;
            const int r = curRow[o], g = curRow[o + 1], b = curRow[o + 2];
            // Skip pure white background
            if (r >= 246 && g >= 246 && b >= 246) continue;

            const int blurR = (r * 4 + prevRow[o] + nextRow[o] + curRow[o - 4] + curRow[o + 4]) >> 3;
            const int blurG = (g * 4 + prevRow[o + 1] + nextRow[o + 1] + curRow[o - 3] + curRow[o + 5]) >> 3;
            const int blurB = (b * 4 + prevRow[o + 2] + nextRow[o + 2] + curRow[o - 2] + curRow[o + 6]) >> 3;

            const int dr = r - blurR;
            const int dg = g - blurG;
            const int db = b - blurB;
            if (std::abs(dr) > threshold || std::abs(dg) > threshold || std::abs(db) > threshold) {
                dstRow[o]     = static_cast<uint8_t>(clamp255(r + static_cast<int>(std::lround(dr * amount))));
                dstRow[o + 1] = static_cast<uint8_t>(clamp255(g + static_cast<int>(std::lround(dg * amount))));
                dstRow[o + 2] = static_cast<uint8_t>(clamp255(b + static_cast<int>(std::lround(db * amount))));
            }
        }
        prevRow.swap(curRow);
        std::memcpy(curRow.data(), nextRow, w * 4);
    }
}

} // namespace

void enhanceRgbaInPlace(uint8_t* rgba, int width, int height, int strideBytes, int filterMode) {
    if (!rgba || filterMode == FILTER_ORIGINAL || width <= 4 || height <= 4) return;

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

    if (filterMode == FILTER_DOCUMENT) {
        // S-curve LUT: clean white >= 232, crisp dark ink <= 22, vivid midtones
        uint8_t lut[256];
        for (int v = 0; v < 256; ++v) {
            if (v >= 232) {
                lut[v] = 255;
            } else if (v <= 22) {
                lut[v] = static_cast<uint8_t>(std::lround(v * 0.50f));
            } else {
                float t = static_cast<float>(v - 22) / static_cast<float>(232 - 22);
                float curved = (t < 0.5f)
                    ? 0.5f * std::pow(2.0f * t, 1.24f)
                    : 1.0f - 0.5f * std::pow(2.0f * (1.0f - t), 1.30f);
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
                    int nr = clamp255(static_cast<int>(std::lround((p[0] * 251.0f) / bR)));
                    int ng = clamp255(static_cast<int>(std::lround((p[1] * 251.0f) / bG)));
                    int nb = clamp255(static_cast<int>(std::lround((p[2] * 251.0f) / bB)));

                    int lr = lut[nr], lg = lut[ng], lb = lut[nb];
                    // Gentle saturation preservation boost on colored stamps/headers (keeps red stamps & blue bars rich!)
                    int mx = std::max(lr, std::max(lg, lb));
                    int mn = std::min(lr, std::min(lg, lb));
                    if (mx - mn > 22 && mx < 252) {
                        float mean = (lr + lg + lb) * (1.0f / 3.0f);
                        lr = clamp255(static_cast<int>(std::lround(mean + (lr - mean) * 1.12f)));
                        lg = clamp255(static_cast<int>(std::lround(mean + (lg - mean) * 1.12f)));
                        lb = clamp255(static_cast<int>(std::lround(mean + (lb - mean) * 1.12f)));
                    }
                    p[0] = static_cast<uint8_t>(lr);
                    p[1] = static_cast<uint8_t>(lg);
                    p[2] = static_cast<uint8_t>(lb);
                    p[3] = 255;
                }
            }
        });

        // Crisp edge-aware unsharp mask matching CamScanner text sharpness (~70-85 Laplacian std)
        applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, 0.88f, 8);
    } else if (filterMode == FILTER_GRAYSCALE) {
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
                    float norm = std::min(255.0f, std::max(0.0f, lum * 252.0f / bgY));
                    norm = std::min(255.0f, std::max(0.0f, (norm - 14.0f) * (255.0f / (236.0f - 14.0f))));
                    uint8_t gv = static_cast<uint8_t>(std::lround(norm));
                    p[0] = gv; p[1] = gv; p[2] = gv; p[3] = 255;
                }
            }
        });
        applyEdgeAwareUsmRgba(rgba, width, height, strideBytes, 0.42f, 8);
    } else if (filterMode == FILTER_BW) {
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
                    if (norm >= 214.0f) out = 255;
                    else if (norm <= 132.0f) out = std::min(28, std::max(0, static_cast<int>(std::lround(norm * 0.16f))));
                    else {
                        float t = (norm - 132.0f) / (214.0f - 132.0f);
                        float smooth = t * t * (3.0f - 2.0f * t);
                        out = clamp255(static_cast<int>(std::lround(20.0f + smooth * 235.0f)));
                    }
                    uint8_t bv = static_cast<uint8_t>(out);
                    p[0] = bv; p[1] = bv; p[2] = bv; p[3] = 255;
                }
            }
        });
    }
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
