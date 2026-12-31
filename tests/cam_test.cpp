// Menjalankan kelas Camera yang asli dengan webcam palsu di tingkat ioctl usbfs.
#include <poll.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <cstdio>
int fakeIoctl(int, unsigned long, void*);
int fakePoll(pollfd*, unsigned long, int);
#define ioctl(fd, req, arg) fakeIoctl(fd, req, (void*)(arg))
#define poll fakePoll
#include "../app/src/main/cpp/cam.cpp"
#undef ioctl
#undef poll
#define CHECK(x) do { if (!(x)) { printf("GAGAL baris %d: %s\n", __LINE__, #x); exit(1); } } while (0)
static std::mutex fm; static std::deque<usbdevfs_urb*> q; static std::vector<uint8_t> img; static size_t off; static int fid, errors, altNow, sent;
static std::atomic<bool> gone{false}; static bool discard, bulkMode; static uint8_t probe[48]; static int64_t due; static std::atomic<int> starve{0}; static size_t biggest;   // starve: 1 = memori kernel sedang habis
static int put(uint8_t* o, int cap) {            // satu payload UVC
    size_t n = std::min<size_t>(cap - 12, img.size() - off); memset(o, 0, 12); o[0] = 12; o[1] = 0x80 | fid;
    memcpy(o + 12, img.data() + off, n); off += n;
    if (off == img.size()) { o[1] |= 2; off = 0; fid ^= 1; sent++; }
    return n + 12;
}
int fakeIoctl(int, unsigned long r, void* a) {
    Lock l(fm);
    if (gone) { errno = ENODEV; return -1; }
    if (r == USBDEVFS_CONTROL) { auto* c = (usbdevfs_ctrltransfer*)a;
        if (c->bRequest == 1) { memcpy(probe, c->data, c->wLength); return c->wLength; }
        memcpy(c->data, probe, c->wLength); int p = bulkMode ? 60000 : 3000; ((uint8_t*)c->data)[22] = p; ((uint8_t*)c->data)[23] = p >> 8; return c->wLength; }
    if (r == USBDEVFS_SETINTERFACE) { altNow = ((usbdevfs_setinterface*)a)->altsetting; discard = false; return 0; }
    if (r == USBDEVFS_SUBMITURB) { biggest = std::max<size_t>(biggest, ((usbdevfs_urb*)a)->buffer_length); if (starve || q.size() >= 20) { errno = ENOMEM; return -1; } q.push_back((usbdevfs_urb*)a); return 0; }
    if (r == USBDEVFS_DISCARDURB) { discard = true; return 0; }
    if (r == USBDEVFS_REAPURBNDELAY) {
        if (q.empty() || (!discard && nowNs() < due)) { errno = EAGAIN; return -1; }
        auto* u = q.front(); q.pop_front(); *(usbdevfs_urb**)a = u;
        if (discard) { u->status = -ENOENT; return 0; }
        due = nowNs() + 300000;
        if (u->type == USBDEVFS_URB_TYPE_BULK) {
            static std::vector<uint8_t> pay; static size_t po;
            if (po >= pay.size()) { pay.resize(60000); pay.resize(put(pay.data(), 60000)); po = 0; }
            size_t n = std::min<size_t>(u->buffer_length, pay.size() - po); memcpy(u->buffer, pay.data() + po, n); po += n; u->actual_length = n; u->status = 0;
        } else for (int i = 0; i < u->number_of_packets; i++) {
            int cap = u->iso_frame_desc[i].length; u->iso_frame_desc[i].actual_length = put((uint8_t*)u->buffer + i * cap, cap);
            if (rand() % 400 == 0) { u->iso_frame_desc[i].status = -EPROTO; errors++; }
        }
        return 0; }
    return 0;
}
int fakePoll(pollfd* p, unsigned long, int) { usleep(200); p->revents = gone ? POLLHUP : 0; return 1; }

