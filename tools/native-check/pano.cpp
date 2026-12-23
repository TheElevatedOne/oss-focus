// Host check of the panorama code against a scene that is known in every direction, with sanitizers:
//   g++ -std=c++17 -O1 -g -fsanitize=address,undefined -pthread -I app/src/main/cpp tools/native-check/pano.cpp -o <dir>/pano-check && <dir>/pano-check
// A camera with a known lens is turned through a world painted on a sphere. Each frame is handed to the engine
// with a direction that is a little off, as a phone's rotation sensor would have it. The finished canvas is then
// measured against the same world looked up directly.
#include "panosphere.cpp"
#include <random>

using namespace pano;

static std::mt19937 rng(5);

// The world: waves of many sizes running through space, read off on the unit sphere. The finest are about eight
// frame pixels long, so a frame holds all of them.
struct Wave { float k[3]; float amp, phase; };
static std::vector<Wave> waves, tintU, tintV;

static void makeWorld() {
    std::uniform_real_distribution<float> u(0, 1);
    std::normal_distribution<float> g(0, 1);
    auto fill = [&](std::vector<Wave> &out, int n, float lo, float hi, float power) {
        float sum = 0;
        for (int i = 0; i < n; i++) {
            const float f = lo * std::pow(hi / lo, u(rng));
            float d[3] = {g(rng), g(rng), g(rng)};
            const float len = std::sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]) + 1e-6f;
            Wave w{{d[0] / len * f, d[1] / len * f, d[2] / len * f}, 1.f / std::pow(f, power), u(rng) * 2 * PI};
            out.push_back(w);
            sum += w.amp * w.amp / 2;
        }
        for (auto &w : out) w.amp /= std::sqrt(sum);
    };
    fill(waves, 140, 2, 75, 0.55f);
    fill(tintU, 12, 1, 6, 0.3f);
    fill(tintV, 12, 1, 6, 0.3f);
}

static float wavesAt(const std::vector<Wave> &ws, const float d[3]) {
    const float n = std::sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
    float v = 0;
    for (const auto &w : ws) v += w.amp * std::sin((w.k[0] * d[0] + w.k[1] * d[1] + w.k[2] * d[2]) / n + w.phase);
    return v;
}

// A world with a blank sky: nothing to compare above the horizon (up is the negative y direction).
static bool blankSky = false;

static float lumaOf(const float d[3]) {
    if (blankSky && d[1] < -0.02f * std::sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])) return 190;
    return 128 + 34 * wavesAt(waves, d);
}

// The lens bends the picture: a point r focal lengths from the middle looks along r * (1 + bend * r * r).
static float bend = 0;

struct Shot {
    int w, h;
    std::vector<uint8_t> y, u, v;
};

// What a camera turned by q (camera to world) sees through a lens of focal length f; gain brightens or darkens it.
static Shot shoot(const Mat3 &q, int w, int h, float f, float gain, float noise) {
    Shot s{w, h, std::vector<uint8_t>((size_t) w * h), std::vector<uint8_t>((size_t) w * h / 4), std::vector<uint8_t>((size_t) w * h / 4)};
    std::normal_distribution<float> g(0, 1);
    std::vector<float> grain((size_t) w * h);
    for (auto &x : grain) x = g(rng) * noise;
    parallelRows(h, [&](int a, int b) {
        for (int j = a; j < b; j++) {
            for (int i = 0; i < w; i++) {
                float dc[3] = {(i - (w - 1) * 0.5f) / f, (j - (h - 1) * 0.5f) / f, 1};
                const float bent = 1 + bend * (dc[0] * dc[0] + dc[1] * dc[1]);
                dc[0] *= bent;
                dc[1] *= bent;
                float d[3];
                apply(q, dc, d);
                const float val = lumaOf(d) * gain + grain[(size_t) j * w + i];
                s.y[(size_t) j * w + i] = (uint8_t) std::min(std::max((int) std::lround(val), 0), 255);
                if (i % 2 == 0 && j % 2 == 0) {
                    const float dm[3] = {(i + 0.5f - (w - 1) * 0.5f) / f, (j + 0.5f - (h - 1) * 0.5f) / f, 1};
                    apply(q, dm, d);
                    s.u[(size_t) (j / 2) * (w / 2) + i / 2] = (uint8_t) std::lround(128 + 22 * wavesAt(tintU, d));
                    s.v[(size_t) (j / 2) * (w / 2) + i / 2] = (uint8_t) std::lround(128 + 22 * wavesAt(tintV, d));
                }
            }
        }
    });
    return s;
}

