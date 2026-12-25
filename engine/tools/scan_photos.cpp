// Runs the engine on a folder of .ppm photos: scan_photos <out-prefix> <focal/long-edge or 0> <detail> a.ppm b.ppm ...
#include "../src/scan.h"
#include <chrono>
using namespace ts;
int main(int c, char** v) {
  if (c < 5) { printf("usage: scan_photos out focalFrac detail photos.ppm...\n"); return 1; } std::vector<ImageRGB> ph;
  for (int i = 4; i < c; i++) { ImageRGB I; FILE* f = fopen(v[i], "rb"); if (!f || fscanf(f, "P6 %d %d 255", &I.w, &I.h) != 2 || I.w < 1 || I.h < 1 || I.w > 20000 || I.h > 20000) { printf("can't read %s\n", v[i]); return 1; } fgetc(f); I.d.resize((size_t)I.w * I.h * 3); if (fread(I.d.data(), 1, I.d.size(), f) != I.d.size()) { printf("short file %s\n", v[i]); return 1; } fclose(f); ph.push_back(std::move(I)); }
  auto t0 = std::chrono::steady_clock::now(); Scan S; Progress p; std::string last; p.report = [&](float f, const char* s) { if (last != s) { printf("%5.1fs %3.0f%% %s\n", std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(), 100 * f, s); last = s; } };
  ScanOptions o; o.focalFrac = atof(v[2]); try { std::vector<Photo> pp; for (auto& q : ph) pp.push_back(prepare(q, Scan::denseEdge(atoi(v[3])))); S.run(pp, o, p); } catch (std::exception& e) { printf("FAILED: %s\n", e.what()); return 2; }
  int r = 0; for (auto& P : S.poses) r += P.ok; printf("photos %d/%d rms %.3f px points %d focal/long %.4f k1 %.4f k2 %.4f table %d noise %.5f of distance\n", r, S.total, S.rms, S.points, S.K.f / std::max(S.w, S.h), S.K.k1, S.K.k2, S.hasTable, S.noise / S.camDist);
  S.save(std::string(v[1]) + ".tsn"); writeMesh(S.raw, std::string(v[1]) + "_raw.ply", "ply", 1); Mesh m = S.edit(EditOptions()); writeMesh(m, std::string(v[1]) + ".ply", "ply", 1); printf("raw %zu tris, edited %zu tris\n", S.raw.f.size(), m.f.size()); return 0;
}
