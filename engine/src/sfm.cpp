// Camera solve: works out where every photo was taken from, plus the lens itself, from natural image detail alone.
#include "sfm.h"
#include "geometry.h"
#include <map>
#include <numeric>
#include <set>
namespace ts {
namespace {
typedef Eigen::Matrix<double, 6, 1> Vec6; typedef Eigen::Matrix<double, 5, 1> Vec5;
Matrix3d expSO3(const Vector3d& w) { double a = w.norm(); return a < 1e-12 ? Matrix3d::Identity() : Eigen::AngleAxisd(a, w / a).toRotationMatrix(); }

struct Solver {
  const std::vector<FeatureSet>& F; const SfmOptions& opt; Progress& pg; int n; Intrinsics K, K0; std::vector<Pose> P; std::vector<Point3> T;  // T: tracks (all)
  std::vector<char> has; std::vector<std::vector<std::pair<int, int>>> camTracks;  // cam -> (track, feat)
  Solver(const std::vector<FeatureSet>& f, const SfmOptions& o, Progress& p, Intrinsics k) : F(f), opt(o), pg(p), n((int)f.size()), K(k), K0(k), P(f.size()) {}
  Vector2d px(const Obs& o) const { auto& k = F[o.cam].kp[o.feat]; return {k.x, k.y}; }
  Vector2d nz(const Obs& o) const { return K.normalize(px(o)); }
  double err(const Obs& o, const Vector3d& X) const { Vector3d p = P[o.cam].R * X + P[o.cam].t; return p.z() <= 1e-9 ? 1e6 : (K.project(p) - px(o)).norm(); }

