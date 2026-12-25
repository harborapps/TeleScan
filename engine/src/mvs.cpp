// Dense depth: PatchMatch multi-view stereo, coarse to fine, checked across neighbouring photos.
#include "mvs.h"
namespace ts {
Roi findRoi(const SfmResult& s, int w, int h) {
  // The user keeps the object centred, so take the depth of whatever sits mid-frame in every photo.
  std::vector<std::vector<double>> z(s.poses.size()); for (auto& p : s.pts) for (auto& o : p.obs) { auto& P = s.poses[o.cam]; Vector3d q = P.R * p.X + P.t; Vector2d u = s.K.project(q);
    if (std::abs(u.x() - w * .5) < .17 * w && std::abs(u.y() - h * .5) < .17 * h) z[o.cam].push_back(q.z()); }
  std::vector<Vector3d> c; std::vector<double> d; for (size_t i = 0; i < z.size(); i++) if (z[i].size() >= 5) { auto& v = z[i]; std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end()); double m = v[v.size() / 2]; auto& P = s.poses[i]; c.push_back(P.R.transpose() * (Vector3d(0, 0, m) - P.t)); d.push_back(m); }
  if (c.empty()) throw ScanError("Couldn't find the object in the middle of the photos."); Roi r; auto med = [](std::vector<double> v) { std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end()); return v[v.size() / 2]; };
  for (int k = 0; k < 3; k++) { std::vector<double> v; for (auto& p : c) v.push_back(p[k]); r.c[k] = med(v); }
  std::vector<double> dist; for (auto& P : s.poses) if (P.ok) dist.push_back((P.center() - r.c).norm()); double L = std::max(w, h); r.r = med(dist) * std::min(.42, .46 * L / s.K.f); return r;
}

