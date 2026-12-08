#include "docaligner_engine.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define SCANVL_NEON 1
#define SCANVL_SSE2 0
#elif defined(__SSE2__)
#include <emmintrin.h>
#define SCANVL_NEON 0
#define SCANVL_SSE2 1
#else
#define SCANVL_NEON 0
#define SCANVL_SSE2 0
#endif

namespace scanvl {

namespace {

enum OpCode : uint8_t {
    OP_CONV = 1,
    OP_RELU = 2,
    OP_WEIGHTED_SUM = 3,
    OP_RESIZE_2X = 4,
    OP_MAX_POOL = 5,
    OP_GLOBAL_AVG_POOL = 6,
    OP_ADD_SCALAR = 7,
    OP_CLIP = 8,
    OP_MUL_SCALAR = 9,
    OP_MUL_BROADCAST = 10,
    OP_SIGMOID = 11,
};

struct Tensor {
    int c = 0, h = 0, w = 0;
    std::vector<float> data;

    void alloc(int cc, int hh, int ww) {
        c = cc; h = hh; w = ww;
        data.resize(static_cast<size_t>(cc) * hh * ww);
    }
    void release() {
        c = h = w = 0;
        std::vector<float>().swap(data);
    }
};

// IEEE-754 binary16 -> float32 (exact, branch-minimal, portable across all ABIs)
inline float fp16ToFp32(uint16_t h) {
    uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x03FFu;
    uint32_t bits = 0;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            exp = 1;
            while ((mant & 0x0400u) == 0) {
                mant <<= 1;
                exp--;
            }
            mant &= 0x03FFu;
            bits = sign | ((exp + 112u) << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7F800000u | (mant << 13);
    } else {
        bits = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float out;
    std::memcpy(&out, &bits, sizeof(float));
    return out;
}

class BinaryReader {
public:
    BinaryReader(const uint8_t* ptr, size_t len) : ptr_(ptr), len_(len), pos_(0) {}

    bool readBytes(void* dst, size_t n) {
        if (pos_ + n > len_) return false;
        std::memcpy(dst, ptr_ + pos_, n);
        pos_ += n;
        return true;
    }

    template <typename T>
    bool read(T& out) {
        return readBytes(&out, sizeof(T));
    }

    const uint8_t* skipAndPtr(size_t n) {
        if (pos_ + n > len_) return nullptr;
        const uint8_t* p = ptr_ + pos_;
        pos_ += n;
        return p;
    }

private:
    const uint8_t* ptr_;
    size_t len_;
    size_t pos_;
};

// Persistent 3-worker thread pool (0 pthread_create overhead per layer/frame!)
class TinyThreadPool {
public:
    static TinyThreadPool& instance() {
        static TinyThreadPool pool;
        return pool;
    }

    int threadCount() const { return totalThreads_; }

    template <typename Fn>
    void parallelFor(int count, int minWorkPerThread, Fn&& fn) {
        int threads = totalThreads_;
        if (threads <= 1 || count < minWorkPerThread * 2) {
            fn(0, count);
            return;
        }
        threads = std::min(threads, count / std::max(1, minWorkPerThread));
        if (threads <= 1) {
            fn(0, count);
            return;
        }

        // If another thread is already using the pool, execute inline cleanly without blocking
        if (!dispatchMutex_.try_lock()) {
            fn(0, count);
            return;
        }
        std::unique_lock<std::mutex> dispatchGuard(dispatchMutex_, std::adopt_lock);

        int chunk = (count + threads - 1) / threads;
        int workersToWake = 0;
        for (int t = 1; t < threads; ++t) {
            int s = t * chunk;
            int e = std::min(count, s + chunk);
            if (s >= e) break;
            workerRanges_[t - 1][0] = s;
            workerRanges_[t - 1][1] = e;
            workersToWake++;
        }
        if (workersToWake == 0) {
            fn(0, count);
            return;
        }

        currentFn_ = [&](int s, int e) { fn(s, e); };
        activeWorkers_ = workersToWake;
        remaining_.store(workersToWake, std::memory_order_release);
        {
            std::lock_guard<std::mutex> lk(mu_);
            generation_++;
        }
        cvStart_.notify_all();

        // Main thread runs chunk 0
        fn(0, std::min(count, chunk));

        // Wait for all woken workers (spin briefly for ultra-low latency before sleeping)
        int spins = 0;
        while (remaining_.load(std::memory_order_acquire) > 0) {
            if (++spins > 2000) {
                std::unique_lock<std::mutex> lk(mu_);
                cvDone_.wait(lk, [&]() { return remaining_.load(std::memory_order_acquire) == 0; });
            }
        }
        currentFn_ = nullptr;
    }

private:
    TinyThreadPool() {
        int hw = static_cast<int>(std::thread::hardware_concurrency());
        totalThreads_ = std::min(4, std::max(1, hw));
        for (int i = 0; i < totalThreads_ - 1; ++i) {
            workers_.emplace_back([this, i]() { workerLoop(i); });
        }
    }

    ~TinyThreadPool() {
        {
            std::lock_guard<std::mutex> lk(mu_);
            stop_ = true;
            generation_++;
        }
        cvStart_.notify_all();
        for (auto& w : workers_) {
            if (w.joinable()) w.join();
        }
    }

    void workerLoop(int idx) {
        uint64_t seenGen = 0;
        while (true) {
            {
                std::unique_lock<std::mutex> lk(mu_);
                cvStart_.wait(lk, [&]() { return stop_ || generation_ != seenGen; });
                if (stop_) return;
                seenGen = generation_;
            }
            if (idx < activeWorkers_ && currentFn_) {
                currentFn_(workerRanges_[idx][0], workerRanges_[idx][1]);
                if (remaining_.fetch_sub(1, std::memory_order_acq_rel) == 1) {
                    std::lock_guard<std::mutex> lk(mu_);
                    cvDone_.notify_one();
                }
            }
        }
    }

    int totalThreads_ = 1;
    std::vector<std::thread> workers_;
    std::mutex dispatchMutex_;
    std::mutex mu_;
    std::condition_variable cvStart_;
    std::condition_variable cvDone_;
    bool stop_ = false;
    uint64_t generation_ = 0;
    int activeWorkers_ = 0;
    int workerRanges_[3][2] = {{0, 0}, {0, 0}, {0, 0}};
    std::atomic<int> remaining_{0};
    std::function<void(int, int)> currentFn_;
};

template <typename Fn>
inline void parallelFor(int count, int minWorkPerThread, Fn&& fn) {
    TinyThreadPool::instance().parallelFor(count, minWorkPerThread, std::forward<Fn>(fn));
}

// Fast 1x1 pointwise convolution (the dominant FLOPs in LCNet + BiFPN)
// Uses NEON fused multiply-add over 4 spatial positions simultaneously!
void conv1x1(
    const Tensor& in,
    Tensor& out,
    const float* weights, // [oc, ic]
    const float* bias,    // [oc]
    int oc,
    bool relu
) {
    const int ic = in.c;
    const int hw = in.h * in.w;
    out.alloc(oc, in.h, in.w);
    const float* inPtr = in.data.data();
    float* outPtr = out.data.data();

    parallelFor(oc, 8, [&](int c0, int c1) {
        for (int o = c0; o < c1; ++o) {
            float* dst = outPtr + static_cast<size_t>(o) * hw;
            const float* wRow = weights + static_cast<size_t>(o) * ic;
            const float bVal = bias[o];

            // Initialize output channel with bias
            int p = 0;
#if SCANVL_NEON
            float32x4_t vb = vdupq_n_f32(bVal);
            for (; p + 4 <= hw; p += 4) {
                vst1q_f32(dst + p, vb);
            }
#elif SCANVL_SSE2
            __m128 vb = _mm_set1_ps(bVal);
            for (; p + 4 <= hw; p += 4) {
                _mm_storeu_ps(dst + p, vb);
            }
#endif
            for (; p < hw; ++p) dst[p] = bVal;

            // Accumulate 4 input channels at a time to reduce output memory traffic 4x
            int i = 0;
            for (; i + 4 <= ic; i += 4) {
                const float w0 = wRow[i];
                const float w1 = wRow[i + 1];
                const float w2 = wRow[i + 2];
                const float w3 = wRow[i + 3];
                const float* s0 = inPtr + static_cast<size_t>(i) * hw;
                const float* s1 = s0 + hw;
                const float* s2 = s1 + hw;
                const float* s3 = s2 + hw;
                int j = 0;
#if SCANVL_NEON
                float32x4_t vw0 = vdupq_n_f32(w0);
                float32x4_t vw1 = vdupq_n_f32(w1);
                float32x4_t vw2 = vdupq_n_f32(w2);
                float32x4_t vw3 = vdupq_n_f32(w3);
                for (; j + 4 <= hw; j += 4) {
                    float32x4_t acc = vld1q_f32(dst + j);
                    acc = vmlaq_f32(acc, vld1q_f32(s0 + j), vw0);
                    acc = vmlaq_f32(acc, vld1q_f32(s1 + j), vw1);
                    acc = vmlaq_f32(acc, vld1q_f32(s2 + j), vw2);
                    acc = vmlaq_f32(acc, vld1q_f32(s3 + j), vw3);
                    vst1q_f32(dst + j, acc);
                }
#elif SCANVL_SSE2
                __m128 vw0 = _mm_set1_ps(w0);
                __m128 vw1 = _mm_set1_ps(w1);
                __m128 vw2 = _mm_set1_ps(w2);
                __m128 vw3 = _mm_set1_ps(w3);
                for (; j + 4 <= hw; j += 4) {
                    __m128 acc = _mm_loadu_ps(dst + j);
                    acc = _mm_add_ps(acc, _mm_mul_ps(_mm_loadu_ps(s0 + j), vw0));
                    acc = _mm_add_ps(acc, _mm_mul_ps(_mm_loadu_ps(s1 + j), vw1));
                    acc = _mm_add_ps(acc, _mm_mul_ps(_mm_loadu_ps(s2 + j), vw2));
                    acc = _mm_add_ps(acc, _mm_mul_ps(_mm_loadu_ps(s3 + j), vw3));
                    _mm_storeu_ps(dst + j, acc);
                }
#endif
                for (; j < hw; ++j) {
                    dst[j] += s0[j] * w0 + s1[j] * w1 + s2[j] * w2 + s3[j] * w3;
                }
            }
            for (; i < ic; ++i) {
                const float w0 = wRow[i];
                const float* s0 = inPtr + static_cast<size_t>(i) * hw;
                int j = 0;
#if SCANVL_NEON
                float32x4_t vw0 = vdupq_n_f32(w0);
                for (; j + 4 <= hw; j += 4) {
                    float32x4_t acc = vld1q_f32(dst + j);
                    acc = vmlaq_f32(acc, vld1q_f32(s0 + j), vw0);
                    vst1q_f32(dst + j, acc);
                }
#elif SCANVL_SSE2
                __m128 vw0 = _mm_set1_ps(w0);
                for (; j + 4 <= hw; j += 4) {
                    __m128 acc = _mm_loadu_ps(dst + j);
                    acc = _mm_add_ps(acc, _mm_mul_ps(_mm_loadu_ps(s0 + j), vw0));
                    _mm_storeu_ps(dst + j, acc);
                }
#endif
                for (; j < hw; ++j) dst[j] += s0[j] * w0;
            }

            if (relu) {
                int j = 0;
#if SCANVL_NEON
                float32x4_t zero = vdupq_n_f32(0.0f);
                for (; j + 4 <= hw; j += 4) {
                    vst1q_f32(dst + j, vmaxq_f32(vld1q_f32(dst + j), zero));
                }
#elif SCANVL_SSE2
                __m128 zero = _mm_setzero_ps();
                for (; j + 4 <= hw; j += 4) {
                    _mm_storeu_ps(dst + j, _mm_max_ps(_mm_loadu_ps(dst + j), zero));
                }
#endif
                for (; j < hw; ++j) {
                    if (dst[j] < 0.0f) dst[j] = 0.0f;
                }
            }
        }
    });
}

// Fast depthwise convolution (groups == oc == ic), supports 3x3 and 5x5, stride 1 or 2
void convDepthwise(
    const Tensor& in,
    Tensor& out,
    const float* weights, // [oc, kh, kw]
    const float* bias,
    int kh, int kw,
    int sh, int sw,
    int pt, int pl, int pb, int pr,
    bool relu
) {
    const int c = in.c;
    const int ih = in.h, iw = in.w;
    const int oh = (ih + pt + pb - kh) / sh + 1;
    const int ow = (iw + pl + pr - kw) / sw + 1;
    out.alloc(c, oh, ow);

    const float* inPtr = in.data.data();
    float* outPtr = out.data.data();
    const int ihw = ih * iw;
    const int ohw = oh * ow;
    const int ksize = kh * kw;

    parallelFor(c, 8, [&](int c0, int c1) {
        for (int ch = c0; ch < c1; ++ch) {
            const float* src = inPtr + static_cast<size_t>(ch) * ihw;
            float* dst = outPtr + static_cast<size_t>(ch) * ohw;
            const float* k = weights + static_cast<size_t>(ch) * ksize;
            const float bVal = bias[ch];

            for (int oy = 0; oy < oh; ++oy) {
                const int iyBase = oy * sh - pt;
                float* dRow = dst + oy * ow;
                for (int ox = 0; ox < ow; ++ox) {
                    const int ixBase = ox * sw - pl;
                    float sum = bVal;
                    for (int ky = 0; ky < kh; ++ky) {
                        const int iy = iyBase + ky;
                        if (iy < 0 || iy >= ih) continue;
                        const float* sRow = src + iy * iw;
                        const float* kRow = k + ky * kw;
                        for (int kx = 0; kx < kw; ++kx) {
                            const int ix = ixBase + kx;
                            if (ix >= 0 && ix < iw) {
                                sum += sRow[ix] * kRow[kx];
                            }
                        }
                    }
                    if (relu && sum < 0.0f) sum = 0.0f;
                    dRow[ox] = sum;
                }
            }
        }
    });
}

// General Conv2D (used for stem 3x3 stride 2 and any standard non-1x1 conv)
void convGeneral(
    const Tensor& in,
    Tensor& out,
    const float* weights,
    const float* bias,
    int oc, int icG, int groups,
    int kh, int kw,
    int sh, int sw,
    int pt, int pl, int pb, int pr,
    bool relu
) {
    const int ih = in.h, iw = in.w;
    const int oh = (ih + pt + pb - kh) / sh + 1;
    const int ow = (iw + pl + pr - kw) / sw + 1;
    out.alloc(oc, oh, ow);

    const float* inPtr = in.data.data();
    float* outPtr = out.data.data();
    const int ihw = ih * iw;
    const int ohw = oh * ow;
    const int ocPerG = oc / groups;
    const int kPerOc = icG * kh * kw;

    parallelFor(oc, 4, [&](int c0, int c1) {
        for (int o = c0; o < c1; ++o) {
            const int g = o / ocPerG;
            const int icStart = g * icG;
            float* dst = outPtr + static_cast<size_t>(o) * ohw;
            const float* wBase = weights + static_cast<size_t>(o) * kPerOc;
            const float bVal = bias[o];

            for (int oy = 0; oy < oh; ++oy) {
                const int iyBase = oy * sh - pt;
                float* dRow = dst + oy * ow;
                for (int ox = 0; ox < ow; ++ox) {
                    const int ixBase = ox * sw - pl;
                    float sum = bVal;
                    for (int ic = 0; ic < icG; ++ic) {
                        const float* src = inPtr + static_cast<size_t>(icStart + ic) * ihw;
                        const float* k = wBase + ic * kh * kw;
                        for (int ky = 0; ky < kh; ++ky) {
                            const int iy = iyBase + ky;
                            if (iy < 0 || iy >= ih) continue;
                            const float* sRow = src + iy * iw;
                            const float* kRow = k + ky * kw;
                            for (int kx = 0; kx < kw; ++kx) {
                                const int ix = ixBase + kx;
                                if (ix >= 0 && ix < iw) {
                                    sum += sRow[ix] * kRow[kx];
                                }
                            }
                        }
                    }
                    if (relu && sum < 0.0f) sum = 0.0f;
                    dRow[ox] = sum;
                }
            }
        }
    });
}

// Bilinear 2x upsample matching ONNX Resize(mode=linear, coordinate_transformation_mode=half_pixel)
void resize2xBilinear(const Tensor& in, Tensor& out) {
    const int c = in.c;
    const int ih = in.h, iw = in.w;
    const int oh = ih * 2, ow = iw * 2;
    out.alloc(c, oh, ow);

    // Precompute source indices and weights once for all channels!
    std::vector<int> y0v(oh), y1v(oh), x0v(ow), x1v(ow);
    std::vector<float> wyv(oh), wxv(ow);
    for (int oy = 0; oy < oh; ++oy) {
        float sy = (oy + 0.5f) * 0.5f - 0.5f;
        sy = std::max(0.0f, std::min(static_cast<float>(ih - 1), sy));
        int y0 = static_cast<int>(sy);
        int y1 = std::min(y0 + 1, ih - 1);
        y0v[oy] = y0; y1v[oy] = y1; wyv[oy] = sy - y0;
    }
    for (int ox = 0; ox < ow; ++ox) {
        float sx = (ox + 0.5f) * 0.5f - 0.5f;
        sx = std::max(0.0f, std::min(static_cast<float>(iw - 1), sx));
        int x0 = static_cast<int>(sx);
        int x1 = std::min(x0 + 1, iw - 1);
        x0v[ox] = x0; x1v[ox] = x1; wxv[ox] = sx - x0;
    }

    const int ihw = ih * iw;
    const int ohw = oh * ow;
    const float* inPtr = in.data.data();
    float* outPtr = out.data.data();

    parallelFor(c, 8, [&](int c0, int c1) {
        for (int ch = c0; ch < c1; ++ch) {
            const float* src = inPtr + static_cast<size_t>(ch) * ihw;
            float* dst = outPtr + static_cast<size_t>(ch) * ohw;
            for (int oy = 0; oy < oh; ++oy) {
                const float* r0 = src + y0v[oy] * iw;
                const float* r1 = src + y1v[oy] * iw;
                const float wy = wyv[oy];
                const float iy = 1.0f - wy;
                float* dRow = dst + oy * ow;
                for (int ox = 0; ox < ow; ++ox) {
                    const int x0 = x0v[ox], x1 = x1v[ox];
                    const float wx = wxv[ox];
                    const float ix = 1.0f - wx;
                    dRow[ox] = (r0[x0] * ix + r0[x1] * wx) * iy +
                               (r1[x0] * ix + r1[x1] * wx) * wy;
                }
            }
        }
    });
}

void maxPool2d(const Tensor& in, Tensor& out, int kh, int kw, int sh, int sw, int pt, int pl, int pb, int pr) {
    const int c = in.c;
    const int ih = in.h, iw = in.w;
    const int oh = (ih + pt + pb - kh) / sh + 1;
    const int ow = (iw + pl + pr - kw) / sw + 1;
    out.alloc(c, oh, ow);

    const int ihw = ih * iw;
    const int ohw = oh * ow;
    const float* inPtr = in.data.data();
    float* outPtr = out.data.data();

    for (int ch = 0; ch < c; ++ch) {
        const float* src = inPtr + static_cast<size_t>(ch) * ihw;
        float* dst = outPtr + static_cast<size_t>(ch) * ohw;
        for (int oy = 0; oy < oh; ++oy) {
            const int iy0 = oy * sh - pt;
            float* dRow = dst + oy * ow;
            for (int ox = 0; ox < ow; ++ox) {
                const int ix0 = ox * sw - pl;
                float m = -1e30f;
                for (int ky = 0; ky < kh; ++ky) {
                    int iy = iy0 + ky;
                    if (iy < 0 || iy >= ih) continue;
                    const float* sRow = src + iy * iw;
                    for (int kx = 0; kx < kw; ++kx) {
                        int ix = ix0 + kx;
                        if (ix >= 0 && ix < iw && sRow[ix] > m) {
                            m = sRow[ix];
                        }
                    }
                }
                dRow[ox] = m;
            }
        }
    }
}

} // namespace

bool DocAlignerEngine::loadFromMemory(const uint8_t* data, size_t size) {
    loaded_ = false;
    ops_.clear();
    lastUse_.clear();

    if (!data || size < 20) return false;
    BinaryReader r(data, size);

    char magic[4];
    uint32_t version = 0, numOps = 0;
    if (!r.readBytes(magic, 4) || std::memcmp(magic, "SVDA", 4) != 0) return false;
    if (!r.read(version) || version != 2) return false;
    if (!r.read(numOps) || !r.read(numTensors_) || !r.read(outTid_)) return false;
    if (numOps == 0 || numOps > 2048 || numTensors_ == 0 || numTensors_ > 4096) return false;

    lastUse_.resize(numTensors_);
    if (!r.readBytes(lastUse_.data(), numTensors_ * sizeof(int32_t))) return false;

    ops_.reserve(numOps);
    for (uint32_t i = 0; i < numOps; ++i) {
        OpNode node;
        uint8_t nIn = 0;
        if (!r.read(node.code) || !r.read(nIn) || !r.read(node.outId)) return false;
        node.inIds.resize(nIn);
        for (uint8_t k = 0; k < nIn; ++k) {
            if (!r.read(node.inIds[k])) return false;
        }

        if (node.code == OP_CONV) {
            uint8_t useFp16 = 0;
            if (!r.read(node.oc) || !r.read(node.icG) || !r.read(node.kh) || !r.read(node.kw) ||
                !r.read(node.groups) || !r.read(node.sh) || !r.read(node.sw) ||
                !r.read(node.pt) || !r.read(node.pl) || !r.read(node.pb) || !r.read(node.pr) ||
                !r.read(node.relu) || !r.read(useFp16)) {
                return false;
            }
            node.bias.resize(node.oc);
            if (!r.readBytes(node.bias.data(), node.oc * sizeof(float))) return false;

            const size_t perOc = static_cast<size_t>(node.icG) * node.kh * node.kw;
            const size_t totalW = static_cast<size_t>(node.oc) * perOc;
            node.weights.resize(totalW);

            if (useFp16) {
                const uint8_t* raw = r.skipAndPtr(totalW * sizeof(uint16_t));
                if (!raw) return false;
                const uint16_t* hPtr = reinterpret_cast<const uint16_t*>(raw);
                for (size_t j = 0; j < totalW; ++j) {
                    node.weights[j] = fp16ToFp32(hPtr[j]);
                }
            } else {
                std::vector<float> scales(node.oc);
                if (!r.readBytes(scales.data(), node.oc * sizeof(float))) return false;
                const uint8_t* raw = r.skipAndPtr(totalW);
                if (!raw) return false;
                const int8_t* qPtr = reinterpret_cast<const int8_t*>(raw);
                for (uint16_t o = 0; o < node.oc; ++o) {
                    const float sc = scales[o];
                    const size_t base = static_cast<size_t>(o) * perOc;
                    for (size_t j = 0; j < perOc; ++j) {
                        node.weights[base + j] = static_cast<float>(qPtr[base + j]) * sc;
                    }
                }
            }
        } else if (node.code == OP_WEIGHTED_SUM) {
            if (!r.read(node.relu)) return false;
            node.scalars.resize(nIn);
            if (!r.readBytes(node.scalars.data(), nIn * sizeof(float))) return false;
        } else if (node.code == OP_MAX_POOL) {
            uint8_t kh, kw, sh, sw, pt, pl, pb, pr;
            if (!r.read(kh) || !r.read(kw) || !r.read(sh) || !r.read(sw) ||
                !r.read(pt) || !r.read(pl) || !r.read(pb) || !r.read(pr)) {
                return false;
            }
            node.kh = kh; node.kw = kw; node.sh = sh; node.sw = sw;
            node.pt = pt; node.pl = pl; node.pb = pb; node.pr = pr;
        } else if (node.code == OP_ADD_SCALAR || node.code == OP_MUL_SCALAR) {
            float v = 0.0f;
            if (!r.read(v)) return false;
            node.scalars.push_back(v);
        } else if (node.code == OP_CLIP) {
            float lo = 0.0f, hi = 6.0f;
            if (!r.read(lo) || !r.read(hi)) return false;
            node.scalars.push_back(lo);
            node.scalars.push_back(hi);
        }
        ops_.push_back(std::move(node));
    }

    loaded_ = true;
    return true;
}

NeuralDetectResult DocAlignerEngine::runBgr256(const float* inputChw) const {
    NeuralDetectResult res;
    if (!loaded_ || !inputChw) return res;

    std::vector<Tensor> tensors(numTensors_);
    tensors[0].alloc(3, 256, 256);
    std::memcpy(tensors[0].data.data(), inputChw, 3 * 256 * 256 * sizeof(float));

    const int numOps = static_cast<int>(ops_.size());
    for (int step = 0; step < numOps; ++step) {
        const OpNode& op = ops_[step];
        Tensor& out = tensors[op.outId];

        switch (op.code) {
            case OP_CONV: {
                const Tensor& in = tensors[op.inIds[0]];
                if (op.kh == 1 && op.kw == 1 && op.groups == 1 && op.sh == 1 && op.sw == 1 &&
                    op.pt == 0 && op.pl == 0 && op.pb == 0 && op.pr == 0) {
                    conv1x1(in, out, op.weights.data(), op.bias.data(), op.oc, op.relu != 0);
                } else if (op.groups == op.oc && op.icG == 1) {
                    convDepthwise(in, out, op.weights.data(), op.bias.data(),
                                  op.kh, op.kw, op.sh, op.sw, op.pt, op.pl, op.pb, op.pr, op.relu != 0);
                } else {
                    convGeneral(in, out, op.weights.data(), op.bias.data(),
                                op.oc, op.icG, op.groups, op.kh, op.kw,
                                op.sh, op.sw, op.pt, op.pl, op.pb, op.pr, op.relu != 0);
                }
                break;
            }
            case OP_RELU: {
                const Tensor& in = tensors[op.inIds[0]];
                out.alloc(in.c, in.h, in.w);
                const size_t n = in.data.size();
                for (size_t i = 0; i < n; ++i) {
                    float v = in.data[i];
                    out.data[i] = v > 0.0f ? v : 0.0f;
                }
                break;
            }
            case OP_WEIGHTED_SUM: {
                const Tensor& in0 = tensors[op.inIds[0]];
                out.alloc(in0.c, in0.h, in0.w);
                const size_t n = in0.data.size();
                const int m = static_cast<int>(op.inIds.size());
                const float* p0 = in0.data.data();
                const float w0 = op.scalars[0];
                float* dst = out.data.data();

                if (m == 2) {
                    const float* p1 = tensors[op.inIds[1]].data.data();
                    const float w1 = op.scalars[1];
                    for (size_t i = 0; i < n; ++i) {
                        float v = p0[i] * w0 + p1[i] * w1;
                        if (op.relu && v < 0.0f) v = 0.0f;
                        dst[i] = v;
                    }
                } else if (m == 3) {
                    const float* p1 = tensors[op.inIds[1]].data.data();
                    const float* p2 = tensors[op.inIds[2]].data.data();
                    const float w1 = op.scalars[1];
                    const float w2 = op.scalars[2];
                    for (size_t i = 0; i < n; ++i) {
                        float v = p0[i] * w0 + p1[i] * w1 + p2[i] * w2;
                        if (op.relu && v < 0.0f) v = 0.0f;
                        dst[i] = v;
                    }
                } else {
                    std::fill(dst, dst + n, 0.0f);
                    for (int k = 0; k < m; ++k) {
                        const float* pk = tensors[op.inIds[k]].data.data();
                        const float wk = op.scalars[k];
                        for (size_t i = 0; i < n; ++i) dst[i] += pk[i] * wk;
                    }
                    if (op.relu) {
                        for (size_t i = 0; i < n; ++i) if (dst[i] < 0.0f) dst[i] = 0.0f;
                    }
                }
                break;
            }
            case OP_RESIZE_2X: {
                resize2xBilinear(tensors[op.inIds[0]], out);
                break;
            }
            case OP_MAX_POOL: {
                maxPool2d(tensors[op.inIds[0]], out, op.kh, op.kw, op.sh, op.sw, op.pt, op.pl, op.pb, op.pr);
                break;
            }
            case OP_GLOBAL_AVG_POOL: {
                const Tensor& in = tensors[op.inIds[0]];
                out.alloc(in.c, 1, 1);
                const int hw = in.h * in.w;
                const float invHw = 1.0f / static_cast<float>(std::max(1, hw));
                for (int ch = 0; ch < in.c; ++ch) {
                    const float* s = in.data.data() + static_cast<size_t>(ch) * hw;
                    float sum = 0.0f;
                    for (int j = 0; j < hw; ++j) sum += s[j];
                    out.data[ch] = sum * invHw;
                }
                break;
            }
            case OP_ADD_SCALAR: {
                const Tensor& in = tensors[op.inIds[0]];
                out.alloc(in.c, in.h, in.w);
                const float s = op.scalars[0];
                for (size_t i = 0; i < in.data.size(); ++i) out.data[i] = in.data[i] + s;
                break;
            }
            case OP_CLIP: {
                const Tensor& in = tensors[op.inIds[0]];
                out.alloc(in.c, in.h, in.w);
                const float lo = op.scalars[0], hi = op.scalars[1];
                for (size_t i = 0; i < in.data.size(); ++i) {
                    float v = in.data[i];
                    out.data[i] = v < lo ? lo : (v > hi ? hi : v);
                }
                break;
            }
            case OP_MUL_SCALAR: {
                const Tensor& in = tensors[op.inIds[0]];
                out.alloc(in.c, in.h, in.w);
                const float s = op.scalars[0];
                for (size_t i = 0; i < in.data.size(); ++i) out.data[i] = in.data[i] * s;
                break;
            }
            case OP_MUL_BROADCAST: {
                const Tensor& a = tensors[op.inIds[0]]; // [C, H, W]
                const Tensor& b = tensors[op.inIds[1]]; // [C, 1, 1]
                out.alloc(a.c, a.h, a.w);
                const int hw = a.h * a.w;
                for (int ch = 0; ch < a.c; ++ch) {
                    const float scale = b.data[ch];
                    const float* s = a.data.data() + static_cast<size_t>(ch) * hw;
                    float* d = out.data.data() + static_cast<size_t>(ch) * hw;
                    for (int j = 0; j < hw; ++j) d[j] = s[j] * scale;
                }
                break;
            }
            case OP_SIGMOID: {
                const Tensor& in = tensors[op.inIds[0]];
                out.alloc(in.c, in.h, in.w);
                for (size_t i = 0; i < in.data.size(); ++i) {
                    out.data[i] = 1.0f / (1.0f + std::exp(-in.data[i]));
                }
                break;
            }
            default:
                break;
        }

        // Eagerly free dead input tensors so peak RAM stays under ~4 MB!
        for (uint16_t inId : op.inIds) {
            if (inId < lastUse_.size() && lastUse_[inId] <= step) {
                tensors[inId].release();
            }
        }
    }

    const Tensor& hm = tensors[outTid_];
    if (hm.c != 4 || hm.h <= 1 || hm.w <= 1) return res;

    const int hmH = hm.h;
    const int hmW = hm.w;
    const int hw = hmH * hmW;
    const float invW = 1.0f / static_cast<float>(hmW - 1);
    const float invH = 1.0f / static_cast<float>(hmH - 1);

    int validCorners = 0;
    float peakSum = 0.0f;
    float minPeak = 1.0f;

    for (int k = 0; k < 4; ++k) {
        const float* plane = hm.data.data() + static_cast<size_t>(k) * hw;
        float maxVal = 0.0f;
        int maxIdx = 0;
        for (int i = 0; i < hw; ++i) {
            if (plane[i] > maxVal) {
                maxVal = plane[i];
                maxIdx = i;
            }
        }
        res.peaks[k] = maxVal;
        peakSum += maxVal;
        if (maxVal < minPeak) minPeak = maxVal;

        if (maxVal >= 0.30f) {
            // Weighted centroid in local 11x11 window around peak (immune to secondary noise blobs!)
            const int py = maxIdx / hmW;
            const int px = maxIdx % hmW;
            const float thresh = std::max(0.28f, maxVal * 0.45f);
            double sumW = 0.0, sumX = 0.0, sumY = 0.0;
            const int y0 = std::max(0, py - 6), y1 = std::min(hmH - 1, py + 6);
            const int x0 = std::max(0, px - 6), x1 = std::min(hmW - 1, px + 6);
            for (int y = y0; y <= y1; ++y) {
                const float* row = plane + y * hmW;
                for (int x = x0; x <= x1; ++x) {
                    const float v = row[x];
                    if (v >= thresh) {
                        sumW += v;
                        sumX += v * x;
                        sumY += v * y;
                    }
                }
            }
            if (sumW > 1e-6) {
                res.corners[k * 2] = static_cast<float>((sumX / sumW) * invW);
                res.corners[k * 2 + 1] = static_cast<float>((sumY / sumW) * invH);
                validCorners++;
            }
        }
    }

    res.confidence = 0.6f * (peakSum * 0.25f) + 0.4f * minPeak;
    res.detected = (validCorners == 4 && minPeak >= 0.30f && res.confidence >= 0.42f);
    return res;
}

NeuralDetectResult DocAlignerEngine::detectFromYuv(
    const uint8_t* yData, int yLimit, int yRowStride, int yPixelStride,
    const uint8_t* uData, int uLimit, int uvRowStride, int uvPixelStride,
    const uint8_t* vData, int vLimit,
    int width, int height, int rotationDegrees
) const {
    NeuralDetectResult empty;
    if (!loaded_ || !yData || width <= 4 || height <= 4) return empty;

    const int rot = ((rotationDegrees % 360) + 360) % 360;
    const int rotW = (rot == 90 || rot == 270) ? height : width;
    const int rotH = (rot == 90 || rot == 270) ? width : height;
    const bool hasUv = (uData != nullptr && vData != nullptr && uvRowStride > 0 && uvPixelStride > 0);

    std::vector<float> chw(3 * 256 * 256);
    float* bPlane = chw.data();
    float* gPlane = bPlane + 256 * 256;
    float* rPlane = gPlane + 256 * 256;
    constexpr float inv255 = 1.0f / 255.0f;

    for (int dy = 0; dy < 256; ++dy) {
        const int ry = (dy * rotH) / 256;
        const int rowOff = dy * 256;
        for (int dx = 0; dx < 256; ++dx) {
            const int rx = (dx * rotW) / 256;
            int sx, sy;
            if (rot == 90) {
                sx = ry; sy = height - 1 - rx;
            } else if (rot == 180) {
                sx = width - 1 - rx; sy = height - 1 - ry;
            } else if (rot == 270) {
                sx = width - 1 - ry; sy = rx;
            } else {
                sx = rx; sy = ry;
            }
            const int yPos = sy * yRowStride + sx * yPixelStride;
            const int yv = (yPos >= 0 && yPos < yLimit) ? yData[yPos] : 0;
            int uv = 128, vv = 128;
            if (hasUv) {
                const int uvPos = (sy >> 1) * uvRowStride + (sx >> 1) * uvPixelStride;
                if (uvPos >= 0 && uvPos < uLimit && uvPos < vLimit) {
                    uv = uData[uvPos];
                    vv = vData[uvPos];
                }
            }
            const int c = yv;
            const int d = uv - 128;
            const int e = vv - 128;
            int r = (256 * c + 359 * e + 128) >> 8;
            int g = (256 * c - 88 * d - 183 * e + 128) >> 8;
            int b = (256 * c + 454 * d + 128) >> 8;
            r = r < 0 ? 0 : (r > 255 ? 255 : r);
            g = g < 0 ? 0 : (g > 255 ? 255 : g);
            b = b < 0 ? 0 : (b > 255 ? 255 : b);

            const int idx = rowOff + dx;
            bPlane[idx] = b * inv255;
            gPlane[idx] = g * inv255;
            rPlane[idx] = r * inv255;
        }
    }
    return runBgr256(chw.data());
}

NeuralDetectResult DocAlignerEngine::detectFromArgb(const uint32_t* argb, int width, int height) const {
    NeuralDetectResult empty;
    if (!loaded_ || !argb || width <= 4 || height <= 4) return empty;

    std::vector<float> chw(3 * 256 * 256);
    float* bPlane = chw.data();
    float* gPlane = bPlane + 256 * 256;
    float* rPlane = gPlane + 256 * 256;
    constexpr float inv255 = 1.0f / 255.0f;

    // Bilinear resize into 256x256 BGR CHW (matching PIL/OpenCV BILINEAR!)
    const float scaleX = static_cast<float>(width) / 256.0f;
    const float scaleY = static_cast<float>(height) / 256.0f;

    for (int dy = 0; dy < 256; ++dy) {
        float sy = (dy + 0.5f) * scaleY - 0.5f;
        sy = std::max(0.0f, std::min(static_cast<float>(height - 1), sy));
        int y0 = static_cast<int>(sy);
        int y1 = std::min(y0 + 1, height - 1);
        float wy = sy - y0;
        const uint32_t* r0 = argb + static_cast<size_t>(y0) * width;
        const uint32_t* r1 = argb + static_cast<size_t>(y1) * width;
        const int rowOff = dy * 256;

        for (int dx = 0; dx < 256; ++dx) {
            float sx = (dx + 0.5f) * scaleX - 0.5f;
            sx = std::max(0.0f, std::min(static_cast<float>(width - 1), sx));
            int x0 = static_cast<int>(sx);
            int x1 = std::min(x0 + 1, width - 1);
            float wx = sx - x0;

            const float w00 = (1.0f - wx) * (1.0f - wy);
            const float w10 = wx * (1.0f - wy);
            const float w01 = (1.0f - wx) * wy;
            const float w11 = wx * wy;

            const uint32_t c00 = r0[x0], c10 = r0[x1], c01 = r1[x0], c11 = r1[x1];
            // Android Bitmap ABGR_8888 (R in low byte) vs ARGB int (R in bits 16..23):
            // Note: This function expects Java ARGB IntArray (0xAARRGGBB).
            const float rr = ((c00 >> 16) & 0xFF) * w00 + ((c10 >> 16) & 0xFF) * w10 +
                             ((c01 >> 16) & 0xFF) * w01 + ((c11 >> 16) & 0xFF) * w11;
            const float gg = ((c00 >> 8) & 0xFF) * w00 + ((c10 >> 8) & 0xFF) * w10 +
                             ((c01 >> 8) & 0xFF) * w01 + ((c11 >> 8) & 0xFF) * w11;
            const float bb = (c00 & 0xFF) * w00 + (c10 & 0xFF) * w10 +
                             (c01 & 0xFF) * w01 + (c11 & 0xFF) * w11;

            const int idx = rowOff + dx;
            bPlane[idx] = bb * inv255;
            gPlane[idx] = gg * inv255;
            rPlane[idx] = rr * inv255;
        }
    }
    return runBgr256(chw.data());
}

NeuralDetectResult DocAlignerEngine::detectFromRgba(const uint8_t* rgba, int width, int height, int strideBytes) const {
    NeuralDetectResult empty;
    if (!loaded_ || !rgba || width <= 4 || height <= 4) return empty;

    std::vector<float> chw(3 * 256 * 256);
    float* bPlane = chw.data();
    float* gPlane = bPlane + 256 * 256;
    float* rPlane = gPlane + 256 * 256;
    constexpr float inv255 = 1.0f / 255.0f;

    const float scaleX = static_cast<float>(width) / 256.0f;
    const float scaleY = static_cast<float>(height) / 256.0f;

    for (int dy = 0; dy < 256; ++dy) {
        float sy = (dy + 0.5f) * scaleY - 0.5f;
        sy = std::max(0.0f, std::min(static_cast<float>(height - 1), sy));
        int y0 = static_cast<int>(sy);
        int y1 = std::min(y0 + 1, height - 1);
        float wy = sy - y0;
        const uint8_t* r0 = rgba + static_cast<size_t>(y0) * strideBytes;
        const uint8_t* r1 = rgba + static_cast<size_t>(y1) * strideBytes;
        const int rowOff = dy * 256;

        for (int dx = 0; dx < 256; ++dx) {
            float sx = (dx + 0.5f) * scaleX - 0.5f;
            sx = std::max(0.0f, std::min(static_cast<float>(width - 1), sx));
            int x0 = static_cast<int>(sx);
            int x1 = std::min(x0 + 1, width - 1);
            float wx = sx - x0;

            const float w00 = (1.0f - wx) * (1.0f - wy);
            const float w10 = wx * (1.0f - wy);
            const float w01 = (1.0f - wx) * wy;
            const float w11 = wx * wy;

            const uint8_t* p00 = r0 + x0 * 4;
            const uint8_t* p10 = r0 + x1 * 4;
            const uint8_t* p01 = r1 + x0 * 4;
            const uint8_t* p11 = r1 + x1 * 4;

            const float rr = p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11;
            const float gg = p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11;
            const float bb = p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11;

            const int idx = rowOff + dx;
            bPlane[idx] = bb * inv255;
            gPlane[idx] = gg * inv255;
            rPlane[idx] = rr * inv255;
        }
    }
    return runBgr256(chw.data());
}

} // namespace scanvl
