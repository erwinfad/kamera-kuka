// Akses webcam UVC langsung lewat usbfs. File descriptor-nya berasal dari UsbManager,
// jadi hanya perangkat yang diizinkan pengguna yang bisa dibuka.
#include "uvc_proto.h"
#include <jni.h>
#ifdef __ANDROID__
#include <android/log.h>
#define SAY(...) __android_log_print(ANDROID_LOG_INFO, "KameraKUKA", __VA_ARGS__)
#else
#define SAY(...) (void)0
#endif
#include <turbojpeg.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <time.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif

using Lock = std::unique_lock<std::mutex>;
using std::chrono::milliseconds;

static int64_t nowNs() { timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000LL + t.tv_nsec; }

struct Packet { std::vector<uint8_t> data; int64_t pts = 0; };
using PacketRef = std::shared_ptr<Packet>;

struct Slot {
    enum State { FREE, DECODING, READY, HELD } state = FREE;
    uint8_t* mem = nullptr;
    int64_t pts = 0; uint64_t order = 0;
    int w = 0, h = 0, cw = 0, ch = 0;
};

class Camera {
public:
    UvcInfo info;
    std::atomic<bool> lost{false};
    std::atomic<uint32_t> received{0}, damagedCount{0}, skipped{0};

    explicit Camera(int fd) : fd_(fd) {}
    ~Camera() { stop(); if (claimed_) { release(info.streamIf); release(info.controlIf); } }

    bool claim() {
        claimed_ = claimIf(info.controlIf) && claimIf(info.streamIf);
        return claimed_;
    }

    // 1 = low, 2 = full (12 Mbps), 3 = high (480 Mbps), 5+ = super; negatif = tidak diketahui
    int speed() { return ioctl(fd_, USBDEVFS_GET_SPEED, 0); }

    // Bantuan cahaya di kamera sendiri: kompensasi cahaya belakang, dan pencahayaan lebih lama saat gelap.
    bool light(int level) {
        if (level == 0 && !lit_) return true;
        lit_ = level > 0;
        bool any = false;
        if (info.processControls >> 8 & 1) {
            int def = getU(info.processUnit, 1, 0x87, 2), max = getU(info.processUnit, 1, 0x83, 2);
            if (def >= 0 && max >= def) any |= setU(info.processUnit, 1, 2, def + (max - def) * level / 2);
        }
        if (info.cameraControls >> 2 & 1) any |= setU(info.cameraUnit, 3, 1, level == 2);
        return any;
    }

    // hardware: frame MJPEG diserahkan mentah ke decoder TV, tanpa thread decode dan tanpa memori YUV.
    int start(const UvcMode& m, bool hardware = false) {
        stop();
        mode_ = m;
        int err = negotiate();
        if (err) return err;
        const UvcAlt* alt = chooseAlt(info, payload_);
        if (!alt) return EINVAL;
        alt_ = *alt;
        if (!setAlt(alt_.alt)) return errno;
        if (!hardware) for (auto& s : slots_) {
            s.mem = (uint8_t*)malloc((size_t)m.width * m.height * 3);
            s.state = Slot::FREE;
            if (!s.mem) { freeSlots(); return ENOMEM; }
        }
        size_t raw = (size_t)m.width * m.height * 2;
        asm_.reset(m.type, raw, raw + 65536);
        asm_.onFrame = [this](std::vector<uint8_t>& b) { deliver(b); };
        received = damagedCount = skipped = 0;
        order_ = 0;
        running_ = true;
        usb_ = std::thread([this] { usbLoop(); });
        for (int i = 0; i < (hardware ? 0 : 3); i++) decoders_.emplace_back([this] { decodeLoop(); });
        return 0;
    }

    void stop() {
        if (!running_) return;
        { Lock l(m_); running_ = false; tap_ = false; }
        cv_.notify_all();
        usb_.join();
        for (auto& t : decoders_) t.join();
        decoders_.clear(); queue_.clear(); tapQueue_.clear(); pool_.clear(); snap_.reset();
        freeSlots();
        setAlt(0);
    }