  // nK: 0 = fixed lens, 3 = focal + distortion, 5 = also principal point. Returns RMS in pixels.
  double bundle(int nK, int iters, const std::vector<char>* freeCams = nullptr) {
    std::vector<int> cs, cid(n, -1); bool first = true; int nc = 0;
    for (int i = 0; i < n; i++) if (P[i].ok) { bool fr = freeCams ? (*freeCams)[i] : !first; first = false; if (fr) cid[i] = nc++; }
    std::vector<int> ps; for (int i = 0; i < (int)T.size(); i++) if (has[i]) { if (freeCams) { bool any = false; for (auto& o : T[i].obs) any |= P[o.cam].ok && cid[o.cam] >= 0; if (!any) continue; } ps.push_back(i); }
    int dim = nc * 6 + nK; if (ps.empty()) return 0; double lam = 1e-4; const double hub = 1.0;
    const double sg[5] = {opt.focalSigma * K0.f, 0.15, 0.3, 0.008 * K0.f, 0.008 * K0.f};
    auto kv = [](const Intrinsics& k) { Vec5 v; v << k.f, k.k1, k.k2, k.cx, k.cy; return v; };
    auto cost = [&](const Intrinsics& k, const std::vector<Pose>& Q, const std::vector<Vector3d>& X) { double c = 0;
      for (size_t i = 0; i < ps.size(); i++) for (auto& o : T[ps[i]].obs) if (Q[o.cam].ok) { Vector3d p = Q[o.cam].R * X[i] + Q[o.cam].t; if (p.z() <= 1e-9) { c += 1e4; continue; } double e = (k.project(p) - px(o)).norm(); c += e < hub ? e * e : 2 * hub * e - hub * hub; }
      Vec5 d = kv(k) - kv(K0); for (int i = 0; i < nK; i++) c += d[i] * d[i] / (sg[i] * sg[i]); return c; };
    std::vector<Vector3d> X(ps.size()); for (size_t i = 0; i < ps.size(); i++) X[i] = T[ps[i]].X; double c0 = cost(K, P, X);
    struct PB { Matrix3d V; Vector3d g; std::vector<std::pair<int, Eigen::Matrix<double, 6, 3>>> W; Eigen::Matrix<double, 5, 3> WK; };
    for (int it = 0; it < iters; it++) { pg.check();
      int TH = std::min(workerCount(), 6); std::vector<Eigen::MatrixXd> SS(TH); std::vector<Eigen::VectorXd> BB(TH); std::vector<PB> B(ps.size());
      std::vector<Eigen::VectorXd> DD(TH);
      auto build = [&](bool fresh, double lm) { (void)fresh;
        parallelFor(TH, [&](int th) { auto& S = SS[th]; auto& b = BB[th]; S = Eigen::MatrixXd::Zero(dim, dim); b = Eigen::VectorXd::Zero(dim); DD[th] = Eigen::VectorXd::Zero(dim);
          for (size_t i = th; i < ps.size(); i += TH) { PB q; q.V.setZero(); q.g.setZero(); q.WK.setZero();
            for (auto& o : T[ps[i]].obs) { if (!P[o.cam].ok) continue; Vector3d rx = P[o.cam].R * X[i], p = rx + P[o.cam].t; if (p.z() <= 1e-9) continue;
              double iz = 1 / p.z(), x = p.x() * iz, y = p.y() * iz, r2 = x * x + y * y, s = 1 + r2 * (K.k1 + r2 * K.k2), ds = K.k1 + 2 * r2 * K.k2;
              Vector2d r(K.f * s * x + K.cx - px(o).x(), K.f * s * y + K.cy - px(o).y()); double e = r.norm(), w = e < hub ? 1 : hub / e;
              Eigen::Matrix2d A; A << s + 2 * x * x * ds, 2 * x * y * ds, 2 * x * y * ds, s + 2 * y * y * ds; A *= K.f;
              Eigen::Matrix<double, 2, 3> Jn; Jn << iz, 0, -x * iz, 0, iz, -y * iz; Eigen::Matrix<double, 2, 3> Jp = A * Jn, Jx = Jp * P[o.cam].R;
              q.V += w * Jx.transpose() * Jx; q.g += w * Jx.transpose() * r; Eigen::Matrix<double, 2, 5> Jk; Jk << s * x, K.f * x * r2, K.f * x * r2 * r2, 1, 0, s * y, K.f * y * r2, K.f * y * r2 * r2, 0, 1;
              int c = cid[o.cam]; if (nK) { S.block(nc * 6, nc * 6, nK, nK) += w * (Jk.transpose() * Jk).topLeftCorner(nK, nK); b.segment(nc * 6, nK) += w * (Jk.transpose() * r).head(nK); q.WK += w * Jk.transpose() * Jx; }
              if (c >= 0) { Matrix3d sk; sk << 0, rx.z(), -rx.y(), -rx.z(), 0, rx.x(), rx.y(), -rx.x(), 0; Eigen::Matrix<double, 2, 6> Jc; Jc << Jp * sk, Jp;
                S.block<6, 6>(c * 6, c * 6) += w * Jc.transpose() * Jc; b.segment<6>(c * 6) += w * Jc.transpose() * r; q.W.push_back({c, w * Jc.transpose() * Jx});
                if (nK) S.block(c * 6, nc * 6, 6, nK) += w * (Jc.transpose() * Jk).leftCols(nK); } }
            DD[th] += Eigen::VectorXd::Zero(dim); Matrix3d V = q.V; V.diagonal() *= 1 + lm; V.diagonal().array() += 1e-12; Matrix3d Vi = V.inverse(); Vector3d vg = Vi * q.g;
            for (size_t a = 0; a < q.W.size(); a++) { Eigen::Matrix<double, 6, 3> wv = q.W[a].second * Vi; int ca = q.W[a].first; DD[th].segment<6>(ca * 6) -= q.W[a].second * vg;
              for (size_t d = 0; d < q.W.size(); d++) if (q.W[d].first >= ca) S.block<6, 6>(ca * 6, q.W[d].first * 6) -= wv * q.W[d].second.transpose();
              if (nK) S.block(ca * 6, nc * 6, 6, nK) -= (wv * q.WK.transpose()).leftCols(nK); }
            if (nK) { S.block(nc * 6, nc * 6, nK, nK) -= (q.WK * Vi * q.WK.transpose()).topLeftCorner(nK, nK); DD[th].segment(nc * 6, nK) -= (q.WK * vg).head(nK); }
            B[i] = std::move(q); } }, TH); };
      bool good = false;
      for (int tr = 0; tr < 6 && !good; tr++) { build(true, lam); Eigen::MatrixXd S = SS[0]; Eigen::VectorXd b = BB[0] + DD[0]; for (int t = 1; t < TH; t++) { S += SS[t]; b += BB[t] + DD[t]; }
        Vec5 dk = kv(K) - kv(K0); for (int i = 0; i < nK; i++) { S(nc * 6 + i, nc * 6 + i) += 1 / (sg[i] * sg[i]); b[nc * 6 + i] += dk[i] / (sg[i] * sg[i]); }
        for (int i = 0; i < dim; i++) S(i, i) += lam * std::max(std::abs(S(i, i)), 1e-6);
        Eigen::VectorXd d = dim ? Eigen::VectorXd(-S.selfadjointView<Eigen::Upper>().ldlt().solve(b)) : Eigen::VectorXd(); if (dim && !d.allFinite()) { lam *= 10; continue; }
        std::vector<Pose> Q = P; Intrinsics k2 = K; for (int i = 0; i < n; i++) if (cid[i] >= 0) { Q[i].R = expSO3(d.segment<3>(cid[i] * 6)) * P[i].R; Q[i].t = P[i].t + d.segment<3>(cid[i] * 6 + 3); }
        if (nK) { double* kp[5] = {&k2.f, &k2.k1, &k2.k2, &k2.cx, &k2.cy}; for (int i = 0; i < nK; i++) *kp[i] += d[nc * 6 + i]; }
        std::vector<Vector3d> Y(X.size()); parallelFor(TH, [&](int th) { for (size_t i = th; i < X.size(); i += TH) { Vector3d g = B[i].g; for (auto& w : B[i].W) g += w.second.transpose() * d.segment<6>(w.first * 6);
          if (nK) g += B[i].WK.topRows(nK).transpose() * d.segment(nc * 6, nK); Matrix3d V = B[i].V; V.diagonal() *= 1 + lam; V.diagonal().array() += 1e-12; Y[i] = X[i] - V.inverse() * g; } }, TH);
        double c1 = cost(k2, Q, Y); if (std::isfinite(c1) && c1 < c0) { bool done = (c0 - c1) < 1e-5 * c0; P = Q; K = k2; X = Y; c0 = c1; lam = std::max(lam * .2, 1e-9); good = true; if (done) it = iters; } else lam *= 8; }
      if (!good) break;
    }
    double s = 0; int c = 0; for (size_t i = 0; i < ps.size(); i++) { T[ps[i]].X = X[i]; for (auto& o : T[ps[i]].obs) if (P[o.cam].ok) { double e = err(o, X[i]); if (e < 10) { s += e * e; c++; } } }
    return c ? std::sqrt(s / c) : 0;
  }

