// Panoramas put together on a sphere.
//
// Every frame comes with the direction the camera looked in (from the phone's rotation sensor) and the lens'
// focal length in pixels. The frame is laid onto a canvas in one of three projections: a strip or a whole sphere
// with even angles (equirectangular), a flat wide-angle view (rectilinear) or a fisheye (stereographic).
//
// The sensor is good to a degree or so, which is not enough for sharp joins. So before a frame is laid down, its
// coarse picture is compared with what the canvas already holds in that place, and the frame is nudged (shift and
// a little turn) until the two agree. The nudge is kept for the frames that follow, because the sensor's error
// changes slowly.
//
// Joins: the picture is split in two. The soft part (a blurred quarter-size copy) is averaged across the whole
// overlap, each frame weighing more near its middle, so brightness and colour flow from one frame to the next.
// The fine part (what the blur took away) comes from one frame only at each point, the one whose middle is
// nearest, so nothing is doubled where frames do not agree to the pixel.

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include <pthread.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>
#define PLOG(...) __android_log_print(ANDROID_LOG_INFO, "focusproc", __VA_ARGS__)
#else
// Host build for the test harness (tools/native-check).
#include <cstdio>
#define PLOG(...) (std::printf(__VA_ARGS__), std::printf("\n"))
#endif

namespace pano {

const int EQUIRECT = 0;
const int RECTILINEAR = 1;
const int FISHEYE = 2;

const float PI = 3.14159265358979f;

template<typename Fn>
void parallelRows(int n, Fn fn) {
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    int t = (int) std::max(1L, std::min(4L, std::min(cores, (long) n)));
    if (t == 1) {
        fn(0, n);
        return;
    }
    struct Part {
        Fn *fn;
        int a, b;
    };
    std::vector<Part> parts((size_t) t);
    std::vector<pthread_t> th((size_t) t);
    std::vector<char> started((size_t) t, 0);
    for (int i = 0; i < t; i++) {
        parts[i] = {&fn, (int) ((int64_t) n * i / t), (int) ((int64_t) n * (i + 1) / t)};
        auto run = [](void *p) -> void * {
            auto *part = (Part *) p;
            (*part->fn)(part->a, part->b);
            return nullptr;
        };
        if (i < t - 1 && pthread_create(&th[i], nullptr, run, &parts[i]) == 0) started[i] = 1;
        else (*parts[i].fn)(parts[i].a, parts[i].b);
    }
    for (int i = 0; i < t; i++) if (started[i]) pthread_join(th[i], nullptr);
}

/** Row-major 3x3. */
struct Mat3 {
    float m[9];
};

inline Mat3 identity() { return {{1, 0, 0, 0, 1, 0, 0, 0, 1}}; }

inline Mat3 mul(const Mat3 &a, const Mat3 &b) {
    Mat3 o{};
    for (int r = 0; r < 3; r++)
        for (int c = 0; c < 3; c++) o.m[r * 3 + c] = a.m[r * 3] * b.m[c] + a.m[r * 3 + 1] * b.m[3 + c] + a.m[r * 3 + 2] * b.m[6 + c];
    return o;
}

inline Mat3 transpose(const Mat3 &a) { return {{a.m[0], a.m[3], a.m[6], a.m[1], a.m[4], a.m[7], a.m[2], a.m[5], a.m[8]}}; }

inline void apply(const Mat3 &a, const float v[3], float o[3]) {
    o[0] = a.m[0] * v[0] + a.m[1] * v[1] + a.m[2] * v[2];
    o[1] = a.m[3] * v[0] + a.m[4] * v[1] + a.m[5] * v[2];
    o[2] = a.m[6] * v[0] + a.m[7] * v[1] + a.m[8] * v[2];
}

/** Turns about the camera's own axes: x to the right, y down, z forward. */
inline Mat3 rotX(float a) {
    const float c = std::cos(a), s = std::sin(a);
    return {{1, 0, 0, 0, c, -s, 0, s, c}};
}

inline Mat3 rotY(float a) {
    const float c = std::cos(a), s = std::sin(a);
    return {{c, 0, s, 0, 1, 0, -s, 0, c}};
}

inline Mat3 rotZ(float a) {
    const float c = std::cos(a), s = std::sin(a);
    return {{c, -s, 0, s, c, 0, 0, 0, 1}};
}

/** Rounding errors pile up over many products: make the rows unit length and square to each other again. */
inline void orthonormalise(Mat3 &q) {
    float *x = q.m, *y = q.m + 3, *z = q.m + 6;
    auto norm = [](float *v) {
        const float n = std::sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (n > 1e-9f) {
            v[0] /= n;
            v[1] /= n;
            v[2] /= n;
        }
    };
    norm(x);
    const float d = x[0] * y[0] + x[1] * y[1] + x[2] * y[2];
    for (int i = 0; i < 3; i++) y[i] -= d * x[i];
    norm(y);
    z[0] = x[1] * y[2] - x[2] * y[1];
    z[1] = x[2] * y[0] - x[0] * y[2];
    z[2] = x[0] * y[1] - x[1] * y[0];
}

/** A frame held back so that the canvas can be laid a second time. */
struct Kept {
    std::vector<uint8_t> y, u, v;
    int w = 0, h = 0;
    Mat3 raw{};
    float fx = 0, fy = 0, cx = 0, cy = 0;
};

struct Pano;

/** Frees what [compose] made (panostitch.inc). */
void dropComposed(Pano &p);

struct Pano {
    /** The picture put together from all kept frames at once, once that has been done (a Composed). */
    void *comp = nullptr;

    ~Pano() { dropComposed(*this); }

    int proj = EQUIRECT;
    int W = 0, H = 0;
    /** Pixels per radian (strip, sphere), the focal length (flat view), or pixels per unit of 2·tan(angle / 2) (fisheye). */
    float f = 1;
    /** Where the direction the first frame looked in lies on the canvas. */
    float cx = 0, cy = 0;
    /** The canvas goes all the way round: its left edge continues at the right one. */
    bool wrap = false;

    /** The fine part of the brightness, halved to fit a byte, and the weight of the frame it came from (0 = none). */
    std::vector<int8_t> detail;
    std::vector<uint8_t> best;

    /** The soft part at a quarter of the size: sums of Y, U, V times weight, and the weights. */
    int lw = 0, lh = 0;
    std::vector<float> low;

    /** What the comparison with the canvas has found the sensor to be off by so far. */
    Mat3 corr = identity();
    /** What the sensor said for the frame at which [corr] was last set. */
    Mat3 corrRaw = identity();
    int frames = 0;

