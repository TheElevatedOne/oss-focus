// Putting a panorama together from all its frames at once. Part of panosphere.cpp (included there).
//
// The canvas in panosphere.cpp is laid frame by frame while the phone turns: each frame is fitted to what is
// there and can never be moved again. That is what a live strip needs. A panorama taken frame by frame (sphere,
// wide angle, fisheye) keeps its frames, and once the last one is in they are put together properly, the way
// stitching programs do it:
//
//   1. Points that stand out (corners) are found in every frame and looked for in every frame that overlaps it,
//      starting from where the rotation sensor says they should be.
//   2. All camera directions, the focal length and the lens' barrel or pincushion bend are then solved together
//      so that every pair of points looks in the same direction (bundle adjustment).
//   3. A brightness factor for each frame is solved from all the overlaps, so no frame is lighter than its
//      neighbours.
//   4. Where two frames overlap, the join is put where they differ least (a minimum cut through their
//      difference), so it runs around things instead of through them.
//   5. The picture is mixed in five bands of detail: coarse brightness flows over a wide stretch, fine detail
//      changes over at the join itself.
//
// Nothing here moves parts of a frame against each other: a thing close to the camera seen from two places
// (parallax) can only be hidden by the join, not put right.

namespace pano {

struct StLens {
    float f = 1, cx = 0, cy = 0;
    /** A point r from the middle (in focal lengths) looks along r * (1 + k1 * r * r). */
    float k1 = 0;
};

struct StCorner {
    float x, y, score;
};

struct StView {
    const Kept *k = nullptr;
    int w = 0, h = 0;
    /** Camera axes to canvas axes. */
    Mat3 R{};
    float gain = 1;
    /** Brightness at 1/2, 1/4, 1/8 and 1/16 of the size, each blurred to about a pixel of its own. */
    std::vector<uint8_t> g[4];
    int gw[4]{}, gh[4]{};
    /** U and V at 1/4, 1/8 and 1/16 (the frame's own are at 1/2). */
    std::vector<uint8_t> c[2][3];
    /** Points that stand out, in the quarter-size picture. */
    std::vector<StCorner> corners;
};

struct StMatch {
    int i, j;
    float ui, vi, uj, vj;
};

/** Up to four frames and their shares (of 255) at a point of a coarse band. */
struct StShare {
    uint8_t id[4];
    uint8_t w[4];
};

struct Composed {
    /** The canvas of the finished picture: only its shape is used. */
    Pano geo;
    StLens lens;
    std::vector<StView> views;
    /** Cells of 8 x 8 canvas pixels: the frame each is taken from (255 none), and the same grown outwards. */
    int W8 = 0, H8 = 0;
    std::vector<uint8_t> shown, lab;
    /** Everything but the finest band, mixed, at half the size; brightness and colour times 16. */
    int W2 = 0, H2 = 0;
    std::vector<int16_t> baseY, baseU, baseV;
    int pairs = 0, matches = 0;
    float before = 0, after = 0, stepBefore = 0, stepAfter = 0;
};

inline void stRay(const StLens &L, float u, float v, float d[3]) {
    const float x = (u - L.cx) / L.f, y = (v - L.cy) / L.f;
    const float s = 1 + L.k1 * (x * x + y * y);
    d[0] = x * s;
    d[1] = y * s;
    d[2] = 1;
}

inline bool stPixel(const StLens &L, const float d[3], float &u, float &v) {
    if (d[2] <= 1e-6f) return false;
    const float x = d[0] / d[2], y = d[1] / d[2];
    const float r2 = x * x + y * y;
    if (r2 > 16) return false;
    float s = 1;
    if (L.k1 != 0) for (int i = 0; i < 4; i++) s = 1 / (1 + L.k1 * r2 * s * s);
    u = L.cx + L.f * x * s;
    v = L.cy + L.f * y * s;
    return true;
}

inline float st8(const uint8_t *a, int w, int h, float x, float y) {
    x = std::min(std::max(x, 0.f), (float) (w - 1));
    y = std::min(std::max(y, 0.f), (float) (h - 1));
    const int x0 = (int) x, y0 = (int) y;
    const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    const float fx = x - x0, fy = y - y0;
    const uint8_t *r0 = a + (size_t) y0 * w, *r1 = a + (size_t) y1 * w;
    const float top = r0[x0] + (r0[x1] - r0[x0]) * fx, bot = r1[x0] + (r1[x1] - r1[x0]) * fx;
    return top + (bot - top) * fy;
}

/** A place in the full-size frame, in the picture [level] halvings down. */
inline float stLv(float u, int level) { return (u + 0.5f) / (float) (1 << level) - 0.5f; }

/** Half the size, then blurred to about a pixel of its own: smooth enough to be read between its points without loss. */
static void stReduce(const uint8_t *src, int sw, int sh, std::vector<uint8_t> &dst, int &dw, int &dh) {
    dw = (sw + 1) / 2;
    dh = (sh + 1) / 2;
    dst.resize((size_t) dw * dh);
    for (int j = 0; j < dh; j++) {
        const uint8_t *a = src + (size_t) (2 * j) * sw, *b = src + (size_t) std::min(2 * j + 1, sh - 1) * sw;
        for (int i = 0; i < dw; i++) {
            const int i0 = 2 * i, i1 = std::min(2 * i + 1, sw - 1);
            dst[(size_t) j * dw + i] = (uint8_t) ((a[i0] + a[i1] + b[i0] + b[i1] + 2) >> 2);
        }
    }
    std::vector<uint8_t> tmp(dst.size());
    for (int pass = 0; pass < 2; pass++) {
        for (int j = 0; j < dh; j++) {
            const uint8_t *r = &dst[(size_t) j * dw];
            uint8_t *o = &tmp[(size_t) j * dw];
            for (int i = 0; i < dw; i++) o[i] = (uint8_t) ((r[std::max(i - 1, 0)] + 2 * r[i] + r[std::min(i + 1, dw - 1)] + 2) >> 2);
        }
        for (int j = 0; j < dh; j++) {
            const uint8_t *a = &tmp[(size_t) std::max(j - 1, 0) * dw], *b = &tmp[(size_t) j * dw], *c = &tmp[(size_t) std::min(j + 1, dh - 1) * dw];
            uint8_t *o = &dst[(size_t) j * dw];
            for (int i = 0; i < dw; i++) o[i] = (uint8_t) ((a[i] + 2 * b[i] + c[i] + 2) >> 2);
        }
    }
}

static void stPrepare(StView &v) {
    const Kept &k = *v.k;
    stReduce(k.y.data(), k.w, k.h, v.g[0], v.gw[0], v.gh[0]);
    for (int l = 1; l < 4; l++) stReduce(v.g[l - 1].data(), v.gw[l - 1], v.gh[l - 1], v.g[l], v.gw[l], v.gh[l]);
    for (int ch = 0; ch < 2; ch++) {
        const std::vector<uint8_t> &src = ch == 0 ? k.u : k.v;
        int w = 0, h = 0;
        stReduce(src.data(), k.w / 2, k.h / 2, v.c[ch][0], w, h);
        for (int l = 1; l < 3; l++) stReduce(v.c[ch][l - 1].data(), v.gw[l], v.gh[l], v.c[ch][l], w, h);
    }
    // Corners: where the picture changes in two directions at once (the smaller eigenvalue of the gradients'
    // spread over 5 x 5 points), the best of each cell of a grid so that they are spread over the frame.
    const int w = v.gw[1], h = v.gh[1];
    const uint8_t *a = v.g[1].data();
    std::vector<float> xx((size_t) w * h, 0), yy((size_t) w * h, 0), xy((size_t) w * h, 0), tmp((size_t) w * h, 0);
    for (int j = 1; j < h - 1; j++) {
        for (int i = 1; i < w - 1; i++) {
            const size_t at = (size_t) j * w + i;
            const float gx = (float) a[at + 1] - a[at - 1], gy = (float) a[at + w] - a[at - w];
            xx[at] = gx * gx;
            yy[at] = gy * gy;
            xy[at] = gx * gy;
        }
    }
    auto box5 = [&](std::vector<float> &m) {
        for (int j = 0; j < h; j++) {
            for (int i = 2; i < w - 2; i++) {
                const float *r = &m[(size_t) j * w + i];
                tmp[(size_t) j * w + i] = r[-2] + r[-1] + r[0] + r[1] + r[2];
            }
        }
        for (int j = 2; j < h - 2; j++) {
            for (int i = 2; i < w - 2; i++) {
                const size_t at = (size_t) j * w + i;
                m[at] = tmp[at - 2 * w] + tmp[at - w] + tmp[at] + tmp[at + w] + tmp[at + 2 * w];
            }
        }
    };
    box5(xx);
    box5(yy);
    box5(xy);
    const int gx = 12, gy = 9, edge = 8;
    for (int cj = 0; cj < gy; cj++) {
        for (int ci = 0; ci < gx; ci++) {
            const int x0 = std::max(edge, w * ci / gx), x1 = std::min(w - edge, w * (ci + 1) / gx);
            const int y0 = std::max(edge, h * cj / gy), y1 = std::min(h - edge, h * (cj + 1) / gy);
            float best = 40;
            int bx = -1, by = -1;
            for (int j = y0; j < y1; j++) {
                for (int i = x0; i < x1; i++) {
                    const size_t at = (size_t) j * w + i;
                    const float d = xx[at] - yy[at];
                    const float r = 0.5f * (xx[at] + yy[at] - std::sqrt(d * d + 4 * xy[at] * xy[at]));
                    if (r > best) {
                        best = r;
                        bx = i;
                        by = j;
                    }
                }
            }
            if (bx >= 0) v.corners.push_back({(float) bx, (float) by, best});
        }
    }
    std::sort(v.corners.begin(), v.corners.end(), [](const StCorner &p, const StCorner &q) { return p.score > q.score; });
}

/** A square of points out of a picture, ready to be compared: the mean taken off, and its size. */
struct StPatch {
    float v[169];
    float norm = 0;
    int n = 0;
};

static inline void stFinishPatch(StPatch &p) {
    float m = 0;
    for (int i = 0; i < p.n; i++) m += p.v[i];
    m /= p.n;
    float s = 0;
    for (int i = 0; i < p.n; i++) {
        p.v[i] -= m;
        s += p.v[i] * p.v[i];
    }
    p.norm = std::sqrt(s);
}

/** How alike two squares are, whatever their brightness and contrast: 1 the same, 0 nothing in common. */
static inline float stAlike(const StPatch &a, StPatch &b) {
    stFinishPatch(b);
    if (a.norm < 1e-3f || b.norm < 1e-3f) return 0;
    float s = 0;
    for (int i = 0; i < a.n; i++) s += a.v[i] * b.v[i];
    return s / (a.norm * b.norm);
}

/** The top of a curve through three values at -1, 0 and 1. */
static inline float stPeak(float a, float b, float c) {
    const float d = a - 2 * b + c;
    return d < -1e-6f ? std::min(std::max(0.5f * (a - c) / d, -0.5f), 0.5f) : 0;
}

/** The corners of frame [ia] looked for in frame [ib]. */
static void stMatchPair(const StView &A, const StView &B, int ia, int ib, const StLens &L, std::vector<StMatch> &out) {
    const Mat3 AB = mul(transpose(B.R), A.R);
    auto map = [&](float u, float v, float &u2, float &v2) -> bool {
        float d[3], e[3];
        stRay(L, u, v, d);
        apply(AB, d, e);
        return stPixel(L, e, u2, v2);
    };
    struct Cand {
        float u, v, u2, v2, J[4];
    };
    std::vector<Cand> cs;
    const float m = 40;
    for (const StCorner &c : A.corners) {
        Cand k{};
        k.u = (c.x + 0.5f) * 4 - 0.5f;
        k.v = (c.y + 0.5f) * 4 - 0.5f;
        if (!map(k.u, k.v, k.u2, k.v2)) continue;
        if (k.u2 < m || k.v2 < m || k.u2 > B.w - 1 - m || k.v2 > B.h - 1 - m) continue;
        // How the surroundings of the point are turned and stretched on their way into the other frame.
        float ua, va, ub, vb;
        if (!map(k.u + 8, k.v, ua, va) || !map(k.u, k.v + 8, ub, vb)) continue;
        k.J[0] = (ua - k.u2) / 8;
        k.J[1] = (ub - k.u2) / 8;
        k.J[2] = (va - k.v2) / 8;
        k.J[3] = (vb - k.v2) / 8;
        cs.push_back(k);
    }
    if (cs.size() < 6) return;
    auto patchA = [&](const Cand &k, int level, int half, StPatch &p) {
        const int l = level - 1;
        const float x = stLv(k.u, level), y = stLv(k.v, level);
        p.n = 0;
        for (int b = -half; b <= half; b++) for (int a = -half; a <= half; a++) p.v[p.n++] = st8(A.g[l].data(), A.gw[l], A.gh[l], x + a, y + b);
        stFinishPatch(p);
    };
    auto patchB = [&](const Cand &k, int level, int half, float x, float y, StPatch &p) {
        const int l = level - 1;
        p.n = 0;
        for (int b = -half; b <= half; b++) {
            for (int a = -half; a <= half; a++) {
                p.v[p.n++] = st8(B.g[l].data(), B.gw[l], B.gh[l], x + k.J[0] * a + k.J[1] * b, y + k.J[2] * a + k.J[3] * b);
            }
        }
    };
    // The sensor is off by the same turn for the whole pair: the best corners vote on it together, in the
    // picture at an eighth of the size, where even a few degrees are a few points.
    const int R = 11, S = 2 * R + 1;
    std::vector<float> vote((size_t) S * S, 0);
    int voters = 0;
    StPatch pa, pb;
    for (size_t n = 0; n < cs.size() && voters < 14; n++) {
        patchA(cs[n], 3, 3, pa);
        if (pa.norm < 8) continue;
        const float x = stLv(cs[n].u2, 3), y = stLv(cs[n].v2, 3);
        for (int dy = -R; dy <= R; dy++) {
            for (int dx = -R; dx <= R; dx++) {
                patchB(cs[n], 3, 3, x + dx, y + dy, pb);
                vote[(size_t) (dy + R) * S + dx + R] += stAlike(pa, pb);
            }
        }
        voters++;
    }
    if (voters < 4) return;
    int bi = 0;
    for (int i = 1; i < S * S; i++) if (vote[i] > vote[bi]) bi = i;
    if (vote[bi] / voters < 0.45f) return;
    const float offX = (float) (bi % S - R) * 8, offY = (float) (bi / S - R) * 8;
    // Then each corner by itself: at a quarter of the size to within a point, at half the size to a fraction of one.
    for (size_t n = 0; n < cs.size() && n < 90; n++) {
        const Cand &k = cs[n];
        patchA(k, 2, 4, pa);
        if (pa.norm < 10) continue;
        const int r2 = 5, s2 = 2 * r2 + 1;
        float surf[121];
        const float x2 = stLv(k.u2 + offX, 2), y2 = stLv(k.v2 + offY, 2);
        int b2 = 0;
        for (int dy = -r2; dy <= r2; dy++) {
            for (int dx = -r2; dx <= r2; dx++) {
                patchB(k, 2, 4, x2 + dx, y2 + dy, pb);
                const int at = (dy + r2) * s2 + dx + r2;
                surf[at] = stAlike(pa, pb);
                if (surf[at] > surf[b2]) b2 = at;
            }
        }
        const int bx = b2 % s2, by = b2 / s2;
        if (surf[b2] < 0.75f) continue;
        if (bx == 0 || by == 0 || bx == s2 - 1 || by == s2 - 1) continue;
        const float qx = bx - r2 + stPeak(surf[b2 - 1], surf[b2], surf[b2 + 1]);
        const float qy = by - r2 + stPeak(surf[b2 - s2], surf[b2], surf[b2 + s2]);
        const float u4 = k.u2 + offX + 4 * qx, v4 = k.v2 + offY + 4 * qy;
        patchA(k, 1, 6, pa);
        if (pa.norm < 10) continue;
        const float x1 = stLv(u4, 1), y1 = stLv(v4, 1);
        float fine[49];
        int b1 = 0;
        for (int dy = 0; dy < 7; dy++) {
            for (int dx = 0; dx < 7; dx++) {
                patchB(k, 1, 6, x1 + (dx - 3) * 0.5f, y1 + (dy - 3) * 0.5f, pb);
                fine[dy * 7 + dx] = stAlike(pa, pb);
                if (fine[dy * 7 + dx] > fine[b1]) b1 = dy * 7 + dx;
            }
        }
        const int fx = b1 % 7, fy = b1 / 7;
        if (fine[b1] < 0.8f) continue;
        if (fx == 0 || fy == 0 || fx == 6 || fy == 6) continue;
        const float hx = (fx - 3 + stPeak(fine[b1 - 1], fine[b1], fine[b1 + 1])) * 0.5f;
        const float hy = (fy - 3 + stPeak(fine[b1 - 7], fine[b1], fine[b1 + 7])) * 0.5f;
        out.push_back({ia, ib, k.u, k.v, u4 + 2 * hx, v4 + 2 * hy});
    }
}

/** Solves A x = b for a symmetric A that is positive definite; b becomes x. False when A is not. */
static bool stSolve(std::vector<double> &A, std::vector<double> &b, int n) {
    for (int j = 0; j < n; j++) {
        double d = A[(size_t) j * n + j];
        for (int k = 0; k < j; k++) d -= A[(size_t) j * n + k] * A[(size_t) j * n + k];
        if (!(d > 1e-12)) return false;
        d = std::sqrt(d);
        A[(size_t) j * n + j] = d;
        for (int i = j + 1; i < n; i++) {
            double s = A[(size_t) i * n + j];
            for (int k = 0; k < j; k++) s -= A[(size_t) i * n + k] * A[(size_t) j * n + k];
            A[(size_t) i * n + j] = s / d;
        }
    }
    for (int i = 0; i < n; i++) {
        double s = b[i];
        for (int k = 0; k < i; k++) s -= A[(size_t) i * n + k] * b[k];
        b[i] = s / A[(size_t) i * n + i];
    }
    for (int i = n - 1; i >= 0; i--) {
        double s = b[i];
        for (int k = i + 1; k < n; k++) s -= A[(size_t) k * n + i] * b[k];
        b[i] = s / A[(size_t) i * n + i];
    }
    return true;
}

/** A turn about the direction of [w] by its length. */
static Mat3 stTurn(const double w[3]) {
    const double t = std::sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2]);
    if (t < 1e-12) return identity();
    const double x = w[0] / t, y = w[1] / t, z = w[2] / t, c = std::cos(t), s = std::sin(t), o = 1 - c;
    return {{(float) (c + x * x * o), (float) (x * y * o - z * s), (float) (x * z * o + y * s),
             (float) (y * x * o + z * s), (float) (c + y * y * o), (float) (y * z * o - x * s),
             (float) (z * x * o - y * s), (float) (z * y * o + x * s), (float) (c + z * z * o)}};
}

