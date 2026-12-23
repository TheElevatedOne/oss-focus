// OSS Focus image processing: multi-frame merge (YUV and Bayer RAW) and exposure fusion.
// Plain C++17, no dependencies. All buffers come from Java as direct ByteBuffers.
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

#include <pthread.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "focusproc", __VA_ARGS__)
#else
// Host build for the test harness (tools/native-check).
#include <cstdio>
#define LOGI(...) (std::printf(__VA_ARGS__), std::printf("\n"))
#endif

namespace {

struct Plane8 {
    int w = 0, h = 0;
    std::vector<uint8_t> d;
};

void downBox(const uint8_t *src, int sw, int sh, int stride, Plane8 &out) {
    out.w = sw / 2;
    out.h = sh / 2;
    out.d.resize((size_t) out.w * out.h);
    for (int y = 0; y < out.h; y++) {
        const uint8_t *a = src + (size_t) (2 * y) * stride;
        const uint8_t *b = a + stride;
        uint8_t *o = &out.d[(size_t) y * out.w];
        for (int x = 0; x < out.w; x++) {
            o[x] = (uint8_t) ((a[2 * x] + a[2 * x + 1] + b[2 * x] + b[2 * x + 1] + 2) >> 2);
        }
    }
}

// lv[0] is the working resolution (the unit of all offsets), every further level halves it.
struct Pyr {
    std::vector<Plane8> lv;
};

void finishPyr(Pyr &p) {
    while (p.lv.size() < 7 && p.lv.back().w > 96 && p.lv.back().h > 96) {
        Plane8 next;
        const Plane8 &prev = p.lv.back();
        downBox(prev.d.data(), prev.w, prev.h, prev.w, next);
        p.lv.push_back(std::move(next));
    }
}

// Mean absolute difference between A and B sampled at (x+dx, y+dy); gain256 scales B (exposure matching).
uint32_t sad(const Plane8 &A, const Plane8 &B, int dx, int dy, int x0, int y0, int x1, int y1, int step, int gain256) {
    x0 = std::max(x0, std::max(0, -dx));
    y0 = std::max(y0, std::max(0, -dy));
    x1 = std::min(x1, std::min(A.w, B.w - dx));
    y1 = std::min(y1, std::min(A.h, B.h - dy));
    if (x1 - x0 < step * 4 || y1 - y0 < step * 4) return UINT32_MAX;
    uint64_t sum = 0;
    uint32_t n = 0;
    for (int y = y0; y < y1; y += step) {
        const uint8_t *a = &A.d[(size_t) y * A.w];
        const uint8_t *b = &B.d[(size_t) (y + dy) * B.w + dx];
        if (gain256 == 256) {
            for (int x = x0; x < x1; x += step) {
                sum += (uint32_t) std::abs((int) a[x] - (int) b[x]);
                n++;
            }
        } else {
            for (int x = x0; x < x1; x += step) {
                int v = std::min(255, (b[x] * gain256) >> 8);
                sum += (uint32_t) std::abs((int) a[x] - v);
                n++;
            }
        }
    }
    return n ? (uint32_t) (sum * 256 / n) : UINT32_MAX;
}

// Coarse-to-fine translation of the whole frame, in lv[0] pixels.
void globalAlign(const Pyr &R, const Pyr &F, int gain256, int &outDx, int &outDy) {
    int top = (int) std::min(R.lv.size(), F.lv.size()) - 1;
    int bx = 0, by = 0;
    for (int l = top; l >= 0; l--) {
        const Plane8 &a = R.lv[l];
        const Plane8 &b = F.lv[l];
        int radius = (l == top) ? 6 : 1;
        int step = std::max(1, a.w / 320);
        int margin = a.w / 16;
        uint32_t best = UINT32_MAX;
        int cx = bx, cy = by;
        for (int dy = by - radius; dy <= by + radius; dy++) {
            for (int dx = bx - radius; dx <= bx + radius; dx++) {
                uint32_t s = sad(a, b, dx, dy, margin, margin, a.w - margin, a.h - margin, step, gain256);
                // Prefer the smaller motion when two candidates are equally good.
                if (s < best || (s == best && std::abs(dx) + std::abs(dy) < std::abs(cx) + std::abs(cy))) {
                    best = s;
                    cx = dx;
                    cy = dy;
                }
            }
        }
        bx = cx;
        by = cy;
        if (l > 0) {
            bx *= 2;
            by *= 2;
        }
    }
    outDx = bx;
    outDy = by;
}

constexpr int TILE = 32; // in lv[0] pixels
// Super resolution: how far a sample reaches, as the sigma of its weight in pixels of one frame.
// (0.45 and the sharpening below gave the smallest error against known scenes: tools/native-check/super.cpp.)
constexpr float SUPER_SIGMA = 0.45f;
// ... and how much of the contrast the finest detail lost on the way is given back at the end; below zero:
// by the noise, from 1.0 for clean frames down to 0.4 for noisy ones.
constexpr float SUPER_SHARPEN = -1.0f;

struct Offsets {
    int tx = 0, ty = 0;
    std::vector<int16_t> d; // dx, dy per tile, lv[0] pixels
};

// One tile on one level: the best offset within `radius` of the start (sx, sy). The start is only left for a
// clear win (a fifth less difference); flat or dark tiles would follow the noise otherwise. `sure`, where asked
// for, says whether the picture in the tile pins the offset down (two pixels away things are clearly worse),
// and (fx, fy) is then the offset to a part of a pixel, read off the differences beside the best one.
void searchTile(const Plane8 &a, const Plane8 &b, int x0, int y0, int x1, int y1, int radius, int step, int gain256, int &sx, int &sy,
                bool *sure, float *fx, float *fy) {
    if (sure) *sure = false;
    const int ox = sx, oy = sy;
    const uint32_t base = sad(a, b, ox, oy, x0, y0, x1, y1, step, gain256);
    if (base == UINT32_MAX) return;
    if (base <= 256 && !sure) return; // already perfect
    const int side = 2 * radius + 1;
    uint32_t all[121];
    if (side * side > 121) return;
    uint32_t best = base;
    int bx = 0, by = 0;
    for (int dy = -radius; dy <= radius; dy++) {
        for (int dx = -radius; dx <= radius; dx++) {
            const uint32_t v = (dx == 0 && dy == 0) ? base : sad(a, b, ox + dx, oy + dy, x0, y0, x1, y1, step, gain256);
            all[(dy + radius) * side + dx + radius] = v;
            if (v < best) {
                best = v;
                bx = dx;
                by = dy;
            }
        }
    }
    // Whether the picture pins an offset down: everything two pixels or more away from it is worse by more than
    // noise can make it. The mean of n absolute differences wanders by about three quarters of itself over the
    // root of n; six times that is no accident, also not for the least of a hundred tries.
    const int count = std::max(1, ((x1 - x0) / step) * ((y1 - y0) / step));
    auto pinned = [&](int px, int py, uint32_t at) {
        uint32_t away = UINT32_MAX;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (std::abs(dx - px) < 2 && std::abs(dy - py) < 2) continue;
                away = std::min(away, all[(dy + radius) * side + dx + radius]);
            }
        }
        if (away == UINT32_MAX || away <= at) return false;
        return (double) (away - at) >= std::max(16.0, 4.5 * (double) at / std::sqrt((double) count));
    };
    uint32_t kept = base;
    int kx = 0, ky = 0;
    bool pin = false;
    if (sure && best < base && pinned(bx, by, best)) {
        // Sure of the best place: taken as it is, also when it is only a little better than the start.
        kx = bx;
        ky = by;
        kept = best;
        pin = true;
    } else if (base > 256 && (uint64_t) best * 10 <= (uint64_t) base * 8) {
        kx = bx;
        ky = by;
        kept = best;
    }
    sx = ox + kx;
    sy = oy + ky;
    if (!sure) return;
    *sure = pin || pinned(kx, ky, kept);
    *fx = (float) sx;
    *fy = (float) sy;
    if (!*sure) return;
    // Summed absolute differences fall off in straight lines on either side of the true offset: where the two
    // lines of equal slope meet is the offset to a part of a pixel.
    auto part = [&](int i0, int i1, int i2) {
        const uint32_t l = all[i0], m = all[i1], r = all[i2];
        if (l == UINT32_MAX || r == UINT32_MAX || m == UINT32_MAX) return 0.0f;
        const double den = (double) std::max(l, r) - (double) m;
        if (den <= 1e-6) return 0.0f;
        return (float) std::clamp(0.5 * ((double) l - (double) r) / den, -0.5, 0.5);
    };
    const int c = (ky + radius) * side + kx + radius;
    if (std::abs(kx) < radius) *fx += part(c - 1, c, c + 1);
    if (std::abs(ky) < radius) *fy += part(c - side, c, c + side);
}

// The offsets of the tiles that are sure of theirs, made into a field for every tile: round each tile a plane
// is laid through the sure ones near it, the nearer the more they count. A picture that turned or stretched
// comes out right to a part of a pixel, also where a tile shows nothing itself (dark sky between the stars).
// Five fields: from the tiles all round, and from those above, below, left and right of the tile only. Where
// two things move differently (a sky over still ground) the field from all round is neither; one of the
// one-sided ones is right, and the tile's own picture says which. NaN where no sure tile is on that side.
constexpr int SIDES = 5;

void smoothField(const std::vector<float> &d, const std::vector<uint8_t> &sure, int tx, int ty, std::vector<float> out[SIDES]) {
    for (int k = 0; k < SIDES; k++) out[k].assign((size_t) tx * ty * 2, std::numeric_limits<float>::quiet_NaN());
    const int R = 3;
    struct Acc {
        double sw = 0, sp = 0, sq = 0, spp = 0, spq = 0, sqq = 0;
        double bu[3] = {0, 0, 0}, bv[3] = {0, 0, 0};
        int count = 0;
    };
    for (int j = 0; j < ty; j++) {
        for (int i = 0; i < tx; i++) {
            Acc acc[SIDES];
            for (int q = std::max(0, j - R); q <= std::min(ty - 1, j + R); q++) {
                for (int p = std::max(0, i - R); p <= std::min(tx - 1, i + R); p++) {
                    if (!sure[(size_t) q * tx + p]) continue;
                    const double dp = p - i, dq = q - j;
                    const double w = std::exp(-(dp * dp + dq * dq) / (2 * 1.5 * 1.5));
                    const double u = d[((size_t) q * tx + p) * 2], v = d[((size_t) q * tx + p) * 2 + 1];
                    const bool in[SIDES] = {true, q < j, q > j, p < i, p > i};
                    for (int k = 0; k < SIDES; k++) {
                        if (!in[k]) continue;
                        Acc &c = acc[k];
                        c.sw += w;
                        c.sp += w * dp;
                        c.sq += w * dq;
                        c.spp += w * dp * dp;
                        c.spq += w * dp * dq;
                        c.sqq += w * dq * dq;
                        c.bu[0] += w * u;
                        c.bu[1] += w * u * dp;
                        c.bu[2] += w * u * dq;
                        c.bv[0] += w * v;
                        c.bv[1] += w * v * dp;
                        c.bv[2] += w * v * dq;
                        c.count++;
                    }
                }
            }
            for (int k = 0; k < SIDES; k++) {
                const Acc &c = acc[k];
                if (c.count < (k == 0 ? 1 : 2) || c.sw < 0.05) continue;
                float u = (float) (c.bu[0] / c.sw), v = (float) (c.bv[0] / c.sw);
                if (c.count >= 4) {
                    // A little weight on "no slope" keeps a few tiles in a row from tilting the plane at will.
                    const double lam = (k == 0 ? 0.15 : 0.6) * c.sw;
                    const double A[3][3] = {{c.sw, c.sp, c.sq}, {c.sp, c.spp + lam, c.spq}, {c.sq, c.spq, c.sqq + lam}};
                    const double det = A[0][0] * (A[1][1] * A[2][2] - A[1][2] * A[2][1]) - A[0][1] * (A[1][0] * A[2][2] - A[1][2] * A[2][0]) +
                                       A[0][2] * (A[1][0] * A[2][1] - A[1][1] * A[2][0]);
                    if (std::fabs(det) > 1e-9) {
                        auto first = [&](const double r[3]) {
                            return (r[0] * (A[1][1] * A[2][2] - A[1][2] * A[2][1]) - A[0][1] * (r[1] * A[2][2] - A[1][2] * r[2]) +
                                    A[0][2] * (r[1] * A[2][1] - A[1][1] * r[2])) / det;
                        };
                        u = (float) first(c.bu);
                        v = (float) first(c.bv);
                    }
                }
                out[k][((size_t) j * tx + i) * 2] = u;
                out[k][((size_t) j * tx + i) * 2 + 1] = v;
            }
        }
    }
}