    /**
     * The focal length a phone reports is good to a few percent. On a strip that only makes the strip a little
     * longer or shorter; on a sphere the ring would not close. A lens told too long shows as a nudge against the
     * way the camera turned, the same share of the turn frame after frame. The first [keep] frames are held back:
     * once they agree on that share the canvas is laid again with the lens put right. 0 = leave the lens alone.
     */
    int keep = 0;
    /**
     * Every frame is held back until the end ([settle]): a ring of frames only closes when the focal length is
     * right to a few parts in a thousand, and that is only known once all of them have been compared.
     */
    bool keepAll = false;
    std::vector<Kept> kept;
    std::vector<float> ratios;
    /** The focal length told is multiplied by this. */
    float lens = 1;
    int minX = 0, minY = 0, maxX = -1, maxY = -1;
};

/** A point of the canvas as a direction (not of unit length). False where the canvas shows nothing. */
inline bool unproject(const Pano &p, float X, float Y, float d[3]) {
    const float a = (X - p.cx) / p.f, b = (Y - p.cy) / p.f;
    switch (p.proj) {
        case EQUIRECT: {
            if (b < -PI / 2 || b > PI / 2) return false;
            const float cl = std::cos(b);
            d[0] = std::sin(a) * cl;
            d[1] = std::sin(b);
            d[2] = std::cos(a) * cl;
            return true;
        }
        case RECTILINEAR:
            d[0] = a;
            d[1] = b;
            d[2] = 1;
            return true;
        default: {
            const float r2 = a * a + b * b;
            d[0] = 4 * a;
            d[1] = 4 * b;
            d[2] = 4 - r2;
            return true;
        }
    }
}

/** A direction as a point of the canvas. False where the projection cannot show it. */
inline bool project(const Pano &p, const float d[3], float &X, float &Y) {
    switch (p.proj) {
        case EQUIRECT: {
            const float lon = std::atan2(d[0], d[2]);
            const float lat = std::atan2(d[1], std::sqrt(d[0] * d[0] + d[2] * d[2]));
            X = p.cx + p.f * lon;
            Y = p.cy + p.f * lat;
            return true;
        }
        case RECTILINEAR:
            if (d[2] <= 0.05f * std::sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])) return false;
            X = p.cx + p.f * d[0] / d[2];
            Y = p.cy + p.f * d[1] / d[2];
            return true;
        default: {
            const float n = std::sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
            // Straight behind lies at infinity; leave out the last ten degrees around it.
            if (n + d[2] <= 0.015f * n) return false;
            X = p.cx + p.f * 2 * d[0] / (n + d[2]);
            Y = p.cy + p.f * 2 * d[1] / (n + d[2]);
            return true;
        }
    }
}

inline int wrapX(const Pano &p, int x) {
    if (!p.wrap) return x;
    x %= p.W;
    return x < 0 ? x + p.W : x;
}

/** A frame as the engine uses it: the planes as they come from the camera, and the soft part at a quarter of the size. */
struct Frame {
    const uint8_t *y = nullptr;
    int yStride = 0;
    int w = 0, h = 0;
    float fx = 1, fy = 1, cx = 0, cy = 0;
    int w4 = 0, h4 = 0;
    std::vector<float> lowY, lowU, lowV;
};

void blur121(std::vector<float> &a, int w, int h, std::vector<float> &tmp) {
    tmp.resize(a.size());
    for (int y = 0; y < h; y++) {
        const float *s = &a[(size_t) y * w];
        float *d = &tmp[(size_t) y * w];
        for (int x = 0; x < w; x++) {
            const float l = s[x > 0 ? x - 1 : 0], r = s[x < w - 1 ? x + 1 : w - 1];
            d[x] = (l + 2 * s[x] + r) * 0.25f;
        }
    }
    for (int y = 0; y < h; y++) {
        const float *u = &tmp[(size_t) (y > 0 ? y - 1 : 0) * w];
        const float *m = &tmp[(size_t) y * w];
        const float *b = &tmp[(size_t) (y < h - 1 ? y + 1 : h - 1) * w];
        float *d = &a[(size_t) y * w];
        for (int x = 0; x < w; x++) d[x] = (u[x] + 2 * m[x] + b[x]) * 0.25f;
    }
}

void prepare(Frame &f, const uint8_t *u, const uint8_t *v, int uvStride, int uvPixel) {
    f.w4 = f.w / 4;
    f.h4 = f.h / 4;
    const size_t n = (size_t) f.w4 * f.h4;
    f.lowY.assign(n, 0);
    f.lowU.assign(n, 128);
    f.lowV.assign(n, 128);
    parallelRows(f.h4, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            for (int i = 0; i < f.w4; i++) {
                int s = 0;
                for (int dy = 0; dy < 4; dy++) {
                    const uint8_t *row = f.y + (size_t) (j * 4 + dy) * f.yStride + i * 4;
                    s += row[0] + row[1] + row[2] + row[3];
                }
                f.lowY[(size_t) j * f.w4 + i] = s * (1 / 16.f);
                // Colour is stored at half the size already: two by two of it make one quarter-size point.
                int su = 0, sv = 0;
                for (int dy = 0; dy < 2; dy++) {
                    const size_t o = (size_t) (j * 2 + dy) * uvStride + (size_t) (i * 2) * uvPixel;
                    su += u[o] + u[o + uvPixel];
                    sv += v[o] + v[o + uvPixel];
                }
                f.lowU[(size_t) j * f.w4 + i] = su * 0.25f;
                f.lowV[(size_t) j * f.w4 + i] = sv * 0.25f;
            }
        }
    });
    std::vector<float> tmp;
    for (int k = 0; k < 2; k++) blur121(f.lowY, f.w4, f.h4, tmp);
    blur121(f.lowU, f.w4, f.h4, tmp);
    blur121(f.lowV, f.w4, f.h4, tmp);
}

inline float bilinear(const std::vector<float> &a, int w, int h, float x, float y) {
    x = std::min(std::max(x, 0.f), (float) (w - 1));
    y = std::min(std::max(y, 0.f), (float) (h - 1));
    const int x0 = std::min((int) x, w - 2 < 0 ? 0 : w - 2), y0 = std::min((int) y, h - 2 < 0 ? 0 : h - 2);
    const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    const float ax = x - x0, ay = y - y0;
    const float *r0 = &a[(size_t) y0 * w], *r1 = &a[(size_t) y1 * w];
    return (r0[x0] * (1 - ax) + r0[x1] * ax) * (1 - ay) + (r1[x0] * (1 - ax) + r1[x1] * ax) * ay;
}

inline float lumaAt(const Frame &f, float x, float y) {
    const int x0 = std::min(std::max((int) x, 0), f.w - 2), y0 = std::min(std::max((int) y, 0), f.h - 2);
    const float ax = std::min(std::max(x - x0, 0.f), 1.f), ay = std::min(std::max(y - y0, 0.f), 1.f);
    const uint8_t *r0 = f.y + (size_t) y0 * f.yStride + x0, *r1 = r0 + f.yStride;
    return (r0[0] * (1 - ax) + r0[1] * ax) * (1 - ay) + (r1[0] * (1 - ax) + r1[1] * ax) * ay;
}

/** The soft canvas at a point given in canvas pixels: Y, U, V sums and the weight, each read between its points. */
inline void lowAt(const Pano &p, float X, float Y, float out[4]) {
    const float lx = (X - 1.5f) * 0.25f, ly = std::min(std::max((Y - 1.5f) * 0.25f, 0.f), (float) (p.lh - 1));
    const int y0 = std::min((int) ly, p.lh - 2 < 0 ? 0 : p.lh - 2), y1 = std::min(y0 + 1, p.lh - 1);
    const float ay = ly - y0;
    int x0, x1;
    float ax;
    if (p.wrap) {
        const float fl = std::floor(lx);
        ax = lx - fl;
        x0 = ((int) fl % p.lw + p.lw) % p.lw;
        x1 = (x0 + 1) % p.lw;
    } else {
        const float cl = std::min(std::max(lx, 0.f), (float) (p.lw - 1));
        x0 = std::min((int) cl, p.lw - 2 < 0 ? 0 : p.lw - 2);
        x1 = std::min(x0 + 1, p.lw - 1);
        ax = cl - x0;
    }
    const float *a = &p.low[((size_t) y0 * p.lw + x0) * 4], *b = &p.low[((size_t) y0 * p.lw + x1) * 4];
    const float *c = &p.low[((size_t) y1 * p.lw + x0) * 4], *d = &p.low[((size_t) y1 * p.lw + x1) * 4];
    for (int k = 0; k < 4; k++) out[k] = (a[k] * (1 - ax) + b[k] * ax) * (1 - ay) + (c[k] * (1 - ax) + d[k] * ax) * ay;
}