    // Frame hasil decode berikutnya, selalu berurutan.
    int waitFrame(int timeoutMs) {
        Lock l(m_);
        int found = -1;
        cv_.wait_for(l, milliseconds(timeoutMs), [&] { found = nextReady(); return found >= 0 || !running_ || lost; });
        if (found >= 0) slots_[found].state = Slot::HELD;
        return found;
    }
    void releaseFrame(int i) { { Lock l(m_); slots_[i].state = Slot::FREE; } cv_.notify_all(); }
    Slot& slot(int i) { return slots_[i]; }

    // JPEG utuh dari frame berikutnya (kualitas asli kamera, tanpa kompresi ulang).
    std::vector<uint8_t> snapshot(int timeoutMs) {
        PacketRef p;
        {
            Lock l(m_);
            snap_.reset(); wantSnap_ = true;
            cv_.wait_for(l, milliseconds(timeoutMs), [&] { return snap_ || !running_ || lost; });
            wantSnap_ = false; p = std::move(snap_); snap_.reset();
        }
        if (!p) return {};
        if (mode_.type == FMT_MJPEG) return completeJpeg(p->data.data(), p->data.size());
        return encodeYuy2(p->data);
    }

    void tap(bool on) { { Lock l(m_); tap_ = on; tapQueue_.clear(); } cv_.notify_all(); }
    PacketRef nextRaw(int timeoutMs) {                   // hanya untuk mode hardware
        Lock l(m_);
        cv_.wait_for(l, milliseconds(timeoutMs), [&] { return !queue_.empty() || !running_ || lost; });
        if (queue_.empty()) return nullptr;
        auto p = queue_.front(); queue_.pop_front();
        return p;
    }
    PacketRef tapRead(int timeoutMs) {
        Lock l(m_);
        cv_.wait_for(l, milliseconds(timeoutMs), [&] { return !tapQueue_.empty() || !tap_ || !running_ || lost; });
        if (tapQueue_.empty()) return nullptr;
        auto p = tapQueue_.front(); tapQueue_.pop_front();
        return p;
    }

private:
    int fd_;
    bool claimed_ = false, lit_ = false;
    UvcMode mode_{};
    UvcAlt alt_{};
    uint32_t payload_ = 0;
    FrameAssembler asm_;
    std::atomic<bool> running_{false};
    std::thread usb_;
    std::vector<std::thread> decoders_;
    std::mutex m_;
    std::condition_variable cv_;
    std::deque<PacketRef> queue_, tapQueue_;
    std::vector<PacketRef> pool_;
    PacketRef snap_;
    bool wantSnap_ = false, tap_ = false;
    Slot slots_[5];
    uint64_t order_ = 0;

    void freeSlots() { for (auto& s : slots_) { free(s.mem); s.mem = nullptr; s.state = Slot::FREE; } }

    bool claimIf(int n) {
        usbdevfs_ioctl d{n, USBDEVFS_DISCONNECT, nullptr};
        ioctl(fd_, USBDEVFS_IOCTL, &d);                  // gagal kalau memang tidak ada driver: tidak apa-apa
        return ioctl(fd_, USBDEVFS_CLAIMINTERFACE, &n) == 0;
    }
    void release(int n) { ioctl(fd_, USBDEVFS_RELEASEINTERFACE, &n); }
    bool setAlt(int alt) {
        usbdevfs_setinterface s{(unsigned)info.streamIf, (unsigned)alt};
        return ioctl(fd_, USBDEVFS_SETINTERFACE, &s) == 0;
    }
    int control(uint8_t type, uint8_t req, int selector, uint8_t* data, int len) {
        usbdevfs_ctrltransfer c{};
        c.bRequestType = type; c.bRequest = req; c.wValue = selector << 8;
        c.wIndex = info.streamIf; c.wLength = len; c.timeout = 2000; c.data = data;
        return ioctl(fd_, USBDEVFS_CONTROL, &c);
    }

    int unitControl(uint8_t type, uint8_t req, int unit, int selector, uint8_t* data, int len) {
        usbdevfs_ctrltransfer c{};
        c.bRequestType = type; c.bRequest = req; c.wValue = selector << 8;
        c.wIndex = unit << 8 | info.controlIf; c.wLength = len; c.timeout = 500; c.data = data;
        return ioctl(fd_, USBDEVFS_CONTROL, &c);
    }
    int getU(int unit, int selector, uint8_t req, int len) {
        uint8_t b[2] = {};
        return unitControl(0xA1, req, unit, selector, b, len) == len ? b[0] | b[1] << 8 : -1;
    }
    bool setU(int unit, int selector, int len, int value) {
        uint8_t b[2] = {(uint8_t)value, (uint8_t)(value >> 8)};
        return unitControl(0x21, 0x01, unit, selector, b, len) >= 0;
    }

