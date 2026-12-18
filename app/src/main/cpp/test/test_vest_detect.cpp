// Host-side unit tests for the pure-C++ vest detector.
// Build: g++ -std=c++17 -O2 -I<cpp dir> vest_detect.cpp test_vest_detect.cpp
#include "vest_detect.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace {

int g_failures = 0;

#define CHECK(cond, msg)                                                     \
    do {                                                                      \
        if (!(cond)) {                                                        \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, msg);         \
            ++g_failures;                                                     \
        }                                                                     \
    } while (0)

struct Rect {
    int x, y, w, h, r, g, b;
};

struct Frame {
    int w = 0, h = 0;
    std::vector<uint8_t> y;       // w*h
    std::vector<uint8_t> nv21;    // w*h/2 bytes, VUVU...
    std::vector<uint8_t> up, vp;  // (w/2)*(h/2) each
};

void rgbToYuv(int r, int g, int b, int& Y, int& U, int& V) {
    float fr = r, fg = g, fb = b;
    auto clampi = [](int v) { return std::max(0, std::min(255, v)); };
    Y = clampi((int)(0.299f * fr + 0.587f * fg + 0.114f * fb + 0.5f));
    V = clampi((int)(0.5f * fr - 0.4187f * fg - 0.0813f * fb + 128.f + 0.5f));
    U = clampi((int)(-0.1687f * fr - 0.3312f * fg + 0.5f * fb + 128.f + 0.5f));
}

Frame makeFrame(int w, int h, int bgR, int bgG, int bgB,
                const std::vector<Rect>& rects) {
    Frame f;
    f.w = w;
    f.h = h;
    f.y.assign(w * h, 0);
    f.nv21.assign(w * h / 2, 0);
    f.up.assign((w / 2) * (h / 2), 0);
    f.vp.assign((w / 2) * (h / 2), 0);

    int by, bu, bv;
    rgbToYuv(bgR, bgG, bgB, by, bu, bv);
    std::fill(f.y.begin(), f.y.end(), (uint8_t)by);
    for (int i = 0; i < w * h / 2; i += 2) {
        f.nv21[i] = (uint8_t)bv;
        f.nv21[i + 1] = (uint8_t)bu;
    }
    std::fill(f.up.begin(), f.up.end(), (uint8_t)bu);
    std::fill(f.vp.begin(), f.vp.end(), (uint8_t)bv);

    for (const Rect& rc : rects) {
        int ry, ru, rv;
        rgbToYuv(rc.r, rc.g, rc.b, ry, ru, rv);
        for (int yy = rc.y; yy < rc.y + rc.h; ++yy) {
            for (int xx = rc.x; xx < rc.x + rc.w; ++xx) {
                f.y[yy * w + xx] = (uint8_t)ry;
            }
        }
        // chroma per 2x2 block (rects are aligned in tests)
        for (int cy = rc.y / 2; cy < (rc.y + rc.h) / 2; ++cy) {
            for (int cx = rc.x / 2; cx < (rc.x + rc.w) / 2; ++cx) {
                f.up[cy * (w / 2) + cx] = (uint8_t)ru;
                f.vp[cy * (w / 2) + cx] = (uint8_t)rv;
                f.nv21[cy * w + cx * 2] = (uint8_t)rv;
                f.nv21[cy * w + cx * 2 + 1] = (uint8_t)ru;
            }
        }
    }
    return f;
}

struct Packed {
    std::vector<uint8_t> y, u, v;
    int yStride = 0, uStride = 0, vStride = 0;
    int uPs = 1, vPs = 1;
};

