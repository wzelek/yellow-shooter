#include "vest_detect.h"

#include <algorithm>
#include <cmath>

namespace ys {
namespace {

struct Blob {
    int area = 0;
    float cx = 0.f;  // grid coords
    float cy = 0.f;
};

// Iterative 4-connected flood fill; returns the largest blob.
Blob largestBlob(const std::vector<uint8_t>& mask, int gw, int gh) {
    std::vector<uint8_t> seen(static_cast<size_t>(gw) * gh, 0);
    std::vector<int> stack;
    stack.reserve(256);
    Blob best;
    for (int i = 0; i < gw * gh; ++i) {
        if (!mask[i] || seen[i]) continue;
        stack.clear();
        stack.push_back(i);
        seen[i] = 1;
        int area = 0;
        long long sx = 0, sy = 0;
        while (!stack.empty()) {
            int cur = stack.back();
            stack.pop_back();
            int cyi = cur / gw;
            int cxi = cur - cyi * gw;
            ++area;
            sx += cxi;
            sy += cyi;
            if (cxi > 0 && mask[cur - 1] && !seen[cur - 1]) { seen[cur - 1] = 1; stack.push_back(cur - 1); }
            if (cxi < gw - 1 && mask[cur + 1] && !seen[cur + 1]) { seen[cur + 1] = 1; stack.push_back(cur + 1); }
            if (cyi > 0 && mask[cur - gw] && !seen[cur - gw]) { seen[cur - gw] = 1; stack.push_back(cur - gw); }
            if (cyi < gh - 1 && mask[cur + gw] && !seen[cur + gw]) { seen[cur + gw] = 1; stack.push_back(cur + gw); }
        }
        if (area > best.area) {
            best.area = area;
            best.cx = static_cast<float>(sx) / area;
            best.cy = static_cast<float>(sy) / area;
        }
    }
    return best;
}

inline float clamp255(float x) { return x < 0.f ? 0.f : (x > 255.f ? 255.f : x); }

}  // namespace

DetectResult detectVests(const PlaneView& y, const PlaneView& u, const PlaneView& v,
                         int cropW, int cropH, const DetectParams& p) {
    DetectResult res;
    if (!y.data || !u.data || !v.data) return res;
    if (cropW < 16 || cropH < 16) return res;
    if (y.pixelStride != 1) return res;
    if ((u.pixelStride != 1 && u.pixelStride != 2) ||
        (v.pixelStride != 1 && v.pixelStride != 2)) return res;
    int chromaCols = (cropW + 1) / 2;
    if (y.rowStride < cropW) return res;
    if (u.rowStride < chromaCols * u.pixelStride) return res;
    if (v.rowStride < chromaCols * v.pixelStride) return res;

    // Downscale so the sampled grid stays small (fast flood fill).
    int step = std::max(1, std::max(cropW, cropH) / std::max(8, p.maxGridDim));
    int gw = std::max(1, cropW / step);
    int gh = std::max(1, cropH / step);
    size_t n = static_cast<size_t>(gw) * gh;

    std::vector<float> hue(n), sat(n), val(n);
    std::vector<uint8_t> maskY(n, 0), maskR(n, 0);
    int yTotal = 0, rTotal = 0;

    for (int gy = 0; gy < gh; ++gy) {
        int sy = gy * step;
        const uint8_t* yrow = y.data + static_cast<size_t>(sy) * y.rowStride;
        const uint8_t* urow = u.data + static_cast<size_t>(sy >> 1) * u.rowStride;
        const uint8_t* vrow = v.data + static_cast<size_t>(sy >> 1) * v.rowStride;
        for (int gx = 0; gx < gw; ++gx) {
            int sx = gx * step;
            int idx = gy * gw + gx;
            int Y = yrow[sx];
            int U = urow[(sx >> 1) * u.pixelStride];
            int V = vrow[(sx >> 1) * v.pixelStride];
            // JPEG BT.601 full-range YUV -> RGB
            float cr = static_cast<float>(V) - 128.f;
            float cb = static_cast<float>(U) - 128.f;
            float r = clamp255(Y + 1.402f * cr);
            float g = clamp255(Y - 0.344136f * cb - 0.714136f * cr);
            float b = clamp255(Y + 1.772f * cb);
            float maxc = std::max(r, std::max(g, b));
            float minc = std::min(r, std::min(g, b));
            float delta = maxc - minc;
            if (delta < 6.f || maxc < 1.f) {
                hue[idx] = -1.f;
                sat[idx] = 0.f;
                val[idx] = maxc;
                continue;
            }
            float h;
            if (maxc == r) {
                h = std::fmod((g - b) / delta, 6.f);
                if (h < 0.f) h += 6.f;
                h *= 60.f;
            } else if (maxc == g) {
                h = ((b - r) / delta + 2.f) * 60.f;
            } else {
                h = ((r - g) / delta + 4.f) * 60.f;
            }
            float s = delta * 255.f / maxc;
            hue[idx] = h;
            sat[idx] = s;
            val[idx] = maxc;

            float ss = s;
            float vv = maxc;
            if (h >= p.yellowHueMin && h <= p.yellowHueMax && ss >= p.yellowSatMin && vv >= p.yellowValMin) {
                maskY[idx] = 1;
                ++yTotal;
            } else if ((h <= p.redHueMax || h >= p.redHueMin) && ss >= p.redSatMin && vv >= p.redValMin) {
                maskR[idx] = 1;
                ++rTotal;
            }
        }
    }

    Blob by = largestBlob(maskY, gw, gh);
    Blob br = largestBlob(maskR, gw, gh);
    int minBlob = std::max(p.minBlobAbs, static_cast<int>(n * p.minBlobFracX1000 / 1000));

    Blob dom;
    int domColor = 0;
    if (by.area >= minBlob && by.area >= br.area) {
        dom = by;
        domColor = 1;
    } else if (br.area >= minBlob) {
        dom = br;
        domColor = 2;
    }
    if (domColor != 0) {
        res.hitFlag = domColor;
        res.blobPx = dom.area;
        res.areaFrac = static_cast<float>(dom.area) / static_cast<float>(n);
        // grid cell centers -> normalized crop coordinates
        res.cx = ((dom.cx + 0.5f) * step) / cropW;
        res.cy = ((dom.cy + 0.5f) * step) / cropH;
    }
    res.yellowTotal = yTotal;
    res.redTotal = rTotal;
    return res;
}

}  // namespace ys