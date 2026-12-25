#pragma once
#include "part.h"
namespace ts {
struct SliceSettings {
  double bedX = 220, bedY = 220, bedZ = 250, nozzle = 0.4, filament = 1.75, density = 1.24;
  double layer = 0.2, firstLayer = 0.24; int walls = 3; double topBottom = 0.8; double infill = 0.15;
  bool supports = false; double supportAngle = 50; double brim = 0;            // mm
  double nozzleT = 210, nozzleT1 = 210, bedT = 60, bedT1 = 60;               // T1: first layer
  double speed = 60, outerSpeed = 40, firstSpeed = 20, travel = 150, accel = 1000; double maxFlow = 10;  // mm/s, mm/s2, mm3/s
  double retract = 0.8, retractSpeed = 35; double fan = 1; double minLayerTime = 8;
  std::string start, end;                                                     // may contain {nozzle} {bed} {first_nozzle} {first_bed} {bed_x} {bed_y} {bed_z}
};
enum PathType { OUTER = 0, INNER = 1, SOLID = 2, SPARSE = 3, SUPPORT = 4, SKIRT = 5 };
struct ToolPath { int type; bool closed; std::vector<std::array<float, 2>> p; float width; };
struct SliceLayer { double z, h; std::vector<ToolPath> paths; };
struct SliceResult { std::vector<SliceLayer> layers; double seconds = 0, filamentMm = 0, grams = 0; double solidVolume = 0; };
SliceResult slicePart(const Part& p, const SliceSettings& s, Progress& pg);
bool writeGcode(SliceResult& r, const SliceSettings& s, const std::string& path, const std::string& name);  // also fills in time and filament
}  // namespace ts