namespace {
struct Rng { uint32_t s; float operator()() { s ^= s << 13; s ^= s >> 17; s ^= s << 5; return (s >> 8) * (1.f / 16777216.f); } };
struct Src { Matrix3f A; Vector3f b; const ImageF* im; };  // H = A + b * n^T K^-1 / D
const int NS = 25, STEP = 2;
struct Grid { float x[32], y[32]; Grid() { for (int k = 0; k < 32; k++) { x[k] = k < NS ? (float)(k % 5 - 2) : 0; y[k] = k < NS ? (float)(k / 5 - 2) : 0; } } };
const Grid GR; const float *GX = GR.x, *GY = GR.y;

struct Matcher {
  const ImageF& I; Matrix3f Ki; std::vector<Src> src; float zmin, zmax; Vector3f rc; float rr;  // roi in camera frame
  float pat[32] = {0}, wgt[32] = {0}, sw, mean, var; int px = -1, py = -1;
  Matcher(const ImageF& i) : I(i) {}
  bool setPixel(int x, int y) { px = x; py = y; float c = I.at(x, y); int k = 0; sw = mean = var = 0;
    for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++, k++) { float v = I.at(x + i * STEP, y + j * STEP); pat[k] = v; wgt[k] = std::exp(-std::abs(v - c) * 7.f - (i * i + j * j) * .06f); sw += wgt[k]; mean += wgt[k] * v; }
    mean /= sw; for (k = 0; k < NS; k++) { float d = pat[k] - mean; var += wgt[k] * d * d; } var /= sw; return var > 4e-6f; }
  Vector3f ray(int x, int y) const { return Vector3f(Ki(0, 0) * x + Ki(0, 2), Ki(1, 1) * y + Ki(1, 2), 1); }
  float cost(float z, const Vector3f& n) const {
    float D = z * n.dot(ray(px, py)); if (D > -1e-9f) return 2; Vector3f m = (Ki.transpose() * n) / D; float best[2] = {2, 2}, third = 2;
    alignas(32) float U[32], V[32], P00[32], P01[32], P10[32], P11[32], S[32]; alignas(32) int32_t X[32], Y[32];
    for (auto& s : src) { Matrix3f H = s.A + s.b * m.transpose(); Vector3f o = H * Vector3f((float)px, (float)py, 1); float c = 2;
      if (o[2] > 1e-9f) { const ImageF& J = *s.im; float iz = 1 / o[2], u = o[0] * iz, v = o[1] * iz;
        // Over a 9 px patch the perspective warp is affine to well under a tenth of a pixel, so skip the per-sample divide.
        float ux = (H(0, 0) - u * H(2, 0)) * iz * STEP, uy = (H(0, 1) - u * H(2, 1)) * iz * STEP, vx = (H(1, 0) - v * H(2, 0)) * iz * STEP, vy = (H(1, 1) - v * H(2, 1)) * iz * STEP;
        float ex = 2 * (std::abs(ux) + std::abs(uy)), ey = 2 * (std::abs(vx) + std::abs(vy));
        if (u - ex >= 0 && v - ey >= 0 && u + ex < J.w - 1.01f && v + ey < J.h - 1.01f && ex < 24 && ey < 24) {
          for (int k = 0; k < 32; k++) { U[k] = u + GX[k] * ux + GY[k] * uy; V[k] = v + GX[k] * vx + GY[k] * vy; X[k] = (int32_t)U[k]; Y[k] = (int32_t)V[k]; U[k] -= (float)X[k]; V[k] -= (float)Y[k]; }
          const float* d = J.d.data(); int w = J.w; for (int k = 0; k < NS; k++) { const float* q = d + (size_t)Y[k] * w + X[k]; P00[k] = q[0]; P01[k] = q[1]; P10[k] = q[w]; P11[k] = q[w + 1]; }
          for (int k = NS; k < 32; k++) P00[k] = P01[k] = P10[k] = P11[k] = 0;
          for (int k = 0; k < 32; k++) { float t = P00[k] + U[k] * (P01[k] - P00[k]), b = P10[k] + U[k] * (P11[k] - P10[k]); S[k] = t + V[k] * (b - t); }
          float a0[8] = {0}, a1[8] = {0}, a2[8] = {0}; for (int k = 0; k < 32; k += 8) for (int l = 0; l < 8; l++) { float q = wgt[k + l] * S[k + l]; a0[l] += q; a1[l] += q * S[k + l]; a2[l] += q * pat[k + l]; }
          float su = 0, sq = 0, sc = 0; for (int l = 0; l < 8; l++) { su += a0[l]; sq += a1[l]; sc += a2[l]; } su /= sw; float vj = sq / sw - su * su, cv = sc / sw - su * mean; if (vj > 1e-6f) c = 1 - cv / std::sqrt(vj * var); } }
      if (c < best[0]) { third = best[1]; best[1] = best[0]; best[0] = c; } else if (c < best[1]) { third = best[1]; best[1] = c; } else third = std::min(third, c); }
    return src.size() >= 4 ? (best[0] + best[1] + std::min(third, 1.f)) / 3 : (best[0] + best[1]) / 2;
  }
};
Vector3f randNormal(Rng& g, const Vector3f& ray) { Vector3f n; do n = Vector3f(2 * g() - 1, 2 * g() - 1, 2 * g() - 1); while (n.squaredNorm() > 1 || n.squaredNorm() < .01f); n.normalize(); if (n.dot(ray) > 0) n = -n; return n; }

bool raySphere(const Vector3f& d, const Vector3f& c, float r, float& z0, float& z1) { float a = d.squaredNorm(), b = d.dot(c), q = b * b - a * (c.squaredNorm() - r * r); if (q <= 0) return false; q = std::sqrt(q); z0 = (b - q) / a; z1 = (b + q) / a; z0 = std::max(z0, z1 * .02f); return z1 > 0; }