static inline void stLook(const StLens &L, const Mat3 &R, float u, float v, double D[3]) {
    float d[3], e[3];
    stRay(L, u, v, d);
    apply(R, d, e);
    const double n = std::sqrt((double) e[0] * e[0] + (double) e[1] * e[1] + (double) e[2] * e[2]);
    D[0] = e[0] / n;
    D[1] = e[1] / n;
    D[2] = e[2] / n;
}

/** How far apart the pairs of points look, in frame pixels: the middle one of all. */
static float stMedianError(const std::vector<StView> &vs, const StLens &L, const std::vector<StMatch> &ms, float f0) {
    if (ms.empty()) return 0;
    std::vector<float> e;
    e.reserve(ms.size());
    for (const StMatch &m : ms) {
        double a[3], b[3];
        stLook(L, vs[m.i].R, m.ui, m.vi, a);
        stLook(L, vs[m.j].R, m.uj, m.vj, b);
        e.push_back(f0 * (float) std::sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2])));
    }
    std::nth_element(e.begin(), e.begin() + e.size() / 2, e.end());
    return e[e.size() / 2];
}

/**
 * All directions, the focal length and the lens' bend at once. Each pair of points pulls its two frames
 * together; a pair that will not fit (a wrong match, something that moved) pulls less the further off it is.
 * The sensor's word holds each frame loosely, which is all that holds a frame of blank sky.
 */
