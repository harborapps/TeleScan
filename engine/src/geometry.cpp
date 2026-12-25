#include "geometry.h"
#include <map>
namespace ts {
// Polynomials in x,y,z up to degree 3, using one fixed monomial order.
static const int EXPO[20][3] = {{3,0,0},{2,1,0},{1,2,0},{0,3,0},{2,0,1},{1,1,1},{0,2,1},{1,0,2},{0,1,2},{0,0,3},
                                {2,0,0},{1,1,0},{0,2,0},{1,0,1},{0,1,1},{0,0,2},{1,0,0},{0,1,0},{0,0,1},{0,0,0}};
struct MulTable { int t[20][20]; MulTable() { for (int i = 0; i < 20; i++) for (int j = 0; j < 20; j++) { t[i][j] = -1;
  for (int k = 0; k < 20; k++) if (EXPO[i][0] + EXPO[j][0] == EXPO[k][0] && EXPO[i][1] + EXPO[j][1] == EXPO[k][1] && EXPO[i][2] + EXPO[j][2] == EXPO[k][2]) t[i][j] = k; } } };
static const MulTable MT;
typedef Eigen::Matrix<double, 1, 20> Poly;
static Poly mul(const Poly& a, const Poly& b, int from) {  // from: first possibly non-zero index in a and b
  Poly r = Poly::Zero(); for (int i = from; i < 20; i++) if (a[i] != 0) for (int j = 16; j < 20; j++) if (b[j] != 0) r[MT.t[i][j]] += a[i] * b[j]; return r; }

std::vector<Matrix3d> fivePoint(const Vector2d* a, const Vector2d* b) {
  Eigen::Matrix<double, 9, 9> Q = Eigen::Matrix<double, 9, 9>::Zero();
  for (int i = 0; i < 5; i++) { double x = a[i].x(), y = a[i].y(), u = b[i].x(), v = b[i].y(); Q.row(i) << u * x, u * y, u, v * x, v * y, v, x, y, 1; }
  Eigen::FullPivHouseholderQR<Eigen::Matrix<double, 9, 5>> qr(Q.topRows<5>().transpose()); Eigen::Matrix<double, 9, 9> q = qr.matrixQ();
  Poly E[3][3]; for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) { E[r][c].setZero(); for (int k = 0; k < 4; k++) E[r][c][16 + k] = q(r * 3 + c, 5 + k); }
  Eigen::Matrix<double, 10, 20> M; Poly EE[3][3];
  for (int r = 0; r < 3; r++) for (int c = r; c < 3; c++) { EE[r][c].setZero(); for (int k = 0; k < 3; k++) EE[r][c] += mul(E[r][k], E[c][k], 16); EE[c][r] = EE[r][c]; }
  Poly tr = EE[0][0] + EE[1][1] + EE[2][2];
  for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) { Poly p = Poly::Zero(); for (int k = 0; k < 3; k++) p += 2 * mul(EE[r][k], E[k][c], 10); M.row(r * 3 + c) = p - mul(tr, E[r][c], 10); }
  auto m2 = [&](int a1, int a2, int b1, int b2) { return Poly(mul(E[1][a1], E[2][a2], 16) - mul(E[1][b1], E[2][b2], 16)); };
  M.row(9) = mul(m2(1, 2, 2, 1), E[0][0], 10) - mul(m2(0, 2, 2, 0), E[0][1], 10) + mul(m2(0, 1, 1, 0), E[0][2], 10);
  Eigen::Matrix<double, 10, 10> B = M.leftCols<10>().partialPivLu().solve(M.rightCols<10>()); std::vector<Matrix3d> out; if (!B.allFinite()) return out;
  Eigen::Matrix<double, 10, 10> A = Eigen::Matrix<double, 10, 10>::Zero(); const int L[6] = {0, 1, 2, 4, 5, 7};
  for (int i = 0; i < 6; i++) A.row(i) = -B.row(L[i]); A(6, 0) = A(7, 1) = A(8, 3) = A(9, 6) = 1;
  Eigen::EigenSolver<Eigen::Matrix<double, 10, 10>> es(A); if (es.info() != Eigen::Success) return out;
  for (int i = 0; i < 10; i++) { if (std::abs(es.eigenvalues()[i].imag()) > 1e-9) continue; Eigen::Matrix<double, 10, 1> v = es.eigenvectors().col(i).real(); if (std::abs(v[9]) < 1e-12) continue;
    Eigen::Matrix<double, 9, 1> e = q.col(5) * (v[6] / v[9]) + q.col(6) * (v[7] / v[9]) + q.col(7) * (v[8] / v[9]) + q.col(8);
    Matrix3d R; R << e[0], e[1], e[2], e[3], e[4], e[5], e[6], e[7], e[8]; out.push_back(R / R.norm()); }
  return out;
}

