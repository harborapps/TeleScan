#include "scan.h"
#include "geometry.h"
namespace ts {
Photo prepare(const ImageRGB& full, int edge) {
  Photo p; ImageRGB a = resizeArea(full, Scan::featureEdge()); p.w = a.w; p.h = a.h; p.features = detect(toGray(a), 3000); p.image = resizeArea(a, edge); return p;
}
void Scan::run(std::vector<Photo>& in, const ScanOptions& o, Progress& pg) {
  total = (int)in.size(); if (total < 6) throw ScanError("At least 6 photos are needed (30 or more is best)."); auto part = [&pg](Progress& q, float a, float b) { q.parent = &pg; q.report = [&pg, a, b](float f, const char* s) { pg(a + (b - a) * f, s); }; };
  std::vector<FeatureSet> F; std::vector<ImageRGB> ph; for (auto& p : in) { if (p.w != in[0].w || p.h != in[0].h) throw ScanError("All photos in a scan must come from the same camera and have the same size and orientation."); F.push_back(std::move(p.features)); ph.push_back(std::move(p.image)); }
  w = in[0].w; h = in[0].h; double L = std::max(w, h); SfmOptions so; so.focalPrior = o.focalFrac * L; so.k1 = o.k1; so.k2 = o.k2; so.focalSigma = o.focalFrac <= 0 ? .4 : o.calibrated ? .02 : .06; so.ordered = o.ordered;
  Progress p1; part(p1, 0, .4f); SfmResult s = runSfm(F, w, h, so, p1); F.clear(); K = s.K; rms = s.rms; points = (int)s.pts.size(); lensRefined = s.lensRefined;
  Roi roi = findRoi(s, w, h); std::vector<double> cd; for (auto& P : s.poses) if (P.ok) cd.push_back((P.center() - roi.c).norm()); std::nth_element(cd.begin(), cd.begin() + cd.size() / 2, cd.end()); camDist = cd[cd.size() / 2];
  double ds = (double)std::max(ph[0].w, ph[0].h) / L; Progress p2; part(p2, .4f, .9f); DenseResult D = runMvs(ph, ds, s, roi, p2); ph.clear(); noise = D.noise; voxel = camDist / (K.f * ds);
  Progress p3; part(p3, .9f, .98f); raw = fuse(D, roi, (float)voxel, p3);
  // Stand the model on its table: z = 0 is the table top, z is up.
  std::vector<Vector3d> cams; Vector3d up(0, 0, 0); for (auto& P : s.poses) if (P.ok) { cams.push_back(P.center()); up += (P.center() - roi.c).normalized(); } Plane T = findTable(raw, cams, roi, (float)(2.5 * voxel)); hasTable = T.ok; Vector3d n = T.ok ? Vector3d(T.n.cast<double>()).normalized() : Vector3d(up.normalized());
  Matrix3d R; R.row(2) = n; Vector3d x = s.poses.front().ok ? Vector3d(s.poses.front().R.row(0)) : n.unitOrthogonal(); x = (x - n * n.dot(x)); if (x.norm() < 1e-6) x = n.unitOrthogonal(); R.row(0) = x.normalized(); R.row(1) = n.cross(x.normalized()); Vector3d org = T.ok ? Vector3d(roi.c - n * (n.dot(roi.c) - T.d)) : roi.c; roiR = roi.r;
  Matrix3f Rf = R.cast<float>(); Vector3f of = org.cast<float>(); for (auto& v : raw.v) v = Rf * (v - of); for (auto& v : raw.n) v = Rf * v; poses = s.poses; for (auto& P : poses) if (P.ok) { P.t = P.R * org + P.t; P.R = P.R * R.transpose(); }
  pg(1, "Done");
}

Mesh Scan::edit(const EditOptions& e) const {
  Mesh m = raw; bool cut = e.removeTable && hasTable; float off = cut ? (float)(3.5 * voxel) : 0;
  if (e.radius > 0) clipSphere(m, Vector3f(0, 0, 0), e.radius); if (cut || e.lift > 0) clipPlane(m, Vector3f(0, 0, 1), e.lift + off);
  if (m.f.empty()) return m; if (e.biggest) keepPieces(m, true); else keepPieces(m, false); if (e.smoothing > 0) smooth(m, e.smoothing * 2);
  if (e.close) { Plane b; b.n = Vector3f(0, 0, 1); b.d = e.lift; b.ok = cut || e.lift > 0; closeHoles(m, &b, off + (float)(1.5 * voxel)); if (e.biggest) keepPieces(m, true); } return m;
}

bool Scan::locate(const std::vector<Tap>& t, Vector3d& X, double& e) const {
  std::vector<const Pose*> P; std::vector<Vector2d> x; for (auto& q : t) { if (q.photo < 0 || q.photo >= (int)poses.size() || !poses[q.photo].ok) continue; P.push_back(&poses[q.photo]); x.push_back(K.normalize({q.u * w - .5, q.v * h - .5})); }
  if (P.size() < 2 || !triangulate(P, x, X)) return false; double s = 0; for (size_t i = 0; i < P.size(); i++) s += ((P[i]->R * X + P[i]->t).hnormalized() - x[i]).squaredNorm() * K.f * K.f; e = std::sqrt(s / P.size()); double a = std::acos(std::clamp((X - P[0]->center()).normalized().dot((X - P[1]->center()).normalized()), -1., 1.)) * 57.3; return a > 3;
}

static const uint32_t MAGIC1 = 0x314E5354, MAGIC = 0x324E5354;  // "TSN1" (no quality data), "TSN2"
bool Scan::save(const std::string& path) const {
  std::string tmp = path + ".tmp"; FILE* f = fopen(tmp.c_str(), "wb"); if (!f) return false; auto W = [&](const auto& v) { fwrite(&v, sizeof v, 1, f); }; W(MAGIC); W(w); W(h); W(total); W(K); W(rms); W(noise); W(voxel); W(camDist); W(roiR); W(points); W((int)hasTable); W((int)lensRefined); W((int)poses.size());
  for (auto& P : poses) { double b[13]; for (int i = 0; i < 9; i++) b[i] = P.R(i / 3, i % 3); for (int i = 0; i < 3; i++) b[9 + i] = P.t[i]; b[12] = P.ok; fwrite(b, 8, 13, f); }
  int nv = (int)raw.v.size(), nf = (int)raw.f.size(); W(nv); W(nf); for (int i = 0; i < nv; i++) { fwrite(raw.v[i].data(), 4, 3, f); fwrite(raw.n[i].data(), 4, 3, f); fwrite(raw.c[i].data(), 1, 3, f); } fwrite(raw.f.data(), 12, nf, f); fwrite(raw.q.data(), 1, nv, f); bool ok = !ferror(f); ok = fclose(f) == 0 && ok; return ok && rename(tmp.c_str(), path.c_str()) == 0;
}
bool Scan::load(const std::string& path) {
  FILE* f = fopen(path.c_str(), "rb"); if (!f) return false; bool ok = true; auto Rd = [&](auto& v) { ok = ok && fread(&v, sizeof v, 1, f) == 1; }; uint32_t m = 0; int a = 0, b = 0, np = 0, nv = 0, nf = 0; Rd(m); if (m != MAGIC && m != MAGIC1) { fclose(f); return false; }
  Rd(w); Rd(h); Rd(total); Rd(K); Rd(rms); Rd(noise); Rd(voxel); Rd(camDist); Rd(roiR); Rd(points); Rd(a); Rd(b); Rd(np); hasTable = a; lensRefined = b; if (!ok || np < 0 || np > 5000) { fclose(f); return false; } poses.resize(np);
  for (auto& P : poses) { double q[13] = {0}; ok = ok && fread(q, 8, 13, f) == 13; for (int i = 0; i < 9; i++) P.R(i / 3, i % 3) = q[i]; for (int i = 0; i < 3; i++) P.t[i] = q[9 + i]; P.ok = q[12] != 0; }
  Rd(nv); Rd(nf); if (!ok || nv < 0 || nf < 0 || nv > 40000000 || nf > 80000000) { fclose(f); return false; } raw.v.resize(nv); raw.n.resize(nv); raw.c.resize(nv); raw.f.resize(nf); for (int i = 0; i < nv && ok; i++) ok = fread(raw.v[i].data(), 4, 3, f) == 3 && fread(raw.n[i].data(), 4, 3, f) == 3 && fread(raw.c[i].data(), 1, 3, f) == 3; ok = ok && fread(raw.f.data(), 12, nf, f) == (size_t)nf; raw.q.assign(nv, 255); if (m == MAGIC) ok = ok && fread(raw.q.data(), 1, nv, f) == (size_t)nv; fclose(f);
  for (auto& t : raw.f) for (int k : t) ok = ok && k >= 0 && k < nv; return ok;
}
}  // namespace ts