struct Nudge {
    float dx = 0, dy = 0, roll = 0;
    float overlap = 0, score = 0;
};

/**
 * Sum of absolute differences between F moved by (dx, dy) and E, each taken about its own mean over the points
 * that count, so a frame that is a little brighter or darker still fits. Returns a large number when too few count.
 */
float cost(const std::vector<float> &E, const std::vector<uint8_t> &M, const std::vector<float> &F, int w, int h, int x0, int y0, int x1, int y1, int dx, int dy,
           int minCount, int *count = nullptr) {
    double se = 0, sf = 0;
    int n = 0;
    const int ya = std::max(y0, -dy), yb = std::min(y1, h - dy), xa = std::max(x0, -dx), xb = std::min(x1, w - dx);
    for (int y = ya; y < yb; y++) {
        const size_t o = (size_t) y * w, of = (size_t) (y + dy) * w + dx;
        for (int x = xa; x < xb; x++) {
            if (!M[o + x]) continue;
            se += E[o + x];
            sf += F[of + x];
            n++;
        }
    }
    if (count) *count = n;
    if (n < minCount) return 1e9f;
    const float me = (float) (se / n), mf = (float) (sf / n);
    double s = 0;
    for (int y = ya; y < yb; y++) {
        const size_t o = (size_t) y * w, of = (size_t) (y + dy) * w + dx;
        for (int x = xa; x < xb; x++) {
            if (!M[o + x]) continue;
            s += std::fabs((F[of + x] - mf) - (E[o + x] - me));
        }
    }
    return (float) (s / n);
}

/** Where between three costs around the lowest the true low point lies, -0.5..0.5. */
inline float lowPoint(float a, float b, float c) {
    const float d = a - 2 * b + c;
    if (d <= 1e-6f || a >= 1e8f || c >= 1e8f) return 0;
    return std::min(std::max(0.5f * (a - c) / d, -0.5f), 0.5f);
}

/**
 * Compares the frame with what the canvas holds where the sensor says the frame belongs, and says how far the
 * frame's picture is off: a shift in frame pixels and a small turn about the middle.
 */
void compare(const Pano &p, const Mat3 &Q, const Frame &f, Nudge &out) {
    const int w = f.w4, h = f.h4;
    std::vector<float> E((size_t) w * h, 0);
    std::vector<uint8_t> M((size_t) w * h, 0);
    parallelRows(h, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            for (int i = 0; i < w; i++) {
                const float dc[3] = {(i * 4 + 1.5f - f.cx) / f.fx, (j * 4 + 1.5f - f.cy) / f.fy, 1};
                float dr[3], X, Y;
                apply(Q, dc, dr);
                if (!project(p, dr, X, Y)) continue;
                if (!p.wrap && (X < 0 || X > p.W - 1)) continue;
                if (Y < 0 || Y > p.H - 1) continue;
                float s[4];
                lowAt(p, X, Y, s);
                if (s[3] < 0.08f) continue;
                E[(size_t) j * w + i] = s[0] / s[3];
                M[(size_t) j * w + i] = 1;
            }
        }
    });
    int valid = 0;
    for (uint8_t m: M) valid += m;
    out.overlap = (float) valid / (float) (w * h);
    if (valid < w * h / 20) return;

    // Coarse, at an eighth of the frame: every shift up to ten points either way.
    const int w8 = w / 2, h8 = h / 2;
    std::vector<float> E8((size_t) w8 * h8), F8((size_t) w8 * h8);
    std::vector<uint8_t> M8((size_t) w8 * h8);
    for (int y = 0; y < h8; y++) {
        for (int x = 0; x < w8; x++) {
            const size_t o = (size_t) (y * 2) * w + x * 2;
            E8[(size_t) y * w8 + x] = (E[o] + E[o + 1] + E[o + w] + E[o + w + 1]) * 0.25f;
            F8[(size_t) y * w8 + x] = (f.lowY[o] + f.lowY[o + 1] + f.lowY[o + w] + f.lowY[o + w + 1]) * 0.25f;
            M8[(size_t) y * w8 + x] = M[o] & M[o + 1] & M[o + w] & M[o + w + 1];
        }
    }
    const int R = 10, side = 2 * R + 1;
    std::vector<float> costs((size_t) side * side, 1e9f);
    const int need8 = std::max(40, valid / 4 / 3);
    parallelRows(side, [&](int a, int b) {
        for (int k = a; k < b; k++) {
            for (int i = 0; i < side; i++) costs[(size_t) k * side + i] = cost(E8, M8, F8, w8, h8, 0, 0, w8, h8, i - R, k - R, need8);
        }
    });
    int bi = R, bk = R;
    double sum = 0;
    int counted = 0;
    for (int k = 0; k < side; k++) {
        for (int i = 0; i < side; i++) {
            const float c = costs[(size_t) k * side + i];
            if (c >= 1e8f) continue;
            sum += c;
            counted++;
            if (c < costs[(size_t) bk * side + bi]) {
                bi = i;
                bk = k;
            }
        }
    }
    const float bestCost = costs[(size_t) bk * side + bi];
    if (counted < 9 || bestCost >= 1e8f) return;
    // How much better the best place is than the average one: flat sky or a blank wall gives next to nothing.
    out.score = (float) (sum / counted) / std::max(bestCost, 0.05f);
    if (out.score < 1.25f) return;
    const int cdx = (bi - R) * 2, cdy = (bk - R) * 2;

    // Fine, at a quarter of the frame, on each quarter of the picture by itself: their differences tell the turn.
    struct Tile {
        float x, y, dx, dy, wgt;
    };
    Tile tiles[4];
    int good = 0;
    for (int t = 0; t < 4; t++) {
        const int x0 = (t % 2) * (w / 2), y0 = (t / 2) * (h / 2), x1 = x0 + w / 2, y1 = y0 + h / 2;
        const int need = (w / 2) * (h / 2) / 6;
        float c[5][5];
        int n = 0;
        float lowest = 1e9f;
        int li = 2, lk = 2;
        for (int k = 0; k < 5; k++) {
            for (int i = 0; i < 5; i++) {
                c[k][i] = cost(E, M, f.lowY, w, h, x0, y0, x1, y1, cdx + i - 2, cdy + k - 2, need, i == 2 && k == 2 ? &n : nullptr);
                if (c[k][i] < lowest) {
                    lowest = c[k][i];
                    li = i;
                    lk = k;
                }
            }
        }
        if (lowest >= 1e8f) continue;
        float sx = 0, sy = 0;
        if (li > 0 && li < 4) sx = lowPoint(c[lk][li - 1], c[lk][li], c[lk][li + 1]);
        if (lk > 0 && lk < 4) sy = lowPoint(c[lk - 1][li], c[lk][li], c[lk + 1][li]);
        tiles[good++] = {(x0 + x1) * 0.5f - w * 0.5f, (y0 + y1) * 0.5f - h * 0.5f, cdx + li - 2 + sx, cdy + lk - 2 + sy, (float) n};
    }
    if (good == 0) {
        out.dx = cdx * 4.f;
        out.dy = cdy * 4.f;
        return;
    }
    float sw = 0, mx = 0, my = 0;
    for (int t = 0; t < good; t++) {
        sw += tiles[t].wgt;
        mx += tiles[t].dx * tiles[t].wgt;
        my += tiles[t].dy * tiles[t].wgt;
    }
    mx /= sw;
    my /= sw;
    float roll = 0;
    if (good >= 3) {
        // A turn by a small angle moves a point at (x, y) from the middle by angle times (-y, x).
        float num = 0, den = 0, tx = 0, ty = 0;
        for (int t = 0; t < good; t++) {
            tx += tiles[t].x * tiles[t].wgt;
            ty += tiles[t].y * tiles[t].wgt;
        }
        tx /= sw;
        ty /= sw;
        for (int t = 0; t < good; t++) {
            const float x = tiles[t].x - tx, y = tiles[t].y - ty;
            num += tiles[t].wgt * (-y * (tiles[t].dx - mx) + x * (tiles[t].dy - my));
            den += tiles[t].wgt * (x * x + y * y);
        }
        if (den > 1) roll = std::min(std::max(num / den, -0.03f), 0.03f);
        // The shift found is that of the tiles' common middle; the frame's own middle moves a little differently.
        mx -= roll * -ty;
        my -= roll * tx;
    }
    out.dx = mx * 4;
    out.dy = my * 4;
    out.roll = roll;
}