static void stAdjust(std::vector<StView> &vs, StLens &L, const std::vector<StMatch> &ms) {
    const int N = (int) vs.size(), n = 3 * N + 2;
    if (ms.size() < 8) return;
    const float f0 = L.f;
    const double fStart = L.f;
    std::vector<double> turned((size_t) 3 * N, 0);
    double ls = 0, k1 = L.k1;
    const double holdTurn = 1.0 / (0.026 * f0), holdF = 1.0 / 0.03, holdK = 1.0 / 0.08, c2 = 9;
    auto cost = [&](const std::vector<StView> &views, const StLens &lens, const std::vector<double> &t, double s, double k) {
        double sum = 0;
        for (const StMatch &m : ms) {
            double a[3], b[3];
            stLook(lens, views[m.i].R, m.ui, m.vi, a);
            stLook(lens, views[m.j].R, m.uj, m.vj, b);
            double e2 = 0;
            for (int q = 0; q < 3; q++) e2 += f0 * f0 * (a[q] - b[q]) * (a[q] - b[q]);
            sum += c2 * std::log(1 + e2 / c2);
        }
        for (double x : t) sum += (x * f0 * holdTurn) * (x * f0 * holdTurn);
        return sum + (s * holdF) * (s * holdF) + (k * holdK) * (k * holdK);
    };
    double lambda = 1e-3, now = cost(vs, L, turned, ls, k1);
    std::vector<double> H((size_t) n * n), g((size_t) n), A, x;
    for (int round = 0; round < 14; round++) {
        std::fill(H.begin(), H.end(), 0.0);
        std::fill(g.begin(), g.end(), 0.0);
        StLens Lf = L, Lk = L;
        const double h = 1e-3;
        Lf.f = (float) (fStart * std::exp(ls + h));
        Lk.k1 = (float) (k1 + h);
        for (const StMatch &m : ms) {
            double a[3], b[3], af[3], bf[3], ak[3], bk[3];
            stLook(L, vs[m.i].R, m.ui, m.vi, a);
            stLook(L, vs[m.j].R, m.uj, m.vj, b);
            stLook(Lf, vs[m.i].R, m.ui, m.vi, af);
            stLook(Lf, vs[m.j].R, m.uj, m.vj, bf);
            stLook(Lk, vs[m.i].R, m.ui, m.vi, ak);
            stLook(Lk, vs[m.j].R, m.uj, m.vj, bk);
            double e[3], J[3][8];
            double e2 = 0;
            for (int q = 0; q < 3; q++) {
                e[q] = f0 * (a[q] - b[q]);
                e2 += e[q] * e[q];
                J[q][6] = f0 * ((af[q] - bf[q]) - (a[q] - b[q])) / h;
                J[q][7] = f0 * ((ak[q] - bk[q]) - (a[q] - b[q])) / h;
            }
            // A small turn w moves a direction D by w x D.
            const double ca[3][3] = {{0, a[2], -a[1]}, {-a[2], 0, a[0]}, {a[1], -a[0], 0}};
            const double cb[3][3] = {{0, b[2], -b[1]}, {-b[2], 0, b[0]}, {b[1], -b[0], 0}};
            for (int q = 0; q < 3; q++) {
                for (int r = 0; r < 3; r++) {
                    J[q][r] = f0 * ca[q][r];
                    J[q][3 + r] = -f0 * cb[q][r];
                }
            }
            const double wgt = 1 / (1 + e2 / c2);
            const int col[8] = {3 * m.i, 3 * m.i + 1, 3 * m.i + 2, 3 * m.j, 3 * m.j + 1, 3 * m.j + 2, 3 * N, 3 * N + 1};
            for (int p = 0; p < 8; p++) {
                double gp = 0;
                for (int q = 0; q < 3; q++) gp += J[q][p] * e[q];
                g[col[p]] += wgt * gp;
                for (int r = 0; r <= p; r++) {
                    double hp = 0;
                    for (int q = 0; q < 3; q++) hp += J[q][p] * J[q][r];
                    const int hi = std::max(col[p], col[r]), lo = std::min(col[p], col[r]);
                    H[(size_t) hi * n + lo] += wgt * hp;
                }
            }
        }
        const double pt = (f0 * holdTurn) * (f0 * holdTurn);
        for (int i = 0; i < 3 * N; i++) {
            H[(size_t) i * n + i] += pt;
            g[i] += pt * turned[i];
        }
        H[(size_t) (3 * N) * n + 3 * N] += holdF * holdF;
        g[3 * N] += holdF * holdF * ls;
        H[(size_t) (3 * N + 1) * n + 3 * N + 1] += holdK * holdK;
        g[3 * N + 1] += holdK * holdK * k1;
        bool better = false;
        for (int attempt = 0; attempt < 6 && !better; attempt++) {
            A = H;
            x = g;
            for (int i = 0; i < n; i++) {
                A[(size_t) i * n + i] *= 1 + lambda;
                x[i] = -x[i];
            }
            if (!stSolve(A, x, n)) {
                lambda *= 10;
                continue;
            }
            std::vector<StView> trial = vs;
            std::vector<double> t2 = turned;
            for (int i = 0; i < N; i++) {
                trial[i].R = mul(stTurn(&x[(size_t) 3 * i]), vs[i].R);
                orthonormalise(trial[i].R);
                for (int q = 0; q < 3; q++) t2[(size_t) 3 * i + q] += x[(size_t) 3 * i + q];
            }
            const double s2 = ls + x[3 * N], k2 = k1 + x[3 * N + 1];
            StLens L2 = L;
            L2.f = (float) (fStart * std::exp(s2));
            L2.k1 = (float) k2;
            const double then = cost(trial, L2, t2, s2, k2);
            if (then < now) {
                better = true;
                const bool done = now - then < 1e-4 * now;
                for (int i = 0; i < N; i++) vs[i].R = trial[i].R;
                turned = t2;
                ls = s2;
                k1 = k2;
                L = L2;
                now = then;
                lambda = std::max(lambda / 3, 1e-7);
                if (done) round = 99;
            } else {
                lambda *= 10;
            }
        }
        if (!better) break;
    }
}

