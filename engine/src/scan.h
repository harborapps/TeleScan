#pragma once
#include "mesh.h"
#include "mvs.h"
#include "sfm.h"
namespace ts {
struct ScanOptions { double focalFrac = 0;  /* focal length / long photo edge, 0 = unknown */ double k1 = 0, k2 = 0; bool calibrated = false; bool ordered = true;  };
struct Photo { FeatureSet features; ImageRGB image; int w = 0, h = 0; };  // reduced as soon as it is loaded, to keep memory low
Photo prepare(const ImageRGB& full, int denseEdge);
struct EditOptions { bool removeTable = true, biggest = true, close = true; int smoothing = 1; float lift = 0; /* extra cut above the table, model units */ float radius = 0; /* 0 = no radius cut */ };
struct Tap { int photo; double u, v; };  // 0..1 across the photo
struct Scan {
  // Saved state. Model units are arbitrary until multiplied by a size calibration (mm per unit).
  int w = 0, h = 0, total = 0; Intrinsics K; std::vector<Pose> poses; double rms = 0, noise = 0, voxel = 0, camDist = 0, roiR = 0; int points = 0; bool hasTable = false, lensRefined = false; Mesh raw;
  void run(std::vector<Photo>& photos, const ScanOptions& o, Progress& pg);  // consumes the photos
  Mesh edit(const EditOptions& e) const;
  bool locate(const std::vector<Tap>& taps, Vector3d& X, double& errPx) const;  // same spot tapped in 2+ photos
  bool save(const std::string& path) const; bool load(const std::string& path);
  static int featureEdge() { return 1600; } static int denseEdge(int detail) { return detail <= 0 ? 640 : detail == 1 ? 1000 : 1600; }
};
}  // namespace ts