    int negotiate() {
        const int full = info.bcdUvc >= 0x0150 ? 48 : info.bcdUvc >= 0x0110 ? 34 : 26;
        int err = EIO;
        for (int len : {full, 26}) {
            uint8_t b[48] = {1, 0, (uint8_t)mode_.format, (uint8_t)mode_.frame};
            for (int i = 0; i < 4; i++) b[4 + i] = mode_.interval >> (8 * i);
            if (control(0x21, 0x01, 1, b, len) < 0) { err = errno; continue; }
            int got = control(0xA1, 0x81, 1, b, len);
            if (got < 26) { err = got < 0 ? errno : EIO; continue; }
            if (b[2] != mode_.format || b[3] != mode_.frame) return ENOTSUP;
            if (control(0x21, 0x01, 2, b, len) < 0) { err = errno; continue; }
            payload_ = b[22] | b[23] << 8 | b[24] << 16 | (uint32_t)b[25] << 24;
            return 0;
        }
        return err;
    }

    void usbLoop() {
        // Kernel meminta memori berurutan sebesar satu URB tiap kali dikirim. Di TV ber-RAM kecil, permintaan di atas 32 KB
        // mudah gagal, jadi tiap URB dijaga di bawahnya dan jumlahnya diperbanyak (sekitar 48 ms cadangan).
        const int packets = alt_.bulk ? 0 : std::max(1, std::min(32, 32768 / (int)alt_.packet));
        const int size = alt_.bulk ? 16384 : packets * (int)alt_.packet;
        const int count = alt_.bulk ? 32 : std::min(48, 384 / packets);
        std::vector<std::unique_ptr<uint8_t[]>> mem;
        std::vector<usbdevfs_urb*> urbs, waiting;            // waiting: ditolak kernel, dicoba lagi
        int refused = 0, lastErr = 0; int64_t dryAt = 0;
        std::vector<uint8_t> bulk;
        int pending = 0;
        auto submit = [&](usbdevfs_urb* u) {
            for (int i = 0; i < packets; i++) u->iso_frame_desc[i] = {alt_.packet, 0, 0};
            u->status = 0; u->actual_length = 0;
            if (ioctl(fd_, USBDEVFS_SUBMITURB, u) == 0) { pending++; return true; }
            lastErr = errno; refused++;
            if (errno == ENODEV) lost = true;
            return false;
        };
        for (int i = 0; i < count; i++) {
            size_t head = sizeof(usbdevfs_urb) + packets * sizeof(usbdevfs_iso_packet_desc);
            mem.emplace_back(new uint8_t[head + size]());
            auto* u = (usbdevfs_urb*)mem.back().get();
            u->type = alt_.bulk ? USBDEVFS_URB_TYPE_BULK : USBDEVFS_URB_TYPE_ISO;
            u->flags = alt_.bulk ? 0 : USBDEVFS_URB_ISO_ASAP;
            u->endpoint = alt_.endpoint;
            u->buffer = mem.back().get() + head;
            u->buffer_length = size;
            u->number_of_packets = packets;
            urbs.push_back(u);
            if (!submit(u)) waiting.push_back(u);        // memori kernel terbatas: jalan dengan yang berhasil dulu
        }
        int64_t stopAt = 0;
        while (pending > 0 || (running_ && !lost)) {
            if (!running_ || lost) {
                if (!stopAt) { stopAt = nowNs() + 1000000000LL; for (auto* u : urbs) ioctl(fd_, USBDEVFS_DISCARDURB, u); }
                if (nowNs() > stopAt && !lost) lost = true;
                if (nowNs() > stopAt + 1000000000LL) break;
            }
            if (running_ && !lost) std::this_thread::sleep_for(milliseconds(3));   // ambil beberapa URB sekaligus, CPU lebih jarang bangun
            pollfd p{fd_, POLLOUT, 0};
            poll(&p, 1, waiting.empty() ? 100 : 5);
            usbdevfs_urb* u = nullptr;
            while (ioctl(fd_, USBDEVFS_REAPURBNDELAY, &u) == 0 && u) {
                pending--;
                if (!running_ || lost) continue;
                auto* data = (uint8_t*)u->buffer;
                if (!alt_.bulk) {
                    for (int i = 0; i < packets; i++) {
                        auto& d = u->iso_frame_desc[i];
                        if (d.status) asm_.markError();
                        else if (d.actual_length) asm_.feed(data + (size_t)i * alt_.packet, d.actual_length);
                    }
                } else if (u->status == 0) {
                    bulk.insert(bulk.end(), data, data + u->actual_length);
                    if (u->actual_length < size || (payload_ && bulk.size() >= payload_)) {
                        if (!bulk.empty()) asm_.feed(bulk.data(), bulk.size());
                        bulk.clear();
                    } else if (bulk.size() > (size_t)mode_.width * mode_.height * 3) bulk.clear();
                } else {
                    bulk.clear(); asm_.markError();
                    if (u->status == -EPIPE) { unsigned ep = alt_.endpoint; ioctl(fd_, USBDEVFS_CLEAR_HALT, &ep); }
                }
                damagedCount = asm_.damaged;
                if (!submit(u)) waiting.push_back(u);
                u = nullptr;
            }
            if (errno == ENODEV || (p.revents & POLLHUP)) { if (!lost && running_) SAY("USB: webcam lepas (errno %d, revents %d)", errno, p.revents); lost = true; }
            if (running_ && !lost && !waiting.empty()) {
                std::vector<usbdevfs_urb*> again; again.swap(waiting);
                for (auto* w : again) if (lost || !submit(w)) waiting.push_back(w);
            }
            if (pending > 0) dryAt = 0;
            else if (running_ && !lost) {                // semua ditolak: beri waktu 2 detik sebelum menyerah
                if (!dryAt) dryAt = nowNs();
                else if (nowNs() - dryAt > 2000000000LL) { SAY("USB: kernel menolak semua permintaan, errno %d", lastErr); lost = true; }
            }
        }
        if (refused) SAY("USB: %d permintaan ditolak kernel, errno terakhir %d", refused, lastErr);
        if (pending > 0) for (auto& b : mem) b.release(); // kernel mungkin masih memakainya
        cv_.notify_all();
    }