// Of a few offsets a tile could start from, the first in the list that is as good as the best of them, as far as
// the noise lets one tell (one and a half times what the mean difference wanders by).
int pickStart(const Plane8 &a, const Plane8 &b, int x0, int y0, int x1, int y1, int step, int gain256, const int *cx, const int *cy, int n) {
    if (n <= 1) return 0;
    uint32_t v[8];
    uint32_t least = UINT32_MAX;
    for (int k = 0; k < n; k++) {
        bool seen = false;
        for (int q = 0; q < k; q++) {
            if (cx[q] == cx[k] && cy[q] == cy[k]) {
                v[k] = v[q];
                seen = true;
                break;
            }
        }
        if (!seen) v[k] = sad(a, b, cx[k], cy[k], x0, y0, x1, y1, step, gain256);
        least = std::min(least, v[k]);
    }
    if (least == UINT32_MAX) return 0;
    const int count = std::max(1, ((x1 - x0) / step) * ((y1 - y0) / step));
    const double slack = std::max(8.0, 1.5 * 0.75 * (double) least / std::sqrt((double) count));
    for (int k = 0; k < n; k++) {
        if (v[k] != UINT32_MAX && (double) v[k] <= (double) least + slack) return k;
    }
    return 0;
}

// Per-tile motion around the global offset, found coarse to fine: tiles four times the size on the frame
// shrunk four times first (they see far: a hand that rolled, a night sky that turned), then twice the size,
// then the tile itself. Every tile starts from the field the sure tiles above it make together, or from what
// the one tile above it found, whichever fits its own picture.
void tileAlign(const Pyr &R, const Pyr &F, int gain256, Offsets &o) {
    const Plane8 &a = R.lv[0];
    int gx, gy;
    globalAlign(R, F, gain256, gx, gy);
    o.tx = (a.w + TILE - 1) / TILE;
    o.ty = (a.h + TILE - 1) / TILE;
    o.d.assign((size_t) o.tx * o.ty * 2, 0);
    const int top = std::min(2, (int) std::min(R.lv.size(), F.lv.size()) - 1);
    // The level before: what each tile found, and the fields of its sure tiles; in that level's pixels.
    std::vector<int16_t> prev;
    std::vector<float> field[SIDES];
    int ptx = 0, pty = 0;
    int sureTiles = 0, filled = 0;
    for (int l = top; l >= 0; l--) {
        const Plane8 &ra = R.lv[l];
        const Plane8 &fb = F.lv[l];
        const int tx = (ra.w + TILE - 1) / TILE, ty = (ra.h + TILE - 1) / TILE;
        std::vector<int16_t> cur((size_t) tx * ty * 2);
        std::vector<float> sub((size_t) tx * ty * 2);
        std::vector<uint8_t> sure((size_t) tx * ty);
        const int st = l == 0 ? 2 : 1;
        for (int j = 0; j < ty; j++) {
            for (int i = 0; i < tx; i++) {
                int sx, sy;
                const int x0 = i * TILE, y0 = j * TILE;
                const int x1 = std::min(ra.w, x0 + TILE), y1 = std::min(ra.h, y0 + TILE);
                if (l == top) {
                    // The whole frame's offset, in this level's pixels.
                    sx = gx >= 0 ? (gx + (1 << l) / 2) >> l : -((-gx + (1 << l) / 2) >> l);
                    sy = gy >= 0 ? (gy + (1 << l) / 2) >> l : -((-gy + (1 << l) / 2) >> l);
                } else {
                    int cx[SIDES + 1], cy[SIDES + 1], n = 0;
                    // The fields at this tile's middle, between the middles of the four tiles above it.
                    const int pi = (i & 1) ? i / 2 : i / 2 - 1, pj = (j & 1) ? j / 2 : j / 2 - 1;
                    const float fu = (i & 1) ? 0.25f : 0.75f, fv = (j & 1) ? 0.25f : 0.75f;
                    const int i0 = std::clamp(pi, 0, ptx - 1), i1 = std::clamp(pi + 1, 0, ptx - 1);
                    const int j0 = std::clamp(pj, 0, pty - 1), j1 = std::clamp(pj + 1, 0, pty - 1);
                    const size_t parent = ((size_t) std::min(j / 2, pty - 1) * ptx + std::min(i / 2, ptx - 1)) * 2;
                    for (int k = 0; k < SIDES; k++) {
                        float m[2];
                        bool have = true;
                        for (int c = 0; c < 2; c++) {
                            const float v00 = field[k][((size_t) j0 * ptx + i0) * 2 + c], v10 = field[k][((size_t) j0 * ptx + i1) * 2 + c];
                            const float v01 = field[k][((size_t) j1 * ptx + i0) * 2 + c], v11 = field[k][((size_t) j1 * ptx + i1) * 2 + c];
                            m[c] = (1 - fv) * ((1 - fu) * v00 + fu * v10) + fv * ((1 - fu) * v01 + fu * v11);
                            if (std::isnan(m[c])) have = false;
                        }
                        if (have) {
                            cx[n] = (int) std::lround(m[0] * 2);
                            cy[n] = (int) std::lround(m[1] * 2);
                            n++;
                        }
                        if (k == 0) {
                            // Second in line: what the one tile above found (right beside something that moved by itself).
                            cx[n] = prev[parent] * 2;
                            cy[n] = prev[parent + 1] * 2;
                            n++;
                        }
                    }
                    const int k = pickStart(ra, fb, x0, y0, x1, y1, st, gain256, cx, cy, n);
                    sx = cx[k];
                    sy = cy[k];
                }
                bool s = false;
                float fx = 0, fy = 0;
                const int radius = l == top && l > 0 ? 5 : 2;
                searchTile(ra, fb, x0, y0, x1, y1, radius, st, gain256, sx, sy, &s, &fx, &fy);
                cur[((size_t) j * tx + i) * 2] = (int16_t) sx;
                cur[((size_t) j * tx + i) * 2 + 1] = (int16_t) sy;
                sure[(size_t) j * tx + i] = s ? 1 : 0;
                sub[((size_t) j * tx + i) * 2] = s ? fx : (float) sx;
                sub[((size_t) j * tx + i) * 2 + 1] = s ? fy : (float) sy;
            }
        }
        smoothField(sub, sure, tx, ty, field);
#ifdef ALIGN_DEBUG
        std::printf("level %d (%dx%d), offsets in its pixels; * = sure\n", l, tx, ty);
        for (int j = 0; j < ty; j++) {
            for (int i = 0; i < tx; i++) std::printf("%3d,%2d%c ", cur[((size_t) j * tx + i) * 2], cur[((size_t) j * tx + i) * 2 + 1], sure[(size_t) j * tx + i] ? '*' : ' ');
            std::printf("\n");
        }
#endif
        if (l == 0) {
            // The last word: a tile that shows nothing itself goes with the sure tiles round it, now known to the
            // working plane's own pixels, unless its picture is against that.
            for (int j = 0; j < ty; j++) {
                for (int i = 0; i < tx; i++) {
                    const size_t at = (size_t) j * tx + i;
                    if (sure[at]) {
                        sureTiles++;
                        continue;
                    }
                    int cx[SIDES + 1], cy[SIDES + 1], n = 0;
                    for (int k = 0; k < SIDES; k++) {
                        if (std::isnan(field[k][at * 2]) || std::isnan(field[k][at * 2 + 1])) continue;
                        cx[n] = (int) std::lround(field[k][at * 2]);
                        cy[n] = (int) std::lround(field[k][at * 2 + 1]);
                        n++;
                    }
                    if (n == 0) continue;
                    cx[n] = cur[at * 2];
                    cy[n] = cur[at * 2 + 1];
                    n++;
                    const int x0 = i * TILE, y0 = j * TILE;
                    const int x1 = std::min(ra.w, x0 + TILE), y1 = std::min(ra.h, y0 + TILE);
                    const int k = pickStart(ra, fb, x0, y0, x1, y1, st, gain256, cx, cy, n);
                    if (cx[k] != cur[at * 2] || cy[k] != cur[at * 2 + 1]) filled++;
                    cur[at * 2] = (int16_t) cx[k];
                    cur[at * 2 + 1] = (int16_t) cy[k];
                }
            }
        }
        prev.swap(cur);
        ptx = tx;
        pty = ty;
    }
    // prev is level 0 now, one entry per tile of the working plane.
    int far = 0;
    for (int j = 0; j < o.ty; j++) {
        for (int i = 0; i < o.tx; i++) {
            const size_t src = ((size_t) std::min(j, pty - 1) * ptx + std::min(i, ptx - 1)) * 2;
            const size_t dst = ((size_t) j * o.tx + i) * 2;
            o.d[dst] = prev[src];
            o.d[dst + 1] = prev[src + 1];
            far = std::max(far, std::max(std::abs(prev[src] - gx), std::abs(prev[src + 1] - gy)));
        }
    }
    LOGI("align: global %d,%d (%dx%d tiles, up to %d from it; %d sure of their own, %d of the others went with those round them)", gx, gy, o.tx, o.ty, far,
         sureTiles, filled);
}

// Where a 2x2 block of the working plane takes its samples from in another frame: the offsets of the four
// tiles whose middles lie round it, each with the share it has there. Where those tiles moved by different
// amounts each offset is tried and the results are mixed by the shares, so that no edge shows where one tile
// ends and the next begins. Shares are out of 256.
struct Blend {
    int n;
    int dx[4], dy[4], w[4];
};

static_assert(TILE == 32, "blendAt shifts by the tile size");

inline void blendAt(const Offsets &o, int bx, int by, Blend &b) {
    const int px = 2 * bx + 1 - TILE, py = 2 * by + 1 - TILE; // half pixels from the first tile's middle
    int tx0 = px >> 6, ty0 = py >> 6;
    int u = (px & 63) * 4, v = (py & 63) * 4;
    int tx1 = tx0 + 1, ty1 = ty0 + 1;
    if (tx0 < 0) tx0 = 0;
    if (ty0 < 0) ty0 = 0;
    if (tx1 >= o.tx) tx1 = o.tx - 1;
    if (ty1 >= o.ty) ty1 = o.ty - 1;
    if (tx0 > tx1) tx0 = tx1;
    if (ty0 > ty1) ty0 = ty1;
    const int16_t *d00 = &o.d[((size_t) ty0 * o.tx + tx0) * 2];
    const int16_t *d10 = &o.d[((size_t) ty0 * o.tx + tx1) * 2];
    const int16_t *d01 = &o.d[((size_t) ty1 * o.tx + tx0) * 2];
    const int16_t *d11 = &o.d[((size_t) ty1 * o.tx + tx1) * 2];
    b.dx[0] = d00[0];
    b.dy[0] = d00[1];
    if (d00[0] == d10[0] && d00[1] == d10[1] && d00[0] == d01[0] && d00[1] == d01[1] && d00[0] == d11[0] && d00[1] == d11[1]) {
        b.n = 1;
        b.w[0] = 256;
        return;
    }
    b.n = 4;
    b.w[0] = ((256 - u) * (256 - v)) >> 8;
    b.dx[1] = d10[0];
    b.dy[1] = d10[1];
    b.w[1] = (u * (256 - v)) >> 8;
    b.dx[2] = d01[0];
    b.dy[2] = d01[1];
    b.w[2] = ((256 - u) * v) >> 8;
    b.dx[3] = d11[0];
    b.dy[3] = d11[1];
    b.w[3] = (u * v) >> 8;
}

inline uint8_t clamp8(int v) { return (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v)); }

// Lifts the shadows of a dark scene: gamma chosen from the mean, limited by `tone`.
void nightTone(uint8_t *out, int w, int h, float tone) {
    if (tone <= 0.01f) return;
    const int hw = w / 2, hh = h / 2;
    const size_t ySize = (size_t) w * h;
    uint8_t *oC = out + ySize;
    uint64_t sum = 0;
    for (size_t i = 0; i < ySize; i += 7) sum += out[i];
    float mean = (float) sum / (float) ((ySize + 6) / 7) / 255.0f;
    float target = 0.42f;
    float gamma = 1.0f;
    if (mean > 0.004f && mean < target) gamma = std::log(target) / std::log(mean);
    gamma = std::max(gamma, 1.0f - 0.45f * std::min(1.0f, tone));
    if (gamma >= 0.995f) return;
    uint8_t lut[256];
    int cs[256]; // chroma gain, 8.8
    for (int i = 0; i < 256; i++) {
        float v = std::pow(i / 255.0f, gamma) * 255.0f;
        lut[i] = clamp8((int) (v + 0.5f));
        cs[i] = i < 4 ? 256 : std::min(640, (int) (256.0f * std::sqrt(v / (float) i)));
    }
    for (int by = 0; by < hh; by++) {
        for (int bx = 0; bx < hw; bx++) {
            uint8_t *o0 = out + (size_t) (2 * by) * w + 2 * bx;
            int m = (o0[0] + o0[1] + o0[w] + o0[w + 1] + 2) >> 2;
            o0[0] = lut[o0[0]];
            o0[1] = lut[o0[1]];
            o0[w] = lut[o0[w]];
            o0[w + 1] = lut[o0[w + 1]];
            uint8_t *oc = oC + (size_t) by * w + 2 * bx;
            oc[0] = clamp8(128 + (((oc[0] - 128) * cs[m]) >> 8));
            oc[1] = clamp8(128 + (((oc[1] - 128) * cs[m]) >> 8));
        }
    }
    LOGI("night tone: mean %.3f gamma %.3f", mean, gamma);
}

