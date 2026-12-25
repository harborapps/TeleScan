#pragma once
#include "common.h"
namespace ts {
std::vector<Matrix3d> fivePoint(const Vector2d* a, const Vector2d* b);                      // x_b' E x_a = 0
std::vector<Pose> p3p(const Vector3d* X, const Vector2d* x);                                 // x normalized
struct EResult { Matrix3d E; std::vector<int> inliers; };
EResult ransacE(const std::vector<Vector2d>& a, const std::vector<Vector2d>& b, double thr, int maxIt, unsigned seed);
Pose poseFromE(const Matrix3d& E, const std::vector<Vector2d>& a, const std::vector<Vector2d>& b, const std::vector<int>& idx);
Pose ransacPnP(const std::vector<Vector3d>& X, const std::vector<Vector2d>& x, double thr, int maxIt, unsigned seed, std::vector<int>& inliers);
bool triangulate(const std::vector<const Pose*>& P, const std::vector<Vector2d>& x, Vector3d& X);  // x normalized
}  // namespace ts
