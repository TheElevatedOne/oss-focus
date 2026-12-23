// Host check of the super resolution code against scenes with a known answer, with sanitizers:
//   g++ -std=c++17 -O1 -g -fsanitize=address,undefined -pthread -I app/src/main/cpp tools/native-check/super.cpp -o <dir>/super-check && <dir>/super-check
// Each test photographs a scene that is known everywhere (not only at the pixels) with shifted frames of half
// the final size, and measures the result against the scene sampled at the final size.
#include "focusproc.cpp"
#include <random>

static std::mt19937 rng(11);

// The scene: waves of every size and direction, the fine ones weaker, as in a photo. Many are finer than a
// frame can hold (above 0.5 cycles per pixel of a frame); the final size holds them up to 1.
struct Wave { double fx, fy, amp, phase; };
static std::vector<Wave> waves;

static void makeScene() {
    std::uniform_real_distribution<double> u(0, 1);
    for (int i = 0; i < 180; i++) {
        double f = 0.004 * std::pow(0.95 / 0.004, u(rng)), dir = u(rng) * M_PI;
        waves.push_back({f * std::cos(dir), f * std::sin(dir), 1.0 / std::pow(f, 0.6), u(rng) * 2 * M_PI});
    }
    double sum = 0;
    for (auto &wv : waves) sum += wv.amp * wv.amp / 2;
    for (auto &wv : waves) wv.amp *= 30 / std::sqrt(sum);
}

static double sinc(double x) { return std::fabs(x) < 1e-9 ? 1 : std::sin(M_PI * x) / (M_PI * x); }

// The scene as a square sensor pixel of the given size sees it (its mean over the pixel), centred at (x, y).
static double pixel(double x, double y, double size) {
    double v = 128;
    for (auto &wv : waves) v += wv.amp * sinc(wv.fx * size) * sinc(wv.fy * size) * std::sin(2 * M_PI * (wv.fx * x + wv.fy * y) + wv.phase);
    return v;
}

static int W0, H0;
static std::vector<double> truth; // the scene at the final size

struct Result { double rmse, one, oracle; int used; };

// n frames with the given shifts, noise sigma, and a bright box that sits in frame `mover` only. Frame
// `stranger` shows another place altogether (the phone was swung away).
static Result run(const std::vector<std::pair<double, double>> &shift, double sigma, int mover, const char *name, int stranger = -1) {
    const int w = W0, h = H0, n = (int) shift.size();
    const size_t sz = (size_t) w * h * 3 / 2;
    std::normal_distribution<double> noise(0, sigma);
    std::vector<std::vector<uint8_t>> fr((size_t) n, std::vector<uint8_t>(sz, 128));
    for (int k = 0; k < n; k++) {
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            // frame(x + s) shows what the reference shows at x
            double v = k == stranger ? pixel(x + 3000.5, y + 1700.25, 1.0) : pixel(x - shift[k].first, y - shift[k].second, 1.0);
            if (k == mover && x > 300 && x < 360 && y > 60 && y < 120) v = 240;
            fr[k][(size_t) y * w + x] = clamp8((int) std::lround(v + noise(rng)));
        }
    }
    std::vector<const uint8_t *> p;
    std::vector<float> known;
    for (int k = 0; k < n; k++) {
        p.push_back(fr[k].data());
        known.push_back((float) shift[k].first);
        known.push_back((float) shift[k].second);
    }
    const int W = w * 2, H = h * 2;
    std::vector<uint8_t> out((size_t) W * H * 3 / 2), one((size_t) W * H * 3 / 2), best((size_t) W * H * 3 / 2);
    int rc = superNv21(p, w, h, 0, (float) sigma, out.data());
    std::vector<const uint8_t *> single{p[0]};
    superNv21(single, w, h, 0, (float) sigma, one.data());
    superNv21(p, w, h, 0, (float) sigma, best.data(), known.data());
    double e = 0, e1 = 0, eb = 0;
    long cnt = 0;
    int worstMover = 0;
    for (int j = 2 * STILE; j < H - 2 * STILE; j++) for (int i = 2 * STILE; i < W - 2 * STILE; i++) {
        double t = truth[(size_t) j * W + i];
        double d = out[(size_t) j * W + i] - t, d1 = one[(size_t) j * W + i] - t, db = best[(size_t) j * W + i] - t;
        e += d * d;
        e1 += d1 * d1;
        eb += db * db;
        cnt++;
        double x = i * 0.5 - 0.25, y = j * 0.5 - 0.25;
        if (mover >= 0 && x > 305 && x < 355 && y > 65 && y < 115) worstMover = std::max(worstMover, (int) std::fabs(d));
    }
    Result r{std::sqrt(e / cnt), std::sqrt(e1 / cnt), std::sqrt(eb / cnt), 0};
    std::printf("%-26s frames %d places %d  error: %d frames %.2f, one frame %.2f, with the true shifts %.2f", name, rc & 255, rc >> 8, n, r.rmse, r.one, r.oracle);
    if (mover >= 0) std::printf(", worst where something moved %d", worstMover);
    std::printf("\n");
    r.used = rc;
    return r;
}