// ---------------------------------------------------------------------------------------------------------
// YUV stack: N frames of the same exposure -> one cleaner NV21 frame.
// ---------------------------------------------------------------------------------------------------------
int mergeNv21(const std::vector<const uint8_t *> &frames, int w, int h, int ref, float sigma, float tone, uint8_t *out) {
    const int n = (int) frames.size();
    const int hw = w / 2, hh = h / 2;
    const size_t ySize = (size_t) w * h;
    std::vector<Pyr> pyr(n);
    for (int i = 0; i < n; i++) {
        pyr[i].lv.resize(1);
        downBox(frames[i], w, h, w, pyr[i].lv[0]);
        finishPyr(pyr[i]);
    }
    std::vector<Offsets> offs(n);
    for (int i = 0; i < n; i++) {
        if (i != ref) tileAlign(pyr[ref], pyr[i], 256, offs[i]);
    }
    // Weight of a frame sample by how far its 2x2 mean is from the reference: 1 inside the noise, 0 for motion.
    int wlut[256];
    float t = std::max(1.0f, sigma * 1.5f);
    for (int d = 0; d < 256; d++) {
        float x = (d - t) / (2.0f * t);
        wlut[d] = (int) (256.0f * (x <= 0 ? 1.0f : (x >= 1 ? 0.0f : 1.0f - x)));
    }
    memcpy(out, frames[ref], ySize + (size_t) hw * hh * 2 + ((size_t) w * h / 2 - (size_t) hw * hh * 2));
    const Plane8 &rh = pyr[ref].lv[0];
    const uint8_t *rY = frames[ref];
    const uint8_t *rC = frames[ref] + ySize;
    uint8_t *oC = out + ySize;
    for (int by = 0; by < hh; by++) {
        for (int bx = 0; bx < hw; bx++) {
            int rv = rh.d[(size_t) by * hw + bx];
            const uint8_t *r0 = rY + (size_t) (2 * by) * w + 2 * bx;
            uint32_t a0 = r0[0] << 8, a1 = r0[1] << 8, a2 = r0[w] << 8, a3 = r0[w + 1] << 8;
            const uint8_t *rc = rC + (size_t) by * w + 2 * bx;
            uint32_t av = rc[0] << 8, au = rc[1] << 8;
            uint32_t ws = 256;
            for (int f = 0; f < n; f++) {
                if (f == ref) continue;
                Blend bl;
                blendAt(offs[f], bx, by, bl);
                for (int k = 0; k < bl.n; k++) {
                    if (!bl.w[k]) continue;
                    int sx = bx + bl.dx[k], sy = by + bl.dy[k];
                    if (sx < 0 || sy < 0 || sx >= hw || sy >= hh) continue;
                    int wgt = wlut[std::abs(rv - (int) pyr[f].lv[0].d[(size_t) sy * hw + sx])];
                    if (bl.n > 1) wgt = (wgt * bl.w[k]) >> 8;
                    if (!wgt) continue;
                    const uint8_t *p = frames[f] + (size_t) (2 * sy) * w + 2 * sx;
                    a0 += wgt * p[0];
                    a1 += wgt * p[1];
                    a2 += wgt * p[w];
                    a3 += wgt * p[w + 1];
                    const uint8_t *c = frames[f] + ySize + (size_t) sy * w + 2 * sx;
                    av += wgt * c[0];
                    au += wgt * c[1];
                    ws += wgt;
                }
            }
            uint32_t half = ws >> 1;
            uint8_t *o0 = out + (size_t) (2 * by) * w + 2 * bx;
            o0[0] = (uint8_t) ((a0 + half) / ws);
            o0[1] = (uint8_t) ((a1 + half) / ws);
            o0[w] = (uint8_t) ((a2 + half) / ws);
            o0[w + 1] = (uint8_t) ((a3 + half) / ws);
            uint8_t *oc = oC + (size_t) by * w + 2 * bx;
            oc[0] = (uint8_t) ((av + half) / ws);
            oc[1] = (uint8_t) ((au + half) / ws);
        }
    }
    nightTone(out, w, h, tone);
    return 0;
}

template<typename Fn>
void parallelFor(int n, Fn fn) {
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
        // The last part, and any part no thread could be had for, runs here.
        if (i < t - 1 && pthread_create(&th[i], nullptr, run, &parts[i]) == 0) started[i] = 1;
        else (*parts[i].fn)(parts[i].a, parts[i].b);
    }
    for (int i = 0; i < t; i++) if (started[i]) pthread_join(th[i], nullptr);
}

// ---------------------------------------------------------------------------------------------------------
// A stack that grows frame by frame: the same merge as mergeNv21, but only the sums are kept, so that a
// minute or four of long exposures (stars) need no more memory than five frames. The first frame is the
// one all others are laid on.
// ---------------------------------------------------------------------------------------------------------
struct Stack {
    int w = 0, h = 0, n = 0;
    std::vector<uint8_t> ref;
    Pyr pyr;
    std::vector<uint32_t> ySum; // per pixel; a frame counts up to 256
    std::vector<uint32_t> cSum; // V and U per 2x2 block
    std::vector<uint16_t> ws;   // per 2x2 block
    int wlut[256];
};

constexpr int STACK_MOST = 250; // 250 * 256 still fits the 16 bit weights

Stack *stackBegin(const uint8_t *frame, int w, int h, float sigma) {
    if (!frame || w < 64 || h < 64 || (w & 1) || (h & 1)) return nullptr;
    auto *s = new Stack();
    s->w = w;
    s->h = h;
    const int hw = w / 2, hh = h / 2;
    const size_t ySize = (size_t) w * h;
    s->ref.assign(frame, frame + ySize + ySize / 2);
    s->pyr.lv.resize(1);
    downBox(frame, w, h, w, s->pyr.lv[0]);
    finishPyr(s->pyr);
    s->ySum.resize(ySize);
    s->cSum.resize((size_t) hw * hh * 2);
    s->ws.assign((size_t) hw * hh, 256);
    for (size_t i = 0; i < ySize; i++) s->ySum[i] = (uint32_t) frame[i] << 8;
    for (int by = 0; by < hh; by++) {
        const uint8_t *c = frame + ySize + (size_t) by * w;
        uint32_t *o = &s->cSum[(size_t) by * hw * 2];
        for (int i = 0; i < hw * 2; i++) o[i] = (uint32_t) c[i] << 8;
    }
    const float t = std::max(1.0f, sigma * 1.5f);
    for (int d = 0; d < 256; d++) {
        const float x = (d - t) / (2.0f * t);
        s->wlut[d] = (int) (256.0f * (x <= 0 ? 1.0f : (x >= 1 ? 0.0f : 1.0f - x)));
    }
    s->n = 1;
    return s;
}

// Lays one more frame on the first and adds it to the sums. Returns how many frames the stack holds.
int stackAdd(Stack &s, const uint8_t *frame) {
    if (!frame) return -1;
    if (s.n >= STACK_MOST) return s.n;
    const int w = s.w, h = s.h, hw = w / 2, hh = h / 2;
    const size_t ySize = (size_t) w * h;
    Pyr fp;
    fp.lv.resize(1);
    downBox(frame, w, h, w, fp.lv[0]);
    finishPyr(fp);
    Offsets offs;
    tileAlign(s.pyr, fp, 256, offs);
    const Plane8 &rh = s.pyr.lv[0];
    const Plane8 &fh = fp.lv[0];
    parallelFor(hh, [&](int from, int to) {
        for (int by = from; by < to; by++)
        for (int bx = 0; bx < hw; bx++) {
            const int rv = rh.d[(size_t) by * hw + bx];
            Blend bl;
            blendAt(offs, bx, by, bl);
            uint32_t *y0 = &s.ySum[(size_t) (2 * by) * w + 2 * bx];
            uint32_t *c0 = &s.cSum[((size_t) by * hw + bx) * 2];
            uint32_t add = 0;
            for (int k = 0; k < bl.n; k++) {
                if (!bl.w[k]) continue;
                const int sx = bx + bl.dx[k], sy = by + bl.dy[k];
                if (sx < 0 || sy < 0 || sx >= hw || sy >= hh) continue;
                int wgt = s.wlut[std::abs(rv - (int) fh.d[(size_t) sy * hw + sx])];
                if (bl.n > 1) wgt = (wgt * bl.w[k]) >> 8;
                if (!wgt) continue;
                const uint8_t *p = frame + (size_t) (2 * sy) * w + 2 * sx;
                y0[0] += wgt * p[0];
                y0[1] += wgt * p[1];
                y0[w] += wgt * p[w];
                y0[w + 1] += wgt * p[w + 1];
                const uint8_t *c = frame + ySize + (size_t) sy * w + 2 * sx;
                c0[0] += wgt * c[0];
                c0[1] += wgt * c[1];
                add += wgt;
            }
            s.ws[(size_t) by * hw + bx] = (uint16_t) (s.ws[(size_t) by * hw + bx] + add);
        }
    });
    return ++s.n;
}

// The stack as it stands, as one NV21 frame. May be asked for more than once.
int stackFinish(const Stack &s, uint8_t *out, float tone) {
    if (!out) return -1;
    const int w = s.w, h = s.h, hw = w / 2, hh = h / 2;
    const size_t ySize = (size_t) w * h;
    memcpy(out, s.ref.data(), ySize + ySize / 2);
    for (int by = 0; by < hh; by++) {
        for (int bx = 0; bx < hw; bx++) {
            const uint32_t ws = s.ws[(size_t) by * hw + bx], half = ws >> 1;
            const uint32_t *y0 = &s.ySum[(size_t) (2 * by) * w + 2 * bx];
            uint8_t *o0 = out + (size_t) (2 * by) * w + 2 * bx;
            o0[0] = (uint8_t) ((y0[0] + half) / ws);
            o0[1] = (uint8_t) ((y0[1] + half) / ws);
            o0[w] = (uint8_t) ((y0[w] + half) / ws);
            o0[w + 1] = (uint8_t) ((y0[w + 1] + half) / ws);
            const uint32_t *c0 = &s.cSum[((size_t) by * hw + bx) * 2];
            uint8_t *oc = out + ySize + (size_t) by * w + 2 * bx;
            oc[0] = (uint8_t) ((c0[0] + half) / ws);
            oc[1] = (uint8_t) ((c0[1] + half) / ws);
        }
    }
    nightTone(out, w, h, tone);
    return 0;
}

// ---------------------------------------------------------------------------------------------------------
// Exposure fusion (Mertens et al.) on NV21 frames taken at different exposures.
// Luma is blended in a Laplacian pyramid, 16-bit fixed point (value * 32).
// ---------------------------------------------------------------------------------------------------------
template<typename T>
void down5(const T *src, int w, int h, T *dst, int dw, int dh, std::vector<T> &tmp) {
    tmp.resize((size_t) dw * h);
    for (int y = 0; y < h; y++) {
        const T *s = src + (size_t) y * w;
        T *o = &tmp[(size_t) y * dw];
        for (int x = 0; x < dw; x++) {
            int c = 2 * x;
            int m2 = std::max(0, c - 2), m1 = std::max(0, c - 1);
            int p1 = std::min(w - 1, c + 1), p2 = std::min(w - 1, c + 2);
            int cc = std::min(w - 1, c);
            o[x] = (T) (((int32_t) s[m2] + 4 * (int32_t) s[m1] + 6 * (int32_t) s[cc] + 4 * (int32_t) s[p1] + (int32_t) s[p2] + 8) >> 4);
        }
    }
    for (int y = 0; y < dh; y++) {
        int c = 2 * y;
        const T *m2 = &tmp[(size_t) std::max(0, c - 2) * dw];
        const T *m1 = &tmp[(size_t) std::max(0, c - 1) * dw];
        const T *cc = &tmp[(size_t) std::min(h - 1, c) * dw];
        const T *p1 = &tmp[(size_t) std::min(h - 1, c + 1) * dw];
        const T *p2 = &tmp[(size_t) std::min(h - 1, c + 2) * dw];
        T *o = dst + (size_t) y * dw;
        for (int x = 0; x < dw; x++) {
            o[x] = (T) (((int32_t) m2[x] + 4 * (int32_t) m1[x] + 6 * (int32_t) cc[x] + 4 * (int32_t) p1[x] + (int32_t) p2[x] + 8) >> 4);
        }
    }
}

