#include "../app/src/main/cpp/uvc_proto.h"
#include <turbojpeg.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#define CHECK(x) do { if (!(x)) { printf("GAGAL baris %d: %s\n", __LINE__, #x); exit(1); } } while (0)
using V = std::vector<uint8_t>;
static void add(V& d, V x) { x.insert(x.begin(), x.size() + 1); d.insert(d.end(), x.begin(), x.end()); }
static V frame(uint8_t sub, uint8_t idx, int w, int h, std::vector<uint32_t> fps) {
    V f = {0x24, sub, idx, 0, (uint8_t)w, (uint8_t)(w >> 8), (uint8_t)h, (uint8_t)(h >> 8)};
    f.resize(20 + 4); f.push_back(fps.size());
    for (auto r : fps) { uint32_t i = 10000000 / r; for (int k = 0; k < 4; k++) f.push_back(i >> (8 * k)); }
    return f;
}
static V jpeg(int w, int h) {
    V rgb(w * h * 3); for (size_t i = 0; i < rgb.size(); i++) rgb[i] = i * 7 / 13;
    auto t = tjInitCompress(); unsigned char* o = nullptr; unsigned long n = 0;
    CHECK(!tjCompress2(t, rgb.data(), w, 0, h, TJPF_RGB, &o, &n, TJSAMP_422, 90, 0));
    V r(o, o + n); tjFree(o); tjDestroy(t); return r;
}
static V pay(uint8_t flags, const uint8_t* p, size_t n) { V v = {12, flags}; v.resize(12); v.insert(v.end(), p, p + n); return v; }
int main() {
    V d; V dev(17); dev[0] = 1; add(d, dev);
    add(d, {2, 0, 0, 4, 1, 0, 0x80, 250});
    add(d, {4, 0, 0, 0, 14, 1, 0, 0}); add(d, {0x24, 1, 0x00, 0x01, 0, 0, 0, 0, 0, 0, 1, 1});
    { V ct(17); ct = {0x24, 2, 1, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 3, 0x0e, 0, 0}; add(d, ct); add(d, {0x24, 5, 2, 1, 0, 0, 2, 0x7f, 0x15, 0}); }
    add(d, {4, 1, 0, 0, 14, 2, 0, 0});
    add(d, {0x24, 6, 1, 6, 1, 1, 0, 0, 0, 0});
    add(d, frame(7, 1, 1920, 1080, {60, 30, 15})); add(d, frame(7, 2, 2560, 1440, {30, 15})); add(d, frame(7, 3, 2560, 1920, {30, 15}));
    V yuy = {0x24, 4, 2, 1, 'Y', 'U', 'Y', '2'}; yuy.resize(26); add(d, yuy); add(d, frame(5, 1, 640, 480, {30}));
    for (int a = 1; a <= 3; a++) {
        add(d, {4, 1, (uint8_t)a, 1, 14, 2, 0, 0});
        int mp = 1024 | (a - 1) << 11; add(d, {5, 0x81, 5, (uint8_t)mp, (uint8_t)(mp >> 8), 1});
    }
    add(d, {4, 2, 0, 1, 1, 2, 0, 0}); add(d, {5, 0x82, 5, 0xc0, 0, 4});   // mic: tidak boleh ikut
    UvcInfo u; CHECK(parseDescriptors(d.data(), d.size(), u));
    CHECK(u.controlIf == 0 && u.streamIf == 1 && u.modes.size() == 8 && u.alts.size() == 3);
    CHECK(u.cameraUnit == 1 && u.cameraControls == 0x0e && u.processUnit == 2 && u.processControls == 0x157f);
    CHECK(u.modes[5].width == 2560 && u.modes[5].height == 1920 && u.modes[7].type == FMT_YUY2);
    CHECK(chooseAlt(u, 1500)->packet == 2048 && chooseAlt(u, 9999)->packet == 3072);
    for (size_t n = 0; n < d.size(); n++) { UvcInfo x; V cut(d.begin(), d.begin() + n); parseDescriptors(cut.data(), n, x); }
    srand(1); for (int k = 0; k < 20000; k++) { V z = d; for (int j = 0; j < 8; j++) z[rand() % z.size()] = rand(); UvcInfo x; parseDescriptors(z.data(), z.size(), x); }

    V j = jpeg(640, 480); FrameAssembler a; std::vector<V> got; a.onFrame = [&](V& b) { got.push_back(b); };
    auto send = [&](int fid, bool eof, size_t lose) {
        size_t k = 0; for (size_t o = 0; o < j.size(); o += 1000, k++) {
            size_t n = std::min<size_t>(1000, j.size() - o); bool last = o + n == j.size();
            auto p = pay(fid | (last && eof ? 2 : 0), j.data() + o, n);
            if (k == lose) a.markError(); else a.feed(p.data(), p.size());
        } };
    a.reset(FMT_MJPEG, 0, 1 << 20);
    send(0, true, 0);                       // mulai di tengah: dibuang
    send(1, true, 9999); send(0, true, 9999); CHECK(got.size() == 2 && got[0] == j);
    send(1, true, 3); CHECK(got.size() == 2 && a.damaged == 1);
    send(0, false, 9999); send(1, true, 9999); CHECK(got.size() == 4);     // tanpa EOF
    a.reset(FMT_YUY2, 640 * 480 * 2, 1 << 20); got.clear();
    V raw(640 * 480 * 2, 9); for (int f = 0; f < 3; f++) { auto p = pay((f & 1) | 2, raw.data(), raw.size() - (f == 2 ? 2 : 0)); a.feed(p.data(), p.size()); }
    CHECK(got.size() == 1 && a.damaged == 1);
    for (int k = 0; k < 200000; k++) { V r(rand() % 40); for (auto& b : r) b = rand(); a.feed(r.data(), r.size()); }

    // JPEG tanpa tabel Huffman harus jadi file yang bisa dibuka, dengan gambar yang sama
    V nd = {0xFF, 0xD8}; size_t i = 2; while (j[i + 1] != 0xDA) { size_t n = 2 + (j[i + 2] << 8 | j[i + 3]); if (j[i + 1] != 0xC4) nd.insert(nd.end(), j.begin() + i, j.begin() + i + n); i += n; }
    nd.insert(nd.end(), j.begin() + i, j.end()); CHECK(nd.size() < j.size());
    V c = completeJpeg(nd.data(), nd.size()); CHECK(c.size() > nd.size());  // satu segmen DHT gabungan, jadi sedikit lebih ringkas
    auto t = tjInitDecompress(); V x(640 * 480 * 3), y(x);
    CHECK(!tjDecompress2(t, j.data(), j.size(), x.data(), 640, 0, 480, TJPF_RGB, 0));
    CHECK(!tjDecompress2(t, c.data(), c.size(), y.data(), 640, 0, 480, TJPF_RGB, 0)); CHECK(x == y);
    CHECK(completeJpeg(j.data(), j.size()) == j);
    tjDestroy(t); puts("SEMUA LULUS");
}
