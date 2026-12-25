#include "common.h"
namespace ts {
ImageF toGray(const ImageRGB& im) {
  ImageF g(im.w, im.h);
  for (size_t i = 0; i < g.d.size(); i++) g.d[i] = (0.299f * im.d[3 * i] + 0.587f * im.d[3 * i + 1] + 0.114f * im.d[3 * i + 2]) / 255.f;
  return g;
}
ImageF blur(const ImageF& im, float s) {
  int r = std::max(1, (int)std::ceil(s * 3)); std::vector<float> k(r + 1); float sum = 0;
  for (int i = 0; i <= r; i++) { k[i] = std::exp(-0.5f * i * i / (s * s)); sum += i ? 2 * k[i] : k[i]; }
  for (auto& v : k) v /= sum;
  int w = im.w, h = im.h; ImageF a(w, h), o(w, h); std::vector<float> pad(w + 2 * r);
  for (int y = 0; y < h; y++) {
    const float* s0 = im.row(y); float* d = a.row(y);
    for (int i = 0; i < r; i++) { pad[i] = s0[0]; pad[w + r + i] = s0[w - 1]; }
    std::copy(s0, s0 + w, pad.begin() + r); const float* p = pad.data() + r;
    for (int x = 0; x < w; x++) d[x] = k[0] * p[x];
    for (int i = 1; i <= r; i++) { float c = k[i]; for (int x = 0; x < w; x++) d[x] += c * (p[x - i] + p[x + i]); }
  }
  for (int y = 0; y < h; y++) {
    float* d = o.row(y); const float* c0 = a.row(y); for (int x = 0; x < w; x++) d[x] = k[0] * c0[x];
    for (int i = 1; i <= r; i++) { const float *u = a.row(std::max(0, y - i)), *v = a.row(std::min(h - 1, y + i)); float c = k[i];
      for (int x = 0; x < w; x++) d[x] += c * (u[x] + v[x]); }
  }
  return o;
}
ImageF halve(const ImageF& im) {  // 2x2 mean
  ImageF o(im.w / 2, im.h / 2);
  for (int y = 0; y < o.h; y++) { const float *a = im.row(2 * y), *b = im.row(2 * y + 1); float* d = o.row(y);
    for (int x = 0; x < o.w; x++) d[x] = 0.25f * (a[2 * x] + a[2 * x + 1] + b[2 * x] + b[2 * x + 1]); }
  return o;
}
ImageRGB resizeArea(const ImageRGB& im, int L) {
  int m = std::max(im.w, im.h); if (m <= L) return im;
  double s = (double)m / L; ImageRGB o; o.w = (int)std::lround(im.w / s); o.h = (int)std::lround(im.h / s); o.d.resize((size_t)o.w * o.h * 3);
  double sx = (double)im.w / o.w, sy = (double)im.h / o.h;
  std::vector<float> acc((size_t)o.w * 3), line((size_t)o.w * 3);
  for (int y = 0; y < o.h; y++) {
    double y0 = y * sy, y1 = (y + 1) * sy; std::fill(acc.begin(), acc.end(), 0.f);
    for (int v = (int)y0; v < std::min<double>(im.h, std::ceil(y1)); v++) {
      float wy = (float)(std::min<double>(v + 1, y1) - std::max<double>(v, y0)); if (wy <= 0) continue;
      const uint8_t* s0 = im.d.data() + (size_t)v * im.w * 3;
      for (int x = 0; x < o.w; x++) { double x0 = x * sx, x1 = (x + 1) * sx;
        for (int u = (int)x0; u < std::min<double>(im.w, std::ceil(x1)); u++) {
          float wx = (float)(std::min<double>(u + 1, x1) - std::max<double>(u, x0)) * wy;
          for (int c = 0; c < 3; c++) acc[3 * x + c] += wx * s0[3 * u + c]; } }
    }
    for (int i = 0; i < o.w * 3; i++) o.d[(size_t)y * o.w * 3 + i] = (uint8_t)std::clamp(acc[i] / (float)(sx * sy) + 0.5f, 0.f, 255.f);
  }
  return o;
}
}  // namespace ts