template<typename T>
void up2(const T *src, int sw, int sh, T *dst, int dw, int dh, std::vector<T> &tmp) {
    tmp.resize((size_t) dw * sh);
    for (int y = 0; y < sh; y++) {
        const T *s = src + (size_t) y * sw;
        T *o = &tmp[(size_t) y * dw];
        for (int x = 0; x < dw; x++) {
            int i = x >> 1;
            if (x & 1) {
                int j = std::min(sw - 1, i + 1);
                o[x] = (T) (((int32_t) s[i] + (int32_t) s[j] + 1) >> 1);
            } else {
                int a = std::max(0, i - 1), b = std::min(sw - 1, i + 1);
                o[x] = (T) (((int32_t) s[a] + 6 * (int32_t) s[i] + (int32_t) s[b] + 4) >> 3);
            }
        }
    }
    for (int y = 0; y < dh; y++) {
        int i = y >> 1;
        T *o = dst + (size_t) y * dw;
        if (y & 1) {
            const T *a = &tmp[(size_t) i * dw];
            const T *b = &tmp[(size_t) std::min(sh - 1, i + 1) * dw];
            for (int x = 0; x < dw; x++) o[x] = (T) (((int32_t) a[x] + (int32_t) b[x] + 1) >> 1);
        } else {
            const T *a = &tmp[(size_t) std::max(0, i - 1) * dw];
            const T *c = &tmp[(size_t) i * dw];
            const T *b = &tmp[(size_t) std::min(sh - 1, i + 1) * dw];
            for (int x = 0; x < dw; x++) o[x] = (T) (((int32_t) a[x] + 6 * (int32_t) c[x] + (int32_t) b[x] + 4) >> 3);
        }
    }
}

int fuseNv21(const std::vector<const uint8_t *> &frames, int w, int h, int ref, const float *rel, uint8_t *out) {
    const int n = (int) frames.size();
    const int hw = w / 2, hh = h / 2;
    const size_t ySize = (size_t) w * h;
    if (hw < 16 || hh < 16) return -1;

    // 1. Global alignment against the reference exposure (brightness matched by the known exposure ratio).
    std::vector<int> sdx(n, 0), sdy(n, 0);
    {
        Pyr rp;
        rp.lv.resize(1);
        downBox(frames[ref], w, h, w, rp.lv[0]);
        finishPyr(rp);
        for (int i = 0; i < n; i++) {
            if (i == ref) continue;
            Pyr fp;
            fp.lv.resize(1);
            downBox(frames[i], w, h, w, fp.lv[0]);
            finishPyr(fp);
            int gain = (int) (256.0f * std::pow(1.0f / std::max(0.01f, rel[i]), 1.0f / 2.2f));
            int dx, dy;
            globalAlign(rp, fp, std::min(gain, 256 * 16), dx, dy);
            sdx[i] = dx * 2;
            sdy[i] = dy * 2;
            LOGI("fuse: frame %d rel %.2f shift %d,%d", i, rel[i], sdx[i], sdy[i]);
        }
    }

    // 2. Per-pixel weights: well-exposedness, a little saturation. Stored as 8 bit, normalised later.
    uint8_t expo[256];
    for (int i = 0; i < 256; i++) {
        float d = i / 255.0f - 0.5f;
        expo[i] = (uint8_t) (1.0f + 254.0f * std::exp(-d * d / (2.0f * 0.2f * 0.2f)));
    }
    std::vector<std::vector<uint8_t>> wraw(n);
    for (int k = 0; k < n; k++) {
        wraw[k].resize(ySize);
        const uint8_t *fy = frames[k];
        const uint8_t *fc = frames[k] + ySize;
        for (int y = 0; y < h; y++) {
            int sy = std::clamp(y + sdy[k], 0, h - 1);
            const uint8_t *row = fy + (size_t) sy * w;
            const uint8_t *crow = fc + (size_t) (sy >> 1) * w;
            uint8_t *o = &wraw[k][(size_t) y * w];
            for (int x = 0; x < w; x++) {
                int sx = std::clamp(x + sdx[k], 0, w - 1);
                int cx = sx & ~1;
                int sat = std::abs((int) crow[cx] - 128) + std::abs((int) crow[cx + 1] - 128);
                int wv = (expo[row[sx]] * (48 + std::min(sat, 80))) >> 7;
                if (k == ref) wv = wv * 3 / 2; // the metered frame leads; the others fill in what it lost
                o[x] = (uint8_t) std::max(1, std::min(255, wv));
            }
        }
    }

    // 3. Pyramid sizes.
    std::vector<int> lw{w}, lh{h};
    while (lw.size() < 9 && lw.back() > 24 && lh.back() > 24) {
        lw.push_back((lw.back() + 1) / 2);
        lh.push_back((lh.back() + 1) / 2);
    }
    const int L = (int) lw.size();
    std::vector<std::vector<int16_t>> acc(L);
    for (int l = 0; l < L; l++) acc[l].assign((size_t) lw[l] * lh[l], 0);

    std::vector<std::vector<uint16_t>> w1(n); // normalised weights at half resolution (for chroma)
    std::vector<std::vector<int16_t>> y1(n);  // luma at half resolution (for chroma scaling)
    std::vector<int16_t> g, gNext, up, tmp16;
    std::vector<uint16_t> wg, wNext, tmpU;

    for (int k = 0; k < n; k++) {
        // Normalised weight, level 0.
        wg.resize(ySize);
        for (size_t i = 0; i < ySize; i++) {
            uint32_t s = 0;
            for (int j = 0; j < n; j++) s += wraw[j][i];
            wg[i] = (uint16_t) ((uint32_t) wraw[k][i] * 65535u / s);
        }
        // Aligned luma, level 0, value * 32.
        g.resize(ySize);
        for (int y = 0; y < h; y++) {
            int sy = std::clamp(y + sdy[k], 0, h - 1);
            const uint8_t *row = frames[k] + (size_t) sy * w;
            int16_t *o = &g[(size_t) y * w];
            for (int x = 0; x < w; x++) o[x] = (int16_t) (row[std::clamp(x + sdx[k], 0, w - 1)] << 5);
        }
        for (int l = 0; l < L; l++) {
            const size_t cnt = (size_t) lw[l] * lh[l];
            if (l == L - 1) {
                int16_t *a = acc[l].data();
                for (size_t i = 0; i < cnt; i++) a[i] = (int16_t) (a[i] + (((int32_t) wg[i] * g[i] + 32768) >> 16));
                break;
            }
            gNext.resize((size_t) lw[l + 1] * lh[l + 1]);
            down5<int16_t>(g.data(), lw[l], lh[l], gNext.data(), lw[l + 1], lh[l + 1], tmp16);
            up.resize(cnt);
            up2<int16_t>(gNext.data(), lw[l + 1], lh[l + 1], up.data(), lw[l], lh[l], tmp16);
            int16_t *a = acc[l].data();
            for (size_t i = 0; i < cnt; i++) {
                int32_t lap = (int32_t) g[i] - (int32_t) up[i];
                a[i] = (int16_t) (a[i] + (((int32_t) wg[i] * lap + 32768) >> 16));
            }
            wNext.resize((size_t) lw[l + 1] * lh[l + 1]);
            down5<uint16_t>(wg.data(), lw[l], lh[l], wNext.data(), lw[l + 1], lh[l + 1], tmpU);
            g.swap(gNext);
            wg.swap(wNext);
            if (l == 0) {
                y1[k] = g;
                w1[k] = wg;
            }
        }
    }
    wraw.clear();
    wraw.shrink_to_fit();

    // 4. Collapse.
    std::vector<int16_t> cur = acc[L - 1];
    for (int l = L - 2; l >= 0; l--) {
        const size_t cnt = (size_t) lw[l] * lh[l];
        up.resize(cnt);
        up2<int16_t>(cur.data(), lw[l + 1], lh[l + 1], up.data(), lw[l], lh[l], tmp16);
        const int16_t *a = acc[l].data();
        for (size_t i = 0; i < cnt; i++) up[i] = (int16_t) std::clamp((int32_t) up[i] + a[i], -32768, 32767);
        cur.swap(up);
        acc[l].clear();
        acc[l].shrink_to_fit();
    }
    for (size_t i = 0; i < ySize; i++) out[i] = clamp8((cur[i] + 16) >> 5);

    // 4b. Fusion compresses the range; give most of the lost contrast back so the result is not hazy.
    {
        uint32_t hist[256] = {0};
        for (size_t i = 0; i < ySize; i += 3) hist[out[i]]++;
        const uint32_t total = (uint32_t) ((ySize + 2) / 3);
        int lo = 0, hi = 255;
        uint32_t accum = 0;
        while (lo < 120 && accum + hist[lo] < total / 250) accum += hist[lo++];
        accum = 0;
        while (hi > 135 && accum + hist[hi] < total / 250) accum += hist[hi--];
        float nlo = lo * 0.3f;
        const float nhi = hi + (255 - hi) * 0.7f;
        float slope = (nhi - nlo) / (float) std::max(1, hi - lo);
        if (slope > 1.35f) {
            // A scene that really is flat (fog, a wall) must stay flat: limited stretch around its middle.
            slope = 1.35f;
            const float mid = (lo + hi) * 0.5f;
            nlo = mid - (mid - lo) * slope;
        }
        if (slope > 1.02f) {
            uint8_t lut[256];
            for (int i = 0; i < 256; i++) lut[i] = clamp8((int) (nlo + (i - lo) * slope + 0.5f));
            for (size_t i = 0; i < ySize; i++) out[i] = lut[out[i]];
            LOGI("fuse levels: %d..%d, slope %.2f", lo, hi, slope);
        }
    }

    // 5. Chroma: weighted mean, each frame's chroma scaled to the fused brightness.
    const int w1w = lw.size() > 1 ? lw[1] : hw;
    uint8_t *oc = out + ySize;
    memcpy(oc, frames[ref] + ySize, ySize / 2);
    for (int by = 0; by < hh; by++) {
        for (int bx = 0; bx < hw; bx++) {
            const uint8_t *o0 = out + (size_t) (2 * by) * w + 2 * bx;
            int yo = ((o0[0] + o0[1] + o0[w] + o0[w + 1]) << 3); // mean * 32
            int64_t sv = 0, su = 0;
            int64_t sw = 0;
            size_t hi = (size_t) by * w1w + bx;
            for (int k = 0; k < n; k++) {
                int cy = std::clamp(by + (sdy[k] >> 1), 0, hh - 1);
                int cx = std::clamp(bx + (sdx[k] >> 1), 0, hw - 1);
                const uint8_t *c = frames[k] + ySize + (size_t) cy * w + 2 * cx;
                int yk = std::max<int>(y1[k][hi], 160);
                int scale = std::clamp(yo * 256 / yk, 96, 640); // 8.8
                int64_t wk = w1[k][hi];
                sv += wk * (((c[0] - 128) * scale) >> 8);
                su += wk * (((c[1] - 128) * scale) >> 8);
                sw += wk;
            }
            if (sw <= 0) continue;
            uint8_t *o = oc + (size_t) by * w + 2 * bx;
            o[0] = clamp8(128 + (int) (sv / sw));
            o[1] = clamp8(128 + (int) (su / sw));
        }
    }
    return 0;
}

