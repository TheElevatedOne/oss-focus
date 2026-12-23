// Host check of the native merge code, with sanitizers:
//   g++ -std=c++17 -O2 -g -fsanitize=address,undefined -pthread -I app/src/main/cpp tools/native-check/check.cpp -o ref/build/focus-check && ref/build/focus-check
#include "focusproc.cpp"
#include <random>
static std::mt19937 rng(7);
static uint8_t scene(int x, int y) { return (uint8_t)(128 + 60*std::sin(x*0.05)+50*std::cos(y*0.07) + ((x/40+y/40)&1)*10); }
static int failures = 0;
static void expect(bool ok, const char *what) {
    if (!ok) { failures++; std::printf("FAILED: %s\n", what); }
}
int main() {
    const int w = 640, h = 480; size_t n = (size_t)w*h*3/2;
    std::normal_distribution<float> noise(0, 8);
    int shifts[4][2] = {{0,0},{6,-4},{-10,8},{2,2}};
    std::vector<std::vector<uint8_t>> fr(4, std::vector<uint8_t>(n));
    for (int f = 0; f < 4; f++) {
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
            fr[f][(size_t)y*w+x] = clamp8((int)(scene(x+shifts[f][0], y+shifts[f][1]) + noise(rng)));
        for (size_t i = (size_t)w*h; i < n; i++) fr[f][i] = clamp8(128 + (int)noise(rng));
    }
    std::vector<const uint8_t*> p; for (auto &v : fr) p.push_back(v.data());
    std::vector<uint8_t> out(n);
    int rc = mergeNv21(p, w, h, 0, 8.0f, 1.0f, out.data());
    double e0 = 0, e1 = 0; int cnt = 0;
    std::vector<uint8_t> plain(n);
    mergeNv21(p, w, h, 0, 8.0f, 0.0f, plain.data());
    for (int y = 40; y < h-40; y++) for (int x = 40; x < w-40; x++) { double t = scene(x,y); e0 += std::pow(fr[0][(size_t)y*w+x]-t,2); e1 += std::pow(plain[(size_t)y*w+x]-t,2); cnt++; }
    std::printf("merge rc=%d rmse ref=%.2f merged=%.2f\n", rc, std::sqrt(e0/cnt), std::sqrt(e1/cnt));
    expect(rc == 0 && std::sqrt(e1/cnt) < 4.3, "four shifted frames merge to about half the noise");
    // exposure fusion
    float rel[3] = {0.25f, 1.0f, 4.0f};
    std::vector<std::vector<uint8_t>> ex(3, std::vector<uint8_t>(n, 128));
    for (int f = 0; f < 3; f++) for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
        float lin = std::pow(scene(x + (f==2?4:0), y)/255.0f * (x > w/2 ? 1.0f : 0.15f), 2.2f) * rel[f] * 2.5f;
        ex[f][(size_t)y*w+x] = clamp8((int)(255*std::pow(std::min(1.0f, lin), 1/2.2f)));
    }
    std::vector<const uint8_t*> q; for (auto &v : ex) q.push_back(v.data());
    rc = fuseNv21(q, w, h, 1, rel, out.data());
    long sum = 0, clip = 0, clipRef = 0; for (size_t i = 0; i < (size_t)w*h; i++) { sum += out[i]; clip += out[i] >= 254; clipRef += ex[1][i] >= 254; }
    std::printf("fuse rc=%d mean=%.1f clipped=%ld (ref frame %ld)\n", rc, sum/(double)(w*h), clip, clipRef);
    // raw
    const int rw = 644, rh = 484, stride = rw*2 + 16;
    std::vector<std::vector<uint8_t>> raw(5, std::vector<uint8_t>((size_t)stride*rh));
    std::normal_distribution<float> rn(0, 12);
    int rs[5][2] = {{0,0},{4,2},{-6,4},{2,-8},{0,2}};
    auto truth = [&](int x, int y) { return 64 + scene(x/2, y/2) * 3 * (((x&1)+(y&1)) == 1 ? 1.0 : 0.6); };
    for (int f = 0; f < 5; f++) for (int y = 0; y < rh; y++) for (int x = 0; x < rw; x++) {
        uint16_t v = (uint16_t)std::clamp((int)(truth(x + rs[f][0], y + rs[f][1]) + rn(rng)), 0, 1023);
        memcpy(&raw[f][(size_t)y*stride + x*2], &v, 2);
    }
    std::vector<const uint8_t*> r; for (auto &v : raw) r.push_back(v.data());
    std::vector<uint8_t> ro((size_t)stride*rh);
    rc = mergeRaw16(r, rw, rh, stride, 0, 64, 1023, 2e-4f, 1e-4f, 4, ro.data(), stride);
    e0 = e1 = 0; cnt = 0;
    for (int y = 40; y < rh-40; y++) for (int x = 40; x < rw-40; x++) { uint16_t a, b; memcpy(&a, &raw[0][(size_t)y*stride+x*2], 2); memcpy(&b, &ro[(size_t)y*stride+x*2], 2); double t = truth(x,y); e0 += std::pow(a-t,2); e1 += std::pow(b/4.0-t,2); cnt++; }
    std::printf("raw rc=%d rmse ref=%.2f merged=%.2f\n", rc, std::sqrt(e0/cnt), std::sqrt(e1/cnt));
    expect(rc == 0 && std::sqrt(e1/cnt) < 5.8, "five shifted RAW frames merge to under half the noise");
    // A hand that rolled between the frames: every frame turned a little about a point off the middle.
    {
        const int W = 1280, H = 960; const size_t N = (size_t) W * H * 3 / 2;
        // Waves of many lengths and directions: nothing that repeats within the picture.
        struct Wave { double kx, ky, ph, a; };
        std::vector<Wave> waves;
        std::uniform_real_distribution<double> ud(0, 1);
        for (int i = 0; i < 14; i++) {
            const double len = 9 * std::pow(40.0, ud(rng)), dir = ud(rng) * 2 * M_PI;
            waves.push_back({2 * M_PI / len * std::cos(dir), 2 * M_PI / len * std::sin(dir), ud(rng) * 2 * M_PI, 10 + 12 * ud(rng)});
        }
        auto tex = [&](double x, double y) { double v = 128; for (const Wave &q : waves) v += q.a * std::sin(q.kx * x + q.ky * y + q.ph); return v; };
        const double ang[6] = {0, 0.6, -0.5, 0.9, -0.8, 0.35};
        const double sh[6][2] = {{0, 0}, {5, -3}, {-7, 6}, {3, 9}, {-4, -8}, {8, 2}};
        std::normal_distribution<float> nz(0, 8);
        std::vector<std::vector<uint8_t>> fr(6, std::vector<uint8_t>(N, 128));
        for (int f = 0; f < 6; f++) {
            const double c = std::cos(ang[f] * M_PI / 180), sn = std::sin(ang[f] * M_PI / 180);
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                const double rx = x - 500, ry = y - 400;
                fr[f][(size_t) y * W + x] = clamp8((int) std::lround(tex(500 + c * rx - sn * ry + sh[f][0], 400 + sn * rx + c * ry + sh[f][1]) + nz(rng)));
            }
        }
        std::vector<const uint8_t *> p; for (auto &v : fr) p.push_back(v.data());
        std::vector<uint8_t> out(N);
        const int rc = mergeNv21(p, W, H, 0, 8.0f, 0.0f, out.data());
        double e0 = 0, e1 = 0; long cnt = 0;
        for (int y = 60; y < H - 60; y++) for (int x = 60; x < W - 60; x++) {
            const double t = tex(x, y);
            e0 += std::pow(fr[0][(size_t) y * W + x] - t, 2); e1 += std::pow(out[(size_t) y * W + x] - t, 2); cnt++;
        }
        std::printf("rolled hand rc=%d rmse ref=%.2f merged=%.2f (a perfect merge of 6: %.2f)\n", rc, std::sqrt(e0 / cnt), std::sqrt(e1 / cnt), 8 / std::sqrt(6.0));
        // Before the tiles followed the frame's own motion this came to 4.48.
        expect(rc == 0 && std::sqrt(e1 / cnt) < 3.8, "frames that turned by up to 0.9 degrees still merge");
    }
    // A night sky that turned over still ground: faint stars must add up, not be averaged away.
    {
        const int W = 1280, H = 960; const size_t N = (size_t) W * H * 3 / 2;
        struct Star { double x, y, a; };
        std::vector<Star> stars;
        std::uniform_real_distribution<double> ux(-200, W + 200), uy(-200, 700), ua(0, 1);
        for (int i = 0; i < 900; i++) { const double a = ua(rng); stars.push_back({ux(rng), uy(rng), a < 0.75 ? 14 + 10 * a : 60 + 120 * a}); }
        const int NF = 8;
        const double per = 0.22; // degrees a frame, about a pole far above the picture
        const double px = 300, py = -1500;
        std::normal_distribution<float> nz(0, 5);
        // Still ground under the sky, dim and with nothing that repeats.
        struct GW { double kx, ky, ph, a; };
        std::vector<GW> gws;
        std::uniform_real_distribution<double> gd(0, 1);
        for (int i = 0; i < 10; i++) {
            const double len = 10 * std::pow(30.0, gd(rng)), dir = gd(rng) * 2 * M_PI;
            gws.push_back({2 * M_PI / len * std::cos(dir), 2 * M_PI / len * std::sin(dir), gd(rng) * 2 * M_PI, 2 + 4 * gd(rng)});
        }
        auto ground = [&](int x, int y) {
            if (y <= 700 + 30 * std::sin(x * 0.01)) return -1.0;
            double v = 34;
            for (const GW &q : gws) v += q.a * std::sin(q.kx * x + q.ky * y + q.ph);
            return std::max(0.0, v);
        };
        std::vector<std::vector<uint8_t>> fr(NF, std::vector<uint8_t>(N, 128));
        std::vector<std::vector<float>> clean(NF, std::vector<float>((size_t) W * H, 12.f));
        for (int f = 0; f < NF; f++) {
            const double an = (f - 3) * per * M_PI / 180, c = std::cos(an), sn = std::sin(an);
            for (const Star &st : stars) {
                const double rx = st.x - px, ry = st.y - py;
                const double sx = px + c * rx - sn * ry, sy = py + sn * rx + c * ry;
                for (int y = (int) sy - 4; y <= (int) sy + 5; y++) for (int x = (int) sx - 4; x <= (int) sx + 5; x++) {
                    if (x < 0 || y < 0 || x >= W || y >= H) continue;
                    clean[f][(size_t) y * W + x] += (float) (st.a * std::exp(-((x - sx) * (x - sx) + (y - sy) * (y - sy)) / (2 * 1.3 * 1.3)));
                }
            }
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
                const double g = ground(x, y);
                if (g >= 0) clean[f][(size_t) y * W + x] = (float) g;
                fr[f][(size_t) y * W + x] = clamp8((int) std::lround(clean[f][(size_t) y * W + x] + nz(rng)));
            }
        }
        std::vector<const uint8_t *> p; for (auto &v : fr) p.push_back(v.data());
        std::vector<uint8_t> out(N);
        const int ref = 3;
        const int rc = mergeNv21(p, W, H, ref, 5.0f, 0.0f, out.data());
        // How much of each faint star's light is left, and how much noise is left in the sky and on the ground.
        double keptFaint = 0, keptBright = 0; int nFaint = 0, nBright = 0;
        for (const Star &st : stars) {
            const int x = (int) std::lround(st.x), y = (int) std::lround(st.y);
            if (x < 40 || y < 40 || x >= W - 40 || y >= 640) continue;
            double got = 0, want = 0;
            for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) { got += out[(size_t) (y + j) * W + x + i] - 12.0; want += clean[ref][(size_t) (y + j) * W + x + i] - 12.0; }
            if (st.a < 30) { keptFaint += got / want; nFaint++; } else { keptBright += got / want; nBright++; }
        }
        double es = 0, eg = 0; long ns = 0, ng = 0;
        for (int y = 40; y < H - 40; y++) for (int x = 40; x < W - 40; x++) {
            const double d = out[(size_t) y * W + x] - clean[ref][(size_t) y * W + x];
            if (y < 640) { es += d * d; ns++; } else if (y > 760) { eg += d * d; ng++; }
        }
        std::printf("turning sky rc=%d faint stars keep %.0f%% of their light (%d), bright %.0f%% (%d); noise left: sky %.2f, ground %.2f of 5.00 (best %.2f)\n",
                    rc, 100 * keptFaint / std::max(1, nFaint), nFaint, 100 * keptBright / std::max(1, nBright), nBright, std::sqrt(es / ns), std::sqrt(eg / ng), 5 / std::sqrt((double) NF));
        // The same frames through the stack that grows frame by frame (what the stars mode uses), first frame first.
        {
            Stack *st = stackBegin(fr[0].data(), W, H, 5.0f);
            for (int f = 1; f < NF; f++) stackAdd(*st, fr[f].data());
            std::vector<uint8_t> grown(N), all(N);
            const int r2 = stackFinish(*st, grown.data(), 0.0f);
            const int held = st->n;
            delete st;
            mergeNv21(p, W, H, 0, 5.0f, 0.0f, all.data());
            long differ = 0;
            for (size_t i = 0; i < N; i++) differ += std::abs((int) grown[i] - (int) all[i]) > 1;
            std::printf("grown stack rc=%d, %d frames, %ld of %zu samples differ from the merge of all at once\n", r2, held, differ, N);
            expect(r2 == 0 && held == NF && differ == 0, "the growing stack gives the same picture as the merge of all frames");
            expect(stackBegin(fr[0].data(), 63, 64, 5.0f) == nullptr && stackBegin(nullptr, W, H, 5.0f) == nullptr, "the stack refuses odd sizes and no frame");
        }
        // With one offset per tile round the whole frame's the faint stars kept 23 % of their light.
        expect(rc == 0 && keptFaint / std::max(1, nFaint) > 0.65, "faint stars survive a sky that turned");
        expect(keptBright / std::max(1, nBright) > 0.9, "bright stars are kept");
        expect(std::sqrt(es / ns) < 2.0 && std::sqrt(eg / ng) < 2.0, "sky and ground both get their noise averaged");
    }
    // odd / tiny sizes must not crash
    std::vector<uint8_t> tiny((size_t)66*50*3/2, 100), tout(tiny.size());
    std::vector<const uint8_t*> t3{tiny.data(), tiny.data(), tiny.data()};
    std::printf("tiny merge %d fuse %d\n", mergeNv21(t3, 66, 50, 0, 4, 1, tout.data()), fuseNv21(t3, 66, 50, 1, rel, tout.data()));
    {
        // Pixels for a PNG: grey stays exactly grey, the colours are those of a JPEG decoder, and every turn puts
        // each pixel where the upright picture has it.
        const int pw = 8, ph = 6;
        std::vector<uint8_t> nv((size_t) pw * ph * 3 / 2);
        for (int y = 0; y < ph; y++) for (int x = 0; x < pw; x++) nv[(size_t) y * pw + x] = (uint8_t) (10 + y * pw + x);
        std::fill(nv.begin() + pw * ph, nv.end(), 128);
        bool grey = true, placed = true;
        for (int rot = 0; rot < 360; rot += 90) {
            for (int mir = 0; mir < 2; mir++) {
                const int ow = rot % 180 ? ph : pw, oh = rot % 180 ? pw : ph;
                std::vector<uint8_t> px((size_t) ow * oh * 4, 7);
                expect(nv21ToRgba(nv.data(), pw, ph, px.data(), ow * 4, rot, mir != 0) == 0, "nv21ToRgba runs");
                for (int y = 0; y < ph; y++) for (int x = 0; x < pw; x++) {
                    int ox = x, oy = y;
                    if (rot == 90) { ox = ph - 1 - y; oy = x; }
                    if (rot == 180) { ox = pw - 1 - x; oy = ph - 1 - y; }
                    if (rot == 270) { ox = y; oy = pw - 1 - x; }
                    if (mir) ox = ow - 1 - ox;
                    const uint8_t *d = &px[((size_t) oy * ow + ox) * 4];
                    const int want = 10 + y * pw + x;
                    if (d[0] != want || d[1] != want || d[2] != want) placed = false;
                    if (d[0] != d[1] || d[1] != d[2] || d[3] != 255) grey = false;
                }
            }
        }
        expect(grey, "PNG pixels: grey stays grey and opaque");
        expect(placed, "PNG pixels: every turn and the mirror put each pixel in its place, the brightness untouched");
        // Flat colours come out as a JPEG decoder has them (BT.601, full range).
        struct { int y, u, v, r, g, b; } known[] = {{76, 85, 255, 254, 0, 0}, {150, 44, 21, 0, 255, 1}, {29, 255, 107, 0, 0, 254}, {255, 128, 128, 255, 255, 255}, {0, 128, 128, 0, 0, 0}};
        bool colours = true;
        for (auto &k : known) {
            std::fill(nv.begin(), nv.begin() + pw * ph, (uint8_t) k.y);
            for (size_t i = (size_t) pw * ph; i < nv.size(); i += 2) { nv[i] = (uint8_t) k.v; nv[i + 1] = (uint8_t) k.u; }
            std::vector<uint8_t> px((size_t) pw * ph * 4);
            nv21ToRgba(nv.data(), pw, ph, px.data(), pw * 4, 0, false);
            for (size_t i = 0; i < px.size(); i += 4) {
                if (std::abs(px[i] - k.r) > 1 || std::abs(px[i + 1] - k.g) > 1 || std::abs(px[i + 2] - k.b) > 1) colours = false;
            }
        }
        expect(colours, "PNG pixels: red, green, blue, white and black as a JPEG decoder shows them");
        // Odd sizes and turns that are none are refused, not read past.
        std::vector<uint8_t> px((size_t) pw * ph * 4);
        expect(nv21ToRgba(nv.data(), 7, 6, px.data(), 28, 0, false) != 0 && nv21ToRgba(nv.data(), pw, ph, px.data(), pw * 4, 45, false) != 0 &&
               nv21ToRgba(nv.data(), pw, ph, px.data(), pw * 2, 0, false) != 0, "PNG pixels: bad sizes refused");
    }
    std::printf(failures ? "%d checks FAILED\n" : "all checks passed\n", failures);
    return failures ? 1 : 0;
}