void patchMatch(Matcher& M, DepthMap& D, int iters, Rng& g, float pert, const Progress& pg) {
  int w = D.w, h = D.h; const int B = 2 * STEP + 1; auto id = [&](int x, int y) { return (size_t)y * w + x; };
  for (int y = B; y < h - B; y++) for (int x = B; x < w - B; x++) { size_t i = id(x, y); if (D.z[i] <= 0) continue; if (!M.setPixel(x, y)) { D.z[i] = 0; continue; } D.cost[i] = M.cost(D.z[i], D.n[i]); }
  static const int NX[8] = {-1, 1, 0, 0, -4, 4, 0, 0}, NY[8] = {0, 0, -1, 1, 0, 0, -4, 4};
  for (int it = 0; it < iters; it++) { pg.check(); for (int col = 0; col < 2; col++) for (int y = B; y < h - B; y++) for (int x = B + ((y + col) & 1); x < w - B; x += 2) { size_t i = id(x, y); if (D.z[i] <= 0) continue;
      M.setPixel(x, y); Vector3f ray = M.ray(x, y); float zb = D.z[i], cb = D.cost[i], z0, z1; Vector3f nb = D.n[i]; if (!raySphere(ray, M.rc, M.rr, z0, z1)) continue;
      for (int k = (it & 1) * 4, e = k + 4; k < e; k++) { int u = x + NX[k], v = y + NY[k]; if (u < B || v < B || u >= w - B || v >= h - B) continue; size_t j = id(u, v); if (D.z[j] <= 0 || D.cost[j] > 1.2f) continue; const Vector3f& n = D.n[j]; float q = n.dot(ray); if (q > -.05f) continue; float z = D.z[j] * n.dot(M.ray(u, v)) / q; if (z < z0 || z > z1) continue; float c = M.cost(z, n); if (c < cb) { cb = c; zb = z; nb = n; } }
      float p = pert * std::pow(.5f, it); if (cb > .6f && pert > .01f) { float z = 1 / (1 / z1 + g() * (1 / z0 - 1 / z1)); Vector3f n = randNormal(g, ray); float c = M.cost(z, n); if (c < cb) { cb = c; zb = z; nb = n; } }
      for (int k = 0; k < 3; k++) { float a = p * std::pow(.3f, k); float z = k == 1 ? zb : zb * (1 + (2 * g() - 1) * a); Vector3f n = nb; float an = std::min(.6f, 12 * a); if (k != 2) { n += an * Vector3f(2 * g() - 1, 2 * g() - 1, 2 * g() - 1); n.normalize(); if (n.dot(ray) > -.05f) n = nb; } if (z < z0 || z > z1) continue; float c = M.cost(z, n); if (c < cb) { cb = c; zb = z; nb = n; } }
      D.z[i] = zb; D.n[i] = nb; D.cost[i] = cb; } }
}
}  // namespace

