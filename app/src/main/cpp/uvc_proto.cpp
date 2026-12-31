#include "uvc_proto.h"
#include <algorithm>
#include <cstring>

static uint32_t le16(const uint8_t* p) { return p[0] | p[1] << 8; }
static uint32_t le32(const uint8_t* p) { return le16(p) | le16(p + 2) << 16; }

bool parseDescriptors(const uint8_t* d, size_t n, UvcInfo& out) {
    int cls = 0, sub = 0, ifNum = -1, alt = 0, configs = 0;
    int type = -1, format = 0;
    for (size_t i = 0; i + 2 <= n;) {
        const uint8_t* p = d + i;
        size_t len = p[0];
        if (len < 2 || i + len > n) break;
        i += len;
        if (p[1] == 0x02) {                              // konfigurasi: pakai yang pertama saja
            if (++configs > 1) break;
        } else if (p[1] == 0x04 && len >= 9) {           // interface
            ifNum = p[2]; alt = p[3]; cls = p[5]; sub = p[6];
            if (cls == 14 && sub == 1 && out.controlIf < 0) out.controlIf = ifNum;
            if (cls == 14 && sub == 2 && out.streamIf < 0) out.streamIf = ifNum;
        } else if (cls != 14) {
            continue;
        } else if (p[1] == 0x24 && sub == 1 && len >= 5 && p[2] == 1) {
            out.bcdUvc = le16(p + 3);
        } else if (p[1] == 0x24 && sub == 1 && len >= 15 && p[2] == 2 && le16(p + 4) == 0x0201) {
            out.cameraUnit = p[3];
            for (int k = 0; k < p[14] && k < 4 && 15 + k < (int)len; k++) out.cameraControls |= (uint32_t)p[15 + k] << (8 * k);
        } else if (p[1] == 0x24 && sub == 1 && len >= 8 && p[2] == 5) {
            out.processUnit = p[3];
            for (int k = 0; k < p[7] && k < 4 && 8 + k < (int)len; k++) out.processControls |= (uint32_t)p[8 + k] << (8 * k);
        } else if (sub == 2 && ifNum == out.streamIf) {
            if (p[1] == 0x24 && len >= 4) {
                if (p[2] == 0x06) { type = FMT_MJPEG; format = p[3]; }
                else if (p[2] == 0x04 && len >= 21) {
                    type = memcmp(p + 5, "YUY2", 4) == 0 ? FMT_YUY2 : -1;
                    format = p[3];
                } else if (p[2] == 0x10 || p[2] == 0x0A || p[2] == 0x0C || p[2] == 0x12) {
                    type = -1;                           // format lain, belum didukung
                } else if ((p[2] == 0x05 || p[2] == 0x07) && len >= 26 && type >= 0) {
                    UvcMode m{type, format, p[3], (int)le16(p + 5), (int)le16(p + 7), 0};
                    if (!m.width || !m.height || (m.width & 1)) continue;
                    std::vector<uint32_t> iv;
                    if (p[25]) for (size_t k = 0; k < p[25] && 26 + k * 4 + 4 <= len; k++) iv.push_back(le32(p + 26 + k * 4));
                    else iv.push_back(le32(p + 21));
                    for (uint32_t v : iv) if (v) { m.interval = v; out.modes.push_back(m); }
                }
            } else if (p[1] == 0x05 && len >= 7 && (p[2] & 0x80)) {
                int xfer = p[3] & 3;
                uint32_t raw = le16(p + 4);
                if (xfer == 1) out.alts.push_back({alt, p[2], false, (raw & 0x7ff) * (1 + ((raw >> 11) & 3))});
                else if (xfer == 2) out.alts.push_back({alt, p[2], true, raw & 0x7ff});
            }
        }
    }
    return out.controlIf >= 0 && out.streamIf >= 0 && !out.modes.empty() && !out.alts.empty();
}

