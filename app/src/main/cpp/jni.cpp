// Thin bridge between the Kotlin app and the portable engine. See Native.kt for the matching declarations.
#include <android/bitmap.h>
#include <jni.h>
#include <mutex>
#include "guide.h"
#include "scan.h"
#include "slicer.h"
using namespace ts;

struct Job { std::vector<Photo> photos; Progress pg; std::atomic<float> done{0}; std::atomic<const char*> stage{""}; std::mutex mu; };
struct Model { Scan scan; Mesh mesh; std::vector<float> vbuf; };

static std::string str(JNIEnv* e, jstring s) { const char* c = e->GetStringUTFChars(s, nullptr); std::string r(c); e->ReleaseStringUTFChars(s, c); return r; }
static bool readBitmap(JNIEnv* e, jobject bmp, ImageRGB& o) {
  AndroidBitmapInfo i; void* p = nullptr; if (AndroidBitmap_getInfo(e, bmp, &i) != 0 || i.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return false; if (AndroidBitmap_lockPixels(e, bmp, &p) != 0) return false;
  o.w = (int)i.width; o.h = (int)i.height; o.d.resize((size_t)o.w * o.h * 3); for (int y = 0; y < o.h; y++) { const uint8_t* s = (const uint8_t*)p + (size_t)y * i.stride; uint8_t* d = &o.d[(size_t)y * o.w * 3]; for (int x = 0; x < o.w; x++) { d[3 * x] = s[4 * x]; d[3 * x + 1] = s[4 * x + 1]; d[3 * x + 2] = s[4 * x + 2]; } }
  AndroidBitmap_unlockPixels(e, bmp); return true;
}
static jfloatArray floats(JNIEnv* e, const std::vector<float>& v) { jfloatArray a = e->NewFloatArray((jsize)v.size()); if (a) e->SetFloatArrayRegion(a, 0, (jsize)v.size(), v.data()); return a; }
static jdoubleArray doubles(JNIEnv* e, const std::vector<double>& v) { jdoubleArray a = e->NewDoubleArray((jsize)v.size()); if (a) e->SetDoubleArrayRegion(a, 0, (jsize)v.size(), v.data()); return a; }

#define FN(r, name) extern "C" JNIEXPORT r JNICALL Java_com_harborapps_telescan_Native_##name

// ---- live guide ----
FN(jlong, guideNew)(JNIEnv*, jobject) { return (jlong) new Guide(); }
FN(void, guideFree)(JNIEnv*, jobject, jlong h) { delete (Guide*)h; }
FN(void, guideKeyframe)(JNIEnv*, jobject, jlong h) { ((Guide*)h)->keyframe(); }
FN(jfloatArray, guideFeed)(JNIEnv* e, jobject, jlong h, jobject buf, jint w, jint hh, jint stride) {
  auto* p = (const uint8_t*)e->GetDirectBufferAddress(buf); if (!p || e->GetDirectBufferCapacity(buf) < (jlong)stride * (hh - 1) + w) return nullptr;
  GuideState s = ((Guide*)h)->feed(p, w, hh, stride); return floats(e, {s.turn, s.overlap, s.speed, s.light, s.detail, s.take ? 1.f : 0.f});
}
FN(jboolean, guideLap)(JNIEnv* e, jobject, jlong h, jobject buf, jint w, jint hh, jint stride, jboolean set) {
  auto* p = (const uint8_t*)e->GetDirectBufferAddress(buf); if (!p || e->GetDirectBufferCapacity(buf) < (jlong)stride * (hh - 1) + w) return false; return ((Guide*)h)->lap(p, w, hh, stride, set);
}
FN(jfloat, sharpness)(JNIEnv* e, jobject, jobject bmp) { ImageRGB i; return readBitmap(e, bmp, i) ? sharpness(i) : 0.f; }

struct Print { Part part; SliceSettings set; SliceResult slice; std::vector<float> vbuf; };
static jfloatArray pickMesh(JNIEnv* e, const Mesh& M, Vector3f o, Vector3f d) {
  float best = 1e30f; Vector3f bn(0, 0, 1); for (auto& f : M.f) { const Vector3f &a = M.v[f[0]]; Vector3f u = M.v[f[1]] - a, v = M.v[f[2]] - a, p = d.cross(v); float det = u.dot(p); if (std::abs(det) < 1e-20f) continue; float inv = 1 / det; Vector3f t = o - a; float b = t.dot(p) * inv; if (b < 0 || b > 1) continue; Vector3f q = t.cross(u); float c = d.dot(q) * inv; if (c < 0 || b + c > 1) continue; float z = v.dot(q) * inv; if (z > 0 && z < best) { best = z; bn = u.cross(v); } }
  if (best > 1e29f) return nullptr; Vector3f r = o + d * best; bn.normalize(); return floats(e, {r[0], r[1], r[2], bn[0], bn[1], bn[2]});
}

// ---- building a scan ----
FN(jlong, jobNew)(JNIEnv*, jobject, jint n) { auto* j = new Job(); j->photos.resize(n); j->pg.report = [j](float f, const char* s) { j->done = f; j->stage = s; }; return (jlong)j; }
FN(void, jobFree)(JNIEnv*, jobject, jlong h) { delete (Job*)h; }
FN(void, jobCancel)(JNIEnv*, jobject, jlong h) { ((Job*)h)->pg.cancel = true; }
FN(jfloat, jobProgress)(JNIEnv*, jobject, jlong h) { return ((Job*)h)->done; }
FN(jstring, jobStage)(JNIEnv* e, jobject, jlong h) { return e->NewStringUTF(((Job*)h)->stage); }
FN(jboolean, jobAdd)(JNIEnv* e, jobject, jlong h, jint i, jobject bmp, jint edge) {
  auto* j = (Job*)h; try { ImageRGB im; if (i < 0 || i >= (int)j->photos.size() || !readBitmap(e, bmp, im)) return false; j->photos[i] = prepare(im, edge); return true; } catch (std::exception&) { return false; }
}
// Returns null when it worked, otherwise a message for the user.
FN(jstring, jobRun)(JNIEnv* e, jobject, jlong h, jdouble f, jdouble k1, jdouble k2, jboolean cal, jstring out) {
  auto* j = (Job*)h; std::string path = str(e, out);
  try { Scan s; ScanOptions o; o.focalFrac = f; o.k1 = k1; o.k2 = k2; o.calibrated = cal; s.run(j->photos, o, j->pg); if (!s.save(path)) return e->NewStringUTF("Couldn't save the scan. The phone may be out of storage."); return nullptr; }
  catch (Cancelled&) { return e->NewStringUTF("Cancelled"); } catch (std::bad_alloc&) { return e->NewStringUTF("The phone ran out of memory. Try the Fast detail level."); } catch (std::exception& x) { return e->NewStringUTF(x.what()); }
}

// ---- finished model ----
FN(jlong, open)(JNIEnv* e, jobject, jstring p) { auto* m = new Model(); try { if (m->scan.load(str(e, p))) return (jlong)m; } catch (std::exception&) {} delete m; return 0; }
FN(void, close)(JNIEnv*, jobject, jlong h) { delete (Model*)h; }
FN(jdoubleArray, info)(JNIEnv* e, jobject, jlong h) { auto& s = ((Model*)h)->scan; double L = std::max(s.w, s.h); int reg = 0; for (auto& p : s.poses) reg += p.ok;
  return doubles(e, {(double)s.w, (double)s.h, s.K.f / L, s.K.k1, s.K.k2, s.rms, s.noise, s.voxel, s.camDist, s.roiR, (double)s.points, (double)s.hasTable, (double)s.lensRefined, (double)reg, (double)s.total}); }
FN(jbooleanArray, photosUsed)(JNIEnv* e, jobject, jlong h) { auto& s = ((Model*)h)->scan; std::vector<jboolean> v; for (auto& p : s.poses) v.push_back(p.ok); auto a = e->NewBooleanArray((jsize)v.size()); e->SetBooleanArrayRegion(a, 0, (jsize)v.size(), v.data()); return a; }
// Builds the edited mesh; returns {triangles, minx,miny,minz, maxx,maxy,maxz} in model units.
FN(jfloatArray, edit)(JNIEnv* e, jobject, jlong h, jboolean table, jboolean biggest, jboolean close, jint smoothing, jfloat lift, jfloat radius) {
  auto* m = (Model*)h; EditOptions o; o.removeTable = table; o.biggest = biggest; o.close = close; o.smoothing = smoothing; o.lift = lift; o.radius = radius;
  try { m->mesh = m->scan.edit(o); } catch (std::exception&) { return nullptr; } auto& M = m->mesh; if (M.f.empty()) return floats(e, {0, 0, 0, 0, 0, 0, 0}); Vector3f lo = M.v[0], hi = lo;
  m->vbuf.resize(M.v.size() * 7); for (size_t i = 0; i < M.v.size(); i++) { lo = lo.cwiseMin(M.v[i]); hi = hi.cwiseMax(M.v[i]); float* p = &m->vbuf[i * 7]; memcpy(p, M.v[i].data(), 12); memcpy(p + 3, M.n[i].data(), 12); uint8_t c[4] = {M.c[i][0], M.c[i][1], M.c[i][2], M.q[i]}; memcpy(p + 6, c, 4); }
  return floats(e, {(float)M.f.size(), lo[0], lo[1], lo[2], hi[0], hi[1], hi[2]});
}
FN(jobject, vertexBuffer)(JNIEnv* e, jobject, jlong h) { auto& v = ((Model*)h)->vbuf; return v.empty() ? nullptr : e->NewDirectByteBuffer(v.data(), (jlong)v.size() * 4); }  // 28 bytes: position, normal, rgba
FN(jobject, indexBuffer)(JNIEnv* e, jobject, jlong h) { auto& f = ((Model*)h)->mesh.f; return f.empty() ? nullptr : e->NewDirectByteBuffer(f.data(), (jlong)f.size() * 12); }
FN(jfloatArray, pick)(JNIEnv* e, jobject, jlong h, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz) {
  return pickMesh(e, ((Model*)h)->mesh, Vector3f(ox, oy, oz), Vector3f(dx, dy, dz));
}
FN(jdoubleArray, locate)(JNIEnv* e, jobject, jlong h, jintArray ph, jdoubleArray uv) {
  jsize n = e->GetArrayLength(ph); if (e->GetArrayLength(uv) != 2 * n) return nullptr; std::vector<jint> p(n); std::vector<double> q(2 * n); e->GetIntArrayRegion(ph, 0, n, p.data()); e->GetDoubleArrayRegion(uv, 0, 2 * n, q.data()); std::vector<Tap> t; for (int i = 0; i < n; i++) t.push_back({p[i], q[2 * i], q[2 * i + 1]});
  Vector3d X; double er; if (!((Model*)h)->scan.locate(t, X, er)) return nullptr; return doubles(e, {X[0], X[1], X[2], er});
}
FN(jdoubleArray, caliper)(JNIEnv* e, jobject, jlong h, jfloatArray a, jfloatArray b, jfloat patch) {
  float p[3], q[3]; e->GetFloatArrayRegion(a, 0, 3, p); e->GetFloatArrayRegion(b, 0, 3, q); if (e->ExceptionCheck()) return nullptr; double d, g; if (!caliperDistance(((Model*)h)->mesh, Vector3f(p[0], p[1], p[2]), Vector3f(q[0], q[1], q[2]), patch, d, g)) return nullptr; return doubles(e, {d, g});
}
FN(jboolean, export)(JNIEnv* e, jobject, jlong h, jstring path, jstring fmt, jfloat scale) { return writeMesh(((Model*)h)->mesh, str(e, path), str(e, fmt), scale); }

// ---- printing and CAD ----
FN(jlong, partNew)(JNIEnv* e, jobject, jlong h, jfloat mm, jboolean flatten, jint maxTris, jfloat maxErr, jfloatArray rot, jobjectArray err) {
  auto* m = (Model*)h; auto* p = new Print(); try { PartOptions o; o.flatten = flatten; o.maxTriangles = maxTris; o.maxError = maxErr; float r[9]; e->GetFloatArrayRegion(rot, 0, 9, r); for (int i = 0; i < 9; i++) o.rot(i / 3, i % 3) = r[i]; float vox = (float)m->scan.voxel * mm; o.flattenTol = std::clamp(vox, .15f, .8f); p->part = makePart(m->mesh, mm, vox, o);
    auto& M = p->part.m; p->vbuf.resize(M.v.size() * 7); for (size_t i = 0; i < M.v.size(); i++) { float* q = &p->vbuf[i * 7]; memcpy(q, M.v[i].data(), 12); memcpy(q + 3, M.n[i].data(), 12); uint8_t c[4] = {M.c[i][0], M.c[i][1], M.c[i][2], M.q[i]}; memcpy(q + 6, c, 4); } return (jlong)p; }
  catch (std::exception& x) { e->SetObjectArrayElement(err, 0, e->NewStringUTF(x.what())); delete p; return 0; }
}
FN(void, partFree)(JNIEnv*, jobject, jlong h) { delete (Print*)h; }
FN(jfloatArray, partInfo)(JNIEnv* e, jobject, jlong h) { auto& p = ((Print*)h)->part; return floats(e, {(float)p.m.f.size(), p.lo[0], p.lo[1], p.lo[2], p.hi[0], p.hi[1], p.hi[2], (float)p.volume, (float)p.open, (float)p.flats, (float)overhangArea(p, 50)}); }
FN(jobject, partVertices)(JNIEnv* e, jobject, jlong h) { auto& v = ((Print*)h)->vbuf; return v.empty() ? nullptr : e->NewDirectByteBuffer(v.data(), (jlong)v.size() * 4); }
FN(jobject, partIndices)(JNIEnv* e, jobject, jlong h) { auto& f = ((Print*)h)->part.m.f; return f.empty() ? nullptr : e->NewDirectByteBuffer(f.data(), (jlong)f.size() * 12); }
FN(jfloatArray, partPick)(JNIEnv* e, jobject, jlong h, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz) { return pickMesh(e, ((Print*)h)->part.m, Vector3f(ox, oy, oz), Vector3f(dx, dy, dz)); }
FN(jboolean, partWrite)(JNIEnv* e, jobject, jlong h, jstring path, jstring fmt, jstring name) { auto& p = ((Print*)h)->part; std::string f = str(e, fmt), o = str(e, path); if (f == "step") return writeStep(p, o, str(e, name), nullptr); if (f == "3mf") return write3mfModel(p, o); return writeMesh(p.m, o, f, 1); }
// v: bedX bedY bedZ nozzle filament density layer first walls topBottom infill supports brim nozzleT nozzleT1 bedT bedT1 speed outer first travel accel maxFlow retract retractSpeed fan
FN(jstring, slice)(JNIEnv* e, jobject, jlong h, jdoubleArray a, jstring start, jstring end) {
  auto* p = (Print*)h; double v[26]; e->GetDoubleArrayRegion(a, 0, 26, v); if (e->ExceptionCheck()) return nullptr; auto& s = p->set; s = SliceSettings(); int i = 0; for (double* d : {&s.bedX, &s.bedY, &s.bedZ, &s.nozzle, &s.filament, &s.density, &s.layer, &s.firstLayer}) *d = v[i++]; s.walls = (int)v[i++]; s.topBottom = v[i++]; s.infill = v[i++]; s.supports = v[i++] > 0; for (double* d : {&s.brim, &s.nozzleT, &s.nozzleT1, &s.bedT, &s.bedT1, &s.speed, &s.outerSpeed, &s.firstSpeed, &s.travel, &s.accel, &s.maxFlow, &s.retract, &s.retractSpeed, &s.fan}) *d = v[i++]; s.start = str(e, start); s.end = str(e, end);
  try { Progress pg; p->slice = slicePart(p->part, s, pg); return nullptr; } catch (std::exception& x) { return e->NewStringUTF(x.what()); }
}
FN(jdoubleArray, sliceSave)(JNIEnv* e, jobject, jlong h, jstring path, jstring name) { auto* p = (Print*)h; if (!writeGcode(p->slice, p->set, str(e, path), str(e, name))) return nullptr; auto& r = p->slice; return doubles(e, {(double)r.layers.size(), r.seconds, r.filamentMm, r.grams}); }
// One layer for the preview: z, then for each path: type, closed, points, x, y ...
FN(jfloatArray, sliceLayer)(JNIEnv* e, jobject, jlong h, jint i) { auto& r = ((Print*)h)->slice; std::vector<float> o; if (i < 0 || i >= (int)r.layers.size()) return floats(e, o); o.push_back((float)r.layers[i].z); for (auto& p : r.layers[i].paths) { o.push_back((float)p.type); o.push_back(p.closed); o.push_back((float)p.p.size()); for (auto& q : p.p) { o.push_back(q[0]); o.push_back(q[1]); } } return floats(e, o); }