// ---------------------------------------------------------------------------------------------------------
// Bayer RAW stack. Offsets are whole 2x2 cells so the colour filter phase never changes.
// ---------------------------------------------------------------------------------------------------------
int mergeRaw16(const std::vector<const uint8_t *> &frames, int w, int h, int stride, int ref, int black, int white,
               float noiseS, float noiseO, int outScale, uint8_t *out, int outStride) {
    const int n = (int) frames.size();
    const int bw = w / 2, bh = h / 2;
    const int range = std::max(1, white - black);
    auto px = [&](const uint8_t *f, int x, int y) -> uint16_t {
        uint16_t v;
        memcpy(&v, f + (size_t) y * stride + (size_t) x * 2, 2);
        return v;
    };
    // Cell means (linear, for the motion test) and their sqrt-encoded 8 bit version (for alignment).
    std::vector<std::vector<uint16_t>> bins(n);
    std::vector<Pyr> pyr(n);
    std::vector<uint8_t> enc((size_t) range + 1);
    for (int i = 0; i <= range; i++) enc[i] = (uint8_t) (255.0f * std::sqrt((float) i / (float) range) + 0.5f);
    for (int f = 0; f < n; f++) {
        bins[f].resize((size_t) bw * bh);
        pyr[f].lv.resize(1);
        Plane8 &p = pyr[f].lv[0];
        p.w = bw;
        p.h = bh;
        p.d.resize((size_t) bw * bh);
        for (int y = 0; y < bh; y++) {
            for (int x = 0; x < bw; x++) {
                int s = (px(frames[f], 2 * x, 2 * y) + px(frames[f], 2 * x + 1, 2 * y) +
                         px(frames[f], 2 * x, 2 * y + 1) + px(frames[f], 2 * x + 1, 2 * y + 1) + 2) >> 2;
                bins[f][(size_t) y * bw + x] = (uint16_t) s;
                p.d[(size_t) y * bw + x] = enc[std::clamp(s - black, 0, range)];
            }
        }
        finishPyr(pyr[f]);
    }
    std::vector<Offsets> offs(n);
    for (int f = 0; f < n; f++) {
        if (f != ref) tileAlign(pyr[ref], pyr[f], 256, offs[f]);
    }
    // Noise threshold per signal level, from the sensor noise model (variance = S*x + O on a 0..1 scale).
    const int TL = 1024;
    std::vector<float> thr(TL + 1);
    for (int i = 0; i <= TL; i++) {
        float xn = (float) i / TL;
        float sd = std::sqrt(std::max(1e-9f, noiseS * xn + noiseO)) * (float) range; // one pixel
        thr[i] = std::max(1.0f, 2.5f * sd * 0.7071f);                                   // difference of two 4-pixel means
    }
    for (int y = 0; y < h; y++) {
        memcpy(out + (size_t) y * outStride, frames[ref] + (size_t) y * stride, (size_t) w * 2);
    }
    const int maxOut = 65535;
    for (int by = 0; by < bh; by++) {
        for (int bx = 0; bx < bw; bx++) {
            int rv = bins[ref][(size_t) by * bw + bx];
            float t = thr[std::clamp((rv - black) * TL / range, 0, TL)];
            float a[4];
            a[0] = px(frames[ref], 2 * bx, 2 * by);
            a[1] = px(frames[ref], 2 * bx + 1, 2 * by);
            a[2] = px(frames[ref], 2 * bx, 2 * by + 1);
            a[3] = px(frames[ref], 2 * bx + 1, 2 * by + 1);
            float ws = 1.0f;
            for (int f = 0; f < n; f++) {
                if (f == ref) continue;
                Blend bl;
                blendAt(offs[f], bx, by, bl);
                for (int k = 0; k < bl.n; k++) {
                    if (!bl.w[k]) continue;
                    int sx = bx + bl.dx[k], sy = by + bl.dy[k];
                    if (sx < 0 || sy < 0 || sx >= bw || sy >= bh) continue;
                    float d = std::fabs((float) rv - (float) bins[f][(size_t) sy * bw + sx]);
                    float x = (d - t) / (2.0f * t);
                    float wgt = x <= 0 ? 1.0f : (x >= 1 ? 0.0f : 1.0f - x);
                    if (bl.n > 1) wgt *= (float) bl.w[k] * (1.0f / 256.0f);
                    if (wgt <= 0) continue;
                    a[0] += wgt * px(frames[f], 2 * sx, 2 * sy);
                    a[1] += wgt * px(frames[f], 2 * sx + 1, 2 * sy);
                    a[2] += wgt * px(frames[f], 2 * sx, 2 * sy + 1);
                    a[3] += wgt * px(frames[f], 2 * sx + 1, 2 * sy + 1);
                    ws += wgt;
                }
            }
            for (int i = 0; i < 4; i++) {
                float v = a[i] / ws * (float) outScale + 0.5f;
                uint16_t o = (uint16_t) std::clamp((int) v, 0, maxOut);
                memcpy(out + (size_t) (2 * by + (i >> 1)) * outStride + (size_t) (2 * bx + (i & 1)) * 2, &o, 2);
            }
        }
    }
    if (outScale != 1) {
        // Rows/columns outside the 2x2 grid (odd sizes) were copied unscaled above; scale them too.
        for (int y = 0; y < h; y++) {
            for (int x = (y < bh * 2 ? bw * 2 : 0); x < w; x++) {
                uint16_t v = px(frames[ref], x, y);
                uint16_t o = (uint16_t) std::min(maxOut, (int) v * outScale);
                memcpy(out + (size_t) y * outStride + (size_t) x * 2, &o, 2);
            }
        }
    }
    return 0;
}

// ---------------------------------------------------------------------------------------------------------
// Super resolution: N hand-held frames -> one frame of twice the width and height. Hand shake puts every
// frame on a slightly different sub-pixel grid; with all samples placed on the fine grid, detail between
// the pixels of one frame comes back. Frames that sit on the same grid (a tripod) only clean the picture.
// ---------------------------------------------------------------------------------------------------------
constexpr int STILE = TILE * 2; // one alignment tile in full size pixels

struct Shifts {
    int tx = 0, ty = 0;
    std::vector<float> sx, sy; // per tile: frame(x + sx, y + sy) ~ ref(x, y), full size pixels
    bool ok = true;            // false: the tiles do not agree on a motion, the frame is left out
};

struct Plane16 {
    int w = 0, h = 0;
    std::vector<int16_t> d; // 8 bit values times 32
};

// A plane smoothed over 5 pixels and, if asked for, its slopes along x and y. Smoothing and slope filters are
// a matched pair (Farid and Simoncelli): the slope really is the slope of the smoothed plane, also for fine
// texture, where a plain difference of neighbours comes out too small and sends the shift search past its goal.
void smoothAndSlopes(const Plane8 &src, Plane16 &sm, Plane16 *gx, Plane16 *gy) {
    static const float P[5] = {0.037659f, 0.249153f, 0.426375f, 0.249153f, 0.037659f};
    static const float D[5] = {-0.109604f, -0.276691f, 0.0f, 0.276691f, 0.109604f};
    const int w = src.w, h = src.h;
    std::vector<float> px((size_t) w * h), dx(gx ? (size_t) w * h : 0);
    for (int y = 0; y < h; y++) {
        const uint8_t *r = &src.d[(size_t) y * w];
        for (int x = 0; x < w; x++) {
            float a = 0, b = 0;
            for (int k = -2; k <= 2; k++) {
                float v = r[std::max(0, std::min(w - 1, x + k))];
                a += P[k + 2] * v;
                b += D[k + 2] * v;
            }
            px[(size_t) y * w + x] = a;
            if (gx) dx[(size_t) y * w + x] = b;
        }
    }
    sm.w = w;
    sm.h = h;
    sm.d.resize((size_t) w * h);
    if (gx) {
        gx->w = gy->w = w;
        gx->h = gy->h = h;
        gx->d.resize((size_t) w * h);
        gy->d.resize((size_t) w * h);
    }
    for (int y = 0; y < h; y++) {
        const float *rows[5];
        const float *drows[5];
        for (int k = -2; k <= 2; k++) {
            size_t yy = (size_t) std::max(0, std::min(h - 1, y + k));
            rows[k + 2] = &px[yy * w];
            drows[k + 2] = gx ? &dx[yy * w] : nullptr;
        }
        for (int x = 0; x < w; x++) {
            float a = 0, b = 0, c = 0;
            for (int k = 0; k < 5; k++) {
                a += P[k] * rows[k][x];
                if (gx) {
                    b += P[k] * drows[k][x];
                    c += D[k] * rows[k][x];
                }
            }
            sm.d[(size_t) y * w + x] = (int16_t) std::lround(a * 32.0f);
            if (gx) {
                gx->d[(size_t) y * w + x] = (int16_t) std::lround(b * 32.0f);
                gy->d[(size_t) y * w + x] = (int16_t) std::lround(c * 32.0f);
            }
        }
    }
}

// Lucas-Kanade over a tile: moves (sx, sy) so that F(x + sx, y + sy) matches R(x, y). R comes smoothed with
// its slopes, F smoothed. Returns how well the tile pins a shift down: the smaller eigenvalue of its slope
// matrix per pixel, in 8 bit units (flat tiles and tiles with lines in one direction only score low).
float lkTile(const Plane16 &R, const Plane16 &GX, const Plane16 &GY, const Plane16 &F, int x0, int y0, int x1, int y1, int iters, float &sx, float &sy) {
    const int w = R.w, h = R.h;
    x0 = std::max(x0, 0);
    y0 = std::max(y0, 0);
    x1 = std::min(x1, w);
    y1 = std::min(y1, h);
    float lam = 0;
    for (int it = 0; it < iters; it++) {
        double a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0;
        int n = 0;
        float fsx = std::floor(sx), fsy = std::floor(sy);
        int ix = (int) fsx, iy = (int) fsy;
        float ax = sx - fsx, ay = sy - fsy;
        float w00 = (1 - ax) * (1 - ay), w01 = ax * (1 - ay), w10 = (1 - ax) * ay, w11 = ax * ay;
        for (int y = y0; y < y1; y++) {
            int fy = y + iy;
            if (fy < 0 || fy >= h - 1) continue;
            const int16_t *r = &R.d[(size_t) y * w];
            const int16_t *gxr = &GX.d[(size_t) y * w];
            const int16_t *gyr = &GY.d[(size_t) y * w];
            const int16_t *f = &F.d[(size_t) fy * w];
            for (int x = x0; x < x1; x++) {
                int fx = x + ix;
                if (fx < 0 || fx >= w - 1) continue;
                float gx = gxr[x], gy = gyr[x];
                float fv = w00 * f[fx] + w01 * f[fx + 1] + w10 * f[fx + w] + w11 * f[fx + w + 1];
                float e = fv - r[x];
                a11 += gx * gx;
                a12 += gx * gy;
                a22 += gy * gy;
                b1 += gx * e;
                b2 += gy * e;
                n++;
            }
        }
        if (n < 64) return 0;
        double tr = a11 + a22, det = a11 * a22 - a12 * a12;
        lam = (float) ((tr / 2 - std::sqrt(std::max(0.0, tr * tr / 4 - det))) / n / 1024.0);
        // Damping keeps flat tiles and tiles with one direction only from running away.
        double damp = 0.005 * tr + 64.0 * n;
        double d11 = a11 + damp, d22 = a22 + damp;
        double dd = d11 * d22 - a12 * a12;
        if (dd <= 0) return 0;
        float dx = (float) (-(d22 * b1 - a12 * b2) / dd);
        float dy = (float) (-(d11 * b2 - a12 * b1) / dd);
        dx = std::max(-1.0f, std::min(1.0f, dx));
        dy = std::max(-1.0f, std::min(1.0f, dy));
        sx += dx;
        sy += dy;
        if (std::fabs(dx) < 0.005f && std::fabs(dy) < 0.005f) break;
    }
    return lam;
}

// Solves the 3x3 system m * x = v (symmetric, from least squares). False when it cannot be solved.
bool solve3(double m[3][3], double v[3], double x[3]) {
    double a[3][4];
    for (int i = 0; i < 3; i++) {
        for (int j = 0; j < 3; j++) a[i][j] = m[i][j];
        a[i][3] = v[i];
    }
    for (int c = 0; c < 3; c++) {
        int p = c;
        for (int r = c + 1; r < 3; r++) if (std::fabs(a[r][c]) > std::fabs(a[p][c])) p = r;
        if (std::fabs(a[p][c]) < 1e-9) return false;
        if (p != c) for (int j = 0; j < 4; j++) std::swap(a[p][j], a[c][j]);
        for (int r = 0; r < 3; r++) {
            if (r == c) continue;
            double f = a[r][c] / a[c][c];
            for (int j = c; j < 4; j++) a[r][j] -= f * a[c][j];
        }
    }
    for (int i = 0; i < 3; i++) x[i] = a[i][3] / a[i][i];
    return true;
}