const UvcAlt* chooseAlt(const UvcInfo& info, uint32_t payload) {
    const UvcAlt *fit = nullptr, *big = nullptr;
    for (auto& a : info.alts) {
        if (a.bulk) return &a;
        if (!a.packet) continue;
        if (!big || a.packet > big->packet) big = &a;
        if (a.packet >= payload && (!fit || a.packet < fit->packet)) fit = &a;
    }
    return fit ? fit : big;
}

void FrameAssembler::reset(int type, size_t exactSize, size_t limit) {
    type_ = type; exact_ = exactSize; limit_ = limit;
    buf_.clear(); fid_ = -1; error_ = active_ = false; damaged = 0;
}

void FrameAssembler::feed(const uint8_t* p, size_t n) {
    if (n < 2 || p[0] < 2 || p[0] > n) { markError(); return; }
    const uint8_t* data = p + p[0];
    size_t size = n - p[0];
    int fid = p[1] & 1;
    bool soi = type_ == FMT_MJPEG && size >= 2 && data[0] == 0xFF && data[1] == 0xD8;
    if (fid_ < 0) {                                      // mulai di tengah frame: tunggu frame berikutnya
        fid_ = fid;
        if (soi) active_ = true;
    } else if (fid != fid_) {
        if (active_ && !buf_.empty()) finish();
        fid_ = fid; buf_.clear(); error_ = false; active_ = true;
    } else if (!active_ && soi) {                        // kamera yang tidak mengganti FID
        buf_.clear(); error_ = false; active_ = true;
    }
    if (!active_) return;
    if (p[1] & 0x40) error_ = true;
    if (buf_.size() + size > limit_) error_ = true;
    else buf_.insert(buf_.end(), data, data + size);
    if (p[1] & 2) { finish(); active_ = false; }
}

void FrameAssembler::finish() {
    bool ok = !error_;
    if (ok && type_ == FMT_MJPEG) {
        size_t n = buf_.size();
        ok = n > 4 && buf_[0] == 0xFF && buf_[1] == 0xD8;
        if (ok) {                                        // buang bantalan setelah penanda akhir (FFD9)
            while (n > 4 && !(buf_[n - 2] == 0xFF && buf_[n - 1] == 0xD9)) n--;
            ok = n > 4;
            if (ok) buf_.resize(n);
        }
    } else if (ok) {
        ok = buf_.size() == exact_;
    }
    if (ok) onFrame(buf_); else damaged++;
    buf_.clear(); error_ = false;
}

// Tabel Huffman standar dari spesifikasi JPEG, ITU-T T.81 Lampiran K.3.
static void addTable(std::vector<uint8_t>& o, uint8_t id, const uint8_t* bits, const uint8_t* vals, size_t n) {
    o.push_back(id); o.insert(o.end(), bits, bits + 16); o.insert(o.end(), vals, vals + n);
}