DenseResult runMvs(const std::vector<ImageRGB>& ims, double sc, const SfmResult& s, const Roi& roi, Progress& pg) {
  int n = (int)ims.size(); DenseResult R; R.views.resize(n); R.maps.resize(n); std::vector<ImageF> half(n);
  pg(0, "Preparing photos"); parallelFor(n, [&](int i) { if (!s.poses[i].ok) return; pg.check(); auto& I = ims[i]; auto& V = R.views[i]; Intrinsics k = s.K; k.f *= sc; k.cx = (k.cx + .5) * sc - .5; k.cy = (k.cy + .5) * sc - .5;
    V.K << (float)k.f, 0, (float)k.cx, 0, (float)k.f, (float)k.cy, 0, 0, 1; V.R = s.poses[i].R.cast<float>(); V.t = s.poses[i].t.cast<float>(); V.rgb.w = I.w; V.rgb.h = I.h; V.rgb.d.assign(I.d.size(), 0); V.ok = true;
    for (int y = 0; y < I.h; y++) for (int x = 0; x < I.w; x++) { Vector2d q = k.project(Vector3d((x - k.cx) / k.f, (y - k.cy) / k.f, 1)); if (!(q.x() >= 0 && q.y() >= 0 && q.x() < I.w - 1 && q.y() < I.h - 1)) continue; int u = (int)q.x(), v = (int)q.y(); float a = (float)q.x() - u, b = (float)q.y() - v; const uint8_t* p = &I.d[((size_t)v * I.w + u) * 3]; int st = I.w * 3;
        for (int c = 0; c < 3; c++) V.rgb.d[((size_t)y * I.w + x) * 3 + c] = (uint8_t)((p[c] * (1 - a) + p[c + 3] * a) * (1 - b) + (p[c + st] * (1 - a) + p[c + 3 + st] * a) * b + .5f); }
    V.img = toGray(V.rgb); half[i] = halve(V.img); });
  // Neighbours: photos that share points, from 5 to 35 degrees apart (about 14 is ideal).
  std::vector<std::vector<double>> sco(n, std::vector<double>(n, 0)); for (auto& p : s.pts) { if ((p.X - roi.c).norm() > roi.r) continue; for (auto& a : p.obs) for (auto& b : p.obs) if (a.cam != b.cam) { Vector3d u = (s.poses[a.cam].center() - p.X).normalized(), v = (s.poses[b.cam].center() - p.X).normalized(); double an = std::acos(std::clamp(u.dot(v), -1., 1.)) * 57.3, d = an - 14; sco[a.cam][b.cam] += std::exp(-d * d / (2 * (d < 0 ? 25 : 100))); } }
  std::vector<std::vector<int>> nb(n); for (int i = 0; i < n; i++) { std::vector<int> o; for (int j = 0; j < n; j++) if (R.views[j].ok && sco[i][j] > 1) o.push_back(j); std::sort(o.begin(), o.end(), [&](int a, int b) { return sco[i][a] > sco[i][b]; }); if (o.size() > 8) o.resize(8); nb[i] = o; }
  std::atomic<int> done{0};
  parallelFor(n, [&](int i) { auto& V = R.views[i]; if (!V.ok || nb[i].size() < 2) return; Rng g{(uint32_t)(i * 7919 + 12345)}; DepthMap prev;
    for (int lv = 1; lv >= 0; lv--) { const ImageF& I = lv ? half[i] : V.img; Matcher M(I); auto sk = [&](Matrix3f K) { if (lv) { K(0, 0) *= .5f; K(1, 1) *= .5f; K(0, 2) = (K(0, 2) + .5f) * .5f - .5f; K(1, 2) = (K(1, 2) + .5f) * .5f - .5f; } return K; };
      Matrix3f K = sk(V.K); M.Ki = K.inverse(); M.rc = V.R * roi.c.cast<float>() + V.t; M.rr = (float)roi.r;
      for (int q = 0; q < std::min(4, (int)nb[i].size()); q++) { auto& W = R.views[nb[i][q]]; Matrix3f Kj = sk(W.K), Rr = W.R * V.R.transpose(); Vector3f tr = W.t - Rr * V.t; M.src.push_back({Kj * Rr * M.Ki, Kj * tr, lv ? &half[nb[i][q]] : &W.img}); }
      DepthMap D; D.w = I.w; D.h = I.h; size_t N = (size_t)D.w * D.h; D.z.assign(N, 0); D.n.assign(N, Vector3f(0, 0, -1)); D.cost.assign(N, 2);
      for (int y = 0; y < D.h; y++) for (int x = 0; x < D.w; x++) { size_t k = (size_t)y * D.w + x; Vector3f ray = M.ray(x, y); float z0, z1; if (!raySphere(ray, M.rc, M.rr, z0, z1)) continue;
          if (lv) { D.z[k] = 1 / (1 / z1 + g() * (1 / z0 - 1 / z1)); D.n[k] = randNormal(g, ray); } else { size_t p = (size_t)std::min(y / 2, prev.h - 1) * prev.w + std::min(x / 2, prev.w - 1); if (prev.z[p] <= 0) continue; D.z[k] = std::clamp(prev.z[p], z0, z1); D.n[k] = prev.n[p]; } }
      if (lv) for (auto& p : s.pts) for (auto& o : p.obs) if (o.cam == i && (p.X - roi.c).norm() < roi.r) { Vector3f q = V.R * p.X.cast<float>() + V.t; Vector3f u = K * q; int x = (int)(u[0] / u[2] + .5f), y = (int)(u[1] / u[2] + .5f); for (int b = -2; b <= 2; b++) for (int a = -2; a <= 2; a++) if (x + a >= 0 && y + b >= 0 && x + a < D.w && y + b < D.h) { size_t k = (size_t)(y + b) * D.w + x + a; if (D.z[k] > 0) { D.z[k] = q[2]; D.n[k] = -M.ray(x + a, y + b).normalized(); } } }
      patchMatch(M, D, lv ? 5 : 2, g, lv ? .05f : .003f, pg); prev = std::move(D); }
    prev.finish(); R.maps[i] = std::move(prev); int d = ++done; if (pg.report) pg.report(.05f + .8f * d / n, "Measuring depth in every photo"); });
  // Keep only depths that other photos agree with, and average the agreeing ones.
  half.clear(); for (auto& v : R.views) v.img = {};
  pg(.88f, "Cross-checking depth"); std::vector<std::vector<float>> out(n); std::vector<std::vector<float>> dis(n);
  parallelFor(n, [&](int i) { auto& D = R.maps[i]; if (D.z.empty()) return; auto& V = R.views[i]; Matrix3f Ki = V.K.inverse(); out[i].assign(D.z.size(), 0);
    for (int y = 0; y < D.h; y++) for (int x = 0; x < D.w; x++) { size_t k = (size_t)y * D.w + x; float z = D.z[k]; if (z <= 0 || D.costAt(k) > .5f) continue; Vector3f ray = Ki * Vector3f((float)x, (float)y, 1), X = V.R.transpose() * (ray * z - V.t); int ok = 0; float sz = z, sw = 1;
        for (int j : nb[i]) { auto& W = R.views[j]; auto& E = R.maps[j]; if (E.z.empty()) continue; Vector3f q = W.R * X + W.t, u = W.K * q; float ux = u[0] / u[2], uy = u[1] / u[2]; int a = (int)(ux + .5f), b = (int)(uy + .5f); if (q[2] <= 0 || a < 0 || b < 0 || a >= E.w || b >= E.h) continue; size_t m = (size_t)b * E.w + a; float zj = E.z[m]; if (zj <= 0 || E.costAt(m) > .7f) continue;
          Matrix3f Kj = W.K.inverse(); Vector3f rj = Kj * Vector3f(ux, uy, 1), ra = Kj * Vector3f((float)a, (float)b, 1); float dn = E.normal(m).dot(rj); if (dn < -.02f) zj *= E.normal(m).dot(ra) / dn;  // slide along the local surface to the exact pixel
          Vector3f Y = W.R.transpose() * (rj * zj - W.t), c = V.R * Y + V.t, e = V.K * c; float dx = e[0] / e[2] - x, dy = e[1] / e[2] - y; if (dx * dx + dy * dy > 1.f || std::abs(c[2] - z) > .008f * z) continue; if (Vector3f(W.R.transpose() * E.normal(m)).dot(Vector3f(V.R.transpose() * D.normal(k))) < .4f) continue; ok++; sz += c[2]; sw += 1; if (((x ^ y) & 7) == 0) dis[i].push_back(std::abs(c[2] - z)); }
        if (ok >= 2) out[i][k] = sz / sw; }
    // drop small floating specks
    std::vector<int> lab(D.z.size(), 0), st; int L = 0; for (size_t k = 0; k < lab.size(); k++) if (out[i][k] > 0 && !lab[k]) { L++; st.assign(1, (int)k); lab[k] = L; for (size_t q = 0; q < st.size(); q++) { int c = st[q], cx = c % D.w, cy = c / D.w; const int ox[4] = {1, -1, 0, 0}, oy[4] = {0, 0, 1, -1}; for (int e = 0; e < 4; e++) { int a = cx + ox[e], b = cy + oy[e]; if (a < 0 || b < 0 || a >= D.w || b >= D.h) continue; int m = b * D.w + a; if (!lab[m] && out[i][m] > 0 && std::abs(out[i][m] - out[i][c]) < .015f * out[i][c]) { lab[m] = L; st.push_back(m); } } } if (st.size() < 40) for (int c : st) out[i][c] = 0; } });
  std::vector<float> all; for (int i = 0; i < n; i++) { if (!R.maps[i].z.empty()) R.maps[i].z = std::move(out[i]); all.insert(all.end(), dis[i].begin(), dis[i].end()); }
  if (all.size() < 200) throw ScanError("Couldn't measure enough of the surface. It may be too smooth, shiny or see-through, or the photos may be blurry.");
  std::nth_element(all.begin(), all.begin() + all.size() / 2, all.end()); R.noise = all[all.size() / 2]; return R;
}
}  // namespace ts
