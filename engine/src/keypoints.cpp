// Scale-invariant blob features (SIFT, patent expired 2020) found in the object's own natural detail.
#include "keypoints.h"
#if defined(__aarch64__) && defined(__linux__)
#include <arm_neon.h>
#include <sys/auxv.h>
#endif
namespace ts {
static const int S = 3; static const float PI = 3.14159265f;

static bool refine(const std::vector<ImageF>& D, int& s, int& x, int& y, float& ds, float& dx, float& dy, float& val, float thr) {
  for (int it = 0; it < 5; it++) {
    const ImageF &p = D[s - 1], &c = D[s], &n = D[s + 1];
    float v = c.at(x, y);
    Vector3f g(.5f * (c.at(x + 1, y) - c.at(x - 1, y)), .5f * (c.at(x, y + 1) - c.at(x, y - 1)), .5f * (n.at(x, y) - p.at(x, y)));
    float xx = c.at(x + 1, y) + c.at(x - 1, y) - 2 * v, yy = c.at(x, y + 1) + c.at(x, y - 1) - 2 * v, ss = n.at(x, y) + p.at(x, y) - 2 * v;
    float xy = .25f * (c.at(x + 1, y + 1) - c.at(x - 1, y + 1) - c.at(x + 1, y - 1) + c.at(x - 1, y - 1));
    float xs = .25f * (n.at(x + 1, y) - n.at(x - 1, y) - p.at(x + 1, y) + p.at(x - 1, y));
    float ys = .25f * (n.at(x, y + 1) - n.at(x, y - 1) - p.at(x, y + 1) + p.at(x, y - 1));
    Matrix3f H; H << xx, xy, xs, xy, yy, ys, xs, ys, ss;
    Vector3f o = -H.inverse() * g; if (!o.allFinite()) return false;
    if (std::abs(o[0]) < .6f && std::abs(o[1]) < .6f && std::abs(o[2]) < .6f) {
      val = v + .5f * g.dot(o); if (std::abs(val) < thr) return false;
      float tr = xx + yy, det = xx * yy - xy * xy; if (det <= 0 || tr * tr * 10 >= 121 * det) return false;  // reject edges
      dx = o[0]; dy = o[1]; ds = o[2]; return true;
    }
    x += (int)std::lround(std::clamp(o[0], -2.f, 2.f)); y += (int)std::lround(std::clamp(o[1], -2.f, 2.f)); s += (int)std::lround(std::clamp(o[2], -1.f, 1.f));
    if (s < 1 || s > S || x < 6 || y < 6 || x >= c.w - 6 || y >= c.h - 6) return false;
  }
  return false;
}

static void describe(const ImageF& g, float x, float y, float sig, float ang, std::array<uint8_t, 128>& out) {
  float h[128] = {0}; float bw = 3 * sig, ca = std::cos(ang), sa = std::sin(ang);
  int r = (int)std::lround(bw * 1.41421f * 2.5f); int xi = (int)std::lround(x), yi = (int)std::lround(y);
  for (int j = -r; j <= r; j++) { int py = yi + j; if (py < 1 || py >= g.h - 1) continue;
    for (int i = -r; i <= r; i++) { int px = xi + i; if (px < 1 || px >= g.w - 1) continue;
      float ox = px - x, oy = py - y, u = (ca * ox + sa * oy) / bw, v = (-sa * ox + ca * oy) / bw, cb = u + 1.5f, rb = v + 1.5f;
      if (cb <= -1 || cb >= 4 || rb <= -1 || rb >= 4) continue;
      float gx = g.at(px + 1, py) - g.at(px - 1, py), gy = g.at(px, py + 1) - g.at(px, py - 1);
      float m = std::sqrt(gx * gx + gy * gy) * std::exp(-(u * u + v * v) / 8), a = std::atan2(gy, gx) - ang;
      a = a / (2 * PI); a -= std::floor(a); float ob = a * 8;
      int c0 = (int)std::floor(cb), r0 = (int)std::floor(rb), o0 = (int)ob; float fc = cb - c0, fr = rb - r0, fo = ob - o0;
      for (int dr = 0; dr < 2; dr++) { int R = r0 + dr; if (R < 0 || R > 3) continue; float wr = m * (dr ? fr : 1 - fr);
        for (int dc = 0; dc < 2; dc++) { int C = c0 + dc; if (C < 0 || C > 3) continue; float wc = wr * (dc ? fc : 1 - fc); float* p = h + (R * 4 + C) * 8;
          p[o0 & 7] += wc * (1 - fo); p[(o0 + 1) & 7] += wc * fo; } } } }
  float n = 1e-12f; for (float v : h) n += v * v; n = std::sqrt(n);
  float sum = 1e-12f; for (float& v : h) { v = std::min(v / n, .2f); sum += v; }
  for (int i = 0; i < 128; i++) out[i] = (uint8_t)std::min(255.f, 512 * std::sqrt(h[i] / sum) + .5f);  // RootSIFT
}

FeatureSet detect(const ImageF& gray, int maxF) {
  struct Cand { Feature f; int o, s; float x, y, sig; };
  std::vector<Cand> cs; std::vector<std::vector<ImageF>> G;
  float thr = 0.008f / S;  // low, so faint surface detail still counts; the strongest are kept below
  ImageF base = blur(gray, std::sqrt(1.6f * 1.6f - .25f)); float k = std::pow(2.f, 1.f / S);
  for (int o = 0; std::min(base.w, base.h) > 32 && o < 6; o++) {
    std::vector<ImageF> g(S + 3), D(S + 2); g[0] = base;
    for (int i = 1; i < S + 3; i++) { float s0 = 1.6f * std::pow(k, i - 1); g[i] = blur(g[i - 1], s0 * std::sqrt(k * k - 1)); }
    for (int i = 0; i < S + 2; i++) { D[i] = ImageF(base.w, base.h); for (size_t j = 0; j < D[i].d.size(); j++) D[i].d[j] = g[i + 1].d[j] - g[i].d[j]; }
    for (int s = 1; s <= S; s++) for (int y = 6; y < base.h - 6; y++) { const float* r = D[s].row(y);
      for (int x = 6; x < base.w - 6; x++) { float v = r[x]; if (std::abs(v) < .8f * thr) continue;
        if (v > 0 ? (v < r[x - 1] || v < r[x + 1]) : (v > r[x - 1] || v > r[x + 1])) continue;
        bool ok = true;
        for (int ds = -1; ds <= 1 && ok; ds++) for (int dy = -1; dy <= 1 && ok; dy++) { const float* q = D[s + ds].row(y + dy) + x;
          for (int dx = -1; dx <= 1; dx++) if (v > 0 ? q[dx] > v : q[dx] < v) { ok = false; break; } }
        if (!ok) continue;
        int xx = x, yy = y, ss = s; float a, b, c, val; if (!refine(D, ss, xx, yy, a, b, c, val, thr)) continue;
        float sig = 1.6f * std::pow(2.f, (ss + a) / S), m = (float)(1 << o); Cand q; q.o = o; q.s = ss; q.x = xx + b; q.y = yy + c; q.sig = sig;
        q.f = {(q.x + .5f) * m - .5f, (q.y + .5f) * m - .5f, sig * m, 0, std::abs(val)}; cs.push_back(q);
      } }
    base = halve(g[S]);  // blurred to 2*sigma0, so 2x2 averaging adds little
    G.push_back(std::move(g));
  }
  // Keep the strongest per grid cell first, so that detail is spread over the whole photo.
  const int GX = 16, GY = 12; std::vector<std::vector<int>> cell(GX * GY);
  std::sort(cs.begin(), cs.end(), [](auto& a, auto& b) { return a.f.resp > b.f.resp; });
  for (int i = 0; i < (int)cs.size(); i++) cell[std::clamp((int)(cs[i].f.y * GY / gray.h), 0, GY - 1) * GX + std::clamp((int)(cs[i].f.x * GX / gray.w), 0, GX - 1)].push_back(i);
  std::vector<int> keep; for (size_t r = 0; (int)keep.size() < maxF; r++) { bool any = false;
    for (auto& c : cell) if (r < c.size()) { any = true; if ((int)keep.size() < maxF) keep.push_back(c[r]); } if (!any) break; }
  std::sort(keep.begin(), keep.end(), [&](int a, int b) { return cs[a].f.scale > cs[b].f.scale; });
  FeatureSet F;
  for (int id : keep) { auto& c = cs[id]; const ImageF& g = G[c.o][c.s];
    float hist[36] = {0}, sw = 1.5f * c.sig; int r = (int)std::lround(3 * sw), xi = (int)std::lround(c.x), yi = (int)std::lround(c.y);
    for (int j = -r; j <= r; j++) for (int i = -r; i <= r; i++) { int px = xi + i, py = yi + j; if (px < 1 || py < 1 || px >= g.w - 1 || py >= g.h - 1) continue;
      float gx = g.at(px + 1, py) - g.at(px - 1, py), gy = g.at(px, py + 1) - g.at(px, py - 1);
      int b = (int)std::floor((std::atan2(gy, gx) / (2 * PI) + 1) * 36 + .5f) % 36; hist[b] += std::sqrt(gx * gx + gy * gy) * std::exp(-(i * i + j * j) / (2 * sw * sw)); }
    for (int it = 0; it < 4; it++) { float t[36]; for (int i = 0; i < 36; i++) t[i] = (hist[(i + 35) % 36] + hist[i] + hist[(i + 1) % 36]) / 3; std::copy(t, t + 36, hist); }
    float mx = *std::max_element(hist, hist + 36); int cnt = 0;
    for (int i = 0; i < 36 && cnt < 2; i++) { float l = hist[(i + 35) % 36], m = hist[i], n = hist[(i + 1) % 36]; if (m < l || m <= n || m < .8f * mx) continue;
      float ang = (i + .5f * (l - n) / (l - 2 * m + n)) / 36 * 2 * PI; std::array<uint8_t, 128> d; describe(g, c.x, c.y, c.sig, ang, d);
      Feature f = c.f; f.angle = ang; F.kp.push_back(f); F.desc.push_back(d); cnt++; }
  }
  return F;
}

static inline int dot(const uint8_t* a, const uint8_t* b) { int s = 0; for (int i = 0; i < 128; i++) s += (int)a[i] * b[i]; return s; }
#if defined(__aarch64__) && defined(__linux__)
// Most phones since about 2018 have a dot-product instruction that makes this several times faster.
__attribute__((target("arch=armv8.2-a+dotprod"))) static void dotRowFast(const uint8_t* a, const std::array<uint8_t, 128>* b, int n, int* out) {
  uint8x16_t q[8]; for (int k = 0; k < 8; k++) q[k] = vld1q_u8(a + 16 * k);
  for (int j = 0; j < n; j++) { const uint8_t* p = b[j].data(); uint32x4_t s = vdupq_n_u32(0), t = s; for (int k = 0; k < 8; k += 2) { s = vdotq_u32(s, q[k], vld1q_u8(p + 16 * k)); t = vdotq_u32(t, q[k + 1], vld1q_u8(p + 16 * k + 16)); } out[j] = (int)vaddvq_u32(vaddq_u32(s, t)); }
}
static const bool HAS_DOT = (getauxval(AT_HWCAP) & (1UL << 20)) != 0;
#endif
static void dotRow(const uint8_t* a, const std::array<uint8_t, 128>* b, int n, int* out) {
#if defined(__aarch64__) && defined(__linux__)
  if (HAS_DOT) { dotRowFast(a, b, n, out); return; }
#endif
  for (int j = 0; j < n; j++) out[j] = dot(a, b[j].data());
}

std::vector<Match> matchFeatures(const FeatureSet& A, const FeatureSet& B, int limit, float ratio) {
  int n = std::min((int)A.desc.size(), limit), m = std::min((int)B.desc.size(), limit); std::vector<Match> out; if (n < 2 || m < 2) return out;
  std::vector<int> b1(m, 0), bi(m, -1), a1(n, 0), a2(n, 0), ai(n, -1);
  const int BL = 256;  // cache blocking
  for (int j0 = 0; j0 < m; j0 += BL) for (int i = 0; i < n; i++) { int e = std::min(m, j0 + BL), row[BL]; dotRow(A.desc[i].data(), &B.desc[j0], e - j0, row);
    for (int j = j0; j < e; j++) { int s = row[j - j0];
      if (s > a1[i]) { a2[i] = a1[i]; a1[i] = s; ai[i] = j; } else if (s > a2[i]) a2[i] = s;
      if (s > b1[j]) { b1[j] = s; bi[j] = i; } } }
  const float Q = 512.f * 512.f; float r2 = ratio * ratio;
  for (int i = 0; i < n; i++) { if (ai[i] < 0 || bi[ai[i]] != i) continue; float d1 = std::max(0.f, 2 - 2 * a1[i] / Q), d2 = std::max(1e-6f, 2 - 2 * a2[i] / Q);
    if (d1 < r2 * d2 && d1 < .5f) out.push_back({i, ai[i]}); }
  return out;
}
}  // namespace ts