    PacketRef freshPacket() {
        for (auto& p : pool_) if (p.use_count() == 1) return p;
        auto p = std::make_shared<Packet>();
        if (pool_.size() < 20) pool_.push_back(p);
        return p;
    }

    void deliver(std::vector<uint8_t>& b) {
        {
            Lock l(m_);
            auto p = freshPacket();
            p->data.swap(b); p->pts = nowNs();
            received++;
            if (wantSnap_ && !snap_) snap_ = p;
            if (tap_) { if (tapQueue_.size() < 12) tapQueue_.push_back(p); else skipped++; }
            if (queue_.size() >= 2) { queue_.pop_front(); skipped++; }
            queue_.push_back(p);
        }
        cv_.notify_all();
    }

    int nextReady() {
        int best = -1; uint64_t decoding = UINT64_MAX;
        for (int i = 0; i < 5; i++) {
            auto& s = slots_[i];
            if (s.state == Slot::DECODING) decoding = std::min(decoding, s.order);
            if (s.state == Slot::READY && (best < 0 || s.order < slots_[best].order)) best = i;
        }
        return best >= 0 && slots_[best].order < decoding ? best : -1;
    }

    int takeSlot() {
        int oldest = -1;
        for (int i = 0; i < 5; i++) {
            if (slots_[i].state == Slot::FREE) return i;
            if (slots_[i].state == Slot::READY && (oldest < 0 || slots_[i].order < slots_[oldest].order)) oldest = i;
        }
        if (oldest >= 0) skipped++;                      // layar tertinggal: buang frame paling lama
        return oldest;
    }