// Sub-pixel shift of every tile of a frame. Whole pixels come from the block search and are refined on the
// half size planes, where detail too fine for one frame (which moves the wrong way between frames) is weak.
// A hand moves the whole picture at once, so one smooth motion (shift, turn, zoom) is fitted to the tiles
// that pin a shift down, leaving out those that disagree; what the tiles still agree on locally (near
// things move more than far ones) is added back as the middle value of their neighbourhood.
void subAlign(const Pyr &pr, const Pyr &pf, const Plane16 &rs, const Plane16 &rgx, const Plane16 &rgy, float sigma, Shifts &s) {
    Offsets o;
    tileAlign(pr, pf, 256, o);
    Plane16 fs;
    smoothAndSlopes(pf.lv[0], fs, nullptr, nullptr);
    s.tx = o.tx;
    s.ty = o.ty;
    const int tx = o.tx, ty = o.ty;
    const size_t n = (size_t) tx * ty;
    s.sx.resize(n);
    s.sy.resize(n);
    std::vector<float> conf(n);
    for (int y = 0; y < ty; y++) {
        for (int x = 0; x < tx; x++) {
            size_t i = (size_t) y * tx + x;
            float hx = o.d[i * 2], hy = o.d[i * 2 + 1];
            conf[i] = lkTile(rs, rgx, rgy, fs, x * TILE, y * TILE, (x + 1) * TILE, (y + 1) * TILE, 5, hx, hy);
            // The block search is right to a pixel; a tile that drifts further has locked on to something else.
            if (std::fabs(hx - o.d[i * 2]) > 1.5f || std::fabs(hy - o.d[i * 2 + 1]) > 1.5f) conf[i] = 0;
            s.sx[i] = hx * 2;
            s.sy[i] = hy * 2;
        }
    }
    // Noise alone gives slopes too, if little after the smoothing: a tile has to show more.
    const float need = 1.0f + sigma * sigma * 0.05f;
    int sure = 0;
    for (size_t i = 0; i < n; i++) if (conf[i] >= need) sure++;
    // One smooth motion for the frame: sx = a*x + b*y + c (and the same for sy), x and y from -1 to 1.
    double mx[3] = {0, 0, 0}, my[3] = {0, 0, 0};
    bool fitted = false;
    int inliers = 0;
    const float limit[5] = {3.0f, 1.5f, 0.8f, 0.5f, 0.5f};
    for (int it = 0; it < 5; it++) {
        double m[3][3] = {{0, 0, 0}, {0, 0, 0}, {0, 0, 0}}, vx[3] = {0, 0, 0}, vy[3] = {0, 0, 0};
        inliers = 0;
        for (int y = 0; y < ty; y++) {
            for (int x = 0; x < tx; x++) {
                size_t i = (size_t) y * tx + x;
                if (conf[i] < need) continue;
                double c[3] = {tx > 1 ? 2.0 * x / (tx - 1) - 1 : 0, ty > 1 ? 2.0 * y / (ty - 1) - 1 : 0, 1};
                if (fitted) {
                    double ex = mx[0] * c[0] + mx[1] * c[1] + mx[2] - s.sx[i], ey = my[0] * c[0] + my[1] * c[1] + my[2] - s.sy[i];
                    if (ex * ex + ey * ey > (double) limit[it] * limit[it]) continue;
                }
                double wgt = std::min(conf[i], need * 8);
                for (int a = 0; a < 3; a++) {
                    for (int b = 0; b < 3; b++) m[a][b] += wgt * c[a] * c[b];
                    vx[a] += wgt * c[a] * s.sx[i];
                    vy[a] += wgt * c[a] * s.sy[i];
                }
                inliers++;
            }
        }
        double nx[3], ny[3];
        double m2[3][3];
        memcpy(m2, m, sizeof(m));
        if (inliers >= 6 && solve3(m, vx, nx) && solve3(m2, vy, ny)) {
            memcpy(mx, nx, sizeof(mx));
            memcpy(my, ny, sizeof(my));
            fitted = true;
        } else if (inliers >= 1 && m[2][2] > 0) {
            // Too few tiles for turn and zoom: the mean shift.
            mx[0] = mx[1] = my[0] = my[1] = 0;
            mx[2] = vx[2] / m[2][2];
            my[2] = vy[2] / m[2][2];
            fitted = true;
        } else {
            break;
        }
    }
    if (!fitted) {
        // Nothing to hold on to (a plain wall): the whole pixels of the block search stay.
        LOGI("super: no tile pins the shift down, whole pixels kept");
        return;
    }
    if (inliers * 3 < sure || inliers < std::min(4, sure)) {
        // The tiles pull in different directions (a blurred frame, a scene that changed): a shift picked
        // from them would smear the detail the other frames bring. Parts that move within a scene that
        // stands still do not come here: the tiles of what stands still agree, the rest gets no trust.
        s.ok = false;
        LOGI("super: frame left out, only %d of %d tiles agree on its shift", inliers, sure);
        return;
    }
    // What the tiles still say beyond the smooth motion, as the middle value of each 5x5 neighbourhood.
    std::vector<float> dx(n, 0.0f), dy(n, 0.0f);
    std::vector<char> good(n, 0);
    for (int y = 0; y < ty; y++) {
        for (int x = 0; x < tx; x++) {
            size_t i = (size_t) y * tx + x;
            double cx = tx > 1 ? 2.0 * x / (tx - 1) - 1 : 0, cy = ty > 1 ? 2.0 * y / (ty - 1) - 1 : 0;
            float px = (float) (mx[0] * cx + mx[1] * cy + mx[2]), py = (float) (my[0] * cx + my[1] * cy + my[2]);
            if (conf[i] >= need) {
                dx[i] = s.sx[i] - px;
                dy[i] = s.sy[i] - py;
                good[i] = std::fabs(dx[i]) < 3 && std::fabs(dy[i]) < 3;
            }
            s.sx[i] = px;
            s.sy[i] = py;
        }
    }
    float around[25], aroundY[25];
    for (int y = 0; y < ty; y++) {
        for (int x = 0; x < tx; x++) {
            int k = 0;
            for (int yy = std::max(0, y - 2); yy <= std::min(ty - 1, y + 2); yy++) {
                for (int xx = std::max(0, x - 2); xx <= std::min(tx - 1, x + 2); xx++) {
                    size_t j = (size_t) yy * tx + xx;
                    if (!good[j]) continue;
                    around[k] = dx[j];
                    aroundY[k++] = dy[j];
                }
            }
            if (k < 9) continue; // too few around to tell a local motion from tiles gone wrong
            std::nth_element(around, around + k / 2, around + k);
            std::nth_element(aroundY, aroundY + k / 2, aroundY + k);
            size_t i = (size_t) y * tx + x;
            s.sx[i] += around[k / 2];
            s.sy[i] += aroundY[k / 2];
        }
    }
    LOGI("super: frame shift %.2f,%.2f, %d of %d tiles agree", mx[2], my[2], inliers, sure);
}

// The shifts along one row of the reference at `count` points spaced `dx` apart from x = x0, as 1/256 pixels.
void shiftRow(const Shifts &s, float x0, float dx, float y, int count, int32_t *sx, int32_t *sy) {
    float tfy = (y - STILE / 2) / STILE;
    int y0 = std::max(0, std::min(s.ty - 1, (int) std::floor(tfy)));
    int y1 = std::min(s.ty - 1, y0 + 1);
    float ay = std::max(0.0f, std::min(1.0f, tfy - y0));
    const float *ax0 = &s.sx[(size_t) y0 * s.tx], *ax1 = &s.sx[(size_t) y1 * s.tx];
    const float *ay0 = &s.sy[(size_t) y0 * s.tx], *ay1 = &s.sy[(size_t) y1 * s.tx];
    for (int i = 0; i < count; i++) {
        float tfx = (x0 + dx * i - STILE / 2) / STILE;
        int c0 = std::max(0, std::min(s.tx - 1, (int) std::floor(tfx)));
        int c1 = std::min(s.tx - 1, c0 + 1);
        float a = std::max(0.0f, std::min(1.0f, tfx - c0));
        float vx0 = ax0[c0] + (ax1[c0] - ax0[c0]) * ay, vx1 = ax0[c1] + (ax1[c1] - ax0[c1]) * ay;
        float vy0 = ay0[c0] + (ay1[c0] - ay0[c0]) * ay, vy1 = ay0[c1] + (ay1[c1] - ay0[c1]) * ay;
        sx[i] = (int32_t) std::lround((vx0 + (vx1 - vx0) * a) * 256.0f);
        sy[i] = (int32_t) std::lround((vy0 + (vy1 - vy0) * a) * 256.0f);
    }
}

// How far a frame can be trusted at every pixel of the reference's quarter size plane: 16 = fully, 0 = not
// at all (something moved, or the shift is wrong there). It is judged that coarse on purpose: detail too
// fine for one frame differs from frame to frame, and that difference is what the fine grid is built from.
// Edges are allowed more than flat areas.
void trustMap(const Plane8 &rq, const Plane8 &fq, const Shifts &s, float sigma, std::vector<uint8_t> &trust) {
    const int qw = rq.w, qh = rq.h;
    trust.assign((size_t) qw * qh, 0);
    const float t0 = std::max(1.5f, sigma * 0.6f);
    parallelFor(qh, [&](int ya, int yb) {
        std::vector<int32_t> sx((size_t) qw), sy((size_t) qw);
        for (int y = ya; y < yb; y++) {
            shiftRow(s, 1.5f, 4.0f, 4.0f * y + 1.5f, qw, sx.data(), sy.data());
            const uint8_t *r = &rq.d[(size_t) y * qw];
            uint8_t *o = &trust[(size_t) y * qw];
            for (int x = 0; x < qw; x++) {
                // Quarter size planes: a quarter of the shift.
                int fxq = x * 256 + sx[x] / 4, fyq = y * 256 + sy[x] / 4;
                int u = fxq >> 8, v = fyq >> 8;
                if (fxq < 0 || fyq < 0 || u >= qw - 1 || v >= qh - 1) continue;
                float ax = (fxq & 255) / 256.0f, ay = (fyq & 255) / 256.0f;
                const uint8_t *f = &fq.d[(size_t) v * qw + u];
                float top = f[0] + (f[1] - f[0]) * ax, bot = f[qw] + (f[qw + 1] - f[qw]) * ax;
                float d = std::fabs(top + (bot - top) * ay - r[x]);
                int xl = std::max(0, x - 1), xr = std::min(qw - 1, x + 1);
                int cx = std::abs(r[xr] - r[xl]);
                int cy = std::abs((int) rq.d[(size_t) std::min(qh - 1, y + 1) * qw + x] - (int) rq.d[(size_t) std::max(0, y - 1) * qw + x]);
                float tol = t0 + 0.15f * std::max(cx, cy);
                float k = 1.0f - (d - tol) / (2.0f * t0);
                o[x] = (uint8_t) (k >= 1 ? 16 : (k <= 0 ? 0 : (int) (k * 16.0f + 0.5f)));
            }
        }
    });
}