/** The box of the canvas a frame falls into. For a canvas that goes round, x0 may be negative or x1 beyond the width. */
bool reach(const Pano &p, const Mat3 &Q, const Frame &f, int &x0, int &y0, int &x1, int &y1) {
    float dc[3] = {0, 0, 1}, dr[3], Xc, Yc;
    apply(Q, dc, dr);
    const bool mid = project(p, dr, Xc, Yc);
    float lo[2] = {1e9f, 1e9f}, hi[2] = {-1e9f, -1e9f};
    int seen = 0;
    const int N = 24;
    for (int j = 0; j <= N; j++) {
        for (int i = 0; i <= N; i++) {
            const float px = (float) i * (f.w - 1) / N, py = (float) j * (f.h - 1) / N;
            const float d[3] = {(px - f.cx) / f.fx, (py - f.cy) / f.fy, 1};
            float r[3], X, Y;
            apply(Q, d, r);
            if (!project(p, r, X, Y)) continue;
            if (p.wrap && mid) {
                // Keep each point on the same side of the join as the frame's middle.
                while (X - Xc > p.W * 0.5f) X -= p.W;
                while (X - Xc < -p.W * 0.5f) X += p.W;
            }
            lo[0] = std::min(lo[0], X);
            hi[0] = std::max(hi[0], X);
            lo[1] = std::min(lo[1], Y);
            hi[1] = std::max(hi[1], Y);
            seen++;
        }
    }
    if (seen < 4) return false;
    x0 = (int) std::floor(lo[0]) - 2;
    x1 = (int) std::ceil(hi[0]) + 2;
    y0 = (int) std::floor(lo[1]) - 2;
    y1 = (int) std::ceil(hi[1]) + 2;
    if (p.proj == EQUIRECT) {
        // A frame that holds the point straight up or straight down spreads over every column there.
        const Mat3 Qt = transpose(Q);
        for (int s = -1; s <= 1; s += 2) {
            const float pole[3] = {0, (float) s, 0};
            float c[3];
            apply(Qt, pole, c);
            if (c[2] <= 1e-3f) continue;
            const float u = f.fx * c[0] / c[2] + f.cx, v = f.fy * c[1] / c[2] + f.cy;
            if (u < 0 || u > f.w - 1 || v < 0 || v > f.h - 1) continue;
            x0 = 0;
            x1 = p.W - 1;
            if (s < 0) y0 = 0; else y1 = p.H - 1;
        }
        // Near the poles the rows grow so wide that the box may as well be the whole width.
        if (x1 - x0 >= p.W) {
            x0 = 0;
            x1 = p.W - 1;
        }
    }
    y0 = std::max(y0, 0);
    y1 = std::min(y1, p.H - 1);
    if (!p.wrap) {
        x0 = std::max(x0, 0);
        x1 = std::min(x1, p.W - 1);
    }
    return x0 <= x1 && y0 <= y1;
}

/** How much a frame counts at one of its points: nothing at the edge, everything in the middle. */
inline float weightAt(const Frame &f, float u, float v) {
    const float wx = std::min(u, f.w - 1 - u) / (f.w * 0.5f), wy = std::min(v, f.h - 1 - v) / (f.h * 0.5f);
    return std::max(wx, 0.f) * std::max(wy, 0.f);
}

void lay(Pano &p, const Mat3 &Q, const Frame &f) {
    int x0, y0, x1, y1;
    if (!reach(p, Q, f, x0, y0, x1, y1)) return;
    const Mat3 Qt = transpose(Q);

    // On a canvas of even angles the sines and cosines repeat along every row and column: work them out once.
    const bool even = p.proj == EQUIRECT;
    std::vector<float> sinLon, cosLon;
    if (even) {
        sinLon.resize((size_t) (x1 - x0 + 1));
        cosLon.resize((size_t) (x1 - x0 + 1));
        for (int Xi = x0; Xi <= x1; Xi++) {
            const float lon = (Xi - p.cx) / p.f;
            sinLon[(size_t) (Xi - x0)] = std::sin(lon);
            cosLon[(size_t) (Xi - x0)] = std::cos(lon);
        }
    }

    // The fine part, point by point of the canvas.
    parallelRows(y1 - y0 + 1, [&](int a, int b) {
        for (int Y = y0 + a; Y < y0 + b; Y++) {
            float sinLat = 0, cosLat = 1;
            if (even) {
                const float lat = (Y - p.cy) / p.f;
                if (lat < -PI / 2 || lat > PI / 2) continue;
                sinLat = std::sin(lat);
                cosLat = std::cos(lat);
            }
            for (int Xi = x0; Xi <= x1; Xi++) {
                float dr[3], dc[3];
                if (even) {
                    dr[0] = sinLon[(size_t) (Xi - x0)] * cosLat;
                    dr[1] = sinLat;
                    dr[2] = cosLon[(size_t) (Xi - x0)] * cosLat;
                } else if (!unproject(p, (float) Xi, (float) Y, dr)) {
                    continue;
                }
                apply(Qt, dr, dc);
                if (dc[2] <= 1e-4f) continue;
                const float u = f.fx * dc[0] / dc[2] + f.cx, v = f.fy * dc[1] / dc[2] + f.cy;
                if (u < 0 || u > f.w - 1 || v < 0 || v > f.h - 1) continue;
                const int q = 1 + (int) (weightAt(f, u, v) * 254.f);
                const size_t o = (size_t) Y * p.W + wrapX(p, Xi);
                const int had = p.best[o];
                // Close to the join the two frames are mixed over a narrow band, so the join is not a hard cut.
                const int band = 10;
                if (had != 0 && q <= had - band) continue;
                const float soft = bilinear(f.lowY, f.w4, f.h4, (u - 1.5f) * 0.25f, (v - 1.5f) * 0.25f);
                const float fine = (lumaAt(f, u, v) - soft) * 0.5f;
                float val = fine;
                if (had != 0 && q < had + band) {
                    const float t = (float) (q - had + band) / (2.f * band);
                    val = p.detail[o] + t * (fine - p.detail[o]);
                }
                p.detail[o] = (int8_t) std::min(std::max((int) std::lround(val), -127), 127);
                if (q > had) p.best[o] = (uint8_t) q;
            }
        }
    });

    // The soft part, on the quarter-size canvas.
    const int ly0 = std::max(y0 / 4 - 1, 0), ly1 = std::min(y1 / 4 + 1, p.lh - 1);
    const int lx0 = (int) std::floor(x0 / 4.f) - 1, lx1 = (int) std::ceil(x1 / 4.f) + 1;
    parallelRows(ly1 - ly0 + 1, [&](int a, int b) {
        for (int j = ly0 + a; j < ly0 + b; j++) {
            for (int ii = lx0; ii <= lx1; ii++) {
                int i = ii;
                if (p.wrap) i = ((ii % p.lw) + p.lw) % p.lw;
                else if (i < 0 || i >= p.lw) continue;
                float dr[3], dc[3];
                if (!unproject(p, i * 4 + 1.5f, j * 4 + 1.5f, dr)) continue;
                apply(Qt, dr, dc);
                if (dc[2] <= 1e-4f) continue;
                const float u = f.fx * dc[0] / dc[2] + f.cx, v = f.fy * dc[1] / dc[2] + f.cy;
                if (u < 0 || u > f.w - 1 || v < 0 || v > f.h - 1) continue;
                const float wgt = weightAt(f, u, v) + 0.002f;
                const float lx = (u - 1.5f) * 0.25f, lyy = (v - 1.5f) * 0.25f;
                float *d = &p.low[((size_t) j * p.lw + i) * 4];
                d[0] += wgt * bilinear(f.lowY, f.w4, f.h4, lx, lyy);
                d[1] += wgt * bilinear(f.lowU, f.w4, f.h4, lx, lyy);
                d[2] += wgt * bilinear(f.lowV, f.w4, f.h4, lx, lyy);
                d[3] += wgt;
            }
        }
    });

    if (p.wrap && (x0 < 0 || x1 >= p.W)) {
        p.minX = 0;
        p.maxX = p.W - 1;
    } else if (p.maxX < p.minX) {
        p.minX = x0;
        p.maxX = x1;
    } else {
        p.minX = std::min(p.minX, x0);
        p.maxX = std::max(p.maxX, x1);
    }
    if (p.maxY < p.minY) {
        p.minY = y0;
        p.maxY = y1;
    } else {
        p.minY = std::min(p.minY, y0);
        p.maxY = std::max(p.maxY, y1);
    }
}