/** A brightness factor for every frame, from what each pair shows of the same things. */
static void stGains(Composed &c) {
    std::vector<StView> &vs = c.views;
    const int N = (int) vs.size();
    std::vector<double> sumA((size_t) N * N, 0), cnt((size_t) N * N, 0);
    parallelRows(N, [&](int from, int to) {
        for (int i = from; i < to; i++) {
            const StView &A = vs[i];
            for (int j = 0; j < N; j++) {
                if (j == i) continue;
                const StView &B = vs[j];
                const Mat3 AB = mul(transpose(B.R), A.R);
                if (AB.m[8] < 0.1f) continue;
                double sa = 0, sb = 0;
                int n = 0;
                for (int y = 1; y < A.gh[3] - 1; y += 2) {
                    for (int x = 1; x < A.gw[3] - 1; x += 2) {
                        const float u = (x + 0.5f) * 16 - 0.5f, v = (y + 0.5f) * 16 - 0.5f;
                        float d[3], e[3], u2, v2;
                        stRay(c.lens, u, v, d);
                        apply(AB, d, e);
                        if (!stPixel(c.lens, e, u2, v2) || u2 < 16 || v2 < 16 || u2 > B.w - 17 || v2 > B.h - 17) continue;
                        const float a = A.g[3][(size_t) y * A.gw[3] + x];
                        const float b = st8(B.g[3].data(), B.gw[3], B.gh[3], stLv(u2, 4), stLv(v2, 4));
                        if (a < 6 || b < 6 || a > 249 || b > 249) continue;
                        sa += a;
                        sb += b;
                        n++;
                    }
                }
                if (n >= 12 && i < j) {
                    sumA[(size_t) i * N + j] = sa / n;
                    sumA[(size_t) j * N + i] = sb / n;
                    cnt[(size_t) i * N + j] = cnt[(size_t) j * N + i] = n;
                }
            }
        }
    });
    std::vector<double> H((size_t) N * N, 0), g((size_t) N, 0);
    // Each frame is held to 1 only loosely: the overlaps decide, the hold just keeps a lone frame where it is.
    const double sn = 1.0 / (10.0 * 10.0), sg = 1.0 / (0.5 * 0.5);
    double all = 0, step = 0;
    for (int i = 0; i < N; i++) {
        for (int j = i + 1; j < N; j++) {
            const double n = cnt[(size_t) i * N + j];
            if (n <= 0) continue;
            const double a = sumA[(size_t) i * N + j], b = sumA[(size_t) j * N + i];
            H[(size_t) i * N + i] += n * (a * a * sn + sg);
            H[(size_t) j * N + j] += n * (b * b * sn + sg);
            H[(size_t) j * N + i] -= n * a * b * sn;
            g[i] += n * sg;
            g[j] += n * sg;
            all += n;
            step += n * std::fabs(a - b);
        }
    }
    c.stepBefore = all > 0 ? (float) (step / all) : 0;
    c.stepAfter = c.stepBefore;
    if (all <= 0) return;
    for (int i = 0; i < N; i++) {
        if (H[(size_t) i * N + i] <= 0) {
            H[(size_t) i * N + i] = 1;
            g[i] = 1;
        }
    }
    if (!stSolve(H, g, N)) return;
    // The picture as a whole keeps its brightness: the factors are spread around 1.
    double lg = 0;
    for (int i = 0; i < N; i++) lg += std::log(std::min(std::max(g[i], 0.5), 2.0));
    const double mid = std::exp(lg / N);
    for (int i = 0; i < N; i++) vs[i].gain = (float) std::min(std::max(g[i] / mid, 0.6), 1.6);
    step = 0;
    for (int i = 0; i < N; i++) {
        for (int j = i + 1; j < N; j++) {
            const double n = cnt[(size_t) i * N + j];
            if (n > 0) step += n * std::fabs(sumA[(size_t) i * N + j] * vs[i].gain - sumA[(size_t) j * N + i] * vs[j].gain);
        }
    }
    c.stepAfter = (float) (step / all);
}

