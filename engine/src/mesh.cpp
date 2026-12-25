// Turns depth maps into one surface (sparse signed-distance volume + surface nets), then cleans, closes and exports it.
#include "mesh.h"
#include <array>
#include <map>
#include <mutex>
#include <numeric>
#include <unordered_map>
#include <unordered_set>
namespace ts {
namespace {
const int BS = 8; inline int64_t key(int x, int y, int z) { return ((int64_t)(x + (1 << 20)) << 42) | ((int64_t)(y + (1 << 20)) << 21) | (int64_t)(z + (1 << 20)); }
struct Block { int x, y, z; float s[512], w[512], c[512][3]; };
inline int fl(int a) { return a >= 0 ? a / BS : -((-a + BS - 1) / BS); }
}  // namespace

Mesh fuse(const DenseResult& R, const Roi& roi, float vox, Progress& pg) {
  pg(0, "Building the surface"); float tr = 4 * vox; Vector3f org = roi.c.cast<float>(); std::unordered_set<int64_t> set; std::mutex mu;
  parallelFor((int)R.views.size(), [&](int i) { auto& V = R.views[i]; auto& D = R.maps[i]; if (!V.ok || D.z.empty()) return; Matrix3f Ki = V.K.inverse(); std::unordered_set<int64_t> loc; int64_t last = -1;
    for (int y = 0; y < D.h; y++) for (int x = 0; x < D.w; x++) { float z = D.z[(size_t)y * D.w + x]; if (z <= 0) continue; Vector3f ray = Ki * Vector3f((float)x, (float)y, 1), dir = ray.normalized();
        for (int k = -1; k <= 1; k++) { Vector3f p = (V.R.transpose() * (ray * z + dir * tr * k - V.t) - org) / (vox * BS); int64_t q = key((int)std::floor(p[0]), (int)std::floor(p[1]), (int)std::floor(p[2])); if (q != last) loc.insert(last = q); } }
    std::lock_guard<std::mutex> l(mu); set.insert(loc.begin(), loc.end()); });
  std::unordered_set<int64_t> grown; auto dec = [](int64_t k, int& x, int& y, int& z) { x = (int)(k >> 42) - (1 << 20); y = (int)((k >> 21) & 0x1fffff) - (1 << 20); z = (int)(k & 0x1fffff) - (1 << 20); };
  for (int64_t k : set) { int x, y, z; dec(k, x, y, z); for (int a = 0; a <= 1; a++) for (int b = 0; b <= 1; b++) for (int c = 0; c <= 1; c++) grown.insert(key(x - a, y - b, z - c)); }
  if (grown.size() > 260000) throw ScanError("This scan is too large for the chosen detail level. Pick a lower detail level.");
  std::vector<int64_t> ks(grown.begin(), grown.end()); std::sort(ks.begin(), ks.end()); std::vector<Block> B(ks.size()); std::unordered_map<int64_t, int> idx; for (size_t i = 0; i < ks.size(); i++) { idx[ks[i]] = (int)i; dec(ks[i], B[i].x, B[i].y, B[i].z); }
  std::atomic<int> done{0};
  parallelFor((int)B.size(), [&](int bi) { Block& b = B[bi]; std::fill(b.s, b.s + 512, 0.f); std::fill(b.w, b.w + 512, 0.f); std::fill(&b.c[0][0], &b.c[0][0] + 1536, 0.f); if ((bi & 255) == 0) pg.check();
    Vector3f bc = org + vox * (Vector3f((float)b.x, (float)b.y, (float)b.z) * BS + Vector3f::Constant(3.5f)); float br = vox * 7;
    for (size_t i = 0; i < R.views.size(); i++) { auto& V = R.views[i]; auto& D = R.maps[i]; if (!V.ok || D.z.empty()) continue; Vector3f cc = V.R * bc + V.t; if (cc[2] < br) continue; float u0 = V.K(0, 0) * cc[0] / cc[2] + V.K(0, 2), v0 = V.K(1, 1) * cc[1] / cc[2] + V.K(1, 2), m = V.K(0, 0) * br / (cc[2] - br); if (u0 < -m || v0 < -m || u0 > D.w + m || v0 > D.h + m) continue;
      for (int k = 0; k < 512; k++) { Vector3f p = org + vox * Vector3f((float)(b.x * BS + (k & 7)), (float)(b.y * BS + ((k >> 3) & 7)), (float)(b.z * BS + (k >> 6))), q = V.R * p + V.t; float iz = 1 / q[2], u = V.K(0, 0) * q[0] * iz + V.K(0, 2), v = V.K(1, 1) * q[1] * iz + V.K(1, 2); int a = (int)(u + .5f), e = (int)(v + .5f); if (!(q[2] > 0 && u >= 0 && v >= 0 && a < D.w && e < D.h)) continue; size_t id = (size_t)e * D.w + a; float z = D.z[id]; if (z <= 0) continue;
        Vector3f ray((a - V.K(0, 2)) / V.K(0, 0), (e - V.K(1, 2)) / V.K(1, 1), 1), n = D.normal(id); float ca = -n.dot(ray) / ray.norm(); if (ca < .2f) continue; float sd = n.dot(q - ray * z);  // distance to the local surface patch
        float along = (z - q[2]) * ray.norm(); if (std::abs(along) > 2.5f * tr || sd < -tr) continue; sd = std::min(sd, tr); float w = ca * ca * std::max(.05f, 1 - D.costAt(id)) * (sd < -.5f * tr ? .3f : 1); b.s[k] += w * sd; b.w[k] += w; const uint8_t* c = &V.rgb.d[id * 3]; float wc = w * ca; for (int h = 0; h < 3; h++) b.c[k][h] += w * c[h]; (void)wc; } }
    int d = ++done; if ((d & 1023) == 0 && pg.report) pg.report(.1f + .7f * d / B.size(), "Building the surface"); });
  // Surface nets: one vertex per cell the surface passes through, joined across sign changes.
  std::vector<std::array<int, 512>> vid(B.size()); std::vector<std::array<int, 8>> nbr(B.size());
  parallelFor((int)B.size(), [&](int i) { for (int k = 0; k < 8; k++) { auto it = idx.find(key(B[i].x + (k & 1), B[i].y + ((k >> 1) & 1), B[i].z + (k >> 2))); nbr[i][k] = it == idx.end() ? -1 : it->second; } });
  auto get = [&](int bi, int x, int y, int z, float& s, float& w) -> const float* { int nb = nbr[bi][(x >> 3) | ((y >> 3) << 1) | ((z >> 3) << 2)]; if (nb < 0) { w = 0; return nullptr; } int k = (x & 7) | ((y & 7) << 3) | ((z & 7) << 6); w = B[nb].w[k]; s = w > 0 ? B[nb].s[k] / w : 0; return B[nb].c[k]; };
  Mesh M; const float mw = .25f;
  for (size_t bi = 0; bi < B.size(); bi++) for (int k = 0; k < 512; k++) { vid[bi][k] = -1; int x = k & 7, y = (k >> 3) & 7, z = k >> 6; float s[8], w[8]; const float* c[8]; int mask = 0; bool ok = true; for (int q = 0; q < 8 && ok; q++) { c[q] = get((int)bi, x + (q & 1), y + ((q >> 1) & 1), z + (q >> 2), s[q], w[q]); ok = w[q] > mw; if (s[q] < 0) mask |= 1 << q; } if (!ok || mask == 0 || mask == 255) continue;
      Vector3f p(0, 0, 0); float col[3] = {0, 0, 0}, cw = 0; int cnt = 0; for (int a = 0; a < 8; a++) for (int d = 0; d < 3; d++) { int b = a | (1 << d); if (b == a || ((mask >> a) & 1) == ((mask >> b) & 1)) continue; float t = s[a] / (s[a] - s[b]); Vector3f e((float)(a & 1), (float)((a >> 1) & 1), (float)(a >> 2)); e[d] = t; p += e; cnt++; int near = t < .5f ? a : b; for (int h = 0; h < 3; h++) col[h] += c[near][h]; cw += w[near]; }
      p /= (float)cnt; vid[bi][k] = (int)M.v.size(); { float a = 0; for (float e : w) a += e; M.q.push_back((uint8_t)std::clamp(a / 8 * 42, 1.f, 255.f)); } M.v.push_back(org + vox * (Vector3f((float)(B[bi].x * BS + x), (float)(B[bi].y * BS + y), (float)(B[bi].z * BS + z)) + p)); M.c.push_back({(uint8_t)std::min(255.f, col[0] / cw + .5f), (uint8_t)std::min(255.f, col[1] / cw + .5f), (uint8_t)std::min(255.f, col[2] / cw + .5f)}); }
  auto cell = [&](int X, int Y, int Z) { auto it = idx.find(key(fl(X), fl(Y), fl(Z))); return it == idx.end() ? -1 : vid[it->second][(X & 7) | ((Y & 7) << 3) | ((Z & 7) << 6)]; };
  for (size_t bi = 0; bi < B.size(); bi++) for (int k = 0; k < 512; k++) { int x = k & 7, y = (k >> 3) & 7, z = k >> 6; float s0, w0; get((int)bi, x, y, z, s0, w0); if (w0 <= mw) continue; int X = B[bi].x * BS + x, Y = B[bi].y * BS + y, Z = B[bi].z * BS + z;
      for (int d = 0; d < 3; d++) { float s1, w1; get((int)bi, x + (d == 0), y + (d == 1), z + (d == 2), s1, w1); if (w1 <= mw || (s0 < 0) == (s1 < 0)) continue; int u = (d + 1) % 3, v = (d + 2) % 3; int q[4]; bool ok = true; const int ou[4] = {-1, 0, 0, -1}, ov[4] = {-1, -1, 0, 0}; for (int e = 0; e < 4 && ok; e++) { int o[3] = {X, Y, Z}; o[u] += ou[e]; o[v] += ov[e]; q[e] = cell(o[0], o[1], o[2]); ok = q[e] >= 0; } if (!ok) continue; if (s0 > 0) std::swap(q[1], q[3]);
        if ((M.v[q[0]] - M.v[q[2]]).squaredNorm() <= (M.v[q[1]] - M.v[q[3]]).squaredNorm()) { M.f.push_back({q[0], q[1], q[2]}); M.f.push_back({q[0], q[2], q[3]}); } else { M.f.push_back({q[0], q[1], q[3]}); M.f.push_back({q[1], q[2], q[3]}); } } }
  keepPieces(M, false); if (M.f.size() < 100) throw ScanError("The surface came out empty. Try more light and more overlap between photos."); computeNormals(M); pg(1, "Building the surface"); return M;
}

void computeNormals(Mesh& m) { m.n.assign(m.v.size(), Vector3f::Zero()); for (auto& f : m.f) { Vector3f n = (m.v[f[1]] - m.v[f[0]]).cross(m.v[f[2]] - m.v[f[0]]); for (int k : f) m.n[k] += n; } for (auto& n : m.n) { float l = n.norm(); if (l > 0) n /= l; else n = Vector3f(0, 0, 1); } }
void compact(Mesh& m) { std::vector<int> id(m.v.size(), -1); Mesh o; bool nn = m.n.size() == m.v.size(); for (auto& f : m.f) { for (int& k : f) { if (id[k] < 0) { id[k] = (int)o.v.size(); o.v.push_back(m.v[k]); o.c.push_back(m.c[k]); o.q.push_back(m.q[k]); if (nn) o.n.push_back(m.n[k]); } k = id[k]; } } o.f = std::move(m.f); m = std::move(o); }
void keepPieces(Mesh& m, bool big) { std::vector<int> p(m.v.size()); std::iota(p.begin(), p.end(), 0); std::function<int(int)> fnd = [&](int x) { while (p[x] != x) x = p[x] = p[p[x]]; return x; }; for (auto& f : m.f) { p[fnd(f[0])] = fnd(f[1]); p[fnd(f[1])] = fnd(f[2]); }
  std::unordered_map<int, int> c; for (auto& f : m.f) c[fnd(f[0])]++; int mx = 0, mi = -1; for (auto& k : c) if (k.second > mx) { mx = k.second; mi = k.first; } std::vector<std::array<int, 3>> o; for (auto& f : m.f) { int r = fnd(f[0]); if (big ? r == mi : c[r] >= std::max(50, mx / 200)) o.push_back(f); } m.f = std::move(o); compact(m); }

Plane findTable(const Mesh& m, const std::vector<Vector3d>& cams, const Roi& roi, float tol) {
  Plane P; int n = (int)m.v.size(); if (n < 500) return P; std::mt19937 g(3); int st = std::max(1, n / 6000), best = 0; Vector3f cc(0, 0, 0); for (auto& c : cams) cc += c.cast<float>(); cc /= (float)cams.size(); int tot = 0; for (int i = 0; i < n; i += st) tot++;
  for (int it = 0; it < 1500; it++) { int a = g() % n; Vector3f N = m.n[a]; int b = g() % n, c = g() % n; Vector3f q = (m.v[b] - m.v[a]).cross(m.v[c] - m.v[a]); if (q.norm() < 1e-9f * roi.r * roi.r) continue; q.normalize(); if (q.dot(N) < 0) q = -q; if (q.dot(N) < .95f) continue; float d = q.dot(m.v[a]); if (q.dot(cc) - d < .15f * (float)roi.r) continue; int k = 0; for (int i = 0; i < n; i += st) if (std::abs(q.dot(m.v[i]) - d) < tol && m.n[i].dot(q) > .8f) k++; if (k > best) { best = k; P.n = q; P.d = d; } }
  if (best < .12 * tot) return P; for (int it = 0; it < 4; it++) { Vector3d c(0, 0, 0); Matrix3d C = Matrix3d::Zero(); int k = 0; float tt = tol / (1 + it); for (int i = 0; i < n; i++) if (std::abs(P.n.dot(m.v[i]) - P.d) < tt && m.n[i].dot(P.n) > .9f) { c += m.v[i].cast<double>(); k++; } if (k < 50) break; c /= k; for (int i = 0; i < n; i++) if (std::abs(P.n.dot(m.v[i]) - P.d) < tt && m.n[i].dot(P.n) > .9f) { Vector3d q = m.v[i].cast<double>() - c; C += q * q.transpose(); } Eigen::SelfAdjointEigenSolver<Matrix3d> e(C); Vector3f N = e.eigenvectors().col(0).cast<float>(); if (N.dot(P.n) < 0) N = -N; P.n = N; P.d = (float)N.cast<double>().dot(c); }
  int below = 0; for (int i = 0; i < n; i += st) if (P.n.dot(m.v[i]) < P.d - 3 * tol) below++; P.ok = below < .1 * tot; return P;  // a real table has almost nothing under it
}

template <class F> static void clipBy(Mesh& m, F val) { std::vector<float> s(m.v.size()); for (size_t i = 0; i < s.size(); i++) s[i] = val(m.v[i]); std::map<std::pair<int, int>, int> cut; std::vector<std::array<int, 3>> o;
  auto edge = [&](int a, int b) { auto k = std::minmax(a, b); auto it = cut.find(k); if (it != cut.end()) return it->second; float t = std::clamp(s[k.first] / (s[k.first] - s[k.second]), .001f, .999f); int id = (int)m.v.size(); Vector3f p = m.v[k.first] + t * (m.v[k.second] - m.v[k.first]); m.v.push_back(p); auto c1 = m.c[k.first], c2 = m.c[k.second]; m.c.push_back({(uint8_t)(c1[0] + t * (c2[0] - c1[0])), (uint8_t)(c1[1] + t * (c2[1] - c1[1])), (uint8_t)(c1[2] + t * (c2[2] - c1[2]))}); m.q.push_back(std::min(m.q[k.first], m.q[k.second])); return cut[k] = id; };
  for (auto f : m.f) { int in = (s[f[0]] >= 0) + (s[f[1]] >= 0) + (s[f[2]] >= 0); if (in == 3) o.push_back(f); else if (in == 1) { while (s[f[0]] < 0) std::rotate(f.begin(), f.begin() + 1, f.end()); int a = edge(f[0], f[1]), b = edge(f[0], f[2]); o.push_back({f[0], a, b}); } else if (in == 2) { while (s[f[0]] >= 0) std::rotate(f.begin(), f.begin() + 1, f.end()); int a = edge(f[0], f[1]), b = edge(f[0], f[2]); o.push_back({a, f[1], f[2]}); o.push_back({a, f[2], b}); } }
  m.f = std::move(o); m.n.clear(); compact(m); computeNormals(m); }
void clipPlane(Mesh& m, const Vector3f& n, float d) { clipBy(m, [&](const Vector3f& p) { return n.dot(p) - d; }); }
void clipSphere(Mesh& m, const Vector3f& c, float r) { clipBy(m, [&](const Vector3f& p) { return r - (p - c).norm(); }); }

static int closePass(Mesh& m, const Plane* base, float tol) {
  std::map<std::pair<int, int>, int> e; for (auto& f : m.f) for (int k = 0; k < 3; k++) e[{f[k], f[(k + 1) % 3]}]++; std::unordered_map<int, std::vector<int>> nx; for (auto& q : e) if (!e.count({q.first.second, q.first.first})) nx[q.first.second].push_back(q.first.first);  // walk opposite to the faces
  int closed = 0; std::vector<int> starts; for (auto& q : nx) starts.push_back(q.first); std::sort(starts.begin(), starts.end());
  for (int s0 : starts) while (!nx[s0].empty()) { std::vector<int> lp; std::unordered_map<int, int> at; int c = s0; while (true) { auto& o = nx[c]; if (o.empty()) { lp.clear(); break; } int d = o.back(); o.pop_back(); at[c] = (int)lp.size(); lp.push_back(c); c = d; auto it = at.find(c); if (it != at.end()) { for (int i = 0; i < it->second; i++) if (i + 1 <= it->second) nx[lp[i]].push_back(i + 1 < (int)lp.size() ? lp[i + 1] : c); lp.erase(lp.begin(), lp.begin() + it->second); break; } }
      if (lp.size() < 3) continue; bool floor = false; Vector3f ce(0, 0, 0); for (int v : lp) ce += m.v[v]; ce /= (float)lp.size();
      if (base && base->ok) { size_t low = 0; for (int v : lp) low += std::abs(base->n.dot(m.v[v]) - base->d) < tol; if (low * 2 > lp.size()) { floor = true; int b0 = (int)m.v.size(), L = (int)lp.size(); for (int v : lp) { Vector3f p = m.v[v] - base->n * (base->n.dot(m.v[v]) - base->d); auto c1 = m.c[v]; m.v.push_back(p); m.c.push_back(c1); m.q.push_back(m.q[v]); } for (int i = 0; i < L; i++) { int j = (i + 1) % L; m.f.push_back({lp[i], lp[j], b0 + j}); m.f.push_back({lp[i], b0 + j, b0 + i}); lp[i] = lp[i]; } for (int i = 0; i < L; i++) lp[i] = b0 + i; } }
      if (!floor && lp.size() > 12) for (int v : lp) m.q[v] = 0;  // a sizeable hole that was filled in, not measured
      // Flat-ish loop: cut ears in its best plane, so concave outlines close properly.
      Vector3f N(0, 0, 0); for (size_t i = 0; i < lp.size(); i++) N += (m.v[lp[i]] - ce).cross(m.v[lp[(i + 1) % lp.size()]] - ce); if (N.norm() < 1e-20f) N = Vector3f(0, 0, 1); N.normalize(); Vector3f U = N.unitOrthogonal(), V = N.cross(U); int L = (int)lp.size(); std::vector<Vector2f> p(L); for (int i = 0; i < L; i++) p[i] = Vector2f(U.dot(m.v[lp[i]] - ce), V.dot(m.v[lp[i]] - ce));
      std::vector<int> pv(L), nt(L); for (int i = 0; i < L; i++) { pv[i] = (i + L - 1) % L; nt[i] = (i + 1) % L; } auto cr = [&](int a, int b, int c) { Vector2f x = p[b] - p[a], y = p[c] - p[a]; return x[0] * y[1] - x[1] * y[0]; }; std::vector<char> dead(L, 0); int left = L, cur = 0, miss = 0;
      while (left > 3) { int a = pv[cur], b = nt[cur]; float ar = cr(a, cur, b); bool ear = ar > 0; if (ear) for (int q = nt[b]; q != a; q = nt[q]) if (cr(a, cur, q) > 0 && cr(cur, b, q) > 0 && cr(b, a, q) > 0) { ear = false; break; }
        if (ear || miss > left) { m.f.push_back({lp[a], lp[cur], lp[b]}); nt[a] = b; pv[b] = a; left--; miss = 0; cur = nt[b]; } else { cur = b; miss++; } }
      m.f.push_back({lp[pv[cur]], lp[cur], lp[nt[cur]]}); closed++; }
  return closed;
}
// Drops faces around edges shared by more than two faces (or joined the wrong way round); the gaps are then closed like any hole.
static int dropTangles(Mesh& m) {
  std::unordered_map<int64_t, int> e; auto k = [](int a, int b) { return ((int64_t)a << 32) | (uint32_t)b; }; for (auto& f : m.f) for (int i = 0; i < 3; i++) e[k(f[i], f[(i + 1) % 3])]++;
  std::vector<std::array<int, 3>> o; for (auto& f : m.f) { bool bad = f[0] == f[1] || f[1] == f[2] || f[0] == f[2]; for (int i = 0; i < 3; i++) { bad |= e[k(f[i], f[(i + 1) % 3])] > 1; auto r = e.find(k(f[(i + 1) % 3], f[i])); bad |= r != e.end() && r->second > 1; } if (!bad) o.push_back(f); }
  int n = (int)(m.f.size() - o.size()); m.f = std::move(o); return n;
}
// Where two openings touch at one point, gives each its own copy of that point, so every opening is a simple loop.
static void splitPinches(Mesh& m) {
  std::vector<std::vector<int>> vf(m.v.size()); for (int i = 0; i < (int)m.f.size(); i++) for (int v : m.f[i]) vf[v].push_back(i); size_t n0 = m.v.size();
  for (size_t v = 0; v < n0; v++) { auto& F = vf[v]; if (F.size() < 2) continue; std::vector<int> g(F.size(), -1); int G = 0; for (size_t s = 0; s < F.size(); s++) { if (g[s] >= 0) continue; std::vector<size_t> q{s}; g[s] = G; for (size_t h = 0; h < q.size(); h++) for (size_t t = 0; t < F.size(); t++) if (g[t] < 0) { int sh = 0; for (int a : m.f[F[q[h]]]) for (int b : m.f[F[t]]) sh += a == b && a != (int)v; if (sh) { g[t] = G; q.push_back(t); } } G++; }
    for (int k = 1; k < G; k++) { int id = (int)m.v.size(); m.v.push_back(m.v[v]); m.c.push_back(m.c[v]); m.q.push_back(m.q[v]); for (size_t t = 0; t < F.size(); t++) if (g[t] == k) for (int& a : m.f[F[t]]) if (a == (int)v) a = id; } }
}
int closeHoles(Mesh& m, const Plane* base, float tol) {
  int n = 0; m.n.clear(); for (int i = 0; i < 6; i++) { int t = dropTangles(m); splitPinches(m); int c = closePass(m, base, tol); n += c; if (!c && !t) break; } compact(m); computeNormals(m); return n;
}

void smooth(Mesh& m, int it) { std::vector<std::vector<int>> nb(m.v.size()); std::vector<char> bd(m.v.size(), 0); { std::map<std::pair<int, int>, int> e; for (auto& f : m.f) for (int k = 0; k < 3; k++) { auto p = std::minmax(f[k], f[(k + 1) % 3]); e[p]++; } for (auto& q : e) { nb[q.first.first].push_back(q.first.second); nb[q.first.second].push_back(q.first.first); if (q.second == 1) bd[q.first.first] = bd[q.first.second] = 1; } }
  for (int i = 0; i < it * 2; i++) { float l = i & 1 ? -.52f : .5f; std::vector<Vector3f> o = m.v; for (size_t k = 0; k < o.size(); k++) if (!bd[k] && !nb[k].empty()) { Vector3f a(0, 0, 0); for (int j : nb[k]) a += m.v[j]; o[k] += l * (a / (float)nb[k].size() - m.v[k]); } m.v = std::move(o); } computeNormals(m); }

bool caliperDistance(const Mesh& m, const Vector3f& a, const Vector3f& b, float patch, double& dist, double& ang) {
  auto fit = [&](const Vector3f& p, Vector3d& c, Vector3d& n) { int s = 0; float bd = 1e30f; for (size_t i = 0; i < m.v.size(); i++) { float d = (m.v[i] - p).squaredNorm(); if (d < bd) { bd = d; s = (int)i; } } Vector3f n0(0, 0, 0); for (size_t i = 0; i < m.v.size(); i++) if ((m.v[i] - p).norm() < patch * .5f && m.n[i].dot(m.n[s]) > .5f) n0 += m.n[i]; if (n0.norm() < 1e-9f) n0 = m.n[s]; n0.normalize();
    c.setZero(); int k = 0; std::vector<Vector3d> q; for (size_t i = 0; i < m.v.size(); i++) if ((m.v[i] - p).norm() < patch && m.n[i].dot(n0) > .85f) { q.push_back(m.v[i].cast<double>()); c += q.back(); k++; } if (k < 8) return false; c /= k; Matrix3d C = Matrix3d::Zero(); for (auto& v : q) C += (v - c) * (v - c).transpose(); Eigen::SelfAdjointEigenSolver<Matrix3d> e(C); n = e.eigenvectors().col(0); if (n.dot(n0.cast<double>()) < 0) n = -n; return true; };
  Vector3d ca, na, cb, nb; if (!fit(a, ca, na) || !fit(b, cb, nb)) return false; ang = std::acos(std::clamp(std::abs(na.dot(nb)), 0., 1.)) * 57.29578; Vector3d n = (na.dot(nb) < 0 ? Vector3d(na - nb) : Vector3d(na + nb)).normalized(); dist = std::abs(n.dot(ca - cb)); return true;
}

bool writeMesh(const Mesh& m, const std::string& path, const std::string& fmt, float sc) {
  FILE* f = fopen(path.c_str(), "wb"); if (!f) return false; auto w = [&](const void* p, size_t n) { fwrite(p, 1, n, f); }; uint32_t nv = (uint32_t)m.v.size(), nf = (uint32_t)m.f.size();
  if (fmt == "stl") { char h[80] = "TeleScan binary STL, units: mm"; w(h, 80); w(&nf, 4); std::vector<char> buf((size_t)nf * 50); for (size_t i = 0; i < nf; i++) { float t[12]; Vector3f a = m.v[m.f[i][0]] * sc, b = m.v[m.f[i][1]] * sc, c = m.v[m.f[i][2]] * sc, n = (b - a).cross(c - a); float l = n.norm(); if (l > 0) n /= l; for (int k = 0; k < 3; k++) { t[k] = n[k]; t[3 + k] = a[k]; t[6 + k] = b[k]; t[9 + k] = c[k]; } memcpy(&buf[i * 50], t, 48); buf[i * 50 + 48] = buf[i * 50 + 49] = 0; } w(buf.data(), buf.size()); }
  else if (fmt == "obj") { fprintf(f, "# TeleScan, units: mm\n"); for (size_t i = 0; i < nv; i++) { Vector3f p = m.v[i] * sc; fprintf(f, "v %.4f %.4f %.4f %.3f %.3f %.3f\n", p[0], p[1], p[2], m.c[i][0] / 255., m.c[i][1] / 255., m.c[i][2] / 255.); } for (auto& n : m.n) fprintf(f, "vn %.3f %.3f %.3f\n", n[0], n[1], n[2]); for (auto& t : m.f) fprintf(f, "f %d//%d %d//%d %d//%d\n", t[0] + 1, t[0] + 1, t[1] + 1, t[1] + 1, t[2] + 1, t[2] + 1); }
  else if (fmt == "ply") { fprintf(f, "ply\nformat binary_little_endian 1.0\ncomment TeleScan, units: mm\nelement vertex %u\nproperty float x\nproperty float y\nproperty float z\nproperty float nx\nproperty float ny\nproperty float nz\nproperty uchar red\nproperty uchar green\nproperty uchar blue\nelement face %u\nproperty list uchar int vertex_indices\nend_header\n", nv, nf); for (size_t i = 0; i < nv; i++) { Vector3f p = m.v[i] * sc; w(p.data(), 12); w(m.n[i].data(), 12); w(m.c[i].data(), 3); } for (auto& t : m.f) { uint8_t c = 3; w(&c, 1); w(t.data(), 12); } }
  else if (fmt == "glb") {  // glTF uses metres and Y up
    float s = sc * .001f; std::vector<float> P, N; P.reserve(nv * 3); N.reserve(nv * 3); std::vector<uint8_t> C; C.reserve(nv * 4); float lo[3] = {1e30f, 1e30f, 1e30f}, hi[3] = {-1e30f, -1e30f, -1e30f}; auto lin = [](uint8_t c) { return (uint8_t)std::lround(255 * std::pow(c / 255., 2.2)); };
    for (size_t i = 0; i < nv; i++) { Vector3f a = m.v[i] * s; float p[3] = {a[0], a[2], -a[1]}, n[3] = {m.n[i][0], m.n[i][2], -m.n[i][1]}; for (int k = 0; k < 3; k++) { P.push_back(p[k]); N.push_back(n[k]); lo[k] = std::min(lo[k], p[k]); hi[k] = std::max(hi[k], p[k]); C.push_back(lin(m.c[i][k])); } C.push_back(255); }
    size_t a = nv * 12, b = nv * 4, c = (size_t)nf * 12; char j[2048]; int jl = snprintf(j, sizeof j, "{\"asset\":{\"version\":\"2.0\",\"generator\":\"TeleScan\"},\"scene\":0,\"scenes\":[{\"nodes\":[0]}],\"nodes\":[{\"mesh\":0}],\"meshes\":[{\"primitives\":[{\"attributes\":{\"POSITION\":0,\"NORMAL\":1,\"COLOR_0\":2},\"indices\":3,\"material\":0}]}],\"materials\":[{\"pbrMetallicRoughness\":{\"metallicFactor\":0,\"roughnessFactor\":0.9},\"doubleSided\":true}],\"buffers\":[{\"byteLength\":%zu}],\"bufferViews\":[{\"buffer\":0,\"byteOffset\":0,\"byteLength\":%zu,\"target\":34962},{\"buffer\":0,\"byteOffset\":%zu,\"byteLength\":%zu,\"target\":34962},{\"buffer\":0,\"byteOffset\":%zu,\"byteLength\":%zu,\"target\":34962},{\"buffer\":0,\"byteOffset\":%zu,\"byteLength\":%zu,\"target\":34963}],\"accessors\":[{\"bufferView\":0,\"componentType\":5126,\"count\":%u,\"type\":\"VEC3\",\"min\":[%g,%g,%g],\"max\":[%g,%g,%g]},{\"bufferView\":1,\"componentType\":5126,\"count\":%u,\"type\":\"VEC3\"},{\"bufferView\":2,\"componentType\":5121,\"normalized\":true,\"count\":%u,\"type\":\"VEC4\"},{\"bufferView\":3,\"componentType\":5125,\"count\":%u,\"type\":\"SCALAR\"}]}", 2 * a + b + c, a, a, a, 2 * a, b, 2 * a + b, c, nv, lo[0], lo[1], lo[2], hi[0], hi[1], hi[2], nv, nv, nf * 3);
    std::string js(j, jl); while (js.size() % 4) js += ' '; uint32_t h[3] = {0x46546C67, 2, (uint32_t)(12 + 8 + js.size() + 8 + 2 * a + b + c)}, c1[2] = {(uint32_t)js.size(), 0x4E4F534A}, c2[2] = {(uint32_t)(2 * a + b + c), 0x004E4942}; w(h, 12); w(c1, 8); w(js.data(), js.size()); w(c2, 8); w(P.data(), a); w(N.data(), a); w(C.data(), b); w(m.f.data(), c); }
  else { fclose(f); return false; }
  bool ok = !ferror(f); return fclose(f) == 0 && ok;
}
}  // namespace ts