static std::vector<uint8_t> standardDht() {
    static const uint8_t dcl[] = {0,1,5,1,1,1,1,1,1,0,0,0,0,0,0,0}, dcc[] = {0,3,1,1,1,1,1,1,1,1,1,0,0,0,0,0};
    static const uint8_t dcv[] = {0,1,2,3,4,5,6,7,8,9,10,11};
    static const uint8_t acl[] = {0,2,1,3,3,2,4,3,5,5,4,4,0,0,1,0x7d}, acc[] = {0,2,1,2,4,4,3,4,7,5,4,4,0,1,2,0x77};
    static const uint8_t aclv[] = {
        0x01,0x02,0x03,0x00,0x04,0x11,0x05,0x12,0x21,0x31,0x41,0x06,0x13,0x51,0x61,0x07,0x22,0x71,0x14,0x32,0x81,0x91,0xa1,0x08,
        0x23,0x42,0xb1,0xc1,0x15,0x52,0xd1,0xf0,0x24,0x33,0x62,0x72,0x82,0x09,0x0a,0x16,0x17,0x18,0x19,0x1a,0x25,0x26,0x27,0x28,
        0x29,0x2a,0x34,0x35,0x36,0x37,0x38,0x39,0x3a,0x43,0x44,0x45,0x46,0x47,0x48,0x49,0x4a,0x53,0x54,0x55,0x56,0x57,0x58,0x59,
        0x5a,0x63,0x64,0x65,0x66,0x67,0x68,0x69,0x6a,0x73,0x74,0x75,0x76,0x77,0x78,0x79,0x7a,0x83,0x84,0x85,0x86,0x87,0x88,0x89,
        0x8a,0x92,0x93,0x94,0x95,0x96,0x97,0x98,0x99,0x9a,0xa2,0xa3,0xa4,0xa5,0xa6,0xa7,0xa8,0xa9,0xaa,0xb2,0xb3,0xb4,0xb5,0xb6,
        0xb7,0xb8,0xb9,0xba,0xc2,0xc3,0xc4,0xc5,0xc6,0xc7,0xc8,0xc9,0xca,0xd2,0xd3,0xd4,0xd5,0xd6,0xd7,0xd8,0xd9,0xda,0xe1,0xe2,
        0xe3,0xe4,0xe5,0xe6,0xe7,0xe8,0xe9,0xea,0xf1,0xf2,0xf3,0xf4,0xf5,0xf6,0xf7,0xf8,0xf9,0xfa};
    static const uint8_t accv[] = {
        0x00,0x01,0x02,0x03,0x11,0x04,0x05,0x21,0x31,0x06,0x12,0x41,0x51,0x07,0x61,0x71,0x13,0x22,0x32,0x81,0x08,0x14,0x42,0x91,
        0xa1,0xb1,0xc1,0x09,0x23,0x33,0x52,0xf0,0x15,0x62,0x72,0xd1,0x0a,0x16,0x24,0x34,0xe1,0x25,0xf1,0x17,0x18,0x19,0x1a,0x26,
        0x27,0x28,0x29,0x2a,0x35,0x36,0x37,0x38,0x39,0x3a,0x43,0x44,0x45,0x46,0x47,0x48,0x49,0x4a,0x53,0x54,0x55,0x56,0x57,0x58,
        0x59,0x5a,0x63,0x64,0x65,0x66,0x67,0x68,0x69,0x6a,0x73,0x74,0x75,0x76,0x77,0x78,0x79,0x7a,0x82,0x83,0x84,0x85,0x86,0x87,
        0x88,0x89,0x8a,0x92,0x93,0x94,0x95,0x96,0x97,0x98,0x99,0x9a,0xa2,0xa3,0xa4,0xa5,0xa6,0xa7,0xa8,0xa9,0xaa,0xb2,0xb3,0xb4,
        0xb5,0xb6,0xb7,0xb8,0xb9,0xba,0xc2,0xc3,0xc4,0xc5,0xc6,0xc7,0xc8,0xc9,0xca,0xd2,0xd3,0xd4,0xd5,0xd6,0xd7,0xd8,0xd9,0xda,
        0xe2,0xe3,0xe4,0xe5,0xe6,0xe7,0xe8,0xe9,0xea,0xf2,0xf3,0xf4,0xf5,0xf6,0xf7,0xf8,0xf9,0xfa};
    static_assert(sizeof aclv == 162 && sizeof accv == 162, "tabel AC harus 162 nilai");
    std::vector<uint8_t> o = {0xFF, 0xC4, 0x01, 0xA2};
    addTable(o, 0x00, dcl, dcv, 12); addTable(o, 0x10, acl, aclv, 162);
    addTable(o, 0x01, dcc, dcv, 12); addTable(o, 0x11, acc, accv, 162);
    return o;
}

std::vector<uint8_t> completeJpeg(const uint8_t* p, size_t n) {
    std::vector<uint8_t> out(p, p + n);
    size_t i = 2;
    while (i + 4 <= n && p[i] == 0xFF) {
        if (p[i + 1] == 0xC4) return out;                // sudah lengkap
        if (p[i + 1] == 0xDA) {
            auto dht = standardDht();
            out.insert(out.begin() + i, dht.begin(), dht.end());
            return out;
        }
        i += 2 + (p[i + 2] << 8 | p[i + 3]);
    }
    return out;
}