/** The cheapest way to part a grid of cells in two (a maximum flow, found by Dinic's method). */
struct StCut {
    int n = 0;
    /** Per cell: its neighbours to the right, below, to the left and above (-1 none), and what may still flow there. */
    std::vector<int> nbr, cap;
    /** What may still flow in from the one side and out to the other. */
    std::vector<int> in, out;
    std::vector<int> level, arc, queue, path, dirs;

    void size(int count) {
        n = count;
        nbr.assign((size_t) n * 4, -1);
        cap.assign((size_t) n * 4, 0);
        in.assign((size_t) n, 0);
        out.assign((size_t) n, 0);
        level.assign((size_t) n, -1);
        arc.assign((size_t) n, 0);
    }

    bool levels() {
        std::fill(level.begin(), level.end(), -1);
        queue.clear();
        for (int v = 0; v < n; v++) {
            if (in[v] > 0) {
                level[v] = 1;
                queue.push_back(v);
            }
        }
        bool reached = false;
        for (size_t head = 0; head < queue.size(); head++) {
            const int v = queue[head];
            if (out[v] > 0) reached = true;
            for (int d = 0; d < 4; d++) {
                const int w = nbr[(size_t) v * 4 + d];
                if (w >= 0 && cap[(size_t) v * 4 + d] > 0 && level[w] < 0) {
                    level[w] = level[v] + 1;
                    queue.push_back(w);
                }
            }
        }
        return reached;
    }

    int push(int root) {
        path.clear();
        dirs.clear();
        path.push_back(root);
        while (!path.empty()) {
            const int v = path.back();
            if (out[v] > 0) {
                int f = std::min(in[root], out[v]);
                for (size_t k = 0; k < dirs.size(); k++) f = std::min(f, cap[(size_t) path[k] * 4 + dirs[k]]);
                out[v] -= f;
                for (size_t k = 0; k < dirs.size(); k++) {
                    cap[(size_t) path[k] * 4 + dirs[k]] -= f;
                    cap[(size_t) path[k + 1] * 4 + (dirs[k] ^ 2)] += f;
                }
                return f;
            }
            bool on = false;
            for (int &d = arc[v]; d < 4; d++) {
                const int w = nbr[(size_t) v * 4 + d];
                if (w >= 0 && cap[(size_t) v * 4 + d] > 0 && level[w] == level[v] + 1) {
                    dirs.push_back(d);
                    path.push_back(w);
                    on = true;
                    break;
                }
            }
            if (!on) {
                level[v] = -2;
                path.pop_back();
                if (!dirs.empty()) dirs.pop_back();
                if (!path.empty()) arc[path.back()]++;
            }
        }
        return 0;
    }

    /** After this, level[v] >= 0 marks the cells that stay on the side things flow in from. */
    void run() {
        while (levels()) {
            std::fill(arc.begin(), arc.end(), 0);
            for (int r = 0; r < n; r++) {
                while (in[r] > 0 && level[r] == 1) {
                    const int f = push(r);
                    if (f <= 0) break;
                    in[r] -= f;
                }
            }
        }
    }
};

/**
 * Which frame each cell of the canvas is taken from. The frames are laid one after the other; where a new one
 * overlaps what is there, the border between the two is the cut through their difference that costs least.
 */
static void stLabels(Composed &c) {
    const Pano &geo = c.geo;
    const int W8 = c.W8, H8 = c.H8, cells = W8 * H8;
    std::vector<float> dir((size_t) cells * 3);
    std::vector<uint8_t> seen((size_t) cells, 0);
    parallelRows(H8, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            for (int i = 0; i < W8; i++) {
                const size_t at = (size_t) j * W8 + i;
                seen[at] = unproject(geo, i * 8 + 3.5f, j * 8 + 3.5f, &dir[at * 3]) ? 1 : 0;
            }
        }
    });
    c.shown.assign((size_t) cells, 255);
    std::vector<uint8_t> compY((size_t) cells, 0), compU((size_t) cells, 0), compV((size_t) cells, 0);
    std::vector<uint8_t> tY((size_t) cells), tU((size_t) cells), tV((size_t) cells), valid((size_t) cells);
    std::vector<int> id((size_t) cells);
    StCut cut;
    // A cell belongs to a frame only well inside it, so that every point of the cell and around it has picture.
    const float margin = 12 * std::max(1.f, c.lens.f / geo.f);
    for (size_t t = 0; t < c.views.size(); t++) {
        const StView &v = c.views[t];
        const Mat3 back = transpose(v.R);
        parallelRows(H8, [&](int a, int b) {
            for (int j = a; j < b; j++) {
                for (int i = 0; i < W8; i++) {
                    const size_t at = (size_t) j * W8 + i;
                    valid[at] = 0;
                    if (!seen[at]) continue;
                    float e[3], u, w;
                    apply(back, &dir[at * 3], e);
                    if (e[2] <= 0.05f) continue;
                    if (!stPixel(c.lens, e, u, w) || u < margin || w < margin || u > v.w - 1 - margin || w > v.h - 1 - margin) continue;
                    valid[at] = 1;
                    const float x = stLv(u, 3), y = stLv(w, 3);
                    tY[at] = (uint8_t) std::min(255.f, st8(v.g[2].data(), v.gw[2], v.gh[2], x, y) * v.gain + 0.5f);
                    tU[at] = (uint8_t) (st8(v.c[0][1].data(), v.gw[2], v.gh[2], x, y) + 0.5f);
                    tV[at] = (uint8_t) (st8(v.c[1][1].data(), v.gw[2], v.gh[2], x, y) + 0.5f);
                }
            }
        });
        int n = 0;
        for (int at = 0; at < cells; at++) id[at] = valid[at] && c.shown[at] != 255 ? n++ : -1;
        if (n > 0) {
            cut.size(n);
            const int INF = 1 << 28;
            const int dx[4] = {1, 0, -1, 0}, dy[4] = {0, 1, 0, -1};
            for (int j = 0; j < H8; j++) {
                for (int i = 0; i < W8; i++) {
                    const int at = j * W8 + i, me = id[at];
                    if (me < 0) continue;
                    const int mine = std::abs(tY[at] - compY[at]) + std::abs(tU[at] - compU[at]) + std::abs(tV[at] - compV[at]);
                    for (int d = 0; d < 4; d++) {
                        int x = i + dx[d];
                        const int y = j + dy[d];
                        if (geo.wrap) x = (x + W8) % W8;
                        if (x < 0 || x >= W8 || y < 0 || y >= H8) continue;
                        const int to = y * W8 + x;
                        if (id[to] >= 0) {
                            const int theirs = std::abs(tY[to] - compY[to]) + std::abs(tU[to] - compU[to]) + std::abs(tV[to] - compV[to]);
                            cut.nbr[(size_t) me * 4 + d] = id[to];
                            cut.cap[(size_t) me * 4 + d] = 1 + mine + theirs;
                        } else if (c.shown[to] != 255) {
                            cut.in[me] = INF;      // next to what only the canvas has: stays as it is
                        } else if (valid[to]) {
                            cut.out[me] = INF;     // next to what only the new frame has: taken from it
                        }
                    }
                }
            }
            cut.run();
        }
        for (int at = 0; at < cells; at++) {
            if (!valid[at]) continue;
            if (id[at] >= 0 && cut.level[id[at]] >= 0) continue;
            c.shown[at] = (uint8_t) t;
            compY[at] = tY[at];
            compU[at] = tU[at];
            compV[at] = tV[at];
        }
    }
    // The coarse bands are read a little beyond the picture's edge: there the nearest frame goes on.
    c.lab = c.shown;
    std::vector<uint8_t> next;
    for (int round = 0; round < 5; round++) {
        next = c.lab;
        for (int j = 0; j < H8; j++) {
            for (int i = 0; i < W8; i++) {
                const int at = j * W8 + i;
                if (c.lab[at] != 255) continue;
                const int l = geo.wrap ? (i + W8 - 1) % W8 : std::max(i - 1, 0), r = geo.wrap ? (i + 1) % W8 : std::min(i + 1, W8 - 1);
                const int around[4] = {j * W8 + l, j * W8 + r, std::max(j - 1, 0) * W8 + i, std::min(j + 1, H8 - 1) * W8 + i};
                for (int k : around) {
                    if (c.lab[k] != 255) {
                        next[at] = c.lab[k];
                        break;
                    }
                }
            }
        }
        c.lab.swap(next);
    }
}