// Mirror of the Kotlin-side crop packing (tight strides, crop-local).
Packed packCrop(const Frame& f, int cx, int cy, int cw, int ch, bool nv21) {
    Packed p;
    p.yStride = cw;
    p.y.assign((size_t)cw * ch, 0);
    for (int r = 0; r < ch; ++r) {
        memcpy(p.y.data() + r * cw, f.y.data() + (cy + r) * f.w + cx, cw);
    }
    int crows = (ch + 1) / 2;
    int ccols = (cw + 1) / 2;
    if (nv21) {
        p.uPs = p.vPs = 2;
        p.uStride = p.vStride = cw;  // ccols*2 bytes per row
        int span = ccols * 2;
        p.u.assign((size_t)span * crows, 0);
        p.v.assign((size_t)span * crows, 0);
        for (int r = 0; r < crows; ++r) {
            const uint8_t* src = f.nv21.data() + (cy / 2 + r) * f.w + (cx / 2) * 2;
            // NV21: V at even byte, U at odd. U plane starts at +1.
            memcpy(p.u.data() + r * span, src + 1, span);
            memcpy(p.v.data() + r * span, src, span);
        }
    } else {
        p.uPs = p.vPs = 1;
        p.uStride = p.vStride = ccols;
        p.u.assign((size_t)ccols * crows, 0);
        p.v.assign((size_t)ccols * crows, 0);
        for (int r = 0; r < crows; ++r) {
            memcpy(p.u.data() + r * ccols, f.up.data() + (cy / 2 + r) * (f.w / 2) + cx / 2, ccols);
            memcpy(p.v.data() + r * ccols, f.vp.data() + (cy / 2 + r) * (f.w / 2) + cx / 2, ccols);
        }
    }
    return p;
}

ys::DetectResult runDetect(const Frame& f, int cx, int cy, int cw, int ch, bool nv21) {
    Packed p = packCrop(f, cx, cy, cw, ch, nv21);
    ys::PlaneView yp{p.y.data(), p.yStride, 1};
    ys::PlaneView up{p.u.data(), p.uStride, p.uPs};
    ys::PlaneView vp{p.v.data(), p.vStride, p.vPs};
    return ys::detectVests(yp, up, vp, cw, ch);
}

const Rect kYellowVest{200, 150, 80, 110, 255, 220, 0};
const Rect kRedVest{300, 120, 80, 80, 220, 30, 40};
const Rect kBg{0, 0, 0, 0, 120, 120, 120};

void testYellowNv21() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {kYellowVest});
    ys::DetectResult r = runDetect(f, 180, 130, 120, 150, true);
    CHECK(r.hitFlag == 1, "yellow NV21 detected");
    CHECK(r.blobPx >= 50, "yellow blob area");
    CHECK(std::fabs(r.cx - 0.5f) < 0.15f, "yellow centroid x");
    CHECK(std::fabs(r.cy - 0.5f) < 0.15f, "yellow centroid y");
    CHECK(r.areaFrac > 0.1f, "yellow area fraction");
}

void testRedNv21() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {kRedVest});
    ys::DetectResult r = runDetect(f, 280, 100, 120, 120, true);
    CHECK(r.hitFlag == 2, "red NV21 detected");
    CHECK(std::fabs(r.cx - 0.5f) < 0.2f, "red centroid x");
    CHECK(std::fabs(r.cy - 0.5f) < 0.2f, "red centroid y");
}

void testEmpty() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {});
    ys::DetectResult r = runDetect(f, 180, 130, 120, 150, true);
    CHECK(r.hitFlag == 0, "empty crop -> no hit");
    CHECK(r.blobPx == 0, "empty crop -> no blob");
}

void testBothVests() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {kYellowVest, kRedVest});
    // crop covering only yellow
    ys::DetectResult ry = runDetect(f, 180, 130, 120, 150, true);
    CHECK(ry.hitFlag == 1, "both-vests frame, yellow-only crop");
    // crop covering both, yellow is bigger -> dominant yellow
    ys::DetectResult rb = runDetect(f, 100, 100, 300, 200, true);
    CHECK(rb.hitFlag == 1, "both vests, yellow dominant");
    // crop centered on red (smaller)
    ys::DetectResult rr = runDetect(f, 280, 100, 120, 120, true);
    CHECK(rr.hitFlag == 2, "red-only crop of both-vests frame");
}