Pano *begin(int proj, int W, int H, float f, float cx, float cy, bool wrap, int keep = 0, float lens = 1, bool keepAll = false) {
    if (W < 16 || H < 16 || (int64_t) W * H > 80LL * 1000 * 1000 || f <= 0 || proj < EQUIRECT || proj > FISHEYE) return nullptr;
    // Going round, the quarter-size canvas has to meet itself too.
    if (wrap && proj == EQUIRECT && W % 4 != 0) return nullptr;
    auto *p = new(std::nothrow) Pano();
    if (!p) return nullptr;
    p->proj = proj;
    p->W = W;
    p->H = H;
    p->f = f;
    p->cx = cx;
    p->cy = cy;
    p->wrap = wrap && proj == EQUIRECT;
    p->keep = std::min(std::max(keep, 0), 6);
    p->keepAll = keepAll;
    p->lens = lens > 0.7f && lens < 1.4f ? lens : 1;
    p->lw = (W + 3) / 4;
    p->lh = (H + 3) / 4;
    try {
        p->detail.assign((size_t) W * H, 0);
        p->best.assign((size_t) W * H, 0);
        p->low.assign((size_t) p->lw * p->lh * 4, 0);
    } catch (...) {
        delete p;
        return nullptr;
    }
    return p;
}

/** One frame onto the canvas: compared with what is there, nudged, laid. Says whether the lens could be measured. */
bool place(Pano &p, const uint8_t *y, int yStride, const uint8_t *u, const uint8_t *v, int uvStride, int uvPixel, int w, int h, const Mat3 &raw, float fx,
           float fy, float cx, float cy, bool refine, Nudge &n) {
    Frame f;
    f.y = y;
    f.yStride = yStride;
    f.w = w;
    f.h = h;
    f.fx = fx;
    f.fy = fy;
    f.cx = cx;
    f.cy = cy;
    prepare(f, u, v, uvStride, uvPixel);
    Mat3 Q = mul(p.corr, raw);
    bool measured = false;
    if (p.frames == 0) p.corrRaw = raw;
    if (refine && p.frames > 0) {
        compare(p, Q, f, n);
        if (n.dx != 0 || n.dy != 0 || n.roll != 0) {
            // The picture lies (dx, dy) from where it was expected: the camera looked that much elsewhere.
            const Mat3 off = mul(rotZ(n.roll), mul(rotY(n.dx / fx), rotX(-n.dy / fy)));
            Q = mul(Q, transpose(off));
            orthonormalise(Q);
            p.corr = mul(Q, transpose(raw));
            orthonormalise(p.corr);
            // Where the middle of the frame the correction dates from lies in this one, by the sensor alone: the
            // picture has moved that far since. The nudge along that way, as a share of it, is the lens' error.
            const float ahead[3] = {0, 0, 1};
            float mid[3], here[3];
            apply(p.corrRaw, ahead, mid);
            apply(transpose(raw), mid, here);
            if (here[2] > 0.3f && n.score >= 1.4f && n.overlap >= 0.15f) {
                const float px = fx * here[0] / here[2], py = fy * here[1] / here[2], len2 = px * px + py * py;
                if (len2 > 0.0144f * fx * fx) {
                    p.ratios.push_back((n.dx * px + n.dy * py) / len2);
                    measured = true;
                }
            }
            p.corrRaw = raw;
        }
    }
    lay(p, Q, f);
    return measured;
}

void wipe(Pano &p) {
    std::fill(p.detail.begin(), p.detail.end(), (int8_t) 0);
    std::fill(p.best.begin(), p.best.end(), (uint8_t) 0);
    std::fill(p.low.begin(), p.low.end(), 0.f);
    p.corr = identity();
    p.corrRaw = identity();
    p.frames = 0;
    p.minX = p.minY = 0;
    p.maxX = p.maxY = -1;
    p.ratios.clear();
}

inline float median(std::vector<float> v) {
    std::sort(v.begin(), v.end());
    const size_t n = v.size();
    return n == 0 ? 0 : n % 2 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) * 0.5f;
}

inline float mean(const std::vector<float> &v) {
    float sum = 0;
    for (float x: v) sum += x;
    return v.empty() ? 0 : sum / (float) v.size();
}

/**
 * Lays one frame onto the canvas. [qIn] turns a direction seen by this frame's camera (x right, y down, z forward)
 * into the canvas' own directions, as the rotation sensor has it. [info] receives eight numbers: the nudge that
 * was found (shift x and y in frame pixels, turn in degrees), the share of the frame that lay on the canvas
 * already, how sure the comparison was, what the focal length told is multiplied by from now on, 1 when the
 * canvas was laid again for that, and the lens' error as this frame measured it (0 = not measured).
 * Returns the number of frames laid so far, or a negative number.
 */