// frames: NV21 of w x h (both even). out: NV21 of 2w x 2h. sigma: noise of one frame in 8 bit units.
// known: for the test harness only, the true shift of every frame (x, y pairs) in place of the search;
// reach and sharpen are its knobs for finding the constants.
// Returns the number of frames that went into the picture (1: the reference alone, a plain enlargement)
// plus 256 times the places between the pixels that they filled (1 to 4; 1: all frames on one grid, as from
// a tripod), or -2 for sizes it cannot work with.
int superNv21(const std::vector<const uint8_t *> &frames, int w, int h, int ref, float sigma, uint8_t *out, const float *known = nullptr,
              float reach = SUPER_SIGMA, float sharpen = SUPER_SHARPEN) {
    const int n = (int) frames.size();
    if (n < 1 || ref < 0 || ref >= n || w < 4 * STILE || h < 4 * STILE || (w & 1) || (h & 1)) return -2;
    const int hw = w / 2, hh = h / 2;
    const int W = w * 2, H = h * 2;
    const size_t ySize = (size_t) w * h;

    std::vector<Pyr> pyr((size_t) n);
    parallelFor(n, [&](int a, int b) {
        for (int i = a; i < b; i++) {
            pyr[i].lv.resize(1);
            downBox(frames[i], w, h, w, pyr[i].lv[0]);
            finishPyr(pyr[i]);
        }
    });
    std::vector<Shifts> shifts((size_t) n);
    std::vector<std::vector<uint8_t>> trust((size_t) n);
    Plane16 rs, rgx, rgy;
    smoothAndSlopes(pyr[ref].lv[0], rs, &rgx, &rgy);
    {
        Shifts &z = shifts[ref];
        z.tx = (hw + TILE - 1) / TILE;
        z.ty = (hh + TILE - 1) / TILE;
        z.sx.assign((size_t) z.tx * z.ty, 0.0f);
        z.sy.assign((size_t) z.tx * z.ty, 0.0f);
    }
    parallelFor(n, [&](int a, int b) {
        for (int i = a; i < b; i++) {
            if (i == ref) continue;
            if (known) {
                shifts[i].tx = shifts[ref].tx;
                shifts[i].ty = shifts[ref].ty;
                shifts[i].sx.assign(shifts[ref].sx.size(), known[2 * i]);
                shifts[i].sy.assign(shifts[ref].sy.size(), known[2 * i + 1]);
            } else {
                subAlign(pyr[ref], pyr[i], rs, rgx, rgy, sigma, shifts[i]);
            }
        }
    });
    if (pyr[ref].lv.size() < 2) return -2;
    const int qw = pyr[ref].lv[1].w, qh = pyr[ref].lv[1].h;
    // Twice the size has four places for a sample between the pixels of a frame: a tripod fills one of them.
    int used = 1, places = 1;
    for (int i = 0; i < n; i++) {
        if (i == ref || !shifts[i].ok) continue;
        trustMap(pyr[ref].lv[1], pyr[i].lv[1], shifts[i], sigma, trust[i]);
        used++;
        const Shifts &z = shifts[i];
        size_t mid = (size_t) (z.ty / 2) * z.tx + z.tx / 2;
        if (mid < z.sx.size()) {
            int px = (int) std::lround(z.sx[mid] * 2) & 1, py = (int) std::lround(z.sy[mid] * 2) & 1;
            places |= 1 << (py * 2 + px);
        }
    }
    int filled = 0;
    for (int b = 0; b < 4; b++) filled += (places >> b) & 1;
    LOGI("super: %d of %d frames used, %d of 4 places between the pixels filled, %dx%d -> %dx%d", used, n, filled, w, h, W, H);

    // The weight of a sample by how far it sits from the output pixel: 16 x 16 positions between four pixels.
    std::vector<uint16_t> kwTable(16 * 16 * 4);
    uint16_t *KW = kwTable.data();
    {
        const float s2 = 2.0f * reach * reach;
        for (int qy = 0; qy < 16; qy++) {
            for (int qx = 0; qx < 16; qx++) {
                float px = (qx + 0.5f) / 16, py = (qy + 0.5f) / 16;
                uint16_t *k = KW + (qy * 16 + qx) * 4;
                k[0] = (uint16_t) std::lround(256 * std::exp(-(px * px + py * py) / s2));
                k[1] = (uint16_t) std::lround(256 * std::exp(-((1 - px) * (1 - px) + py * py) / s2));
                k[2] = (uint16_t) std::lround(256 * std::exp(-(px * px + (1 - py) * (1 - py)) / s2));
                k[3] = (uint16_t) std::lround(256 * std::exp(-((1 - px) * (1 - px) + (1 - py) * (1 - py)) / s2));
            }
        }
    }

    // Brightness: every output pixel takes the samples of all frames that fall near it. Then part of the
    // contrast is given back that the finest detail lost on the way: a pixel of a frame is the mean over its
    // area, and placing the samples smooths once more. The sharpening needs two rows above and below, so
    // every thread keeps its last five rows and writes a row once the two after it are there.
    if (sharpen < 0) sharpen = std::max(0.4f, std::min(1.0f, 1.2f - 0.15f * sigma));
    const int amount = (int) std::lround(sharpen * 256);
    parallelFor(H, [&](int ja, int jb) {
        std::vector<uint32_t> acc((size_t) W), ws((size_t) W);
        std::vector<int32_t> sx((size_t) W), sy((size_t) W);
        std::vector<uint8_t> ring((size_t) W * 5);
        std::vector<int> col((size_t) W);
        auto emit = [&](int e) {
            const uint8_t *r[5];
            for (int k = 0; k < 5; k++) r[k] = &ring[(size_t) (std::max(0, std::min(H - 1, e + k - 2)) % 5) * W];
            uint8_t *o = out + (size_t) e * W;
            if (amount <= 0) {
                memcpy(o, r[2], (size_t) W);
                return;
            }
            for (int i = 0; i < W; i++) col[i] = r[0][i] + 4 * r[1][i] + 6 * r[2][i] + 4 * r[3][i] + r[4][i];
            for (int i = 0; i < W; i++) {
                int l2 = col[std::max(0, i - 2)], l1 = col[std::max(0, i - 1)], r1 = col[std::min(W - 1, i + 1)], r2 = col[std::min(W - 1, i + 2)];
                int blur = l2 + 4 * l1 + 6 * col[i] + 4 * r1 + r2; // the 5x5 mean, times 256
                int v = r[2][i] * 256;
                o[i] = clamp8((v + (((v - blur) * amount) >> 8) + 128) >> 8);
            }
        };
        const int j0 = std::max(0, ja - 2), j1 = std::min(H, jb + 2);
        for (int j = j0; j < j1; j++) {
            std::fill(acc.begin(), acc.end(), 0u);
            std::fill(ws.begin(), ws.end(), 0u);
            const float y = j * 0.5f - 0.25f;
            const int yq = j * 128 - 64;
            for (int k = 0; k < n; k++) {
                const uint8_t *F = frames[k];
                if (k == ref) {
                    // The reference is always there, also at the border: its coordinates are held inside.
                    for (int i = 0; i < W; i++) {
                        int fxq = std::max(0, std::min((w - 1) * 256 - 1, i * 128 - 64));
                        int fyq = std::max(0, std::min((h - 1) * 256 - 1, yq));
                        const uint16_t *kw = KW + ((((fyq & 255) >> 4) << 4) | ((fxq & 255) >> 4)) * 4;
                        const uint8_t *p = F + (size_t) (fyq >> 8) * w + (fxq >> 8);
                        acc[i] += 16u * (kw[0] * p[0] + kw[1] * p[1] + kw[2] * p[w] + kw[3] * p[w + 1]);
                        ws[i] += 16u * (kw[0] + kw[1] + kw[2] + kw[3]);
                    }
                    continue;
                }
                if (trust[k].empty()) continue;
                const uint8_t *tr = &trust[k][(size_t) std::min(qh - 1, j >> 3) * qw];
                shiftRow(shifts[k], -0.25f, 0.5f, y, W, sx.data(), sy.data());
                for (int i = 0; i < W; i++) {
                    uint32_t r = tr[std::min(qw - 1, i >> 3)];
                    if (!r) continue;
                    int fxq = i * 128 - 64 + sx[i], fyq = yq + sy[i];
                    int u = fxq >> 8, v = fyq >> 8;
                    if (fxq < 0 || fyq < 0 || u >= w - 1 || v >= h - 1) continue;
                    const uint16_t *kw = KW + ((((fyq & 255) >> 4) << 4) | ((fxq & 255) >> 4)) * 4;
                    const uint8_t *p = F + (size_t) v * w + u;
                    acc[i] += r * (kw[0] * p[0] + kw[1] * p[1] + kw[2] * p[w] + kw[3] * p[w + 1]);
                    ws[i] += r * (kw[0] + kw[1] + kw[2] + kw[3]);
                }
            }
            uint8_t *o = &ring[(size_t) (j % 5) * W];
            for (int i = 0; i < W; i++) o[i] = ws[i] ? (uint8_t) ((acc[i] + ws[i] / 2) / ws[i]) : 0;
            if (j - 2 >= ja && j - 2 < jb) emit(j - 2);
        }
        // The last rows of the picture have no rows after them.
        for (int e = std::max(ja, j1 - 2); e < jb; e++) emit(e);
    });

    // Colour: merged at its own size (it holds no detail worth placing finer), then scaled up.
    std::vector<uint8_t> chroma((size_t) hw * hh * 2);
    parallelFor(hh, [&](int ya, int yb) {
        std::vector<uint32_t> av((size_t) hw), au((size_t) hw), aw((size_t) hw);
        std::vector<int32_t> sx((size_t) hw), sy((size_t) hw);
        for (int y = ya; y < yb; y++) {
            const uint8_t *rc = frames[ref] + ySize + (size_t) y * w;
            for (int x = 0; x < hw; x++) {
                av[x] = rc[2 * x] * 16u * 256u;
                au[x] = rc[2 * x + 1] * 16u * 256u;
                aw[x] = 16u * 256u;
            }
            for (int k = 0; k < n; k++) {
                if (k == ref || trust[k].empty()) continue;
                const uint8_t *C = frames[k] + ySize;
                const uint8_t *tr = &trust[k][(size_t) std::min(qh - 1, y >> 1) * qw];
                shiftRow(shifts[k], 0.5f, 2.0f, 2.0f * y + 0.5f, hw, sx.data(), sy.data());
                for (int x = 0; x < hw; x++) {
                    uint32_t r = tr[std::min(qw - 1, x >> 1)];
                    if (!r) continue;
                    int fxq = x * 256 + sx[x] / 2, fyq = y * 256 + sy[x] / 2;
                    int u = fxq >> 8, v = fyq >> 8;
                    if (fxq < 0 || fyq < 0 || u >= hw - 1 || v >= hh - 1) continue;
                    uint32_t ax = (fxq & 255) >> 4, ay = (fyq & 255) >> 4;
                    uint32_t w00 = (16 - ax) * (16 - ay), w01 = ax * (16 - ay), w10 = (16 - ax) * ay, w11 = ax * ay;
                    const uint8_t *p = C + (size_t) v * w + 2 * u;
                    av[x] += r * (w00 * p[0] + w01 * p[2] + w10 * p[w] + w11 * p[w + 2]);
                    au[x] += r * (w00 * p[1] + w01 * p[3] + w10 * p[w + 1] + w11 * p[w + 3]);
                    aw[x] += r * 256u;
                }
            }
            uint8_t *o = &chroma[(size_t) y * hw * 2];
            for (int x = 0; x < hw; x++) {
                o[2 * x] = (uint8_t) ((av[x] + aw[x] / 2) / aw[x]);
                o[2 * x + 1] = (uint8_t) ((au[x] + aw[x] / 2) / aw[x]);
            }
        }
    });
    uint8_t *oc = out + (size_t) W * H;
    parallelFor(h, [&](int ya, int yb) {
        for (int y = ya; y < yb; y++) {
            // Output colour sample (x, y) sits at reference pixel (x, y): half a colour sample off the grid.
            int fyq = std::max(0, std::min((hh - 1) * 256 - 1, y * 128 - 64));
            int v = fyq >> 8;
            int ay = fyq & 255;
            const uint8_t *r0 = &chroma[(size_t) v * hw * 2];
            const uint8_t *r1 = r0 + (size_t) hw * 2;
            uint8_t *o = oc + (size_t) y * W;
            for (int x = 0; x < w; x++) {
                int fxq = std::max(0, std::min((hw - 1) * 256 - 1, x * 128 - 64));
                int u = fxq >> 8;
                int ax = fxq & 255;
                for (int c = 0; c < 2; c++) {
                    int top = r0[2 * u + c] * (256 - ax) + r0[2 * u + 2 + c] * ax;
                    int bot = r1[2 * u + c] * (256 - ax) + r1[2 * u + 2 + c] * ax;
                    o[2 * x + c] = (uint8_t) ((top * (256 - ay) + bot * ay + 32768) >> 16);
                }
            }
        }
    });
    return used | (filled << 8);
}

// NV21 to the RGBA pixels of an upright picture: turned `rotation` degrees clockwise, then mirrored left to
// right. It is the picture a JPEG of these samples would decode to (BT.601 at full range), with the colour
// planes brought up to full size the smooth way (9:3:3:1, as libjpeg's "fancy" upsampling), so a photo can be
// kept without compressing anything away. out: (rotation at 90 or 270: h x w, else w x h) pixels, `stride`
// bytes a row.
int nv21ToRgba(const uint8_t *nv21, int w, int h, uint8_t *out, int stride, int rotation, bool mirror) {
    if (!nv21 || !out || w < 2 || h < 2 || (w & 1) || (h & 1)) return -1;
    rotation = ((rotation % 360) + 360) % 360;
    if (rotation % 90) return -1;
    const int ow = rotation % 180 ? h : w;
    if (stride < ow * 4) return -1;
    const uint8_t *yp = nv21, *vu = nv21 + (size_t) w * h;
    const int cw = w / 2, ch = h / 2;
    parallelFor(h, [&](int from, int to) {
        for (int y = from; y < to; y++) {
            const int cy = y >> 1;
            const int cyn = std::min(ch - 1, std::max(0, cy + ((y & 1) ? 1 : -1)));
            const uint8_t *c0 = vu + (size_t) cy * w, *c1 = vu + (size_t) cyn * w;
            const uint8_t *yr = yp + (size_t) y * w;
            for (int x = 0; x < w; x++) {
                const int cx = (x >> 1) * 2;
                const int cxn = std::min(cw - 1, std::max(0, (x >> 1) + ((x & 1) ? 1 : -1))) * 2;
                const int cr = ((9 * c0[cx] + 3 * c0[cxn] + 3 * c1[cx] + c1[cxn] + 8) >> 4) - 128;
                const int cb = ((9 * c0[cx + 1] + 3 * c0[cxn + 1] + 3 * c1[cx + 1] + c1[cxn + 1] + 8) >> 4) - 128;
                const int l = yr[x];
                int r = l + ((91881 * cr + 32768) >> 16);
                int g = l - ((22554 * cb + 46802 * cr + 32768) >> 16);
                int b = l + ((116130 * cb + 32768) >> 16);
                r = r < 0 ? 0 : (r > 255 ? 255 : r);
                g = g < 0 ? 0 : (g > 255 ? 255 : g);
                b = b < 0 ? 0 : (b > 255 ? 255 : b);
                int ox, oy;
                switch (rotation) {
                    case 90: ox = h - 1 - y; oy = x; break;
                    case 180: ox = w - 1 - x; oy = h - 1 - y; break;
                    case 270: ox = y; oy = w - 1 - x; break;
                    default: ox = x; oy = y; break;
                }
                if (mirror) ox = ow - 1 - ox;
                uint8_t *d = out + (size_t) oy * stride + (size_t) ox * 4;
                d[0] = (uint8_t) r;
                d[1] = (uint8_t) g;
                d[2] = (uint8_t) b;
                d[3] = 255;
            }
        }
    });
    return 0;
}

#ifdef __ANDROID__
// The pixels of `bitmap` (RGBA_8888, already of the upright size) from NV21 at `src`.
jint nv21IntoBitmap(JNIEnv *env, jobject bitmap, jint w, jint h, jint rotation, jboolean mirror, void **px, AndroidBitmapInfo *bi) {
    if (w <= 0 || h <= 0) return -1;
    if (AndroidBitmap_getInfo(env, bitmap, bi) != ANDROID_BITMAP_RESULT_SUCCESS || bi->format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -2;
    const bool turned = (((rotation % 180) + 180) % 180) != 0;
    if ((jint) bi->width != (turned ? h : w) || (jint) bi->height != (turned ? w : h)) return -3;
    if (AndroidBitmap_lockPixels(env, bitmap, px) != ANDROID_BITMAP_RESULT_SUCCESS || !*px) return -4;
    (void) mirror;
    return 0;
}

bool collect(JNIEnv *env, jobjectArray arr, std::vector<const uint8_t *> &out, jlong minBytes) {
    jsize n = env->GetArrayLength(arr);
    for (jsize i = 0; i < n; i++) {
        jobject b = env->GetObjectArrayElement(arr, i);
        auto *p = (const uint8_t *) env->GetDirectBufferAddress(b);
        jlong cap = env->GetDirectBufferCapacity(b);
        env->DeleteLocalRef(b);
        if (!p || cap < minBytes) return false;
        out.push_back(p);
    }
    return !out.empty();
}
#endif

} // namespace