/** Directions of the points of a canvas picture at one of its sizes; for a sphere from tables, without a sine per point. */
struct StDirs {
    const Pano &g;
    float step;
    std::vector<float> sa, ca, sb, cb;

    StDirs(const Pano &geo, int w, int h, float pixels) : g(geo), step(pixels) {
        if (g.proj != EQUIRECT) return;
        sa.resize((size_t) w);
        ca.resize((size_t) w);
        sb.resize((size_t) h);
        cb.resize((size_t) h);
        for (int i = 0; i < w; i++) {
            const float a = (x(i) - g.cx) / g.f;
            sa[i] = std::sin(a);
            ca[i] = std::cos(a);
        }
        for (int j = 0; j < h; j++) {
            const float b = std::min(std::max((x(j) - g.cy) / g.f, -PI / 2), PI / 2);
            sb[j] = std::sin(b);
            cb[j] = std::cos(b);
        }
    }

    inline float x(int i) const { return (i + 0.5f) * step - 0.5f; }

    inline bool at(int i, int j, float d[3]) const {
        if (g.proj == EQUIRECT) {
            d[0] = sa[i] * cb[j];
            d[1] = sb[j];
            d[2] = ca[i] * cb[j];
            return true;
        }
        return unproject(g, x(i), x(j), d);
    }
};

/** Adds [src] (half the size of [dst]) to [dst], read between its points. */
static void stRaise(const std::vector<float> &src, int sw, int sh, std::vector<float> &dst, int dw, int dh, bool wrap) {
    parallelRows(dh, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            const float y = std::min(std::max(j * 0.5f - 0.25f, 0.f), (float) (sh - 1));
            const int y0 = (int) y, y1 = std::min(y0 + 1, sh - 1);
            const float fy = y - y0;
            for (int i = 0; i < dw; i++) {
                float x = i * 0.5f - 0.25f;
                int x0, x1;
                float fx;
                if (wrap) {
                    const float fl = std::floor(x);
                    fx = x - fl;
                    x0 = (((int) fl % sw) + sw) % sw;
                    x1 = (x0 + 1) % sw;
                } else {
                    x = std::min(std::max(x, 0.f), (float) (sw - 1));
                    x0 = (int) x;
                    x1 = std::min(x0 + 1, sw - 1);
                    fx = x - x0;
                }
                for (int q = 0; q < 3; q++) {
                    const float p00 = src[((size_t) y0 * sw + x0) * 3 + q], p01 = src[((size_t) y0 * sw + x1) * 3 + q];
                    const float p10 = src[((size_t) y1 * sw + x0) * 3 + q], p11 = src[((size_t) y1 * sw + x1) * 3 + q];
                    const float top = p00 + (p01 - p00) * fx, bot = p10 + (p11 - p10) * fx;
                    dst[((size_t) j * dw + i) * 3 + q] += top + (bot - top) * fy;
                }
            }
        }
    });
}