int main() {
    W0 = 512;
    H0 = 384;
    makeScene();
    truth.resize((size_t) W0 * 2 * H0 * 2);
    for (int j = 0; j < H0 * 2; j++) for (int i = 0; i < W0 * 2; i++) truth[(size_t) j * W0 * 2 + i] = pixel(i * 0.5 - 0.25, j * 0.5 - 0.25, 0.5);
    std::uniform_real_distribution<double> u(-5, 5);
    std::vector<std::pair<double, double>> shake{{0, 0}};
    for (int k = 1; k < 8; k++) shake.push_back({u(rng), u(rng)});
    int bad = 0;
    Result a = run(shake, 2.0, -1, "hand shake, 8 frames");
    if (a.rmse > a.one * 0.85) { std::printf("FAIL: shifted frames should add clearly more than one frame holds\n"); bad++; }
    if (a.rmse > a.oracle * 1.15) { std::printf("FAIL: the shifts are not found well enough\n"); bad++; }
    Result b = run(shake, 6.0, -1, "hand shake, noisy");
    if (b.rmse > b.one * 0.85) { std::printf("FAIL: noisy frames\n"); bad++; }
    std::vector<std::pair<double, double>> still(8, {0, 0});
    Result c = run(still, 2.0, -1, "tripod (no shifts)");
    if ((c.used >> 8) != 1 || (a.used >> 8) < 3) { std::printf("FAIL: places filled, tripod %d (1 expected), hand %d (3 or 4 expected)\n", c.used >> 8, a.used >> 8); bad++; }
    if (c.rmse > c.one * 1.02) { std::printf("FAIL: frames on the same grid must not make it worse\n"); bad++; }
    Result d = run(shake, 2.0, 3, "something moves in frame 3");
    if (d.rmse > a.rmse * 1.1) { std::printf("FAIL: a moving object spoiled the result\n"); bad++; }
    Result s2 = run(shake, 2.0, -1, "frame 5 shows another place", 5);
    if (s2.rmse > a.rmse * 1.1) { std::printf("FAIL: a frame of something else spoiled the result\n"); bad++; }
    if ((a.used & 255) != 8 || (s2.used & 255) != 7) { std::printf("FAIL: frames used %d (8 expected), with a stranger %d (7 expected)\n", a.used, s2.used); bad++; }
    std::vector<std::pair<double, double>> four{{0, 0}, {0.5, 0.5}, {0.5, 0}, {0, 0.5}};
    Result e = run(four, 2.0, -1, "4 frames, half pixel steps");
    if (e.rmse > e.one * 0.9) { std::printf("FAIL: four ideal frames\n"); bad++; }
    // Smallest size taken, and sizes that are refused.
    std::vector<uint8_t> tiny((size_t) 256 * 256 * 3 / 2, 100), tout((size_t) 512 * 512 * 3 / 2);
    std::vector<const uint8_t *> t2{tiny.data(), tiny.data()};
    std::printf("smallest size rc=%d, too small rc=%d, odd size rc=%d\n", superNv21(t2, 256, 256, 0, 2, tout.data()),
                superNv21(t2, 200, 256, 0, 2, tout.data()), superNv21(t2, 255, 256, 0, 2, tout.data()));
    std::printf(bad ? "%d checks FAILED\n" : "all checks passed\n", bad);
    return bad ? 1 : 0;
}
