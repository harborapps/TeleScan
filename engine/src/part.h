#pragma once
#include "mesh.h"
namespace ts {
// A model in millimetres, ready to print or to open in CAD.
struct Part {
  Mesh m; std::vector<int> face;            // face[i] = flat side that triangle i belongs to, or -1
  int flats = 0, open = 0; double volume = 0; // mm3
  Vector3f lo, hi;
};
struct PartOptions { bool flatten = true; float flattenTol = 0.4f; /* mm */ int maxTriangles = 200000; float maxError = 0.05f; /* mm */ Matrix3f rot = Matrix3f::Identity(); };
Part makePart(const Mesh& src, float mmPerUnit, float voxelMm, const PartOptions& o);
void flattenFaces(Mesh& m, std::vector<int>& face, float voxel, float tol, int& flats);
void decimate(Mesh& m, std::vector<int>& face, int target, float maxErr);
double overhangArea(const Part& p, float angleDeg);          // mm2 steeper than the angle, not touching the bed
bool writeStep(const Part& p, const std::string& path, const std::string& name, int* faces);  // solid with one CAD face per flat side
bool write3mfModel(const Part& p, const std::string& path);  // the 3D/3dmodel.model part of a .3mf
}  // namespace ts