/** The bands from the coarsest up to the one at half size, mixed across the joins and summed into the base. */
static void stBands(Composed &c) {
    const Pano &geo = c.geo;
    const int W8 = c.W8, H8 = c.H8;
    const std::vector<StView> &vs = c.views;
    // What one frame holds of band [l] at a place: brightness and the two colours.
    auto band = [&](int l, const StView &v, float u, float w, float out[3]) {
        const Kept &k = *v.k;
        const float x = stLv(u, l), y = stLv(w, l);
        float yy = st8(v.g[l - 1].data(), v.gw[l - 1], v.gh[l - 1], x, y);
        float cu = l == 1 ? st8(k.u.data(), k.w / 2, k.h / 2, x, y) : st8(v.c[0][l - 2].data(), v.gw[l - 1], v.gh[l - 1], x, y);
        float cv = l == 1 ? st8(k.v.data(), k.w / 2, k.h / 2, x, y) : st8(v.c[1][l - 2].data(), v.gw[l - 1], v.gh[l - 1], x, y);
        if (l < 4) {
            const float x2 = stLv(u, l + 1), y2 = stLv(w, l + 1);
            yy -= st8(v.g[l].data(), v.gw[l], v.gh[l], x2, y2);
            cu -= st8(v.c[0][l - 1].data(), v.gw[l], v.gh[l], x2, y2);
            cv -= st8(v.c[1][l - 1].data(), v.gw[l], v.gh[l], x2, y2);
        } else {
            cu -= 128;
            cv -= 128;
        }
        out[0] = yy * v.gain;
        out[1] = cu * v.gain;
        out[2] = cv * v.gain;
    };
    // A frame's share at a point, from the cells around: the wider the band, the wider the stretch it changes over.
    auto shares = [&](float cx, float cy, int radius, float sigma, float acc[256], uint8_t ids[], float ws[], int &n) {
        n = 0;
        const int i0 = (int) std::floor(cx), j0 = (int) std::floor(cy);
        for (int j = j0 - radius; j <= j0 + radius + 1; j++) {
            if (j < 0 || j >= H8) continue;
            for (int i = i0 - radius; i <= i0 + radius + 1; i++) {
                int x = i;
                if (geo.wrap) x = ((i % W8) + W8) % W8;
                else if (i < 0 || i >= W8) continue;
                const uint8_t id = c.lab[(size_t) j * W8 + x];
                if (id == 255) continue;
                const float dx = i - cx, dy = j - cy;
                float wgt;
                if (radius == 0) wgt = std::max(0.f, 1 - std::fabs(dx)) * std::max(0.f, 1 - std::fabs(dy));
                else wgt = std::exp(-(dx * dx + dy * dy) / (2 * sigma * sigma));
                if (wgt <= 0) continue;
                if (acc[id] == 0) ids[n++] = id;
                acc[id] += wgt;
            }
        }
        for (int k = 0; k < n; k++) {
            ws[k] = acc[ids[k]];
            acc[ids[k]] = 0;
        }
    };
    std::vector<float> lower;
    int lw = 0, lh = 0;
    for (int l = 4; l >= 1; l--) {
        const int w = l == 4 ? (W8 + 1) / 2 : geo.W >> l, h = l == 4 ? (H8 + 1) / 2 : geo.H >> l;
        std::vector<float> cur((size_t) w * h * 3, 0);
        std::vector<uint8_t> hole(l == 4 ? (size_t) w * h : 0, 0);
        const StDirs dirs(geo, w, h, (float) (1 << l));
        const int radius = l == 4 ? 7 : l == 3 ? 2 : 0;
        const float sigma = l == 4 ? 3.2f : 1.0f;
        parallelRows(h, [&](int a, int b) {
            float acc[256] = {0};
            uint8_t ids[256];
            float ws[256];
            for (int j = a; j < b; j++) {
                const float cy = (dirs.x(j) + 0.5f) / 8 - 0.5f;
                for (int i = 0; i < w; i++) {
                    const float cx = (dirs.x(i) + 0.5f) / 8 - 0.5f;
                    float d[3];
                    float sum[3] = {0, 0, 0}, all = 0;
                    if (dirs.at(i, j, d)) {
                        int n = 0;
                        shares(cx, cy, radius, sigma, acc, ids, ws, n);
                        for (int k = 0; k < n; k++) {
                            const StView &v = vs[ids[k]];
                            float e[3], u, vv, val[3];
                            apply(transpose(v.R), d, e);
                            if (e[2] <= 0.02f || !stPixel(c.lens, e, u, vv)) continue;
                            // A little beyond the frame its edge goes on; further out it has nothing to say.
                            if (u < -96 || vv < -96 || u > v.w + 95 || vv > v.h + 95) continue;
                            band(l, v, u, vv, val);
                            for (int q = 0; q < 3; q++) sum[q] += ws[k] * val[q];
                            all += ws[k];
                        }
                    }
                    const size_t at = (size_t) j * w + i;
                    if (all > 0) for (int q = 0; q < 3; q++) cur[at * 3 + q] = sum[q] / all;
                    else if (l == 4) hole[at] = 1;
                }
            }
        });
        if (l == 4) {
            // Where no frame reaches, the coarsest band takes what lies next to it, or the edge would go dark.
            for (int round = 0; round < 8; round++) {
                std::vector<uint8_t> still = hole;
                std::vector<float> filled = cur;
                bool any = false;
                for (int j = 0; j < h; j++) {
                    for (int i = 0; i < w; i++) {
                        const size_t at = (size_t) j * w + i;
                        if (!hole[at]) continue;
                        float s[3] = {0, 0, 0};
                        int n = 0;
                        const int lx = geo.wrap ? (i + w - 1) % w : std::max(i - 1, 0), rx = geo.wrap ? (i + 1) % w : std::min(i + 1, w - 1);
                        const size_t around[4] = {(size_t) j * w + lx, (size_t) j * w + rx, (size_t) std::max(j - 1, 0) * w + i, (size_t) std::min(j + 1, h - 1) * w + i};
                        for (size_t o : around) {
                            if (hole[o]) continue;
                            for (int q = 0; q < 3; q++) s[q] += cur[o * 3 + q];
                            n++;
                        }
                        if (n > 0) {
                            for (int q = 0; q < 3; q++) filled[at * 3 + q] = s[q] / n;
                            still[at] = 0;
                            any = true;
                        }
                    }
                }
                cur.swap(filled);
                hole.swap(still);
                if (!any) break;
            }
        } else {
            stRaise(lower, lw, lh, cur, w, h, geo.wrap);
        }
        lower.swap(cur);
        lw = w;
        lh = h;
    }
    c.W2 = lw;
    c.H2 = lh;
    c.baseY.resize((size_t) lw * lh);
    c.baseU.resize((size_t) lw * lh);
    c.baseV.resize((size_t) lw * lh);
    for (size_t i = 0; i < (size_t) lw * lh; i++) {
        c.baseY[i] = (int16_t) std::lround(std::min(std::max(lower[i * 3] * 16, -32000.f), 32000.f));
        c.baseU[i] = (int16_t) std::lround(std::min(std::max(lower[i * 3 + 1] * 16, -32000.f), 32000.f));
        c.baseV[i] = (int16_t) std::lround(std::min(std::max(lower[i * 3 + 2] * 16, -32000.f), 32000.f));
    }
}

void dropComposed(Pano &p) {
    delete (Composed *) p.comp;
    p.comp = nullptr;
}

/**
 * Puts the kept frames together on a canvas [scale] times the size of the one laid so far. 0 when done; the
 * frames have to stay until [composeFinish] has run. [info]: frames, pairs that matched, matched points, how far
 * apart they looked before and after (frame pixels, the middle one), the focal length as a share of what was
 * told, the lens' bend, the canvas (width, height, scale, middle x and y), the mean brightness step between
 * overlapping frames before and after.
 */
int compose(Pano &p, float scale, float info[16]) {
    dropComposed(p);
    const int N = (int) p.kept.size();
    if (N < 2 || N > 250 || N != p.frames || scale < 0.25f || scale > 4) return -1;
    for (const Kept &k : p.kept) if (k.w != p.kept[0].w || k.h != p.kept[0].h || k.w < 256 || k.h < 256) return -2;
    Composed *c = nullptr;
    try {
        c = new Composed();
        Pano &geo = c->geo;
        geo.proj = p.proj;
        geo.wrap = p.wrap;
        geo.W = std::max(64, (int) std::lround(p.W * scale / 16) * 16);
        const float r = (float) geo.W / p.W;
        geo.H = p.H * 2 == p.W ? geo.W / 2 : std::max(64, (int) std::lround(p.H * r / 8) * 8);
        geo.f = p.f * r;
        geo.cx = (p.cx + 0.5f) * r - 0.5f;
        geo.cy = (p.cy + 0.5f) * r - 0.5f;
        c->W8 = geo.W / 8;
        c->H8 = geo.H / 8;
        const Kept &k0 = p.kept[0];
        c->lens.f = k0.fx * p.lens;
        c->lens.cx = k0.cx;
        c->lens.cy = k0.cy;
        c->views.resize((size_t) N);
        for (int i = 0; i < N; i++) {
            c->views[i].k = &p.kept[i];
            c->views[i].w = k0.w;
            c->views[i].h = k0.h;
            c->views[i].R = p.kept[i].raw;
        }
        parallelRows(N, [&](int a, int b) { for (int i = a; i < b; i++) stPrepare(c->views[i]); });
        // Every frame against every frame it may overlap.
        std::vector<std::pair<int, int>> pairs;
        for (int i = 0; i < N; i++) {
            for (int j = 0; j < N; j++) {
                if (i == j) continue;
                const Mat3 &A = c->views[i].R, &B = c->views[j].R;
                if (A.m[2] * B.m[2] + A.m[5] * B.m[5] + A.m[8] * B.m[8] > 0.2f) pairs.emplace_back(i, j);
            }
        }
        std::vector<std::vector<StMatch>> found(pairs.size());
        parallelRows((int) pairs.size(), [&](int a, int b) {
            for (int n = a; n < b; n++) stMatchPair(c->views[pairs[n].first], c->views[pairs[n].second], pairs[n].first, pairs[n].second, c->lens, found[n]);
        });
        std::vector<StMatch> ms;
        for (const auto &f : found) {
            if (f.size() < 4) continue;
            c->pairs++;
            ms.insert(ms.end(), f.begin(), f.end());
        }
        c->matches = (int) ms.size();
        const float f0 = c->lens.f;
        c->before = stMedianError(c->views, c->lens, ms, f0);
        stAdjust(c->views, c->lens, ms);
        c->after = stMedianError(c->views, c->lens, ms, f0);
        stGains(*c);
        stLabels(*c);
        stBands(*c);
        PLOG("pano: %d frames put together: %d pairs, %d points, %.2f px apart before and %.2f after, focal length %.4f, bend %.4f, brightness steps %.2f to %.2f",
             N, c->pairs, c->matches, c->before, c->after, c->lens.f / k0.fx, c->lens.k1, c->stepBefore, c->stepAfter);
        if (info) {
            const float out[14] = {(float) N, (float) c->pairs, (float) c->matches, c->before, c->after, c->lens.f / k0.fx, c->lens.k1,
                                   (float) geo.W, (float) geo.H, geo.f, geo.cx, geo.cy, c->stepBefore, c->stepAfter};
            std::memcpy(info, out, sizeof(out));
        }
    } catch (...) {
        delete c;
        return -3;
    }
    p.comp = c;
    return 0;
}