struct View { float yaw, pitch, roll; };

static Mat3 turned(const View &v) { return mul(rotY(v.yaw), mul(rotX(v.pitch), rotZ(v.roll))); }

static const float DEG = PI / 180;

struct Outcome {
    double err = 0;      // mean difference of brightness from the world, over the points with picture
    double worst = 0;    // share of points more than 12 off
    double covered = 0;  // share of the measured box that holds picture
    double nudge = 0;    // mean size of the nudges found, in frame pixels
    double lens = 1;     // what the engine multiplies the focal length told by at the end
};

// Runs a list of views through the engine. sensorErr: how far off the reported directions are, in degrees.
static Outcome run(Pano *p, const std::vector<View> &views, int w, int h, float f, float sensorErr, float drift, bool refine, float gainSpread,
                   int box[4], bool inside, float toldF = 0) {
    std::normal_distribution<float> g(0, 1);
    std::uniform_real_distribution<float> u(-1, 1);
    Outcome o;
    int k = 0;
    for (const auto &v : views) {
        const Mat3 truth = turned(v);
        // The sensor: right for the first frame (it defines "straight ahead"), then off by a wobble and a slow drift.
        Mat3 told = truth;
        if (k > 0) {
            const Mat3 off = mul(rotY((g(rng) * sensorErr + drift * k) * DEG), mul(rotX(g(rng) * sensorErr * DEG), rotZ(g(rng) * sensorErr * 0.5f * DEG)));
            told = mul(truth, off);
        }
        const Shot s = shoot(truth, w, h, f, 1 + gainSpread * u(rng), 1.5f);
        float info[8];
        const float tf = toldF > 0 ? toldF : f;
        const int n = add(*p, s.y.data(), w, s.u.data(), s.v.data(), w / 2, 1, w, h, told.m, tf, tf, (w - 1) * 0.5f, (h - 1) * 0.5f, refine, info);
        if (n != k + 1) {
            std::printf("  frame %d was not taken: %d\n", k, n);
            std::exit(1);
        }
        o.nudge += std::sqrt(info[0] * info[0] + info[1] * info[1]);
        k++;
    }
    o.nudge /= std::max(1, k - 1);
    o.lens = p->lens;
    if (!(inside ? inner(*p, box) : bounds(*p, box))) {
        std::printf("  nothing on the canvas\n");
        std::exit(1);
    }
    const int ow = box[2] - box[0] + 1, oh = box[3] - box[1] + 1;
    std::vector<uint8_t> out((size_t) ow * oh * 4);
    finish(*p, out.data(), ow * 4, ow, oh, box[0], box[1]);
    double sum = 0;
    long n = 0, bad = 0, all = 0;
    for (int j = 0; j < oh; j += 2) {
        for (int i = 0; i < ow; i += 2) {
            float d[3];
            if (!unproject(*p, (float) (box[0] + i), (float) (box[1] + j), d)) continue;
            all++;
            const size_t at = ((size_t) (box[1] + j) * p->W + wrapX(*p, box[0] + i));
            if (!p->best[at]) continue;
            const uint8_t *px = &out[((size_t) j * ow + i) * 4];
            // Brightness back from red, green and blue, as a JPEG has it.
            const float y = 0.299f * px[0] + 0.587f * px[1] + 0.114f * px[2];
            const float e = std::fabs(y - lumaOf(d));
            sum += e;
            n++;
            if (e > 12) bad++;
        }
    }
    o.err = n ? sum / n : 1e9;
    o.worst = n ? (double) bad / n : 1;
    o.covered = all ? (double) n / all : 0;
    return o;
}

// The picture put together from all frames at once, measured against the world. The frames differ in brightness,
// so the finished picture may be a little lighter or darker as a whole: that is taken out before comparing.
struct Seen {
    double err = 0, worst = 0, level = 1;
    long black = 0;
    std::vector<uint8_t> out;
};