#ifdef __ANDROID__
extern "C" {

// YUV_420_888 planes (any strides) -> tightly packed NV21.
JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_packNv21(JNIEnv *env, jclass, jobject yBuf, jobject uBuf, jobject vBuf,
                                                    jint w, jint h, jint yStride, jint uvStride, jint uvPixel, jobject outBuf) {
    auto *y = (const uint8_t *) env->GetDirectBufferAddress(yBuf);
    auto *u = (const uint8_t *) env->GetDirectBufferAddress(uBuf);
    auto *v = (const uint8_t *) env->GetDirectBufferAddress(vBuf);
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!y || !u || !v || !out) return -1;
    jlong yCap = env->GetDirectBufferCapacity(yBuf);
    jlong uCap = env->GetDirectBufferCapacity(uBuf);
    jlong vCap = env->GetDirectBufferCapacity(vBuf);
    if (env->GetDirectBufferCapacity(outBuf) < (jlong) w * h * 3 / 2) return -2;
    if (yCap < (jlong) yStride * (h - 1) + w) return -3;
    for (int r = 0; r < h; r++) memcpy(out + (size_t) r * w, y + (size_t) r * yStride, (size_t) w);
    uint8_t *c = out + (size_t) w * h;
    const int cw = w / 2, ch = h / 2;
    const jlong need = (jlong) uvStride * (ch - 1) + (jlong) (cw - 1) * uvPixel + 1;
    if (uCap < need || vCap < need) return -4;
    for (int r = 0; r < ch; r++) {
        const uint8_t *ur = u + (size_t) r * uvStride;
        const uint8_t *vr = v + (size_t) r * uvStride;
        uint8_t *o = c + (size_t) r * w;
        for (int x = 0; x < cw; x++) {
            o[2 * x] = vr[(size_t) x * uvPixel];
            o[2 * x + 1] = ur[(size_t) x * uvPixel];
        }
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_mergeNv21(JNIEnv *env, jclass, jobjectArray frames, jint w, jint h, jint ref,
                                                     jfloat sigma, jfloat tone, jobject outBuf) {
    std::vector<const uint8_t *> f;
    jlong need = (jlong) w * h * 3 / 2;
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!collect(env, frames, f, need) || !out || env->GetDirectBufferCapacity(outBuf) < need) return -1;
    if (ref < 0 || ref >= (int) f.size() || (w & 1) || (h & 1)) return -2;
    return mergeNv21(f, w, h, ref, sigma, tone, out);
}

// Super resolution: frames of w x h -> out, an NV21 picture of 2w x 2h in a byte array (it goes straight
// to the JPEG encoder, which wants one). Returns what superNv21 returns, or a negative error.
JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_superNv21(JNIEnv *env, jclass, jobjectArray frames, jint w, jint h, jint ref,
                                                     jfloat sigma, jbyteArray outArr) {
    std::vector<const uint8_t *> f;
    jlong need = (jlong) w * h * 3 / 2;
    if (!outArr || !collect(env, frames, f, need)) return -1;
    if (ref < 0 || ref >= (int) f.size()) return -2;
    if ((jlong) env->GetArrayLength(outArr) < need * 4) return -1;
    jbyte *out = env->GetByteArrayElements(outArr, nullptr);
    if (!out) return -3;
    int rc = superNv21(f, w, h, ref, sigma, (uint8_t *) out);
    env->ReleaseByteArrayElements(outArr, out, 0);
    return rc;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_fuseNv21(JNIEnv *env, jclass, jobjectArray frames, jint w, jint h, jint ref,
                                                    jfloatArray relExposure, jobject outBuf) {
    std::vector<const uint8_t *> f;
    jlong need = (jlong) w * h * 3 / 2;
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!collect(env, frames, f, need) || !out || env->GetDirectBufferCapacity(outBuf) < need) return -1;
    if (ref < 0 || ref >= (int) f.size() || (w & 1) || (h & 1)) return -2;
    if (env->GetArrayLength(relExposure) < (jsize) f.size()) return -3;
    std::vector<float> rel(f.size());
    env->GetFloatArrayRegion(relExposure, 0, (jsize) f.size(), rel.data());
    return fuseNv21(f, w, h, ref, rel.data(), out);
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_mergeRaw16(JNIEnv *env, jclass, jobjectArray frames, jint w, jint h, jint stride,
                                                      jint ref, jint black, jint white, jfloat noiseS, jfloat noiseO,
                                                      jint outScale, jobject outBuf, jint outStride) {
    std::vector<const uint8_t *> f;
    jlong need = (jlong) stride * (h - 1) + (jlong) w * 2;
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!collect(env, frames, f, need) || !out) return -1;
    if (env->GetDirectBufferCapacity(outBuf) < (jlong) outStride * (h - 1) + (jlong) w * 2) return -1;
    if (ref < 0 || ref >= (int) f.size() || w < 64 || h < 64) return -2;
    return mergeRaw16(f, w, h, stride, ref, black, white, noiseS, noiseO, std::max(1, (int) outScale), out, outStride);
}

// Long exposure: folds one NV21 frame into the running result; n = frames already folded in.
// mode 0: brightest pixel wins (acc is NV21 bytes). mode 1: running mean (acc holds 16 bit 8.8 fixed point samples).
JNIEXPORT jlong JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_stackBegin(JNIEnv *env, jclass, jobject frame, jint w, jint h, jfloat sigma) {
    const auto *f = (const uint8_t *) env->GetDirectBufferAddress(frame);
    if (!f || w <= 0 || h <= 0 || env->GetDirectBufferCapacity(frame) < (jlong) w * h * 3 / 2) return 0;
    return (jlong) (intptr_t) stackBegin(f, w, h, sigma);
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_stackAdd(JNIEnv *env, jclass, jlong handle, jobject frame) {
    auto *s = (Stack *) (intptr_t) handle;
    const auto *f = (const uint8_t *) env->GetDirectBufferAddress(frame);
    if (!s || !f || env->GetDirectBufferCapacity(frame) < (jlong) s->w * s->h * 3 / 2) return -1;
    return stackAdd(*s, f);
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_stackFinish(JNIEnv *env, jclass, jlong handle, jobject out, jfloat tone) {
    auto *s = (Stack *) (intptr_t) handle;
    auto *o = (uint8_t *) env->GetDirectBufferAddress(out);
    if (!s || !o || env->GetDirectBufferCapacity(out) < (jlong) s->w * s->h * 3 / 2) return -1;
    return stackFinish(*s, o, tone);
}

JNIEXPORT void JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_stackFree(JNIEnv *, jclass, jlong handle) {
    delete (Stack *) (intptr_t) handle;
}

// One plane of a picture from one layout into another: the camera's frame into a video encoder's buffer.
JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_copyPlane(JNIEnv *env, jclass, jobject src, jint srcRow, jint srcPix, jobject dst,
                                                     jint dstRow, jint dstPix, jint w, jint h) {
    const auto *s = (const uint8_t *) env->GetDirectBufferAddress(src);
    auto *d = (uint8_t *) env->GetDirectBufferAddress(dst);
    if (!s || !d || w <= 0 || h <= 0 || srcPix <= 0 || dstPix <= 0 || srcRow <= 0 || dstRow <= 0) return -1;
    // The last row of a plane may end with its last sample.
    if ((jlong) (h - 1) * srcRow + (jlong) (w - 1) * srcPix + 1 > env->GetDirectBufferCapacity(src)) return -2;
    if ((jlong) (h - 1) * dstRow + (jlong) (w - 1) * dstPix + 1 > env->GetDirectBufferCapacity(dst)) return -3;
    for (int y = 0; y < h; y++) {
        const uint8_t *sp = s + (size_t) y * srcRow;
        uint8_t *dp = d + (size_t) y * dstRow;
        if (srcPix == 1 && dstPix == 1) {
            memcpy(dp, sp, (size_t) w);
        } else {
            for (int x = 0; x < w; x++) dp[(size_t) x * dstPix] = sp[(size_t) x * srcPix];
        }
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_longAdd(JNIEnv *env, jclass, jobject accBuf, jobject frameBuf, jint w, jint h,
                                                   jint mode, jint n) {
    auto *acc = (uint8_t *) env->GetDirectBufferAddress(accBuf);
    auto *f = (const uint8_t *) env->GetDirectBufferAddress(frameBuf);
    const jlong size = (jlong) w * h * 3 / 2;
    if (!acc || !f || w < 2 || h < 2 || (w & 1) || (h & 1) || n < 0) return -1;
    if (env->GetDirectBufferCapacity(frameBuf) < size) return -2;
    if (env->GetDirectBufferCapacity(accBuf) < size * (mode == 1 ? 2 : 1)) return -3;
    if (mode == 1) {
        auto *a = (uint16_t *) acc;
        if (n == 0) {
            for (jlong i = 0; i < size; i++) a[i] = (uint16_t) (f[i] << 8);
        } else {
            const int d = n + 1;
            for (jlong i = 0; i < size; i++) {
                const int cur = a[i];
                a[i] = (uint16_t) (cur + (((int) f[i] << 8) - cur) / d);
            }
        }
        return 0;
    }
    if (n == 0) {
        memcpy(acc, f, (size_t) size);
        return 0;
    }
    uint8_t *ac = acc + (size_t) w * h;
    const uint8_t *fc = f + (size_t) w * h;
    for (int by = 0; by < h / 2; by++) {
        uint8_t *a0 = acc + (size_t) (2 * by) * w, *a1 = a0 + w;
        const uint8_t *f0 = f + (size_t) (2 * by) * w, *f1 = f0 + w;
        uint8_t *acr = ac + (size_t) by * w;
        const uint8_t *fcr = fc + (size_t) by * w;
        for (int bx = 0; bx < w; bx += 2) {
            const int sa = a0[bx] + a0[bx + 1] + a1[bx] + a1[bx + 1];
            const int sf = f0[bx] + f0[bx + 1] + f1[bx] + f1[bx + 1];
            if (sf > sa) {
                // The brighter block also brings its colour.
                acr[bx] = fcr[bx];
                acr[bx + 1] = fcr[bx + 1];
            }
            if (f0[bx] > a0[bx]) a0[bx] = f0[bx];
            if (f0[bx + 1] > a0[bx + 1]) a0[bx + 1] = f0[bx + 1];
            if (f1[bx] > a1[bx]) a1[bx] = f1[bx];
            if (f1[bx + 1] > a1[bx + 1]) a1[bx + 1] = f1[bx + 1];
        }
    }
    return 0;
}

// The running mean of longAdd (8.8 fixed point) as plain bytes.
JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_longMean(JNIEnv *env, jclass, jobject accBuf, jobject outBuf, jint size) {
    auto *a = (const uint16_t *) env->GetDirectBufferAddress(accBuf);
    auto *out = (uint8_t *) env->GetDirectBufferAddress(outBuf);
    if (!a || !out || size <= 0) return -1;
    if (env->GetDirectBufferCapacity(accBuf) < (jlong) size * 2 || env->GetDirectBufferCapacity(outBuf) < size) return -2;
    for (jint i = 0; i < size; i++) {
        const int v = (a[i] + 128) >> 8;
        out[i] = (uint8_t) (v > 255 ? 255 : v);
    }
    return 0;
}

// A photo's NV21 pixels into an upright bitmap, for saving without loss. 0 = done.
JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_nv21ToBitmap(JNIEnv *env, jclass, jobject buf, jint w, jint h, jobject bitmap, jint rotation,
                                                       jboolean mirror) {
    const auto *src = (const uint8_t *) env->GetDirectBufferAddress(buf);
    if (!src || env->GetDirectBufferCapacity(buf) < (jlong) w * h * 3 / 2) return -1;
    void *px = nullptr;
    AndroidBitmapInfo bi;
    jint rc = nv21IntoBitmap(env, bitmap, w, h, rotation, mirror, &px, &bi);
    if (rc != 0) return rc;
    rc = nv21ToRgba(src, w, h, (uint8_t *) px, (int) bi.stride, rotation, mirror);
    AndroidBitmap_unlockPixels(env, bitmap);
    return rc;
}

// The same from a byte array (what the merges that work in the app's own memory hand over).
JNIEXPORT jint JNICALL
Java_red_elevated_ossfocus_proc_NativeProc_nv21ArrayToBitmap(JNIEnv *env, jclass, jbyteArray arr, jint w, jint h, jobject bitmap,
                                                            jint rotation, jboolean mirror) {
    if (!arr || env->GetArrayLength(arr) < (jlong) w * h * 3 / 2) return -1;
    void *px = nullptr;
    AndroidBitmapInfo bi;
    jint rc = nv21IntoBitmap(env, bitmap, w, h, rotation, mirror, &px, &bi);
    if (rc != 0) return rc;
    // No other call into the VM between taking and giving back the array.
    auto *src = (const uint8_t *) env->GetPrimitiveArrayCritical(arr, nullptr);
    rc = src ? nv21ToRgba(src, w, h, (uint8_t *) px, (int) bi.stride, rotation, mirror) : -5;
    if (src) env->ReleasePrimitiveArrayCritical(arr, (void *) src, JNI_ABORT);
    AndroidBitmap_unlockPixels(env, bitmap);
    return rc;
}

} // extern "C"
#endif