int add(Pano &p, const uint8_t *y, int yStride, const uint8_t *u, const uint8_t *v, int uvStride, int uvPixel, int w, int h, const float qIn[9],
        float fx, float fy, float cx, float cy, bool refine, float info[8]) {
    if (w < 64 || h < 64 || w % 2 || h % 2 || fx <= 0 || fy <= 0) return -2;
    try {
        Mat3 raw{};
        std::memcpy(raw.m, qIn, sizeof(raw.m));
        if (p.keepAll || (p.keep > 0 && p.frames < p.keep)) {
            p.kept.emplace_back();
            Kept &k = p.kept.back();
            k.w = w;
            k.h = h;
            k.raw = raw;
            k.fx = fx;
            k.fy = fy;
            k.cx = cx;
            k.cy = cy;
            k.y.resize((size_t) w * h);
            k.u.resize((size_t) (w / 2) * (h / 2));
            k.v.resize(k.u.size());
            for (int j = 0; j < h; j++) std::memcpy(&k.y[(size_t) j * w], y + (size_t) j * yStride, (size_t) w);
            for (int j = 0; j < h / 2; j++) {
                for (int i = 0; i < w / 2; i++) {
                    const size_t o = (size_t) j * uvStride + (size_t) i * uvPixel;
                    k.u[(size_t) j * (w / 2) + i] = u[o];
                    k.v[(size_t) j * (w / 2) + i] = v[o];
                }
            }
        }
        Nudge n;
        const bool measured = place(p, y, yStride, u, v, uvStride, uvPixel, w, h, raw, fx * p.lens, fy * p.lens, cx, cy, refine, n);
        const float ratio = measured ? p.ratios.back() : 0;
        p.frames++;
        bool again = false;
        if (p.keep > 0 && p.frames == p.keep) {
            const float m = median(p.ratios);
            bool agree = p.ratios.size() >= 2 && std::fabs(m) > 0.004f && std::fabs(m) < 0.2f;
            for (float r: p.ratios) if (std::fabs(r - m) > 0.008f + 0.5f * std::fabs(m)) agree = false;
            const std::vector<Kept> &held = p.kept;
            if (agree) {
                const int count = p.frames;
                // They agree, so each of them counts.
                float step = mean(p.ratios);
                // The first measure falls a little short of a large error: measure once more on the canvas laid anew.
                for (int round = 0; round < 2; round++) {
                    p.lens *= 1 + step;
                    PLOG("pano: the first %d frames put the focal length at %.4f of what was told, laying them again", count, p.lens);
                    wipe(p);
                    for (const Kept &k: held) {
                        Nudge nn;
                        place(p, k.y.data(), k.w, k.u.data(), k.v.data(), k.w / 2, 1, k.w, k.h, k.raw, k.fx * p.lens, k.fy * p.lens, k.cx, k.cy, refine, nn);
                        p.frames++;
                    }
                    if (p.ratios.size() < 2) break;
                    const float m2 = median(p.ratios);
                    bool close = true;
                    for (float r: p.ratios) if (std::fabs(r - m2) > 0.01f) close = false;
                    step = mean(p.ratios);
                    if (!close || std::fabs(step) < 0.001f || std::fabs(step) > 0.02f) break;
                }
                again = true;
            }
            if (!p.keepAll) {
                p.kept.clear();
                p.kept.shrink_to_fit();
            }
            p.ratios.clear();
        } else if (p.keep > 0 && p.frames > p.keep && p.ratios.size() >= 5) {
            // Later on only small steps: what lies on the canvas keeps its size.
            const float m = median(p.ratios);
            if (std::fabs(m) > 0.003f && std::fabs(m) < 0.05f) {
                p.lens *= 1 + 0.5f * m;
                PLOG("pano: focal length now %.4f of what was told", p.lens);
            }
            p.ratios.clear();
        }
        if (info) {
            info[0] = n.dx;
            info[1] = n.dy;
            info[2] = n.roll * 180 / PI;
            info[3] = n.overlap;
            info[4] = n.score;
            info[5] = p.lens;
            info[6] = again ? 1.f : 0.f;
            info[7] = ratio;
        }
    } catch (...) {
        return -3;
    }
    return p.frames;
}

/**
 * Lays every frame once more, now that all of them are in: with one focal length for all, the one they agree on.
 * While the frames came in, each could only be compared with those before it, and the focal length was still
 * being found, so the first were laid a little too large or too small and a ring of them did not quite close.
 * Returns the number of times everything was laid, 0 when the frames were not kept.
 */
int settle(Pano &p) {
    if (!p.keepAll || p.kept.size() < 3 || (int) p.kept.size() != p.frames) return 0;
    int passes = 0;
    try {
        for (int round = 0; round < 4; round++) {
            wipe(p);
            for (const Kept &k: p.kept) {
                Nudge n;
                place(p, k.y.data(), k.w, k.u.data(), k.v.data(), k.w / 2, 1, k.w, k.h, k.raw, k.fx * p.lens, k.fy * p.lens, k.cx, k.cy, true, n);
                p.frames++;
            }
            passes++;
            if (p.ratios.size() < 4 || round == 3) break;
            const float m = median(p.ratios);
            PLOG("pano: all %d frames laid again, focal length %.4f of what was told, still off by %.4f", p.frames, p.lens, m);
            if (std::fabs(m) < 0.001f || std::fabs(m) > 0.06f) break;
            p.lens *= 1 + m;
        }
    } catch (...) {
        return -3;
    }
    p.kept.clear();
    p.kept.shrink_to_fit();
    p.keepAll = false;
    return passes;
}

/** The part of the canvas that holds picture: left, top, right, bottom (inclusive). False while it is empty. */
bool bounds(const Pano &p, int box[4]) {
    if (p.maxX < p.minX || p.maxY < p.minY) return false;
    box[0] = std::max(p.minX, 0);
    box[1] = std::max(p.minY, 0);
    box[2] = std::min(p.maxX, p.W - 1);
    box[3] = std::min(p.maxY, p.H - 1);
    return true;
}

/**
 * The largest upright rectangle that is picture all over: a hand never sweeps level, so the edges of a strip
 * wander and its ends lean, and a round of frames has no straight edge at all. Found on the quarter-size canvas.
 */
