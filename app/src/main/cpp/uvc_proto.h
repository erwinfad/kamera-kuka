// Bagian protokol UVC murni (tanpa akses USB), supaya bisa diuji di komputer biasa.
#pragma once
#include <cstdint>
#include <cstddef>
#include <functional>
#include <vector>

enum { FMT_MJPEG = 0, FMT_YUY2 = 1 };

struct UvcMode { int type, format, frame, width, height; uint32_t interval; /* satuan 100 ns */ };
struct UvcAlt { int alt, endpoint; bool bulk; uint32_t packet; };
struct UvcInfo {
    int controlIf = -1, streamIf = -1;
    int bcdUvc = 0x0100;
    int cameraUnit = 0, processUnit = 0;            // 0 = tidak ada
    uint32_t cameraControls = 0, processControls = 0;
    std::vector<UvcMode> modes;
    std::vector<UvcAlt> alts;
};

bool parseDescriptors(const uint8_t* d, size_t n, UvcInfo& out);
// Alt setting terkecil yang cukup untuk payload; kalau tidak ada, yang terbesar.
const UvcAlt* chooseAlt(const UvcInfo& info, uint32_t payload);

// Merangkai payload UVC menjadi frame utuh. Frame rusak dibuang.
class FrameAssembler {
public:
    std::function<void(std::vector<uint8_t>&)> onFrame;  // boleh mengambil (swap) isi buffer
    uint32_t damaged = 0;
    void reset(int type, size_t exactSize, size_t limit);
    void feed(const uint8_t* p, size_t n);
    void markError() { if (active_) error_ = true; }
private:
    void finish();
    std::vector<uint8_t> buf_;
    int type_ = 0, fid_ = -1;
    size_t exact_ = 0, limit_ = 0;
    bool error_ = false, active_ = false;
};

// Banyak webcam tidak menyertakan tabel Huffman di MJPEG. File JPEG wajib punya.
std::vector<uint8_t> completeJpeg(const uint8_t* p, size_t n);
