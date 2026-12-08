#pragma once

#include <cstdint>

namespace scanvl {

// Filter mode IDs matching Kotlin DocumentFilter
constexpr int FILTER_ORIGINAL = 0;
constexpr int FILTER_DOCUMENT = 1;
constexpr int FILTER_GRAYSCALE = 2;
constexpr int FILTER_BW = 3;

// Chroma-Protected Multi-Scale Illumination Deshadow & Enhance directly on AndroidBitmap RGBA_8888 (zero JVM IntArray copy!)
void enhanceRgbaInPlace(uint8_t* rgba, int width, int height, int strideBytes, int filterMode);

// Multi-threaded bilinear inverse-homography warp directly between AndroidBitmaps (RGBA_8888)
void warpPerspectiveRgba(
    const uint8_t* src, int srcW, int srcH, int srcStride,
    uint8_t* dst, int dstW, int dstH, int dstStride,
    const double hMat[9]
);

// Multi-threaded 2D Coons-patch / bilinear grid mesh dewarp directly between AndroidBitmaps (RGBA_8888)
// gridX, gridY have size (gridCols + 1) * (gridRows + 1) in source pixel coordinates
void warpMeshRgba(
    const uint8_t* src, int srcW, int srcH, int srcStride,
    uint8_t* dst, int dstW, int dstH, int dstStride,
    const float* gridX, const float* gridY, int gridCols, int gridRows
);

// High-resolution center-ROI Laplacian standard deviation on YUV Y-plane (at native 480-640px resolution!)
float computeBlurScoreYuv(
    const uint8_t* yData, int yLimit, int width, int height, int yRowStride, int yPixelStride
);

} // namespace scanvl
