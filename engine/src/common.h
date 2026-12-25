// TeleScan engine: shared types. Portable C++17, no Android dependencies, so it can be tested on a PC.
#pragma once
#include <Eigen/Dense>
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <functional>
#include <random>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace ts {
using Eigen::Matrix3d; using Eigen::Matrix3f;
using Eigen::Vector2d; using Eigen::Vector2f; using Eigen::Vector3d; using Eigen::Vector3f;

struct Cancelled : std::runtime_error { Cancelled() : std::runtime_error("Cancelled") {} };
struct ScanError : std::runtime_error { using std::runtime_error::runtime_error; };

struct ImageF {
  int w = 0, h = 0; std::vector<float> d;
  ImageF() = default;
  ImageF(int w_, int h_, float v = 0) : w(w_), h(h_), d((size_t)w_ * h_, v) {}
  float* row(int y) { return d.data() + (size_t)y * w; }
  const float* row(int y) const { return d.data() + (size_t)y * w; }
  float& at(int x, int y) { return d[(size_t)y * w + x]; }
  float at(int x, int y) const { return d[(size_t)y * w + x]; }
  float sample(float x, float y) const {  // caller guarantees 0<=x<w-1, 0<=y<h-1
    int xi = (int)x, yi = (int)y; float fx = x - xi, fy = y - yi;
    const float* p = d.data() + (size_t)yi * w + xi;
    return (p[0] * (1 - fx) + p[1] * fx) * (1 - fy) + (p[w] * (1 - fx) + p[w + 1] * fx) * fy;
  }
};
struct ImageRGB { int w = 0, h = 0; std::vector<uint8_t> d; };

ImageF toGray(const ImageRGB& im);                     // 0..1
ImageF blur(const ImageF& im, float sigma);
ImageF halve(const ImageF& im);
ImageRGB resizeArea(const ImageRGB& im, int longEdge);  // never enlarges

inline int workerCount() { int n = (int)std::thread::hardware_concurrency(); return std::clamp(n, 1, 8); }

// Runs f(i) for i in [0,n) on all cores. Exceptions are passed on to the caller.
template <class F> void parallelFor(int n, F f, int threads = 0) {
  if (n <= 0) return;
  int T = std::min(n, threads > 0 ? threads : workerCount());
  if (T <= 1) { for (int i = 0; i < n; i++) f(i); return; }
  std::atomic<int> next{0}; std::exception_ptr err; std::atomic<bool> bad{false};
  auto body = [&] {
    try { for (int i; !bad && (i = next++) < n;) f(i); }
    catch (...) { if (!bad.exchange(true)) err = std::current_exception(); }
  };
  std::vector<std::thread> v; for (int i = 1; i < T; i++) v.emplace_back(body);
  body(); for (auto& t : v) t.join();
  if (err) std::rethrow_exception(err);
}

struct Progress {
  std::function<void(float, const char*)> report; std::atomic<bool> cancel{false}; const Progress* parent = nullptr;
  void operator()(float f, const char* s) { check(); if (report) report(f, s); }
  void check() const { if (cancel) throw Cancelled(); if (parent) parent->check(); }
};

// One lens shared by every photo of a scan (focus is locked while scanning).
struct Intrinsics {
  double f = 0, cx = 0, cy = 0, k1 = 0, k2 = 0;
  Vector2d project(const Vector3d& p) const {
    double x = p.x() / p.z(), y = p.y() / p.z(), r2 = x * x + y * y, s = 1 + r2 * (k1 + r2 * k2);
    return {f * s * x + cx, f * s * y + cy};
  }
  Vector2d normalize(const Vector2d& px) const {  // pixel -> undistorted ray (z=1)
    double xd = (px.x() - cx) / f, yd = (px.y() - cy) / f, x = xd, y = yd;
    for (int i = 0; i < 12; i++) { double r2 = x * x + y * y, s = 1 + r2 * (k1 + r2 * k2); x = xd / s; y = yd / s; }
    return {x, y};
  }
};
struct Pose { Matrix3d R = Matrix3d::Identity(); Vector3d t = Vector3d::Zero(); bool ok = false;
  Vector3d center() const { return -R.transpose() * t; } };
}  // namespace ts