void testNoiseRejected() {
    // 3 isolated yellow pixels must not trigger a hit.
    Frame f = makeFrame(640, 480, 120, 120, 120, {});
    int yy, uu, vv;
    rgbToYuv(255, 220, 0, yy, uu, vv);
    int pts[3][2] = {{210, 160}, {240, 200}, {220, 230}};
    for (auto& pt : pts) f.y[pt[1] * f.w + pt[0]] = (uint8_t)yy;
    ys::DetectResult r = runDetect(f, 180, 130, 120, 150, true);
    CHECK(r.hitFlag == 0, "isolated noise pixels rejected");
}

void testPlanarLayout() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {kYellowVest});
    ys::DetectResult r = runDetect(f, 180, 130, 120, 150, false);
    CHECK(r.hitFlag == 1, "planar (I420-style) layout detected");
    CHECK(std::fabs(r.cx - 0.5f) < 0.15f, "planar centroid x");
}

void testCornerCrop() {
    Rect corner{0, 0, 60, 60, 255, 220, 0};
    Frame f = makeFrame(320, 240, 120, 120, 120, {corner});
    ys::DetectResult r = runDetect(f, 0, 0, 64, 64, true);
    CHECK(r.hitFlag == 1, "vest in frame corner");
    CHECK(r.cx < 0.6f && r.cy < 0.6f, "corner centroid near origin");
}

void testTooDark() {
    Rect dark{200, 150, 80, 110, 60, 52, 0};  // V below yellowValMin
    Frame f = makeFrame(640, 480, 120, 120, 120, {dark});
    ys::DetectResult r = runDetect(f, 180, 130, 120, 150, true);
    CHECK(r.hitFlag == 0, "too-dark vest rejected");
}

void testDownscaledBigCrop() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {kYellowVest});
    ys::DetectResult r = runDetect(f, 100, 80, 400, 300, true);
    CHECK(r.hitFlag == 1, "large crop downsampling still detects");
    // vest center (240, 205); crop (100,80) 400x300 -> rel ((140)/400, 125/300)
    CHECK(std::fabs(r.cx - 0.35f) < 0.12f, "downscaled centroid x");
    CHECK(std::fabs(r.cy - 0.416f) < 0.12f, "downscaled centroid y");
}

void testMultipleBlobs() {
    Rect vest1{100, 100, 60, 60, 255, 220, 0};
    Rect vest2{400, 200, 60, 60, 255, 220, 0};
    Rect ally{250, 300, 50, 50, 220, 30, 40};
    Frame f = makeFrame(640, 480, 120, 120, 120, {vest1, vest2, ally});
    Packed p = packCrop(f, 0, 0, 640, 480, true);
    ys::PlaneView yp{p.y.data(), p.yStride, 1};
    ys::PlaneView up{p.u.data(), p.uStride, p.uPs};
    ys::PlaneView vp{p.v.data(), p.vStride, p.vPs};
    ys::DetectParams params;
    params.minBlobFracX1000 = 3;
    auto blobs = ys::detectVestBlobs(yp, up, vp, 640, 480, 6, params);
    CHECK(blobs.size() == 3, "three blobs found (2 yellow + 1 red)");
    int yellow = 0, red = 0;
    for (const auto& b : blobs) {
        if (b.color == 1) ++yellow;
        else if (b.color == 2) ++red;
    }
    CHECK(yellow == 2, "two yellow blobs");
    CHECK(red == 1, "one red blob");
    if (blobs.size() >= 3) {
        CHECK(blobs[0].areaPx >= blobs[1].areaPx && blobs[1].areaPx >= blobs[2].areaPx,
              "blobs sorted by area desc");
        // vest1 center (130,130) -> normalized ~(0.203, 0.271)
        bool foundVest1 = false;
        for (const auto& b : blobs) {
            if (b.color == 1 && std::fabs(b.cxN - 0.203f) < 0.06f && std::fabs(b.cyN - 0.271f) < 0.06f) {
                foundVest1 = true;
            }
        }
        CHECK(foundVest1, "vest1 centroid location");
    }
}

