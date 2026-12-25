#pragma once
#include "common.h"
#include "keypoints.h"
namespace ts {
struct Obs { int cam, feat; };
struct Point3 { Vector3d X; std::vector<Obs> obs; };
struct SfmResult { Intrinsics K; std::vector<Pose> poses; std::vector<Point3> pts; double rms = 0; int registered = 0; bool lensRefined = false; };
struct SfmOptions { double focalPrior = 0; double k1 = 0, k2 = 0; double focalSigma = 0.05;  /* relative trust in the prior */ bool ordered = true; };
SfmResult runSfm(const std::vector<FeatureSet>& features, int w, int h, const SfmOptions& opt, Progress& pg);
}  // namespace ts
