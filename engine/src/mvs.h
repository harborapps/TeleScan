#pragma once
#include "common.h"
#include "sfm.h"
namespace ts {
struct Roi { Vector3d c; double r; };              // sphere around the thing being scanned
struct MvsView { Matrix3f K, R; Vector3f t; ImageF img; ImageRGB rgb; bool ok = false; Vector3f center() const { return -R.transpose() * t; } };
struct DepthMap {
  static std::array<int16_t, 3> pack(const Vector3f& a) { return {(int16_t)std::lround(a[0] * 32000), (int16_t)std::lround(a[1] * 32000), (int16_t)std::lround(a[2] * 32000)}; }
  std::vector<std::array<int16_t, 3>> pn; std::vector<uint8_t> pc;  // packed copies kept once a map is finished
  Vector3f normal(size_t i) const { return Vector3f(pn[i][0], pn[i][1], pn[i][2]) * (1.f / 32000); }
  float costAt(size_t i) const { return pc[i] / 100.f; }
  void finish() { pn.resize(n.size()); pc.resize(cost.size()); for (size_t i = 0; i < n.size(); i++) { pn[i] = pack(n[i]); pc[i] = (uint8_t)std::min(200.f, std::max(0.f, cost[i]) * 100); } n = {}; cost = {}; }
  int w = 0, h = 0; std::vector<float> z; std::vector<Vector3f> n; std::vector<float> cost; };
struct DenseResult { std::vector<MvsView> views; std::vector<DepthMap> maps; double noise = 0; /* median cross-view depth disagreement, model units */ };
Roi findRoi(const SfmResult& s, int w, int h);
DenseResult runMvs(const std::vector<ImageRGB>& images, double imgScale, const SfmResult& s, const Roi& roi, Progress& pg);
}  // namespace ts
