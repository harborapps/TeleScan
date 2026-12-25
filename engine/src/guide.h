#pragma once
#include "common.h"
#include "keypoints.h"
namespace ts {
// Live capture guide. Follows natural detail in the preview picture (no motion sensors) and says when to take the next photo.
struct GuideState { float turn = 0;      // 0..1+, progress towards the next photo
  float overlap = 1;                     // share of the last photo's detail still in view
  float speed = 0;                       // image motion per frame, fraction of width
  float light = 0; float detail = 0;     // brightness 0..1, share of the frame with usable detail
  bool take = false; };
class Guide {
  struct Pt { float kx, ky, x, y; }; std::vector<Pt> pts; std::vector<ImageF> prev; int nKey = 0; bool want = true; float fDetail = 0;
public:
  void keyframe() { want = true; }  // call when a photo has been taken
  // True when the view has come back round to where the scan (or the last lap) started. Slow, so call it now and then.
  bool lap(const uint8_t* y, int w, int h, int stride, bool setStart); FeatureSet start;
  GuideState feed(const uint8_t* y, int w, int h, int stride);
};
float sharpness(const ImageRGB& im);    // higher = crisper; only comparable within a scan
}  // namespace ts