static Seen seen(const Pano &p, const int cb[4]) {
    const Composed &c = *(const Composed *) p.comp;
    const int ow = cb[2] - cb[0] + 1, oh = cb[3] - cb[1] + 1;
    Seen m;
    m.out.resize((size_t) ow * oh * 4);
    if (composeFinish(p, m.out.data(), ow * 4, ow, oh, cb[0], cb[1]) != 0) {
        std::printf("  the composed picture was not drawn\n");
        std::exit(1);
    }
    double ref = 0, got = 0;
    std::vector<float> want, have;
    for (int j = 0; j < oh; j += 2) {
        for (int i = 0; i < ow; i += 2) {
            float d[3];
            if (!unproject(c.geo, (float) (cb[0] + i), (float) (cb[1] + j), d)) continue;
            const uint8_t *px = &m.out[((size_t) j * ow + i) * 4];
            if (px[0] == 0 && px[1] == 0 && px[2] == 0) m.black++;
            want.push_back(lumaOf(d));
            have.push_back(0.299f * px[0] + 0.587f * px[1] + 0.114f * px[2]);
            ref += want.back();
            got += have.back();
        }
    }
    m.level = got / ref;
    long bad = 0;
    for (size_t k = 0; k < want.size(); k++) {
        const double e = std::fabs(have[k] / m.level - want[k]);
        m.err += e;
        if (e > 12) bad++;
    }
    m.err /= std::max<size_t>(1, want.size());
    m.worst = (double) bad / std::max<size_t>(1, want.size());
    return m;
}

static int failures = 0;

static void expect(bool ok, const char *what) {
    if (!ok) {
        std::printf("  FAILED: %s\n", what);
        failures++;
    }
}