bool inner(const Pano &p, int box[4]) {
    if (!bounds(p, box)) return false;
    const int lx0 = box[0] / 4, lx1 = std::min(box[2] / 4, p.lw - 1), ly0 = box[1] / 4, ly1 = std::min(box[3] / 4, p.lh - 1);
    const int n = lx1 - lx0 + 1;
    if (n < 4 || ly1 - ly0 < 3) return true;
    // For every row: how many cells with picture stand on top of each other up to it. The largest rectangle that
    // ends in the row is then the largest one under that skyline.
    std::vector<int> height((size_t) n, 0), stack;
    int64_t bestArea = 0;
    int bx0 = 0, bx1 = -1, by0 = 0, by1 = -1;
    for (int j = ly0; j <= ly1; j++) {
        for (int i = 0; i < n; i++) height[i] = p.low[((size_t) j * p.lw + lx0 + i) * 4 + 3] > 0.012f ? height[i] + 1 : 0;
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
    if (bx1 - bx0 < 3 || by1 - by0 < 3) return true;
    // The outermost cells are only partly covered: leave them out, except where the picture runs to the canvas' edge.
    const int ix0 = lx0 + bx0, ix1 = lx0 + bx1;
    const bool round = p.wrap && ix0 == 0 && ix1 == p.lw - 1;
    box[0] = round ? 0 : std::max(ix0 * 4 + 4, box[0]);
    box[2] = round ? p.W - 1 : std::min(ix1 * 4 - 1, box[2]);
    box[1] = by0 == 0 ? 0 : std::max(by0 * 4 + 4, box[1]);
    box[3] = by1 == p.lh - 1 ? p.H - 1 : std::min(by1 * 4 - 1, box[3]);
    return true;
}

inline uint32_t colour(float y, float u, float v, bool argb) {
    const float cu = u - 128, cv = v - 128;
    const int r = (int) std::lround(y + 1.402f * cv);
    const int g = (int) std::lround(y - 0.344136f * cu - 0.714136f * cv);
    const int b = (int) std::lround(y + 1.772f * cu);
    const uint32_t R = (uint32_t) std::min(std::max(r, 0), 255), G = (uint32_t) std::min(std::max(g, 0), 255), B = (uint32_t) std::min(std::max(b, 0), 255);
    // Java's colour ints are ARGB; a bitmap's bytes are R, G, B, A in that order.
    return argb ? (0xff000000u | (R << 16) | (G << 8) | B) : (0xff000000u | (B << 16) | (G << 8) | R);
}

/** A small picture of a part of the canvas, from the soft part alone. Points without picture stay 0. */
void preview(const Pano &p, uint32_t *out, int ow, int oh, int x0, int y0, int x1, int y1) {
    for (int j = 0; j < oh; j++) {
        for (int i = 0; i < ow; i++) {
            const float X = x0 + (i + 0.5f) * (x1 - x0 + 1) / ow, Y = y0 + (j + 0.5f) * (y1 - y0 + 1) / oh;
            const int lx = std::min(std::max((int) (X / 4), 0), p.lw - 1), ly = std::min(std::max((int) (Y / 4), 0), p.lh - 1);
            const float *s = &p.low[((size_t) ly * p.lw + lx) * 4];
            out[(size_t) j * ow + i] = s[3] > 0.02f ? colour(s[0] / s[3], s[1] / s[3], s[2] / s[3], true) : 0;
        }
    }
}

/**
 * The finished picture of a part of the canvas ([cw] x [ch] from [x0], [y0]) as the bytes of a bitmap (R, G, B, A),
 * [stride] bytes a row, turned clockwise by [turn] degrees (0, 90, 180, 270). The bitmap is [cw] x [ch], or
 * [ch] x [cw] after a quarter turn.
 */
void finish(const Pano &p, uint8_t *out, int stride, int cw, int ch, int x0, int y0, int turn = 0) {
    const bool quarter = turn == 90 || turn == 270;
    const int ow = quarter ? ch : cw, oh = quarter ? cw : ch;
    parallelRows(oh, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            auto *row = (uint32_t *) (out + (size_t) j * stride);
            for (int i = 0; i < ow; i++) {
                int X, Y;
                switch (turn) {
                    case 90:
                        X = x0 + j;
                        Y = y0 + ch - 1 - i;
                        break;
                    case 180:
                        X = x0 + cw - 1 - i;
                        Y = y0 + ch - 1 - j;
                        break;
                    case 270:
                        X = x0 + cw - 1 - j;
                        Y = y0 + i;
                        break;
                    default:
                        X = x0 + i;
                        Y = y0 + j;
                }
                if (Y < 0 || Y >= p.H || (!p.wrap && (X < 0 || X >= p.W))) {
                    row[i] = 0xff000000u;
                    continue;
                }
                float s[4];
                lowAt(p, (float) X, (float) Y, s);
                if (s[3] < 0.004f) {
                    row[i] = 0xff000000u;
                    continue;
                }
                const size_t o = (size_t) Y * p.W + wrapX(p, X);
                const float fine = p.best[o] ? p.detail[o] * 2.f : 0.f;
                row[i] = colour(s[0] / s[3] + fine, s[1] / s[3], s[2] / s[3], false);
            }
        }
    });
}

/**
 * The brightness of a frame at an eighth of its size, lightly blurred: enough to tell how far the picture has
 * moved between two frames, whatever the lens. [out] holds (w / 8) x (h / 8) bytes.
 */
void small(const uint8_t *y, int yStride, int w, int h, uint8_t *out) {
    const int sw = w / 8, sh = h / 8;
    std::vector<float> a((size_t) sw * sh), tmp;
    for (int j = 0; j < sh; j++) {
        for (int i = 0; i < sw; i++) {
            int s = 0;
            for (int dy = 0; dy < 8; dy++) {
                const uint8_t *row = y + (size_t) (j * 8 + dy) * yStride + i * 8;
                for (int dx = 0; dx < 8; dx++) s += row[dx];
            }
            a[(size_t) j * sw + i] = s * (1 / 64.f);
        }
    }
    blur121(a, sw, sh, tmp);
    for (size_t i = 0; i < a.size(); i++) out[i] = (uint8_t) std::min(std::max((int) std::lround(a[i]), 0), 255);
}

/**
 * How far the picture [b] lies from the picture [a] (two results of [small], [sw] x [sh]): out[0], out[1] the
 * shift in their pixels, out[2] how sure (how much better the best place is than the average one; below 1.3 means
 * nothing to hold on to). Looks up to 45% of the picture either way, which a comparison against the canvas cannot.
 * Only the middle half of [a] is compared, each way: a turning camera moves the edges of its picture further than
 * the middle, and the less of that there is, the nearer the one shift found comes to the mean.
 */
void shift(const uint8_t *a, const uint8_t *b, int sw, int sh, float out[3]) {
    out[0] = out[1] = out[2] = 0;
    const int cw = sw / 4, ch = sh / 4;
    if (cw < 8 || ch < 8) return;
    std::vector<float> A((size_t) sw * sh), B((size_t) sw * sh), A4((size_t) cw * ch), B4((size_t) cw * ch);
    for (size_t i = 0; i < A.size(); i++) {
        A[i] = a[i];
        B[i] = b[i];
    }
    for (int j = 0; j < ch; j++) {
        for (int i = 0; i < cw; i++) {
            float sa = 0, sb = 0;
            for (int dy = 0; dy < 4; dy++) {
                for (int dx = 0; dx < 4; dx++) {
                    sa += A[(size_t) (j * 4 + dy) * sw + i * 4 + dx];
                    sb += B[(size_t) (j * 4 + dy) * sw + i * 4 + dx];
                }
            }
            A4[(size_t) j * cw + i] = sa / 16;
            B4[(size_t) j * cw + i] = sb / 16;
        }
    }
    const std::vector<uint8_t> all4((size_t) cw * ch, 1), all((size_t) sw * sh, 1);
    const int rx = cw * 45 / 100, ry = ch * 45 / 100;
    float best = 1e9f;
    double sum = 0;
    int counted = 0, bx = 0, by = 0;
    for (int dy = -ry; dy <= ry; dy++) {
        for (int dx = -rx; dx <= rx; dx++) {
            const float c = cost(A4, all4, B4, cw, ch, cw / 4, ch / 4, cw - cw / 4, ch - ch / 4, dx, dy, cw * ch / 8);
            if (c >= 1e8f) continue;
            sum += c;
            counted++;
            if (c < best) {
                best = c;
                bx = dx;
                by = dy;
            }
        }
    }
    if (counted < 9) return;
    out[2] = (float) (sum / counted) / std::max(best, 0.05f);
    // Finer, around what the coarse look found.
    const int R = 5, side = 2 * R + 1;
    std::vector<float> fine((size_t) side * side, 1e9f);
    float low = 1e9f;
    int li = R, lk = R;
    for (int k = 0; k < side; k++) {
        for (int i = 0; i < side; i++) {
            const float c = cost(A, all, B, sw, sh, sw / 4, sh / 4, sw - sw / 4, sh - sh / 4, bx * 4 + i - R, by * 4 + k - R, sw * sh / 8);
            fine[(size_t) k * side + i] = c;
            if (c < low) {
                low = c;
                li = i;
                lk = k;
            }
        }
    }
    if (low >= 1e8f) {
        out[0] = bx * 4.f;
        out[1] = by * 4.f;
        return;
    }
    float sx = 0, sy = 0;
    if (li > 0 && li < side - 1) sx = lowPoint(fine[(size_t) lk * side + li - 1], low, fine[(size_t) lk * side + li + 1]);
    if (lk > 0 && lk < side - 1) sy = lowPoint(fine[(size_t) (lk - 1) * side + li], low, fine[(size_t) (lk + 1) * side + li]);
    out[0] = bx * 4 + li - R + sx;
    out[1] = by * 4 + lk - R + sy;
}

} // namespace pano

