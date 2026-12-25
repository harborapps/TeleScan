#pragma once
#include "common.h"
#include "mvs.h"
namespace ts {
struct Mesh { std::vector<Vector3f> v, n; std::vector<std::array<uint8_t, 3>> c; std::vector<uint8_t> q; /* how well each point was measured: 0 filled in, 255 seen by many photos */ std::vector<std::array<int, 3>> f; };
struct Plane { Vector3f n{0, 0, 1}; float d = 0; bool ok = false; };  // n.x = d, n points up from the table
Mesh fuse(const DenseResult& d, const Roi& roi, float voxel, Progress& pg);
void computeNormals(Mesh& m);
void compact(Mesh& m);  // drops unused points
void keepPieces(Mesh& m, bool biggestOnly);                     // otherwise just removes specks
Plane findTable(const Mesh& m, const std::vector<Vector3d>& cams, const Roi& roi, float tol);
void clipPlane(Mesh& m, const Vector3f& n, float d);            // keeps n.x >= d
void clipSphere(Mesh& m, const Vector3f& c, float r);
int closeHoles(Mesh& m, const Plane* base, float baseTol);      // loops near the base are run down to it first
void smooth(Mesh& m, int iters);
// A caliper reading taken off the model: fits a flat patch around each point and measures between the patches.
bool caliperDistance(const Mesh& m, const Vector3f& a, const Vector3f& b, float patch, double& dist, double& angleDeg);
bool writeMesh(const Mesh& m, const std::string& path, const std::string& fmt, float scale);  // stl obj ply glb
}  // namespace ts
