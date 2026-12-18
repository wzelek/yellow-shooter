// Pure C++17 vest detector — no Android dependencies, host-testable.
//
// Segments yellow/red "safety vest" colors from a YUV_420_888 crop using
// HSV thresholding + connected-component finding. Designed to run on a
// small reticle-sized crop (a few dozen px) at 30+ fps on mobile CPUs,
// and on full frames at a lower rate for the ally radar.
#pragma once

#include <cstdint>
#include <vector>

namespace ys {

// One semi-planar plane of a YUV_420_888 image (crop-local, tight strides).
struct PlaneView {
    const uint8_t* data = nullptr;
    int rowStride = 0;     // bytes per row (>= row length in bytes)
    int pixelStride = 1;   // 1 = planar sample, 2 = interleaved (NV12/NV21)
};

struct DetectParams {
    // Yellow vest window (hue in degrees, S/V in 0..255).
    float yellowHueMin = 38.f;
    float yellowHueMax = 68.f;
    int yellowSatMin = 70;
    int yellowValMin = 70;
    // Red vest window: hue <= redHueMax || hue >= redHueMin.
    float redHueMax = 12.f;
    float redHueMin = 346.f;
    int redSatMin = 90;
    int redValMin = 55;
    // A blob must cover at least this fraction (per 1000) of sampled pixels
    // and at least minBlobAbs samples, to count as a vest (noise rejection).
    int minBlobFracX1000 = 5;
    int minBlobAbs = 8;
    // Downscale target: the sampled grid never exceeds maxGridDim on its
    // longer side (step is chosen accordingly, >= 1).
    int maxGridDim = 80;
};

struct DetectResult {
    int hitFlag = 0;          // 0 = none, 1 = yellow, 2 = red
    int blobPx = 0;           // dominant blob area in sampled pixels
    float cx = 0.f;           // centroid x, normalized 0..1 within crop
    float cy = 0.f;           // centroid y, normalized 0..1 within crop
    float areaFrac = 0.f;     // dominant blob area / sampled total (range cue)
    int yellowTotal = 0;      // total yellow samples (debug/tuning)
    int redTotal = 0;         // total red samples (debug/tuning)
};

// One detected vest blob (for multi-target scanning, e.g. the ally radar).
struct VestBlob {
    int color = 0;            // 1 = yellow, 2 = red
    int areaPx = 0;           // area in sampled pixels
    float cxN = 0.f;          // centroid x, normalized 0..1 within crop
    float cyN = 0.f;          // centroid y, normalized 0..1 within crop
};

// Planes must cover the crop: y needs cropH rows of >= cropW bytes,
// u/v need (cropH+1)/2 rows of >= ceil(cropW/2)*pixelStride bytes.
// cropW/cropH should be even for correct chroma alignment.
DetectResult detectVests(const PlaneView& y, const PlaneView& u, const PlaneView& v,
                         int cropW, int cropH,
                         const DetectParams& params = DetectParams());

// All vest blobs (both colors), sorted by area descending, capped at
// maxBlobs. Only blobs >= the noise threshold are returned.
std::vector<VestBlob> detectVestBlobs(const PlaneView& y, const PlaneView& u, const PlaneView& v,
                                      int cropW, int cropH, int maxBlobs,
                                      const DetectParams& params = DetectParams());

}  // namespace ys