#include "panostitch.inc"

#ifdef __ANDROID__
extern "C" {

JNIEXPORT jlong JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoBegin(JNIEnv *, jclass, jint proj, jint w, jint h, jfloat f, jfloat cx, jfloat cy, jboolean wrap, jint keep,
                                                     jfloat lens, jboolean keepAll) {
    return (jlong) (intptr_t) pano::begin(proj, w, h, f, cx, cy, wrap == JNI_TRUE, keep, lens, keepAll == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoAdd(JNIEnv *env, jclass, jlong handle, jobject yBuf, jint yStride, jobject uBuf, jobject vBuf, jint uvStride,
                                                    jint uvPixel, jint w, jint h, jfloatArray q, jfloat fx, jfloat fy, jfloat cx, jfloat cy, jboolean refine,
                                                    jfloatArray info) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !yBuf || !uBuf || !vBuf || !q || env->GetArrayLength(q) < 9) return -1;
    auto *y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *u = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *v = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    if (!y || !u || !v || w <= 0 || h <= 0 || yStride < w || uvPixel < 1 || uvStride < (w / 2 - 1) * uvPixel + 1) return -1;
    // Each plane must hold every byte the frame's last row reaches.
    if (env->GetDirectBufferCapacity(yBuf) < (jlong) (h - 1) * yStride + w) return -2;
    const jlong uvNeed = (jlong) (h / 2 - 1) * uvStride + (jlong) (w / 2 - 1) * uvPixel + 1;
    if (env->GetDirectBufferCapacity(uBuf) < uvNeed || env->GetDirectBufferCapacity(vBuf) < uvNeed) return -2;
    jfloat qv[9];
    env->GetFloatArrayRegion(q, 0, 9, qv);
    float out[8] = {0, 0, 0, 0, 0, 1, 0, 0};
    const int n = pano::add(*p, y, yStride, u, v, uvStride, uvPixel, w, h, qv, fx, fy, cx, cy, refine == JNI_TRUE, out);
    if (info && env->GetArrayLength(info) >= 8) env->SetFloatArrayRegion(info, 0, 8, out);
    return n;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoBounds(JNIEnv *env, jclass, jlong handle, jboolean inner, jintArray box) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !box || env->GetArrayLength(box) < 4) return -1;
    int b[4];
    if (!(inner == JNI_TRUE ? pano::inner(*p, b) : pano::bounds(*p, b))) return 0;
    const jint v[4] = {b[0], b[1], b[2], b[3]};
    env->SetIntArrayRegion(box, 0, 4, v);
    return 1;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoPreview(JNIEnv *env, jclass, jlong handle, jintArray out, jint ow, jint oh, jint x0, jint y0, jint x1,
                                                        jint y1) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !out || ow <= 0 || oh <= 0 || env->GetArrayLength(out) < ow * oh || x1 < x0 || y1 < y0) return -1;
    std::vector<uint32_t> tmp((size_t) ow * oh);
    pano::preview(*p, tmp.data(), ow, oh, x0, y0, x1, y1);
    env->SetIntArrayRegion(out, 0, ow * oh, (const jint *) tmp.data());
    return 0;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoFinish(JNIEnv *env, jclass, jlong handle, jobject bitmap, jint x0, jint y0, jint turn) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !bitmap) return -1;
    AndroidBitmapInfo bi;
    if (AndroidBitmap_getInfo(env, bitmap, &bi) != ANDROID_BITMAP_RESULT_SUCCESS || bi.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -2;
    void *px = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &px) != ANDROID_BITMAP_RESULT_SUCCESS || !px) return -3;
    const bool quarter = turn == 90 || turn == 270;
    pano::finish(*p, (uint8_t *) px, (int) bi.stride, (int) (quarter ? bi.height : bi.width), (int) (quarter ? bi.width : bi.height), x0, y0, turn);
    AndroidBitmap_unlockPixels(env, bitmap);
    return 0;
}

JNIEXPORT jfloat JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoSettle(JNIEnv *, jclass, jlong handle) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p) return 0;
    const int passes = pano::settle(*p);
    // The focal length's factor it settled on; negative when nothing was laid again.
    return passes > 0 ? p->lens : -1.f;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoSmall(JNIEnv *env, jclass, jobject yBuf, jint yStride, jint w, jint h, jobject outBuf) {
    if (!yBuf || !outBuf || w < 64 || h < 64 || yStride < w) return -1;
    auto *y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!y || !out) return -1;
    if (env->GetDirectBufferCapacity(yBuf) < (jlong) (h - 1) * yStride + w) return -2;
    if (env->GetDirectBufferCapacity(outBuf) < (jlong) (w / 8) * (h / 8)) return -2;
    try {
        pano::small(y, yStride, w, h, out);
    } catch (...) {
        return -3;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoShift(JNIEnv *env, jclass, jobject aBuf, jobject bBuf, jint sw, jint sh, jfloatArray out) {
    if (!aBuf || !bBuf || !out || sw < 32 || sh < 32 || env->GetArrayLength(out) < 3) return -1;
    auto *a = (const uint8_t *) env->GetDirectBufferAddress(aBuf);
    auto *b = (const uint8_t *) env->GetDirectBufferAddress(bBuf);
    if (!a || !b) return -1;
    if (env->GetDirectBufferCapacity(aBuf) < (jlong) sw * sh || env->GetDirectBufferCapacity(bBuf) < (jlong) sw * sh) return -2;
    float r[3] = {0, 0, 0};
    try {
        pano::shift(a, b, sw, sh, r);
    } catch (...) {
        return -3;
    }
    env->SetFloatArrayRegion(out, 0, 3, r);
    return 0;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoCompose(JNIEnv *env, jclass, jlong handle, jfloat scale, jfloatArray info) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !info || env->GetArrayLength(info) < 16) return -1;
    float out[16] = {0};
    const int rc = pano::compose(*p, scale, out);
    env->SetFloatArrayRegion(info, 0, 16, out);
    return rc;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoComposeBounds(JNIEnv *env, jclass, jlong handle, jboolean inner, jintArray box) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !box || env->GetArrayLength(box) < 4) return -1;
    int b[4] = {0, 0, -1, -1};
    if (!pano::composeBounds(*p, inner == JNI_TRUE, b)) return 0;
    env->SetIntArrayRegion(box, 0, 4, (const jint *) b);
    return 1;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoComposeFinish(JNIEnv *env, jclass, jlong handle, jobject bitmap, jint x0, jint y0) {
    auto *p = (pano::Pano *) (intptr_t) handle;
    if (!p || !bitmap) return -1;
    AndroidBitmapInfo bi;
    if (AndroidBitmap_getInfo(env, bitmap, &bi) != ANDROID_BITMAP_RESULT_SUCCESS || bi.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -2;
    void *px = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &px) != ANDROID_BITMAP_RESULT_SUCCESS || !px) return -3;
    const int rc = pano::composeFinish(*p, (uint8_t *) px, (int) bi.stride, (int) bi.width, (int) bi.height, x0, y0);
    AndroidBitmap_unlockPixels(env, bitmap);
    return rc;
}

JNIEXPORT void JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_panoFree(JNIEnv *, jclass, jlong handle) {
    delete (pano::Pano *) (intptr_t) handle;
}

} // extern "C"
#endif