static inline double sampson(const Matrix3d& E, const Vector2d& a, const Vector2d& b) {
  Vector3d A = a.homogeneous(), l = E * A, m = E.transpose() * b.homogeneous(); double e = b.homogeneous().dot(l);
  return e * e / (l[0] * l[0] + l[1] * l[1] + m[0] * m[0] + m[1] * m[1] + 1e-18);
}
static int itersFor(double w, int k, int maxIt) { double p = std::pow(w, k); if (p < 1e-9) return maxIt; if (p > .9999) return 10; return (int)std::clamp(std::log(1e-4) / std::log(1 - p), 10., (double)maxIt); }

EResult ransacE(const std::vector<Vector2d>& a, const std::vector<Vector2d>& b, double thr, int maxIt, unsigned seed) {
  EResult best; int n = (int)a.size(); if (n < 8) return best; std::mt19937 rng(seed); double t2 = thr * thr, bs = 1e300; int need = maxIt;
  for (int it = 0; it < need; it++) { Vector2d pa[5], pb[5]; int id[5];
    for (int i = 0; i < 5; i++) { bool dup; do { id[i] = rng() % n; dup = false; for (int j = 0; j < i; j++) dup |= id[j] == id[i]; } while (dup); pa[i] = a[id[i]]; pb[i] = b[id[i]]; }
    for (auto& E : fivePoint(pa, pb)) { double s = 0; int c = 0; for (int i = 0; i < n && s < bs; i++) { double e = sampson(E, a[i], b[i]); if (e < t2) { s += e / t2; c++; } else s += 1; }
      if (s < bs) { bs = s; best.E = E; need = std::min(need, itersFor((double)c / n, 5, maxIt)); } } }
  if (bs < 1e300) for (int i = 0; i < n; i++) if (sampson(best.E, a[i], b[i]) < t2) best.inliers.push_back(i);
  return best;
}

bool triangulate(const std::vector<const Pose*>& P, const std::vector<Vector2d>& x, Vector3d& X) {
  Matrix3d A = Matrix3d::Zero(); Vector3d b = Vector3d::Zero();  // midpoint start, then refine reprojection error
  for (size_t i = 0; i < P.size(); i++) { Vector3d d = (P[i]->R.transpose() * x[i].homogeneous()).normalized(); Matrix3d m = Matrix3d::Identity() - d * d.transpose(); A += m; b += m * P[i]->center(); }
  X = A.ldlt().solve(b); if (!X.allFinite()) return false;
  for (int it = 0; it < 4; it++) { Matrix3d H = Matrix3d::Zero(); Vector3d g = Vector3d::Zero();
    for (size_t i = 0; i < P.size(); i++) { Vector3d p = P[i]->R * X + P[i]->t; if (p.z() <= 1e-9) return false; Vector2d r(p.x() / p.z() - x[i].x(), p.y() / p.z() - x[i].y());
      Eigen::Matrix<double, 2, 3> J; J << 1 / p.z(), 0, -p.x() / (p.z() * p.z()), 0, 1 / p.z(), -p.y() / (p.z() * p.z()); J = J * P[i]->R; H += J.transpose() * J; g += J.transpose() * r; }
    Vector3d dx = H.ldlt().solve(g); if (!dx.allFinite()) return false; X -= dx; }
  for (auto* p : P) if ((p->R * X + p->t).z() <= 1e-9) return false;
  return true;
}

Pose poseFromE(const Matrix3d& E, const std::vector<Vector2d>& a, const std::vector<Vector2d>& b, const std::vector<int>& idx) {
  Eigen::JacobiSVD<Matrix3d> s(E, Eigen::ComputeFullU | Eigen::ComputeFullV); Matrix3d U = s.matrixU(), V = s.matrixV(); if (U.determinant() < 0) U = -U; if (V.determinant() < 0) V = -V;
  Matrix3d W; W << 0, -1, 0, 1, 0, 0, 0, 0, 1; Pose best, id; int bc = -1;
  for (int k = 0; k < 4; k++) { Pose p; p.R = U * (k & 1 ? W : Matrix3d(W.transpose())) * V.transpose(); p.t = U.col(2) * (k & 2 ? 1 : -1); int c = 0; size_t st = std::max<size_t>(1, idx.size() / 100);
    for (size_t i = 0; i < idx.size(); i += st) { Vector3d X; if (triangulate({&id, &p}, {a[idx[i]], b[idx[i]]}, X)) c++; } if (c > bc) { bc = c; best = p; } }
  best.ok = bc > 0; return best;
}