void testBlobNoiseRejected() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {});
    int yy, uu, vv;
    rgbToYuv(255, 220, 0, yy, uu, vv);
    f.y[100 * f.w + 100] = (uint8_t)yy;
    f.y[200 * f.w + 300] = (uint8_t)yy;
    f.y[150 * f.w + 500] = (uint8_t)yy;
    Packed p = packCrop(f, 0, 0, 640, 480, true);
    ys::PlaneView yp{p.y.data(), p.yStride, 1};
    ys::PlaneView up{p.u.data(), p.uStride, p.uPs};
    ys::PlaneView vp{p.v.data(), p.vStride, p.vPs};
    ys::DetectParams params;
    params.minBlobFracX1000 = 3;
    auto blobs = ys::detectVestBlobs(yp, up, vp, 640, 480, 6, params);
    CHECK(blobs.empty(), "isolated noise pixels produce no blobs");
}

void testBlobMaxCap() {
    std::vector<Rect> rects;
    for (int i = 0; i < 5; ++i) {
        rects.push_back(Rect{40 + i * 110, 100, 50, 50, 255, 220, 0});
    }
    Frame f = makeFrame(640, 480, 120, 120, 120, rects);
    Packed p = packCrop(f, 0, 0, 640, 480, true);
    ys::PlaneView yp{p.y.data(), p.yStride, 1};
    ys::PlaneView up{p.u.data(), p.uStride, p.uPs};
    ys::PlaneView vp{p.v.data(), p.vStride, p.vPs};
    ys::DetectParams params;
    params.minBlobFracX1000 = 2;
    auto all = ys::detectVestBlobs(yp, up, vp, 640, 480, 10, params);
    CHECK(all.size() == 5, "five vests found");
    auto capped = ys::detectVestBlobs(yp, up, vp, 640, 480, 3, params);
    CHECK(capped.size() == 3, "maxBlobs cap respected");
}

void testPerf() {
    Frame f = makeFrame(640, 480, 120, 120, 120, {kYellowVest});
    Packed p = packCrop(f, 170, 120, 200, 160, true);
    ys::PlaneView yp{p.y.data(), p.yStride, 1};
    ys::PlaneView up{p.u.data(), p.uStride, p.uPs};
    ys::PlaneView vp{p.v.data(), p.vStride, p.vPs};
    const int kIters = 2000;
    auto t0 = std::chrono::steady_clock::now();
    int hits = 0;
    for (int i = 0; i < kIters; ++i) {
        hits += ys::detectVests(yp, up, vp, 200, 160).hitFlag;
    }
    auto t1 = std::chrono::steady_clock::now();
    double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
    std::printf("[perf] %d iters of 200x160 crop: %.1f ms total, %.0f us/frame (hits=%d)\n",
                kIters, ms, ms * 1000.0 / kIters, hits);
    CHECK(hits == kIters, "perf loop consistency");
    CHECK(ms < kIters * 2.0, "avg under 2 ms/frame on desktop");
}

}  // namespace

int main() {
    testYellowNv21();
    testRedNv21();
    testEmpty();
    testBothVests();
    testNoiseRejected();
    testPlanarLayout();
    testCornerCrop();
    testTooDark();
    testDownscaledBigCrop();
    testMultipleBlobs();
    testBlobNoiseRejected();
    testBlobMaxCap();
    testPerf();
    if (g_failures == 0) {
        std::printf("ALL TESTS PASSED\n");
        return 0;
    }
    std::printf("%d FAILURES\n", g_failures);
    return 1;
}