/** The part of the composed canvas that holds picture, or with [inside] the largest upright rectangle that is picture all over. */
bool composeBounds(const Pano &p, bool inside, int box[4]) {
    const auto *c = (const Composed *) p.comp;
    if (!c) return false;
    const int W8 = c->W8, H8 = c->H8;
    int x0 = W8, y0 = H8, x1 = -1, y1 = -1;
    for (int j = 0; j < H8; j++) {
        for (int i = 0; i < W8; i++) {
            if (c->shown[(size_t) j * W8 + i] == 255) continue;
            x0 = std::min(x0, i);
            x1 = std::max(x1, i);
            y0 = std::min(y0, j);
            y1 = std::max(y1, j);
        }
    }
    if (x1 < x0) return false;
    if (inside) {
        const int n = x1 - x0 + 1;
        std::vector<int> height((size_t) n, 0), stack;
        int64_t bestArea = 0;
        int bx0 = 0, bx1 = -1, by0 = 0, by1 = -1;
        for (int j = y0; j <= y1; j++) {
            for (int i = 0; i < n; i++) height[i] = c->shown[(size_t) j * W8 + x0 + i] != 255 ? height[i] + 1 : 0;
            stack.clear();
            for (int i = 0; i <= n; i++) {
                const int hgt = i < n ? height[i] : 0;
                while (!stack.empty() && height[stack.back()] >= hgt) {
                    const int top = height[stack.back()];
                    stack.pop_back();
                    const int left = stack.empty() ? 0 : stack.back() + 1;
                    const int64_t area = (int64_t) top * (i - left);
                    if (area > bestArea) {
                        bestArea = area;
                        bx0 = left;
                        bx1 = i - 1;
                        by0 = j - top + 1;
                        by1 = j;
                    }
                }
                stack.push_back(i);
            }
        }
        if (bx1 >= bx0 && by1 >= by0) {
            x1 = x0 + bx1;
            x0 = x0 + bx0;
            y0 = by0;
            y1 = by1;
        }
    }
    // The outermost half cell is shared with nothing: left out, except where the picture runs to the canvas' edge.
    const bool round = c->geo.wrap && x0 == 0 && x1 == W8 - 1;
    box[0] = round || x0 == 0 ? 0 : x0 * 8 + 4;
    box[2] = round || x1 == W8 - 1 ? c->geo.W - 1 : x1 * 8 + 3;
    box[1] = y0 == 0 ? 0 : y0 * 8 + 4;
    box[3] = y1 == H8 - 1 ? c->geo.H - 1 : y1 * 8 + 3;
    return true;
}

/** The composed picture from ([x0], [y0]) on into [out] ([cw] x [ch] pixels of R, G, B, A). Black where there is none. */
int composeFinish(const Pano &p, uint8_t *out, int stride, int cw, int ch, int x0, int y0) {
    const auto *c = (const Composed *) p.comp;
    if (!c || c->baseY.empty()) return -1;
    const Pano &geo = c->geo;
    const int W8 = c->W8, H8 = c->H8, W2 = c->W2, H2 = c->H2;
    const StDirs dirs(geo, geo.W, geo.H, 1);
    std::vector<Mat3> back(c->views.size());
    for (size_t i = 0; i < back.size(); i++) back[i] = transpose(c->views[i].R);
    parallelRows(ch, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            auto *row = (uint32_t *) (out + (size_t) j * stride);
            const int Y = y0 + j;
            const float cy = (Y + 0.5f) / 8 - 0.5f;
            const int j0 = (int) std::floor(cy);
            const float fy = cy - j0;
            const int ja = std::min(std::max(j0, 0), H8 - 1), jb = std::min(std::max(j0 + 1, 0), H8 - 1);
            const float by = std::min(std::max(Y * 0.5f - 0.25f, 0.f), (float) (H2 - 1));
            const int b0 = (int) by, b1 = std::min(b0 + 1, H2 - 1);
            const float bfy = by - b0;
            for (int i = 0; i < cw; i++) {
                int X = x0 + i;
                if (geo.wrap) X = ((X % geo.W) + geo.W) % geo.W;
                row[i] = 0xff000000u;
                if (X < 0 || X >= geo.W || Y < 0 || Y >= geo.H) continue;
                // The frame for the finest detail: the one with the largest share among the four cells around.
                const float cx = (X + 0.5f) / 8 - 0.5f;
                const int i0 = (int) std::floor(cx);
                const float fx = cx - i0;
                const int ia = geo.wrap ? (i0 + W8) % W8 : std::min(std::max(i0, 0), W8 - 1);
                const int ib = geo.wrap ? (i0 + 1) % W8 : std::min(std::max(i0 + 1, 0), W8 - 1);
                const uint8_t l00 = c->shown[(size_t) ja * W8 + ia], l01 = c->shown[(size_t) ja * W8 + ib];
                const uint8_t l10 = c->shown[(size_t) jb * W8 + ia], l11 = c->shown[(size_t) jb * W8 + ib];
                uint8_t id = l00;
                if (l01 != id || l10 != id || l11 != id) {
                    const uint8_t ls[4] = {l00, l01, l10, l11};
                    const float ws[4] = {(1 - fx) * (1 - fy), fx * (1 - fy), (1 - fx) * fy, fx * fy};
                    float best = -1;
                    for (int q = 0; q < 4; q++) {
                        float s = 0;
                        for (int r = 0; r < 4; r++) if (ls[r] == ls[q]) s += ws[r];
                        if (s > best) {
                            best = s;
                            id = ls[q];
                        }
                    }
                }
                if (id == 255) continue;
                float d[3], e[3], u, v;
                if (!dirs.at(X, Y, d)) continue;
                const StView &view = c->views[id];
                apply(back[id], d, e);
                if (!stPixel(c->lens, e, u, v)) continue;
                const Kept &k = *view.k;
                const float fine = (st8(k.y.data(), k.w, k.h, u, v) - st8(view.g[0].data(), view.gw[0], view.gh[0], stLv(u, 1), stLv(v, 1))) * view.gain;
                float bx = X * 0.5f - 0.25f;
                int c0, c1;
                float bfx;
                if (geo.wrap) {
                    const float fl = std::floor(bx);
                    bfx = bx - fl;
                    c0 = (((int) fl % W2) + W2) % W2;
                    c1 = (c0 + 1) % W2;
                } else {
                    bx = std::min(std::max(bx, 0.f), (float) (W2 - 1));
                    c0 = (int) bx;
                    c1 = std::min(c0 + 1, W2 - 1);
                    bfx = bx - c0;
                }
                auto base = [&](const std::vector<int16_t> &m) {
                    const float p00 = m[(size_t) b0 * W2 + c0], p01 = m[(size_t) b0 * W2 + c1], p10 = m[(size_t) b1 * W2 + c0], p11 = m[(size_t) b1 * W2 + c1];
                    const float top = p00 + (p01 - p00) * bfx, bot = p10 + (p11 - p10) * bfx;
                    return (top + (bot - top) * bfy) / 16;
                };
                row[i] = colour(fine + base(c->baseY), base(c->baseU) + 128, base(c->baseV) + 128, false);
            }
        }
    });
    return 0;
}

} // namespace pano