  double maxAngle(const Point3& p) const { double best = 1; std::vector<Vector3d> d; for (auto& o : p.obs) if (P[o.cam].ok) d.push_back((p.X - P[o.cam].center()).normalized());
    for (size_t i = 0; i < d.size(); i++) for (size_t j = 0; j < i; j++) best = std::min(best, d[i].dot(d[j])); return std::acos(std::clamp(best, -1., 1.)) * 57.29578; }
  int filter(double thr) { int rem = 0; for (size_t i = 0; i < T.size(); i++) if (has[i]) { auto& t = T[i]; std::vector<Obs> k; int good = 0;
      for (auto& o : t.obs) { if (P[o.cam].ok && err(o, t.X) > thr) { rem++; continue; } if (P[o.cam].ok) good++; k.push_back(o); }
      if (good < 2 || maxAngle(t) < 1.5) { has[i] = 0; if (k.size() < 2) t.obs = k; } else t.obs = k; } return rem; }
  int grow(int cam, double thr) { std::vector<int> ids; if (cam >= 0) for (auto& c : camTracks[cam]) ids.push_back(c.first); else { ids.resize(T.size()); std::iota(ids.begin(), ids.end(), 0); }
    std::atomic<int> add{0}; parallelFor((int)ids.size() / 64 + 1, [&](int b) { for (int q = b * 64; q < std::min((int)ids.size(), b * 64 + 64); q++) { int i = ids[q]; if (has[i]) continue; auto& t = T[i]; std::vector<const Pose*> ps; std::vector<Vector2d> x; std::vector<Obs> os;
        for (auto& o : t.obs) if (P[o.cam].ok) { ps.push_back(&P[o.cam]); x.push_back(nz(o)); os.push_back(o); } if (ps.size() < 2) continue; Vector3d X; if (!triangulate(ps, x, X)) continue;
        t.X = X; bool ok = true; for (auto& o : os) ok &= err(o, X) < thr; if (!ok || maxAngle(t) < 2) continue; has[i] = 1; add++; } }); return add; }
};
struct UF { std::vector<int> p; UF(int n) : p(n) { std::iota(p.begin(), p.end(), 0); } int f(int x) { while (p[x] != x) x = p[x] = p[p[x]]; return x; } void u(int a, int b) { p[f(a)] = f(b); } };
}  // namespace

SfmResult runSfm(const std::vector<FeatureSet>& F, int iw, int ih, const SfmOptions& opt, Progress& pg) {
  int n = (int)F.size(); if (n < 6) throw ScanError("At least 6 photos are needed (30 or more is best)."); std::atomic<int> done{0};
  size_t tot = 0; for (auto& f : F) tot += f.kp.size(); if (tot / n < 120) throw ScanError("The photos have too little visible detail. Try better light, a textured surface under the object, or get closer.");
  pg(0, "Comparing photos");
  // Quick look at every pair with the largest features, then a full match on the promising ones.
  std::vector<std::pair<int, int>> all; for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++) all.push_back({i, j}); std::vector<int> sc(all.size());
  parallelFor((int)all.size(), [&](int k) { pg.check(); sc[k] = (int)matchFeatures(F[all[k].first], F[all[k].second], 500, .8f).size(); });
  std::vector<std::vector<std::pair<int, int>>> nb(n); for (size_t k = 0; k < all.size(); k++) { nb[all[k].first].push_back({sc[k], (int)k}); nb[all[k].second].push_back({sc[k], (int)k}); }
  std::set<int> sel; for (int i = 0; i < n; i++) { std::sort(nb[i].rbegin(), nb[i].rend()); for (int k = 0; k < std::min(10, (int)nb[i].size()); k++) if (nb[i][k].first >= 6 || k < 3) sel.insert(nb[i][k].second); }
  if (opt.ordered) for (size_t k = 0; k < all.size(); k++) if (all[k].second - all[k].first <= 3) sel.insert((int)k);
  std::vector<int> pk(sel.begin(), sel.end()); struct Pair { int a, b; std::vector<Match> m; Matrix3d E; }; std::vector<Pair> pr(pk.size());
  Intrinsics K; K.f = opt.focalPrior; K.cx = iw * .5 - .5; K.cy = ih * .5 - .5; K.k1 = opt.k1; K.k2 = opt.k2;
  double L = std::max(iw, ih); if (K.f <= 0) K.f = .8 * L; double pxScale = L / 1600; done = 0;
  std::vector<std::vector<Vector2d>> N(n); parallelFor(n, [&](int i) { for (auto& k : F[i].kp) N[i].push_back(K.normalize({k.x, k.y})); });
  parallelFor((int)pk.size(), [&](int k) { pg.check(); auto [i, j] = all[pk[k]]; auto m = matchFeatures(F[i], F[j], 1 << 30, .8f); Pair p{i, j, {}, Matrix3d::Zero()};
    if (m.size() >= 20) { std::vector<Vector2d> a, b; for (auto& q : m) { a.push_back(N[i][q.a]); b.push_back(N[j][q.b]); } auto r = ransacE(a, b, 3.0 * pxScale / K.f, 400, 17 + k);
      if (r.inliers.size() >= 16) { p.E = r.E; std::set<int> ua, ub; for (int q : r.inliers) if (ua.insert(m[q].a).second && ub.insert(m[q].b).second) p.m.push_back(m[q]); } }
    pr[k] = std::move(p); int d = ++done; if (d % 16 == 0 && pg.report) pg.report(.05f + .6f * d / pk.size(), "Comparing photos"); });
  pr.erase(std::remove_if(pr.begin(), pr.end(), [](auto& p) { return p.m.empty(); }), pr.end()); if (pr.empty()) throw ScanError("The photos don't overlap enough. Move the phone in smaller steps.");
  // Chain pair matches into tracks.
  std::vector<int> off(n + 1, 0); for (int i = 0; i < n; i++) off[i + 1] = off[i] + (int)F[i].kp.size(); UF uf(off[n]); for (auto& p : pr) for (auto& m : p.m) uf.u(off[p.a] + m.a, off[p.b] + m.b);
  std::map<int, std::vector<Obs>> g; { std::vector<int> cnt(off[n], 0); for (int i = 0; i < off[n]; i++) cnt[uf.f(i)]++; for (int c = 0; c < n; c++) for (int k = off[c]; k < off[c + 1]; k++) if (cnt[uf.f(k)] >= 2) g[uf.f(k)].push_back({c, k - off[c]}); }
  SfmResult R; Solver bestS(F, opt, pg, K); int bestReg = 0;
  std::vector<Point3> tracks; for (auto& t : g) { std::map<int, int> per; for (auto& o : t.second) per[o.cam]++; Point3 p; p.X.setZero(); for (auto& o : t.second) if (per[o.cam] == 1) p.obs.push_back(o); if (p.obs.size() >= 2 && per.size() * 2 > t.second.size()) tracks.push_back(p); }
  // Candidate starting pairs: many matches seen from clearly different directions.
  struct Seed { double s; int k; }; std::vector<Seed> seeds(pr.size()); parallelFor((int)pr.size(), [&](int k) { auto& p = pr[k]; std::vector<Vector2d> a, b; std::vector<int> id; for (auto& m : p.m) { id.push_back((int)a.size()); a.push_back(N[p.a][m.a]); b.push_back(N[p.b][m.b]); }
    Pose q = poseFromE(p.E, a, b, id), I; std::vector<double> an; for (size_t i = 0; i < a.size(); i += 1 + a.size() / 200) { Vector3d X; if (triangulate({&I, &q}, {a[i], b[i]}, X)) an.push_back(std::acos(std::clamp(X.normalized().dot((X - q.center()).normalized()), -1., 1.)) * 57.3); }
    double s = 0; if (an.size() > 10) { std::nth_element(an.begin(), an.begin() + an.size() / 2, an.end()); double m = an[an.size() / 2]; s = a.size() * std::min(1., m / 12) * (m < 4 ? .05 : 1); } seeds[k] = {s, k}; });
  std::sort(seeds.begin(), seeds.end(), [](auto& a, auto& b) { return a.s > b.s; });
  for (int att = 0; att < std::min(4, (int)seeds.size()) && bestReg < .7 * n; att++) {
    Solver S(F, opt, pg, K); S.T = tracks; S.has.assign(S.T.size(), 0); S.camTracks.resize(n); for (int i = 0; i < (int)S.T.size(); i++) for (auto& o : S.T[i].obs) S.camTracks[o.cam].push_back({i, o.feat});
    auto& p = pr[seeds[att].k]; std::vector<Vector2d> a, b; std::vector<int> id; for (auto& m : p.m) { id.push_back((int)a.size()); a.push_back(N[p.a][m.a]); b.push_back(N[p.b][m.b]); }
    S.P[p.a] = Pose(); S.P[p.a].ok = true; S.P[p.b] = poseFromE(p.E, a, b, id); double thr = 4 * pxScale; if (S.grow(p.a, thr) < 30) continue; S.bundle(0, 15); S.filter(thr); S.grow(p.a, thr);
    int reg = 2, lastG = 2; std::set<int> failed;
    while (reg < n) { pg(.7f + .25f * reg / n, "Working out camera positions"); int bc = -1, bv = 0;
      std::vector<int> vis(n, 0); for (int c = 0; c < n; c++) if (!S.P[c].ok && !failed.count(c)) { for (auto& t : S.camTracks[c]) vis[c] += S.has[t.first]; if (vis[c] > bv) { bv = vis[c]; bc = c; } }
      if (bc < 0 || bv < 15) { if (failed.empty() || lastG == reg) break; S.bundle(reg >= 5 ? 3 : 0, 10); S.filter(thr); S.grow(-1, thr); lastG = reg; failed.clear(); continue; }
      std::vector<Vector3d> X; std::vector<Vector2d> x; for (auto& t : S.camTracks[bc]) if (S.has[t.first]) { X.push_back(S.T[t.first].X); x.push_back(S.nz({bc, t.second})); }
      std::vector<int> inl; Pose q = ransacPnP(X, x, thr / S.K.f, 2000, 5 + bc, inl); if (!q.ok || inl.size() < 12 || inl.size() < .25 * X.size()) { failed.insert(bc); continue; }
      S.P[bc] = q; reg++; std::vector<char> fr(n, 0); fr[bc] = 1; std::vector<char> hs = S.has; S.bundle(0, 8, &fr); S.grow(bc, thr);
      if (reg <= 8 || reg >= lastG * 1.12) { S.bundle(reg >= 5 ? 3 : 0, 10); S.filter(thr); S.grow(-1, thr); lastG = reg; } }
    if (reg > bestReg) { bestReg = reg; bestS.K = S.K; bestS.P = S.P; bestS.T = S.T; bestS.has = S.has; bestS.camTracks = S.camTracks; } }
  if (bestReg < std::max(5, n / 4)) throw ScanError("Couldn't line the photos up. Move in smaller steps around the object, and keep it still.");
  pg(.95f, "Calibrating the lens from the photos"); auto& S = bestS; double thr = 2.5 * pxScale; for (int i = 0; i < 3; i++) { R.rms = S.bundle(bestReg >= 12 ? 5 : 3, 20); S.filter(std::max(1.2 * pxScale, std::min(thr, 4 * R.rms))); S.grow(-1, thr); } R.rms = S.bundle(bestReg >= 12 ? 5 : 3, 20);
  if (!(S.K.f > .3 * L && S.K.f < 6 * L)) throw ScanError("The camera solve came out wrong. Take photos from more angles.");
  R.K = S.K; R.poses = S.P; R.registered = bestReg; R.lensRefined = bestReg >= 12; for (size_t i = 0; i < S.T.size(); i++) if (S.has[i]) { Point3 q; q.X = S.T[i].X; for (auto& o : S.T[i].obs) if (S.P[o.cam].ok) q.obs.push_back(o); if (q.obs.size() >= 2) R.pts.push_back(q); }
  return R;
}
}  // namespace ts