    void decodeLoop() {
        tjhandle tj = tjInitDecompress();
        while (true) {
            PacketRef p; int i = -1;
            {
                Lock l(m_);
                cv_.wait(l, [&] { return !running_ || (!queue_.empty() && (i = takeSlot()) >= 0); });
                if (!running_) break;
                p = queue_.front(); queue_.pop_front();
                slots_[i].state = Slot::DECODING; slots_[i].order = order_++; slots_[i].pts = p->pts;
            }
            bool ok = mode_.type == FMT_MJPEG ? decodeJpeg(tj, *p, slots_[i]) : splitYuy2(*p, slots_[i]);
            { Lock l(m_); slots_[i].state = ok ? Slot::READY : Slot::FREE; if (!ok) damagedCount++; }
            cv_.notify_all();
        }
        tjDestroy(tj);
    }

    bool decodeJpeg(tjhandle tj, const Packet& p, Slot& s) {
        int w, h, sub, cs;
        if (tjDecompressHeader3(tj, p.data.data(), p.data.size(), &w, &h, &sub, &cs)) return false;
        // Ukuran dari kamera tidak dipercaya begitu saja: harus sama dengan mode yang diminta.
        if (w != mode_.width || h != mode_.height || sub < 0 || (sub != TJSAMP_GRAY && cs != TJCS_YCbCr)) return false;
        int lay = sub == TJSAMP_GRAY ? TJSAMP_420 : sub;
        s.w = tjPlaneWidth(0, w, lay); s.h = tjPlaneHeight(0, h, lay);
        s.cw = tjPlaneWidth(1, w, lay); s.ch = tjPlaneHeight(1, h, lay);
        size_t y = (size_t)s.w * s.h, c = (size_t)s.cw * s.ch;
        if (y + 2 * c > (size_t)mode_.width * mode_.height * 3) return false;
        uint8_t* planes[3] = {s.mem, s.mem + y, s.mem + y + c};
        int strides[3] = {s.w, s.cw, s.cw};
        if (sub == TJSAMP_GRAY) memset(s.mem + y, 128, 2 * c);
        return tjDecompressToYUVPlanes(tj, p.data.data(), p.data.size(), planes, w, strides, h, TJFLAG_FASTDCT) == 0
               || tjGetErrorCode(tj) == TJERR_WARNING;
    }

    static void split(const uint8_t* in, uint8_t* y, uint8_t* u, uint8_t* v, size_t pairs) {
        for (size_t i = 0; i < pairs; i++, in += 4) { y[2 * i] = in[0]; u[i] = in[1]; y[2 * i + 1] = in[2]; v[i] = in[3]; }
    }
    bool splitYuy2(const Packet& p, Slot& s) {
        s.w = mode_.width; s.h = s.ch = mode_.height; s.cw = s.w / 2;
        size_t y = (size_t)s.w * s.h;
        split(p.data.data(), s.mem, s.mem + y, s.mem + y + y / 2, y / 2);
        return true;
    }
    std::vector<uint8_t> encodeYuy2(const std::vector<uint8_t>& d) {
        int w = mode_.width, h = mode_.height;
        size_t y = (size_t)w * h;
        std::vector<uint8_t> yuv(y * 2);
        split(d.data(), yuv.data(), yuv.data() + y, yuv.data() + y + y / 2, y / 2);
        for (size_t i = 0; i < y * 2; i++) {             // rentang video 16-235/240 ke rentang penuh JPEG
            int c = i < y ? (yuv[i] - 16) * 255 / 219 : (yuv[i] - 128) * 255 / 224 + 128;
            yuv[i] = c < 0 ? 0 : c > 255 ? 255 : c;
        }
        const uint8_t* planes[3] = {yuv.data(), yuv.data() + y, yuv.data() + y + y / 2};
        int strides[3] = {w, w / 2, w / 2};
        unsigned char* out = nullptr; unsigned long size = 0;
        tjhandle tj = tjInitCompress();
        std::vector<uint8_t> r;
        if (tjCompressFromYUVPlanes(tj, planes, w, strides, h, TJSAMP_422, &out, &size, 95, 0) == 0) r.assign(out, out + size);
        tjFree(out); tjDestroy(tj);
        return r;
    }
};

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_id_kuka_kamera_Cam_##name
static Camera* cam(jlong h) { return reinterpret_cast<Camera*>(h); }