std::vector<Pose> p3p(const Vector3d* X, const Vector2d* x) {
  std::vector<Pose> out; Vector3d f1 = x[0].homogeneous().normalized(), f2 = x[1].homogeneous().normalized(), f3 = x[2].homogeneous().normalized();
  double a2 = (X[1] - X[2]).squaredNorm(), b2 = (X[0] - X[2]).squaredNorm(), c2 = (X[0] - X[1]).squaredNorm(); if (std::min({a2, b2, c2}) < 1e-18) return out;
  double ca = f2.dot(f3), cb = f1.dot(f3), cg = f1.dot(f2), q = (a2 - c2) / b2, c_b = c2 / b2, a_b = a2 / b2, s = (a2 + c2) / b2;
  double A4 = (q - 1) * (q - 1) - 4 * c_b * ca * ca, A3 = 4 * (q * (1 - q) * cb - (1 - s) * ca * cg + 2 * c_b * ca * ca * cb),
         A2 = 2 * (q * q - 1 + 2 * q * q * cb * cb + 2 * (1 - c_b) * ca * ca - 4 * s * ca * cb * cg + 2 * (1 - a_b) * cg * cg),
         A1 = 4 * (-q * (1 + q) * cb + 2 * a_b * cg * cg * cb - (1 - s) * ca * cg), A0 = (1 + q) * (1 + q) - 4 * a_b * cg * cg;
  if (std::abs(A4) < 1e-14) return out; Eigen::Matrix4d C = Eigen::Matrix4d::Zero(); C(1, 0) = C(2, 1) = C(3, 2) = 1; C(0, 3) = -A0 / A4; C(1, 3) = -A1 / A4; C(2, 3) = -A2 / A4; C(3, 3) = -A3 / A4;
  Eigen::EigenSolver<Eigen::Matrix4d> es(C, false); if (es.info() != Eigen::Success) return out;
  auto frame = [](const Vector3d& p, const Vector3d& r, const Vector3d& t) { Matrix3d F; F.col(0) = (r - p).normalized(); F.col(2) = F.col(0).cross(t - p).normalized(); F.col(1) = F.col(2).cross(F.col(0)); return F; };
  for (int i = 0; i < 4; i++) { auto ev = es.eigenvalues()[i]; if (std::abs(ev.imag()) > 1e-5 * (1 + std::abs(ev.real()))) continue; double v = ev.real(); if (v <= 0) continue;
    double den = 2 * (cg - v * ca); if (std::abs(den) < 1e-12) continue; double u = ((q - 1) * v * v - 2 * q * cb * v + 1 + q) / den; if (u <= 0) continue;
    double s1 = std::sqrt(b2 / (1 + v * v - 2 * v * cb)); Vector3d p1 = f1 * s1, p2 = f2 * (u * s1), p3 = f3 * (v * s1);
    Pose P; P.R = frame(p1, p2, p3) * frame(X[0], X[1], X[2]).transpose(); P.t = p1 - P.R * X[0]; P.ok = true; if (P.R.allFinite() && P.t.allFinite()) out.push_back(P); }
  return out;
}

Pose ransacPnP(const std::vector<Vector3d>& X, const std::vector<Vector2d>& x, double thr, int maxIt, unsigned seed, std::vector<int>& inl) {
  inl.clear(); Pose best; int n = (int)X.size(); if (n < 6) return best; std::mt19937 rng(seed); double t2 = thr * thr, bs = 1e300; int need = maxIt;
  auto err = [&](const Pose& P, int i) { Vector3d p = P.R * X[i] + P.t; return p.z() <= 1e-9 ? 1e9 : (p.hnormalized() - x[i]).squaredNorm(); };
  for (int it = 0; it < need; it++) { int a = rng() % n, b = rng() % n, c = rng() % n; if (a == b || b == c || a == c) continue; Vector3d P3[3] = {X[a], X[b], X[c]}; Vector2d p2[3] = {x[a], x[b], x[c]};
    for (auto& P : p3p(P3, p2)) { double s = 0; int k = 0; for (int i = 0; i < n && s < bs; i++) { double e = err(P, i); if (e < t2) { s += e / t2; k++; } else s += 1; }
      if (s < bs) { bs = s; best = P; need = std::min(need, itersFor((double)k / n, 3, maxIt)); } } }
  if (best.ok) for (int i = 0; i < n; i++) if (err(best, i) < t2) inl.push_back(i);
  return best;
}
}  // namespace ts