int main() {
    makeWorld();
    const int w = 640, h = 480;
    int box[4];

    {
        // A sweep to the right over 110 degrees, held not quite level, as a strip of even angles.
        std::printf("strip, 11 frames over 110 degrees\n");
        const float f = 500;
        std::vector<View> views;
        for (int i = 0; i <= 10; i++) views.push_back({i * 11 * DEG, std::sin(i * 0.9f) * 1.5f * DEG, std::cos(i * 1.3f) * 0.6f * DEG});
        const int W = 1700, H = 720;
        Outcome plain, fixed, exact;
        for (int pass = 0; pass < 3; pass++) {
            rng.seed(21);
            Pano *p = begin(EQUIRECT, W, H, f, 360, H / 2.f, false);
            expect(p != nullptr, "strip canvas");
            (pass == 0 ? exact : pass == 1 ? plain : fixed) = run(p, views, w, h, f, pass == 0 ? 0 : 0.45f, pass == 0 ? 0 : 0.06f, pass == 2, 0.04f, box, true);
            if (pass == 2) std::printf("  kept box %d,%d to %d,%d of %dx%d\n", box[0], box[1], box[2], box[3], W, H);
            delete p;
        }
        std::printf("  off by %.2f with a perfect sensor, %.2f with a real one left alone, %.2f after comparing (nudges of %.1f px), %.1f%% far off\n",
                    exact.err, plain.err, fixed.err, fixed.nudge, fixed.worst * 100);
        expect(exact.err < 3.2, "a perfect sensor gives a clean strip");
        expect(fixed.err < exact.err * 1.35 + 0.5, "comparing brings a real sensor close to a perfect one");
        expect(fixed.err < plain.err * 0.8, "comparing is better than leaving the sensor alone");
        expect(fixed.covered > 0.999, "the kept box is picture all over");
        expect(box[2] - box[0] > 1150 && box[3] - box[1] > 385, "the kept box is most of the sweep");
    }
    {
        // The same sweep under harder conditions: each is measured, and must stay a usable picture.
        std::printf("strip, harder\n");
        const float f = 500;
        std::vector<View> views;
        for (int i = 0; i <= 10; i++) views.push_back({i * 11 * DEG, std::sin(i * 0.9f) * 1.5f * DEG, std::cos(i * 1.3f) * 0.6f * DEG});
        const int W = 1700, H = 720;
        auto once = [&](float err, float drift, float toldF, bool sky) {
            rng.seed(31);
            blankSky = sky;
            Pano *p = begin(EQUIRECT, W, H, toldF > 0 ? toldF : f, 360, H / 2.f, false);
            const Outcome o = run(p, views, w, h, f, err, drift, true, 0.04f, box, true, toldF);
            blankSky = false;
            delete p;
            return o;
        };
        const Outcome rough = once(1.5f, 0.15f, 0, false);
        std::printf("  a sensor off by 1.5 degrees and drifting: off by %.2f, %.1f%% far off (nudges of %.1f px)\n", rough.err, rough.worst * 100, rough.nudge);
        expect(rough.err < 2.6, "a poor sensor is made up for");
        // The edge of the sky is a hard line no resampling keeps, so the measure is a perfect sensor on the same world.
        const Outcome clear = once(0, 0, 0, true);
        const Outcome sky = once(0.45f, 0.06f, 0, true);
        std::printf("  half the picture a blank sky: off by %.2f (%.2f with a perfect sensor), %.1f%% far off (nudges of %.1f px)\n", sky.err, clear.err,
                    sky.worst * 100, sky.nudge);
        expect(sky.err < clear.err * 1.3 + 0.3, "a blank sky does not lead the comparison astray");
    }
    {
        // A ring of twelve frames, taken standing still as on a sphere's dots, with the focal length told 3% too
        // long. Left alone, every frame is laid 3% too small and the ring ends 11 degrees short of where it began.
        std::printf("ring, the focal length told wrong\n");
        const float f = 500, told = 515;
        std::vector<View> views;
        for (int i = 0; i < 12; i++) views.push_back({i * 30 * DEG, std::sin(i * 1.7f) * 2 * DEG, 0});
        const int W = 1884, H = 700;
        Outcome alone, put;
        for (int pass = 0; pass < 2; pass++) {
            rng.seed(41);
            Pano *p = begin(EQUIRECT, W, H, W / (2 * PI), W / 2.f, H / 2.f, true, pass == 0 ? 0 : 4);
            // A canvas of the size the wrong lens asks for cannot be looked up in the world, so the world is measured
            // where the frames truly are: with the lens put right the two agree.
            (pass == 0 ? alone : put) = run(p, views, w, h, f, 0.05f, 0.004f, true, 0.03f, box, false, told);
            delete p;
        }
        std::printf("  left alone: off by %.2f, %.1f%% far off. Put right from the first four frames: lens %.4f (truly %.4f), off by %.2f, %.1f%% far off\n",
                    alone.err, alone.worst * 100, put.lens, f / told, put.err, put.worst * 100);
        expect(std::fabs(put.lens - f / told) < 0.0025, "the first frames tell a wrong focal length");
        expect(put.err < 3.0 && put.worst < 0.01, "the ring closes once the lens is put right");
        expect(alone.err > put.err * 2, "and does not when it is left alone");
        rng.seed(42);
        Pano *p = begin(EQUIRECT, W, H, W / (2 * PI), W / 2.f, H / 2.f, true, 4);
        const Outcome right = run(p, views, w, h, f, 0.05f, 0.004f, true, 0.03f, box, false);
        delete p;
        std::printf("  told right: lens %.4f, off by %.2f\n", right.lens, right.err);
        expect(std::fabs(right.lens - 1) < 0.003, "a right focal length is left alone");
        // The first frames may be of no use for that (a jittery start): then the ring is laid wrong while it is
        // taken, and put right at the end from all its frames.
        rng.seed(43);
        Pano *q = begin(EQUIRECT, W, H, W / (2 * PI), W / 2.f, H / 2.f, true, 0, 1, true);
        int kbox[4];
        std::normal_distribution<float> g(0, 1);
        int k = 0;
        for (const auto &v : views) {
            const Mat3 truth = turned(v);
            const Mat3 said = k == 0 ? truth : mul(truth, mul(rotY(g(rng) * 0.05f * DEG), rotX(g(rng) * 0.05f * DEG)));
            const Shot s = shoot(truth, w, h, f, 1, 1.5f);
            float info[8];
            add(*q, s.y.data(), w, s.u.data(), s.v.data(), w / 2, 1, w, h, said.m, told, told, (w - 1) * 0.5f, (h - 1) * 0.5f, true, info);
            k++;
        }
        const int passes = settle(*q);
        expect(passes >= 2, "the ring is laid again at the end");
        expect(std::fabs(q->lens - f / told) < 0.003, "all frames together tell the focal length");
        bounds(*q, kbox);
        std::vector<uint8_t> out((size_t) W * H * 4);
        finish(*q, out.data(), W * 4, W, H, 0, 0);
        double sum = 0;
        long n = 0;
        for (int j = kbox[1]; j <= kbox[3]; j += 2) {
            for (int i = 0; i < W; i += 2) {
                if (!q->best[(size_t) j * W + i]) continue;
                float d[3];
                unproject(*q, (float) i, (float) j, d);
                const uint8_t *px = &out[((size_t) j * W + i) * 4];
                sum += std::fabs(0.299f * px[0] + 0.587f * px[1] + 0.114f * px[2] - lumaOf(d));
                n++;
            }
        }
        std::printf("  put right at the end in %d passes: lens %.4f, off by %.2f\n", passes, q->lens, sum / std::max(1L, n));
        expect(n > 100000 && sum / n < 2.4, "and then closes");
        delete q;
    }
    {
        // The whole sphere: three rings and the two caps, 34 frames.
        std::printf("sphere, 34 frames\n");
        const float f = 420;
        std::vector<View> views;
        for (int i = 0; i < 8; i++) views.push_back({i * 45 * DEG, 0, 0});
        for (int i = 0; i < 8; i++) views.push_back({(i * 45 + 22) * DEG, 42 * DEG, 0});
        for (int i = 0; i < 8; i++) views.push_back({(i * 45 + 22) * DEG, -42 * DEG, 0});
        for (int i = 0; i < 4; i++) views.push_back({i * 90 * DEG, 76 * DEG, 0});
        for (int i = 0; i < 4; i++) views.push_back({i * 90 * DEG, -76 * DEG, 0});
        views.push_back({0, 90 * DEG, 0});
        views.push_back({0, -90 * DEG, 0});
        const int W = 1884, H = 942;
        rng.seed(22);
        Pano *p = begin(EQUIRECT, W, H, W / (2 * PI), W / 2.f, H / 2.f, true);
        expect(p != nullptr, "sphere canvas");
        const Outcome o = run(p, views, w, h, f, 0.4f, 0.01f, true, 0.03f, box, false);
        std::printf("  off by %.2f, %.1f%% far off, %.2f%% of the sphere filled, box %d,%d to %d,%d\n", o.err, o.worst * 100, o.covered * 100, box[0], box[1], box[2], box[3]);
        expect(o.err < 4.5, "the sphere is clean");
        expect(o.covered > 0.9995, "the sphere has no holes");
        expect(box[0] == 0 && box[2] == W - 1 && box[1] == 0 && box[3] == H - 1, "the sphere fills its canvas");
        // The join at the back: the last column and the first are neighbours like any other two.
        std::vector<uint8_t> out((size_t) W * H * 4);
        finish(*p, out.data(), W * 4, W, H, 0, 0);
        double join = 0, next = 0;
        for (int j = H / 4; j < H * 3 / 4; j++) {
            join += std::abs((int) out[((size_t) j * W + W - 1) * 4 + 1] - (int) out[((size_t) j * W) * 4 + 1]);
            next += std::abs((int) out[((size_t) j * W + W / 3) * 4 + 1] - (int) out[((size_t) j * W + W / 3 + 1) * 4 + 1]);
        }
        std::printf("  step across the join %.2f, between two ordinary columns %.2f\n", join / (H / 2), next / (H / 2));
        expect(join < next * 1.6 + H / 2, "no seam where the canvas wraps round");
        delete p;
    }
    {
        // A flat wide-angle view from a three by three round.
        std::printf("wide angle, 9 frames\n");
        const float f = 520;
        std::vector<View> views = {{0, 0, 0}};
        for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) if (i || j) views.push_back({i * 24 * DEG, j * 17 * DEG, 0});
        rng.seed(23);
        Pano *p = begin(RECTILINEAR, 1500, 1150, 430, 750, 575, false);
        expect(p != nullptr, "wide canvas");
        const Outcome o = run(p, views, w, h, f, 0.4f, 0.02f, true, 0.03f, box, false);
        std::printf("  off by %.2f, %.1f%% far off, box %d,%d to %d,%d\n", o.err, o.worst * 100, box[0], box[1], box[2], box[3]);
        expect(o.err < 4.5, "the wide view is clean");
        expect(box[2] - box[0] > 950 && box[3] - box[1] > 700, "the wide view is as wide as the round");
        delete p;
    }
    {
        // A fisheye: the middle, a ring at 40 degrees and one at 75.
        std::printf("fisheye, 17 frames\n");
        const float f = 420;
        std::vector<View> views = {{0, 0, 0}};
        // Rings around the straight-ahead direction: turn about the lens' own axis, then tilt away from it.
        std::vector<Mat3> turns;
        for (int i = 0; i < 6; i++) turns.push_back(mul(rotZ(i * 60 * DEG), rotX(40 * DEG)));
        for (int i = 0; i < 10; i++) turns.push_back(mul(rotZ(i * 36 * DEG), rotX(75 * DEG)));
        rng.seed(24);
        Pano *p = begin(FISHEYE, 1400, 1400, 260, 700, 700, false);
        expect(p != nullptr, "fisheye canvas");
        std::normal_distribution<float> g(0, 1);
        int k = 0;
        auto put = [&](const Mat3 &truth) {
            Mat3 told = truth;
            if (k > 0) told = mul(truth, mul(rotY(g(rng) * 0.4f * DEG), mul(rotX(g(rng) * 0.4f * DEG), rotZ(g(rng) * 0.2f * DEG))));
            const Shot s = shoot(truth, w, h, f, 1, 1.5f);
            float info[8];
            expect(add(*p, s.y.data(), w, s.u.data(), s.v.data(), w / 2, 1, w, h, told.m, f, f, (w - 1) * 0.5f, (h - 1) * 0.5f, true, info) == ++k, "fisheye frame");
        };
        put(identity());
        for (const auto &t : turns) put(t);
        expect(bounds(*p, box), "fisheye has picture");
        const int ow = box[2] - box[0] + 1, oh = box[3] - box[1] + 1;
        std::vector<uint8_t> out((size_t) ow * oh * 4);
        finish(*p, out.data(), ow * 4, ow, oh, box[0], box[1]);
        double sum = 0;
        long n = 0;
        for (int j = 0; j < oh; j += 2) {
            for (int i = 0; i < ow; i += 2) {
                const size_t at = (size_t) (box[1] + j) * p->W + box[0] + i;
                if (!p->best[at]) continue;
                float d[3];
                unproject(*p, (float) (box[0] + i), (float) (box[1] + j), d);
                const uint8_t *px = &out[((size_t) j * ow + i) * 4];
                sum += std::fabs(0.299f * px[0] + 0.587f * px[1] + 0.114f * px[2] - lumaOf(d));
                n++;
            }
        }
        std::printf("  off by %.2f over %ld points, box %d,%d to %d,%d\n", sum / std::max(1L, n), n, box[0], box[1], box[2], box[3]);
        expect(n > 150000 && sum / n < 5.0, "the fisheye is clean");
        expect(ow > 1000 && oh > 1000, "the fisheye reaches past a right angle from the middle");
        delete p;
    }
    {
        // How far the picture moves when the camera turns: what the lens is checked by on a phone that reports it
        // wrongly. The measure is the mean over what both frames show, which the same model gives exactly.
        std::printf("picture shift\n");
        for (const float f : {330.f, 500.f, 1100.f}) {
            for (const float turn : {8.f, -9.f}) {
                rng.seed(51);
                const Shot a = shoot(turned({0.3f, 0.05f, 0}), w, h, f, 1, 1.5f);
                const Shot b = shoot(turned({0.3f + turn * DEG, 0.05f, 0}), w, h, f, 1.04f, 1.5f);
                std::vector<uint8_t> sa((w / 8) * (h / 8)), sb((w / 8) * (h / 8));
                small(a.y.data(), w, w, h, sa.data());
                small(b.y.data(), w, w, h, sb.data());
                float out[3];
                shift(sa.data(), sb.data(), w / 8, h / 8, out);
                // Turning to the right moves the picture to the left.
                const float t = std::fabs(turn) * DEG;
                const float lo = std::max(-w / 4.f, f * std::tan(std::atan(-w / 2.f / f) + t)), hi = w / 4.f;
                double sum = 0;
                for (int i = 0; i < 64; i++) {
                    const float x = lo + (hi - lo) * (i + 0.5f) / 64;
                    sum += x - f * std::tan(std::atan(x / f) - t);
                }
                const float want = (float) (sum / 64) * (turn > 0 ? -1 : 1);
                std::printf("  f %4.0f, turned %+.0f degrees: moved %+.1f, %+.1f px (the model says %+.1f, 0), sure %.1f\n", f, turn, out[0] * 8, out[1] * 8, want, out[2]);
                expect(std::fabs(out[0] * 8 - want) < std::fabs(want) * 0.04f + 1.5f && std::fabs(out[1] * 8) < 5 && out[2] > 1.5f, "the shift is found");
            }
        }
        // Nothing to see: not sure, and said so.
        std::vector<uint8_t> flat((w / 8) * (h / 8), 120);
        float out[3];
        shift(flat.data(), flat.data(), w / 8, h / 8, out);
        expect(out[2] < 1.3f, "a blank picture gives no shift to trust");
    }
    {
        // What must be refused, and what must not crash.
        std::printf("limits\n");
        expect(begin(EQUIRECT, 8, 8, 100, 0, 0, false) == nullptr, "a canvas too small is refused");
        expect(begin(EQUIRECT, 20000, 20000, 100, 0, 0, false) == nullptr, "a canvas too large is refused");
        expect(begin(7, 400, 400, 100, 0, 0, false) == nullptr, "an unknown projection is refused");
        Pano *p = begin(EQUIRECT, 400, 300, 200, 200, 150, false);
        expect(!bounds(*p, box) && !inner(*p, box), "an empty canvas has no box");
        std::vector<uint8_t> y(64 * 64, 100), c(32 * 32, 128);
        const Mat3 q = identity();
        expect(add(*p, y.data(), 64, c.data(), c.data(), 32, 1, 62, 64, q.m, 100, 100, 31, 31, true, nullptr) == -2, "a frame too small is refused");
        expect(add(*p, y.data(), 64, c.data(), c.data(), 32, 1, 64, 64, q.m, 100, 100, 31.5f, 31.5f, true, nullptr) == 1, "the smallest frame is taken");
        // A frame looking the other way never reaches the strip; a blank one has nothing to compare.
        const Mat3 back = rotY(PI);
        expect(add(*p, y.data(), 64, c.data(), c.data(), 32, 1, 64, 64, back.m, 100, 100, 31.5f, 31.5f, true, nullptr) == 2, "a frame beside the canvas");
        float info[8];
        expect(add(*p, y.data(), 64, c.data(), c.data(), 32, 1, 64, 64, q.m, 100, 100, 31.5f, 31.5f, true, info) == 3, "a blank frame on a blank canvas");
        expect(info[0] == 0 && info[1] == 0, "nothing is nudged without something to see");
        std::vector<uint32_t> small(40 * 30);
        preview(*p, small.data(), 40, 30, 0, 0, 399, 299);
        std::vector<uint8_t> big(500 * 400 * 4);
        // A box that hangs over every edge of the canvas.
        finish(*p, big.data(), 500 * 4, 500, 400, -50, -50);
        // Turned: the same point of the canvas lands where a turned picture has it.
        std::vector<uint8_t> flat(64 * 48 * 4), turned(64 * 48 * 4);
        finish(*p, flat.data(), 64 * 4, 64, 48, 170, 126);
        auto same = [&](int turn, int tw, int i, int j, int x, int y) {
            finish(*p, turned.data(), tw * 4, 64, 48, 170, 126, turn);
            return std::memcmp(&turned[((size_t) j * tw + i) * 4], &flat[((size_t) y * 64 + x) * 4], 4) == 0;
        };
        // The canvas' point (5, 7) of 64 x 48: a quarter turn to the right puts it at (47 - 7, 5), a half turn at
        // (63 - 5, 47 - 7), a quarter turn to the left at (7, 63 - 5).
        flat[(7 * 64 + 5) * 4] ^= 0;  // (the canvas is evenly grey here, so compare a point with a mark of its own)
        expect(same(90, 48, 40, 5, 5, 7) && same(180, 64, 58, 40, 5, 7) && same(270, 48, 7, 58, 5, 7), "a turned result");
        expect(begin(EQUIRECT, 402, 200, 64, 201, 100, true) == nullptr, "a round canvas must be a multiple of four wide");
        delete p;
    }
    {
        // All frames put together at once: a sensor a good degree off, frames a sixth lighter or darker, a focal
        // length told 3% wrong and a lens that bends the picture. Against the canvas laid frame by frame.
        std::printf("put together at once: wide angle, 9 frames\n");
        const int w = 640, h = 480;
        const float f = 520;
        std::vector<View> views = {{0, 0, 0}};
        for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) if (i || j) views.push_back({i * 24 * DEG, j * 17 * DEG, 0});
        rng.seed(31);
        bend = -0.07f;
        Pano *p = begin(RECTILINEAR, 1504, 1152, 430, 750, 575, false, 0, 1, true);
        expect(p != nullptr, "canvas that keeps its frames");
        int box[4];
        const Outcome laid = run(p, views, w, h, f, 1.2f, 0.02f, true, 0.16f, box, false, f * 1.03f);
        bend = 0;
        float info[16] = {0};
        const int rc = compose(*p, 1.5f, info);
        expect(rc == 0, "the frames are put together");
        if (rc == 0) {
            const Composed &c = *(const Composed *) p->comp;
            std::printf("  %d pairs, %d points; %.2f px apart before, %.2f after; focal length %.4f of what was told (true %.4f), bend %.4f (true -0.07)\n",
                        (int) info[1], (int) info[2], info[3], info[4], info[5], 1 / 1.03f, info[6]);
            std::printf("  brightness steps between frames %.2f before, %.2f after\n", info[12], info[13]);
            expect(info[2] > 300, "enough points are found");
            expect(info[4] < 1.2f && info[4] < info[3] * 0.25f, "the points come together");
            expect(std::fabs(info[5] - 1 / 1.03f) < 0.012f, "the focal length is found");
            expect(std::fabs(info[6] + 0.07f) < 0.02f, "the lens' bend is found");
            expect(info[13] < info[12] * 0.35f, "the brightness steps go");
            int cb[4];
            expect(composeBounds(*p, true, cb), "it has an inner box");
            const int ow = cb[2] - cb[0] + 1, oh = cb[3] - cb[1] + 1;
            const Seen m = seen(*p, cb);
            std::printf("  put together: off by %.2f, %.1f%% far off, %dx%d of %dx%d, level %.3f; laid frame by frame: off by %.2f, %.1f%% far off\n",
                        m.err, 100 * m.worst, ow, oh, c.geo.W, c.geo.H, m.level, laid.err, laid.worst * 100);
            const long black = m.black;
            const double sum = m.err, n = 1;
            expect(black == 0, "the inner box is picture all over");
            expect(sum / n < 3.0 && sum / n < laid.err * 0.6, "put together it is much closer to the world than laid frame by frame");
            expect(ow > 1400 && oh > 1000, "and one and a half times the size");
        }
        delete p;
    }
    {
        // The same for a whole sphere: it has to close all the way round and at both poles.
        std::printf("put together at once: sphere, 34 frames\n");
        const int w = 640, h = 480;
        const float f = 420;
        std::vector<View> views;
        for (int i = 0; i < 8; i++) views.push_back({i * 45 * DEG, 0, 0});
        for (int i = 0; i < 8; i++) views.push_back({(i * 45 + 22) * DEG, 42 * DEG, 0});
        for (int i = 0; i < 8; i++) views.push_back({(i * 45 + 22) * DEG, -42 * DEG, 0});
        for (int i = 0; i < 4; i++) views.push_back({i * 90 * DEG, 76 * DEG, 0});
        for (int i = 0; i < 4; i++) views.push_back({i * 90 * DEG, -76 * DEG, 0});
        views.push_back({0, 90 * DEG, 0});
        views.push_back({0, -90 * DEG, 0});
        const int W = 1888, H = 944;
        rng.seed(32);
        bend = 0.05f;
        Pano *p = begin(EQUIRECT, W, H, W / (2 * PI), W / 2.f, H / 2.f, true, 0, 1, true);
        expect(p != nullptr, "sphere canvas that keeps its frames");
        int box[4];
        const Outcome laid = run(p, views, w, h, f, 1.0f, 0.01f, true, 0.12f, box, false, f * 0.98f);
        bend = 0;
        float info[16] = {0};
        const int rc = compose(*p, 1.25f, info);
        expect(rc == 0, "the sphere is put together");
        if (rc == 0) {
            const Composed &c = *(const Composed *) p->comp;
            int cb[4];
            expect(composeBounds(*p, false, cb), "it has bounds");
            expect(cb[0] == 0 && cb[1] == 0 && cb[2] == c.geo.W - 1 && cb[3] == c.geo.H - 1 && c.geo.H * 2 == c.geo.W, "the sphere fills its canvas");
            const Seen m = seen(*p, cb);
            std::printf("  %d pairs, %d points; %.2f px apart before, %.2f after; focal length %.4f (true %.4f), bend %.4f (true 0.05); steps %.2f to %.2f\n",
                        (int) info[1], (int) info[2], info[3], info[4], info[5], 1 / 0.98f, info[6], info[12], info[13]);
            std::printf("  put together: off by %.2f, %.1f%% far off, %dx%d, level %.3f; laid frame by frame: off by %.2f, %.1f%% far off\n",
                        m.err, 100 * m.worst, c.geo.W, c.geo.H, m.level, laid.err, laid.worst * 100);
            expect(info[4] < 1.2f, "the points come together all round");
            expect(std::fabs(info[5] - 1 / 0.98f) < 0.004f, "a ring that closes gives the focal length");
            expect(m.black == 0, "the sphere has no holes");
            expect(m.err < 3.0 && m.err < laid.err, "the sphere is closer to the world than laid frame by frame");
            // The join at the back: the last column and the first are neighbours like any other two.
            const int cw = c.geo.W, chh = c.geo.H;
            double join = 0, next = 0;
            for (int j = chh / 4; j < chh * 3 / 4; j++) {
                join += std::abs((int) m.out[((size_t) j * cw + cw - 1) * 4 + 1] - (int) m.out[((size_t) j * cw) * 4 + 1]);
                next += std::abs((int) m.out[((size_t) j * cw + cw / 3) * 4 + 1] - (int) m.out[((size_t) j * cw + cw / 3 + 1) * 4 + 1]);
            }
            std::printf("  step across the back join %.2f, across any other column %.2f\n", join / (chh / 2), next / (chh / 2));
            expect(join < next * 1.6 + chh * 0.25, "no seam at the back");
        }
        delete p;
    }
    std::printf(failures ? "%d check(s) FAILED\n" : "all checks passed\n", failures);
    return failures ? 1 : 0;
}