JNI(jlong, nOpen)(JNIEnv* e, jclass, jint fd, jbyteArray desc) {
    std::vector<uint8_t> d(e->GetArrayLength(desc));
    e->GetByteArrayRegion(desc, 0, d.size(), (jbyte*)d.data());
    auto c = std::make_unique<Camera>(fd);
    if (!parseDescriptors(d.data(), d.size(), c->info) || !c->claim()) return 0;
    return reinterpret_cast<jlong>(c.release());
}
JNI(void, nClose)(JNIEnv*, jclass, jlong h) { delete cam(h); }
JNI(jintArray, nModes)(JNIEnv* e, jclass, jlong h) {
    std::vector<jint> v;
    for (auto& m : cam(h)->info.modes) v.insert(v.end(), {m.type, m.format, m.frame, m.width, m.height, (jint)m.interval});
    auto a = e->NewIntArray(v.size());
    e->SetIntArrayRegion(a, 0, v.size(), v.data());
    return a;
}
JNI(jint, nStart)(JNIEnv*, jclass, jlong h, jint index, jboolean hw) { return cam(h)->start(cam(h)->info.modes.at(index), hw); }
JNI(void, nStop)(JNIEnv*, jclass, jlong h) { cam(h)->stop(); }
JNI(jboolean, nLost)(JNIEnv*, jclass, jlong h) { return cam(h)->lost; }
JNI(jint, nWaitFrame)(JNIEnv* e, jclass, jlong h, jint ms, jlongArray meta) {
    int i = cam(h)->waitFrame(ms);
    if (i >= 0) {
        auto& s = cam(h)->slot(i);
        jlong v[5] = {s.pts, s.w, s.h, s.cw, s.ch};
        e->SetLongArrayRegion(meta, 0, 5, v);
    }
    return i;
}
JNI(jobject, nPlane)(JNIEnv* e, jclass, jlong h, jint i, jint plane) {
    auto& s = cam(h)->slot(i);
    size_t y = (size_t)s.w * s.h, c = (size_t)s.cw * s.ch;
    return e->NewDirectByteBuffer(s.mem + (plane == 0 ? 0 : plane == 1 ? y : y + c), plane == 0 ? y : c);
}
JNI(void, nReleaseFrame)(JNIEnv*, jclass, jlong h, jint i) { cam(h)->releaseFrame(i); }
static jbyteArray bytes(JNIEnv* e, const std::vector<uint8_t>& v) {
    if (v.empty()) return nullptr;
    auto a = e->NewByteArray(v.size());
    if (a) e->SetByteArrayRegion(a, 0, v.size(), (const jbyte*)v.data());
    return a;
}
JNI(jbyteArray, nSnapshot)(JNIEnv* e, jclass, jlong h, jint ms) { return bytes(e, cam(h)->snapshot(ms)); }
JNI(void, nTap)(JNIEnv*, jclass, jlong h, jboolean on) { cam(h)->tap(on); }
// Menyalin ke buffer Java. Hasil: ukuran, 0 = belum ada, -1 = buffer kurang besar.
static jint copyJpeg(JNIEnv* e, const PacketRef& p, jobject dst, jlongArray pts) {
    if (!p) return 0;
    auto full = completeJpeg(p->data.data(), p->data.size());
    if ((jlong)full.size() > e->GetDirectBufferCapacity(dst)) return -1;
    memcpy(e->GetDirectBufferAddress(dst), full.data(), full.size());
    jlong t = p->pts;
    e->SetLongArrayRegion(pts, 0, 1, &t);
    return full.size();
}
JNI(jint, nSpeed)(JNIEnv*, jclass, jlong h) { return cam(h)->speed(); }
JNI(jboolean, nLight)(JNIEnv*, jclass, jlong h, jint level) { return cam(h)->light(level); }
JNI(jint, nTapRead)(JNIEnv* e, jclass, jlong h, jint ms, jobject dst, jlongArray pts) { return copyJpeg(e, cam(h)->tapRead(ms), dst, pts); }
JNI(jint, nNextJpeg)(JNIEnv* e, jclass, jlong h, jint ms, jobject dst, jlongArray pts) { return copyJpeg(e, cam(h)->nextRaw(ms), dst, pts); }
JNI(jintArray, nStats)(JNIEnv* e, jclass, jlong h) {
    jint v[3] = {(jint)cam(h)->received.load(), (jint)cam(h)->damagedCount.load(), (jint)cam(h)->skipped.load()};
    auto a = e->NewIntArray(3); e->SetIntArrayRegion(a, 0, 3, v); return a;
}