int main() {
    const int W = 640, H = 480;
    std::vector<uint8_t> rgb(W * H * 3); for (size_t i = 0; i < rgb.size(); i++) rgb[i] = i * 7 / 13;
    auto t = tjInitCompress(); unsigned char* o = nullptr; unsigned long n = 0;
    CHECK(!tjCompress2(t, rgb.data(), W, 0, H, TJPF_RGB, &o, &n, TJSAMP_422, 80, 0)); std::vector<uint8_t> jpg(o, o + n); tjFree(o); tjDestroy(t);
    for (int pass = 0; pass < 3; pass++) {       // MJPEG iso, YUY2 iso, MJPEG bulk
        bulkMode = pass == 2; Camera c(3); c.info.controlIf = 0; c.info.streamIf = 1; c.info.bcdUvc = 0x0110;
        c.info.alts.push_back({1, 0x81, false, 1024}); c.info.alts.push_back({7, 0x81, false, 3072});
        if (bulkMode) { c.info.alts.clear(); c.info.alts.push_back({0, 0x81, true, 512}); }
        UvcMode m{pass == 1 ? FMT_YUY2 : FMT_MJPEG, 1, 2, W, H, 333333};
        CHECK(c.claim());
        for (int round = 0; round < 3; round++) {
            { Lock l(fm); off = 0; img = pass == 1 ? std::vector<uint8_t>(W * H * 2, 90) : jpg; }
            CHECK(c.start(m) == 0); if (pass == 0) CHECK(altNow == 7);
            c.tap(true); std::atomic<int> taps{0}; std::atomic<bool> go{true};
            std::thread tap([&] { while (go) if (auto p = c.tapRead(50)) { CHECK(!p->data.empty()); taps++; } });
            std::thread snap([&] { auto s = c.snapshot(3000); CHECK(s.size() > 100 && s[0] == 0xFF && s[1] == 0xD8); });
            int64_t last = 0;
            for (int f = 0; f < 25; f++) { int i = c.waitFrame(3000); CHECK(i >= 0); auto& s = c.slot(i);
                CHECK(s.pts > last && s.w == W && s.h == H && s.cw == W / 2 && s.ch == H); last = s.pts;
                if (pass == 1) CHECK(s.mem[1000] == 90); c.releaseFrame(i); }
            snap.join(); go = false; tap.join(); CHECK(taps > 5); c.stop(); CHECK(altNow == 0 && !c.lost);
        }
        if (pass != 1) {                         // jalur decoder hardware: JPEG utuh, tanpa thread decode
            { Lock l(fm); off = 0; } CHECK(c.start(m, true) == 0); int64_t last = 0;
            for (int f = 0; f < 15; f++) { auto p = c.nextRaw(3000); CHECK(p && p->data == jpg && p->pts > last); last = p->pts; }
            CHECK(c.snapshot(3000).size() > 100); c.stop(); CHECK(!c.nextRaw(10));
        }
        starve = 1; { Lock l(fm); off = 0; } CHECK(c.start(m, true) == 0);      // memori kernel habis saat mulai, lalu pulih
        usleep(300000); CHECK(!c.lost); starve = 0; if (pass != 1) CHECK(c.nextRaw(3000));
        starve = 1; usleep(500000); CHECK(!c.lost); starve = 0;                 // habis di tengah jalan: tidak putus
        { uint32_t n = c.received; for (int k = 0; k < 300 && c.received <= n + 3; k++) usleep(10000); CHECK(c.received > n + 3); }
        starve = 1; for (int k = 0; k < 400 && !c.lost; k++) usleep(10000); CHECK(c.lost); c.stop(); starve = 0;   // tidak pernah pulih: menyerah
        c.lost = false; CHECK(biggest <= 32768);
        { Lock l(fm); off = 0; } CHECK(c.start(m) == 0); CHECK(c.waitFrame(3000) >= 0);
        gone = true;                             // webcam dicabut
        for (int k = 0; k < 100 && !c.lost; k++) usleep(10000);
        CHECK(c.lost); c.stop(); gone = false; { Lock l(fm); q.clear(); }
    }
    printf("SEMUA LULUS, %d paket rusak disimulasikan\n", errors);
}
