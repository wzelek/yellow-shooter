#include "vest_detect.h"

#include <algorithm>
#include <cmath>

namespace ys {
namespace {

struct Blob {
    int color = 0;
    int area = 0;
    float cx = 0.f;  // grid coords
    float cy = 0.f;
};

// Iterative 4-connected flood fill; collects ALL components, sorted by area
// descending (largest first).
std::vector<Blob> collectBlobs(const std::vector<uint8_t>& mask, int color, int gw, int gh) {
    std::vector<uint8_t> seen(static_cast<size_t>(gw) * gh, 0);
    std::vector<int> stack;
    stack.reserve(256);
    std::vector<Blob> out;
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
        Blob b;
        b.color = color;
        b.area = area;
        b.cx = static_cast<float>(sx) / area;
        b.cy = static_cast<float>(sy) / area;
        out.push_back(b);
    }
    std::sort(out.begin(), out.end(), [](const Blob& a, const Blob& b) { return a.area > b.area; });
    return out;
}

inline float clamp255(float x) { return x < 0.f ? 0.f : (x > 255.f ? 255.f : x); }

// Thresholded sample grid shared by both detection APIs.
struct Grid {
    std::vector<uint8_t> maskY, maskR;
    int gw = 0, gh = 0, step = 1;
    int yellowTotal = 0, redTotal = 0;
    bool valid = false;
};

Grid buildGrid(const PlaneView& y, const PlaneView& u, const PlaneView& v,
               int cropW, int cropH, const DetectParams& p) {
    Grid g;
    int step = std::max(1, std::max(cropW, cropH) / std::max(8, p.maxGridDim));
    g.step = step;
    g.gw = std::max(1, cropW / step);
    g.gh = std::max(1, cropH / step);
    size_t n = static_cast<size_t>(g.gw) * g.gh;
    g.maskY.assign(n, 0);
    g.maskR.assign(n, 0);

    for (int gy = 0; gy < g.gh; ++gy) {
        int sy = gy * step;
        const uint8_t* yrow = y.data + static_cast<size_t>(sy) * y.rowStride;
        const uint8_t* urow = u.data + static_cast<size_t>(sy >> 1) * u.rowStride;
        const uint8_t* vrow = v.data + static_cast<size_t>(sy >> 1) * v.rowStride;
        for (int gx = 0; gx < g.gw; ++gx) {
            int sx = gx * step;
            int idx = gy * g.gw + gx;
            int Y = yrow[sx];
            int U = urow[(sx >> 1) * u.pixelStride];
            int V = vrow[(sx >> 1) * v.pixelStride];
            // JPEG BT.601 full-range YUV -> RGB
            float cr = static_cast<float>(V) - 128.f;
            float cb = static_cast<float>(U) - 128.f;
            float r = clamp255(Y + 1.402f * cr);
            float gg = clamp255(Y - 0.344136f * cb - 0.714136f * cr);
            float b = clamp255(Y + 1.772f * cb);
            float maxc = std::max(r, std::max(gg, b));
            float minc = std::min(r, std::min(gg, b));
            float delta = maxc - minc;
            if (delta < 6.f || maxc < 1.f) continue;
            float h;
            if (maxc == r) {
                h = std::fmod((gg - b) / delta, 6.f);
                if (h < 0.f) h += 6.f;
                h *= 60.f;
            } else if (maxc == gg) {
                h = ((b - r) / delta + 2.f) * 60.f;
            } else {
                h = ((r - gg) / delta + 4.f) * 60.f;
            }
            float s = delta * 255.f / maxc;

            if (h >= p.yellowHueMin && h <= p.yellowHueMax && s >= p.yellowSatMin && maxc >= p.yellowValMin) {
                g.maskY[idx] = 1;
                ++g.yellowTotal;
            } else if ((h <= p.redHueMax || h >= p.redHueMin) && s >= p.redSatMin && maxc >= p.redValMin) {
                g.maskR[idx] = 1;
                ++g.redTotal;
            }
        }
    }
    g.valid = true;
    return g;
}

std::vector<VestBlob> blobsToNormalized(const std::vector<Blob>& blobs,
                                        int step, int cropW, int cropH, int minBlob) {
    std::vector<VestBlob> out;
    for (const Blob& b : blobs) {
        if (b.area < minBlob) break;  // sorted desc -> rest are smaller
        VestBlob vb;
        vb.color = b.color;
        vb.areaPx = b.area;
        vb.cxN = ((b.cx + 0.5f) * step) / cropW;
        vb.cyN = ((b.cy + 0.5f) * step) / cropH;
        out.push_back(vb);
    }
    return out;
}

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

    Grid g = buildGrid(y, u, v, cropW, cropH, p);
    size_t n = static_cast<size_t>(g.gw) * g.gh;
    int minBlob = std::max(p.minBlobAbs, static_cast<int>(n * p.minBlobFracX1000 / 1000));

    auto blobsY = collectBlobs(g.maskY, 1, g.gw, g.gh);
    auto blobsR = collectBlobs(g.maskR, 2, g.gw, g.gh);

    const Blob* by = blobsY.empty() ? nullptr : &blobsY[0];
    const Blob* br = blobsR.empty() ? nullptr : &blobsR[0];
    const Blob* dom = nullptr;
    if (by && by->area >= minBlob && (!br || br->area < minBlob || by->area >= br->area)) dom = by;
    else if (br && br->area >= minBlob) dom = br;

    if (dom != nullptr) {
        res.hitFlag = dom->color;
        res.blobPx = dom->area;
        res.areaFrac = static_cast<float>(dom->area) / static_cast<float>(n);
        res.cx = ((dom->cx + 0.5f) * g.step) / cropW;
        res.cy = ((dom->cy + 0.5f) * g.step) / cropH;
    }
    res.yellowTotal = g.yellowTotal;
    res.redTotal = g.redTotal;
    return res;
}

std::vector<VestBlob> detectVestBlobs(const PlaneView& y, const PlaneView& u, const PlaneView& v,
                                      int cropW, int cropH, int maxBlobs,
                                      const DetectParams& p) {
    std::vector<VestBlob> empty;
    if (!y.data || !u.data || !v.data) return empty;
    if (cropW < 16 || cropH < 16 || maxBlobs <= 0) return empty;
    if (y.pixelStride != 1) return empty;
    if ((u.pixelStride != 1 && u.pixelStride != 2) ||
        (v.pixelStride != 1 && v.pixelStride != 2)) return empty;
    int chromaCols = (cropW + 1) / 2;
    if (y.rowStride < cropW) return empty;
    if (u.rowStride < chromaCols * u.pixelStride) return empty;
    if (v.rowStride < chromaCols * v.pixelStride) return empty;

    Grid g = buildGrid(y, u, v, cropW, cropH, p);
    size_t n = static_cast<size_t>(g.gw) * g.gh;
    int minBlob = std::max(p.minBlobAbs, static_cast<int>(n * p.minBlobFracX1000 / 1000));

    std::vector<VestBlob> out;
    auto by = blobsToNormalized(collectBlobs(g.maskY, 1, g.gw, g.gh), g.step, cropW, cropH, minBlob);
    auto br = blobsToNormalized(collectBlobs(g.maskR, 2, g.gw, g.gh), g.step, cropW, cropH, minBlob);
    out.insert(out.end(), by.begin(), by.end());
    out.insert(out.end(), br.begin(), br.end());
    std::sort(out.begin(), out.end(), [](const VestBlob& a, const VestBlob& b) { return a.areaPx > b.areaPx; });
    if (static_cast<int>(out.size()) > maxBlobs) out.resize(maxBlobs);
    return out;
}

}  // namespace ys