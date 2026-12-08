#pragma once

#include <cstdint>
#include <vector>

namespace scanvl {

struct NeuralDetectResult {
    bool detected = false;
    // Normalized [0..1] corners: TL, TR, BR, BL
    float corners[8] = {0};
    float peaks[4] = {0};
    float confidence = 0.0f;
};

class DocAlignerEngine {
public:
    DocAlignerEngine() = default;
    ~DocAlignerEngine() = default;

    // Load hybrid FP16/INT8 binary produced by write_hybrid_asset.py (magic "SVDA", version 2).
    bool loadFromMemory(const uint8_t* data, size_t size);
    bool isLoaded() const { return loaded_; }

    // Run inference on 256x256 BGR float CHW input [3 * 256 * 256] normalized to [0..1].
    NeuralDetectResult runBgr256(const float* inputChw) const;

    // Direct zero-Bitmap entry points
    NeuralDetectResult detectFromYuv(
        const uint8_t* yData, int yLimit, int yRowStride, int yPixelStride,
        const uint8_t* uData, int uLimit, int uvRowStride, int uvPixelStride,
        const uint8_t* vData, int vLimit,
        int width, int height, int rotationDegrees
    ) const;

    NeuralDetectResult detectFromArgb(const uint32_t* argb, int width, int height) const;
    // Zero-copy AndroidBitmap RGBA_8888 (bytes R,G,B,A in memory)
    NeuralDetectResult detectFromRgba(const uint8_t* rgba, int width, int height, int strideBytes) const;

private:
    struct OpNode {
        uint8_t code = 0;
        uint16_t outId = 0;
        std::vector<uint16_t> inIds;

        // Conv params
        uint16_t oc = 0, icG = 0, kh = 0, kw = 0, groups = 1;
        uint8_t sh = 1, sw = 1, pt = 0, pl = 0, pb = 0, pr = 0;
        uint8_t relu = 0;
        std::vector<float> bias;
        std::vector<float> weights; // dequantized once on load (~4.5 MB total)

        // WeightedSum / scalar / clip / maxpool params
        std::vector<float> scalars;
    };

    bool loaded_ = false;
    uint32_t numTensors_ = 0;
    uint32_t outTid_ = 0;
    std::vector<int32_t> lastUse_;
    std::vector<OpNode> ops_;
};

} // namespace scanvl
