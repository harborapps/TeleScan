#pragma once
#include "common.h"
#include <array>
namespace ts {
struct Feature { float x, y, scale, angle, resp; };
struct FeatureSet { std::vector<Feature> kp; std::vector<std::array<uint8_t, 128>> desc; };  // sorted by scale, largest first
struct Match { int a, b; };
FeatureSet detect(const ImageF& gray, int maxFeatures);
std::vector<Match> matchFeatures(const FeatureSet& A, const FeatureSet& B, int limit, float ratio);
}  // namespace ts
