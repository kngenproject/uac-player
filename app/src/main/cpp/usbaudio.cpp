#include <jni.h>
#include <libusb.h>
#include <unistd.h>
#include <sys/resource.h>
#include <cmath>
#include <cstdint>
#include <vector>
#include <thread>
#include <mutex>
#include <condition_variable>
#include <atomic>
#include <string>
#include <cstring>
#include <cstdlib>
#include <algorithm>
#include <chrono>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

struct Alt { int intf, alt, ep, maxpkt, interval, sub, bits, ch; };

struct Biquad {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
    double z1L = 0.0, z2L = 0.0, z1R = 0.0, z2R = 0.0;

    void reset() { z1L = z2L = z1R = z2R = 0.0; }

    inline double processL(double in) {
        double out = b0 * in + z1L;
        z1L = b1 * in - a1 * out + z2L;
        z2L = b2 * in - a2 * out;
        return out;
    }

    inline double processR(double in) {
        double out = b0 * in + z1R;
        z1R = b1 * in - a1 * out + z2R;
        z2R = b2 * in - a2 * out;
        return out;
    }
};

static constexpr int SPEC_N = 256;
static constexpr int SPEC_BANDS = 16;
static constexpr int EQ_BANDS = 12; // 0..9 = 10-band EQ, 10 = Bass shelf, 11 = Treble shelf

static struct {
    libusb_context* ctx = nullptr;
    libusb_device_handle* h = nullptr;
    libusb_device* dev = nullptr;
    int acIntf = -1, clockId = -1, fuId = -1, hwMask = 0, speed = 0;
    int16_t hwMin = 0, hwMax = 0, hwRes = 256;
    bool hasHwVol = false;
    std::vector<Alt> alts;
    Alt cur{};
    int rate = 0, srcCh = 2, srcBits = 16, pps = 1000, np = 4, fb = 4, acc = 0;
    std::vector<uint8_t> ring;
    size_t head = 0, tail = 0, count = 0, cap = 0;
    std::mutex mu, usbMu, dspMu;
    std::condition_variable cv;
    std::vector<libusb_transfer*> tr;
    std::atomic<int> active{0}, volPct{100}, peakL{0}, peakR{0};
    std::atomic<uint64_t> specLo{0}, specHi{0}, waveLo{0}, waveHi{0};
    float goertzelCoeff[SPEC_BANDS]{};
    float specWin[SPEC_N]{};
    int specPos = 0;
    std::atomic<bool> running{false}, abort{false}, eqEnabled{false};
    std::atomic<float> gain{1.0f};
    float eqDb[EQ_BANDS]{};
    float preampDb = 0.0f;
    double preampLin = 1.0;
    Biquad filters[EQ_BANDS]{};
    bool streaming = false;
    bool configured = false;
    std::thread th;
} g;

static jstring J(JNIEnv* e, const std::string& s) { return e->NewStringUTF(s.c_str()); }
static std::string E(const char* w, int r) { return std::string("ERR ") + w + ": " + libusb_error_name(r); }

static void rebuildBiquadLocked(int idx, int rate) {
    static const double freqs[10] = {
        31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0
    };
    double sr = rate > 0 ? (double)rate : 44100.0;
    double db = (idx >= 0 && idx < EQ_BANDS) ? (double)g.eqDb[idx] : 0.0;
    Biquad& q = g.filters[idx];

    if (std::abs(db) < 0.05) {
        q.b0 = 1.0; q.b1 = 0.0; q.b2 = 0.0; q.a1 = 0.0; q.a2 = 0.0;
        return;
    }

    if (idx < 10) {
        double f0 = freqs[idx];
        if (f0 >= sr * 0.46) {
            q.b0 = 1.0; q.b1 = 0.0; q.b2 = 0.0; q.a1 = 0.0; q.a2 = 0.0;
            return;
        }
        double A = std::pow(10.0, db / 40.0);
        double w0 = 2.0 * M_PI * f0 / sr;
        double cw = std::cos(w0);
        double sw = std::sin(w0);
        double alpha = sw / (2.0 * 1.414);
        double b0 = 1.0 + alpha * A;
        double b1 = -2.0 * cw;
        double b2 = 1.0 - alpha * A;
        double a0 = 1.0 + alpha / A;
        double a1 = -2.0 * cw;
        double a2 = 1.0 - alpha / A;
        q.b0 = b0 / a0; q.b1 = b1 / a0; q.b2 = b2 / a0;
        q.a1 = a1 / a0; q.a2 = a2 / a0;
    } else if (idx == 10) {
        // Low Shelf (Bass) @ 105 Hz
        double f0 = std::min(105.0, sr * 0.4);
        double A = std::pow(10.0, db / 40.0);
        double w0 = 2.0 * M_PI * f0 / sr;
        double cw = std::cos(w0);
        double sw = std::sin(w0);
        double S = 0.75;
        double alpha = (sw / 2.0) * std::sqrt((A + 1.0 / A) * (1.0 / S - 1.0) + 2.0);
        double beta = 2.0 * std::sqrt(A) * alpha;
        double b0 = A * ((A + 1.0) - (A - 1.0) * cw + beta);
        double b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cw);
        double b2 = A * ((A + 1.0) - (A - 1.0) * cw - beta);
        double a0 = (A + 1.0) + (A - 1.0) * cw + beta;
        double a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cw);
        double a2 = (A + 1.0) + (A - 1.0) * cw - beta;
        q.b0 = b0 / a0; q.b1 = b1 / a0; q.b2 = b2 / a0;
        q.a1 = a1 / a0; q.a2 = a2 / a0;
    } else if (idx == 11) {
        // High Shelf (Treble) @ 8500 Hz
        double f0 = std::min(8500.0, sr * 0.42);
        double A = std::pow(10.0, db / 40.0);
        double w0 = 2.0 * M_PI * f0 / sr;
        double cw = std::cos(w0);
        double sw = std::sin(w0);
        double S = 0.75;
        double alpha = (sw / 2.0) * std::sqrt((A + 1.0 / A) * (1.0 / S - 1.0) + 2.0);
        double beta = 2.0 * std::sqrt(A) * alpha;
        double b0 = A * ((A + 1.0) + (A - 1.0) * cw + beta);
        double b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cw);
        double b2 = A * ((A + 1.0) + (A - 1.0) * cw - beta);
        double a0 = (A + 1.0) - (A - 1.0) * cw + beta;
        double a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cw);
        double a2 = (A + 1.0) - (A - 1.0) * cw - beta;
        q.b0 = b0 / a0; q.b1 = b1 / a0; q.b2 = b2 / a0;
        q.a1 = a1 / a0; q.a2 = a2 / a0;
    }
}

static void updateAllFilters(int rate) {
    std::lock_guard<std::mutex> dl(g.dspMu);
    for (int i = 0; i < EQ_BANDS; i++) {
        g.filters[i].reset();
        rebuildBiquadLocked(i, rate);
    }
    g.preampLin = std::pow(10.0, (double)g.preampDb / 20.0);
}

static void initGoertzel(int rate) {
    static const float freqs[SPEC_BANDS] = {
        32.f, 55.f, 90.f, 140.f, 220.f, 350.f, 550.f, 880.f,
        1400.f, 2200.f, 3400.f, 5000.f, 7200.f, 10000.f, 13000.f, 16000.f
    };
    float sr = rate > 0 ? (float)rate : 44100.f;
    float nyq = sr * 0.46f;
    for (int b = 0; b < SPEC_BANDS; b++) {
        float f = std::min(freqs[b], nyq);
        float k = std::max(1.0f, std::round((SPEC_N * f) / sr));
        float w = (2.0f * (float)M_PI * k) / (float)SPEC_N;
        g.goertzelCoeff[b] = 2.0f * std::cos(w);
    }
    g.specPos = 0;
}

static void pushSpectrumWindow() {
    uint8_t vals[SPEC_BANDS];
    for (int b = 0; b < SPEC_BANDS; b++) {
        float c = g.goertzelCoeff[b];
        float s0 = 0.f, s1 = 0.f, s2 = 0.f;
        for (int n = 0; n < SPEC_N; n++) {
            s0 = g.specWin[n] + c * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        float power = s1 * s1 + s2 * s2 - c * s1 * s2;
        float mag = std::sqrt(std::max(0.f, power)) / (SPEC_N * 0.35f);
        float db = mag > 1e-5f ? 20.0f * std::log10(mag) : -60.0f;
        int norm = (int)std::lround(((db + 48.0f) / 48.0f) * 255.0f);
        vals[b] = (uint8_t)std::max(0, std::min(255, norm));
    }
    uint64_t lo = 0, hi = 0, wlo = 0, whi = 0;
    for (int i = 0; i < 8; i++) {
        lo |= ((uint64_t)vals[i]) << (i * 8);
        hi |= ((uint64_t)vals[i + 8]) << (i * 8);
        int idx0 = i * (SPEC_N / 16);
        int idx1 = (i + 8) * (SPEC_N / 16);
        uint8_t sA = (uint8_t)std::max(0, std::min(255, (int)std::lround((g.specWin[idx0] * 0.5f + 0.5f) * 255.0f)));
        uint8_t sB = (uint8_t)std::max(0, std::min(255, (int)std::lround((g.specWin[idx1] * 0.5f + 0.5f) * 255.0f)));
        wlo |= ((uint64_t)sA) << (i * 8);
        whi |= ((uint64_t)sB) << (i * 8);
    }
    g.waveLo.store(wlo, std::memory_order_relaxed);
    g.waveHi.store(whi, std::memory_order_relaxed);

    auto mergeMax = [](std::atomic<uint64_t>& dst, uint64_t incoming) {
        uint64_t cur = dst.load(std::memory_order_relaxed);
        while (true) {
            uint64_t merged = 0;
            for (int i = 0; i < 8; i++) {
                uint64_t a = (cur >> (i * 8)) & 0xFFULL;
                uint64_t b = (incoming >> (i * 8)) & 0xFFULL;
                merged |= (a > b ? a : b) << (i * 8);
            }
            if (merged == cur || dst.compare_exchange_weak(cur, merged, std::memory_order_relaxed)) break;
        }
    };
    mergeMax(g.specLo, lo);
    mergeMax(g.specHi, hi);
}

static std::string info() {
    int outBits = g.cur.bits > 0 ? g.cur.bits : (g.cur.sub * 8);
    int slotBits = g.cur.sub * 8;
    long long kbps = ((long long)g.rate * 2 * outBits + 500) / 1000;
    bool bp = (!g.eqEnabled.load()) && (g.gain.load() >= 0.9999f) && (outBits >= g.srcBits);
    return "OK|" + std::to_string(g.rate) + "|" + std::to_string(outBits) + "|" +
           std::to_string(slotBits) + "|" + std::to_string(kbps) + "|" +
           (bp ? "1" : "0") + "|" + (g.hasHwVol ? "1" : "0");
}

static void parse(libusb_config_descriptor* cfg) {
    for (int i = 0; i < cfg->bNumInterfaces; i++) {
        const libusb_interface& itf = cfg->interface[i];
        for (int a = 0; a < itf.num_altsetting; a++) {
            const libusb_interface_descriptor& d = itf.altsetting[a];
            if (d.bInterfaceClass != 1) continue;
            if (d.bInterfaceSubClass == 1 && a == 0) {
                g.acIntf = d.bInterfaceNumber;
                bool uac2 = (d.bInterfaceProtocol == 0x20);
                for (int p = 0; p + 2 < d.extra_length;) {
                    const uint8_t* x = d.extra + p;
                    int l = x[0];
                    if (l < 3) break;
                    if (x[1] == 0x24) {
                        if (x[2] == 0x0A && l >= 4) g.clockId = x[3];
                        if (x[2] == 0x06 && l >= 6) {
                            int mask = 0;
                            if (uac2 && l >= 10) {
                                uint32_t m0 = x[6] | (x[7] << 8) | (x[8] << 16) | (x[9] << 24);
                                uint32_t m1 = l >= 14 ? (x[10] | (x[11] << 8) | (x[12] << 16) | (x[13] << 24)) : 0;
                                if (m0 & 0x0C) mask |= 1;
                                if (m1 & 0x0C) mask |= 6;
                            } else if (!uac2 && l >= 7) {
                                int cs = x[5];
                                if (cs > 0 && 6 + cs <= l && (x[6] & 0x02)) mask |= 1;
                                if (cs > 0 && 6 + 2 * cs <= l && (x[6 + cs] & 0x02)) mask |= 6;
                            }
                            if (mask) { g.fuId = x[3]; g.hwMask = mask; }
                        }
                    }
                    p += l;
                }
            } else if (d.bInterfaceSubClass == 2 && d.bNumEndpoints > 0) {
                const libusb_endpoint_descriptor* ep = nullptr;
                for (int k = 0; k < d.bNumEndpoints; k++) {
                    const libusb_endpoint_descriptor& c = d.endpoint[k];
                    if (!(c.bEndpointAddress & 0x80) && (c.bmAttributes & 3) == 1) ep = &c;
                }
                if (!ep) continue;
                Alt al{};
                al.intf = d.bInterfaceNumber;
                al.alt = d.bAlternateSetting;
                al.ep = ep->bEndpointAddress;
                int w = ep->wMaxPacketSize;
                al.maxpkt = (w & 0x7ff) * (((w >> 11) & 3) + 1);
                al.interval = ep->bInterval ? ep->bInterval : 1;
                for (int p = 0; p + 2 < d.extra_length;) {
                    const uint8_t* x = d.extra + p;
                    int l = x[0];
                    if (l < 3) break;
                    if (x[1] == 0x24) {
                        if (x[2] == 0x01 && l >= 11) al.ch = x[10];
                        if (x[2] == 0x02 && l >= 6) { al.sub = x[4]; al.bits = x[5]; }
                    }
                    p += l;
                }
                if (al.sub && al.ch) g.alts.push_back(al);
            }
        }
    }
}

static void fill(libusb_transfer* t) {
    uint8_t* p = t->buffer;
    std::lock_guard<std::mutex> l(g.mu);
    for (int i = 0; i < g.np; i++) {
        g.acc += g.rate;
        int n = g.acc / g.pps;
        g.acc %= g.pps;
        size_t bytes = (size_t)n * g.fb;
        size_t mx = ((size_t)g.cur.maxpkt / g.fb) * g.fb;
        if (bytes > mx) bytes = mx;
        size_t take = std::min(bytes, (g.count / g.fb) * g.fb);
        if (take) {
            size_t first = std::min(take, g.ring.size() - g.head);
            memcpy(p, &g.ring[g.head], first);
            if (take > first) memcpy(p + first, &g.ring[0], take - first);
            g.head = (g.head + take) % g.ring.size();
            g.count -= take;
        }
        if (bytes > take) memset(p + take, 0, bytes - take);
        t->iso_packet_desc[i].length = (unsigned int)bytes;
        p += bytes;
    }
    g.cv.notify_all();
}

static void LIBUSB_CALL cb(libusb_transfer* t) {
    if (g.running && t->status != LIBUSB_TRANSFER_CANCELLED && t->status != LIBUSB_TRANSFER_NO_DEVICE) {
        fill(t);
        if (libusb_submit_transfer(t) == 0) return;
    }
    g.active--;
}

static void begin() {
    if (g.streaming) return;
    g.streaming = true;
    g.running = true;
    g.acc = 0;
    const int nt = 8;
    for (int i = 0; i < nt; i++) {
        libusb_transfer* t = libusb_alloc_transfer(g.np);
        int len = g.np * g.cur.maxpkt;
        uint8_t* buf = (uint8_t*)malloc(len);
        libusb_fill_iso_transfer(t, g.h, g.cur.ep, buf, len, g.np, cb, nullptr, 0);
        t->flags |= LIBUSB_TRANSFER_FREE_BUFFER;
        g.tr.push_back(t);
        fill(t);
        if (libusb_submit_transfer(t) == 0) g.active++;
    }
    g.th = std::thread([] {
        setpriority(PRIO_PROCESS, 0, -19);
        timeval tv{0, 100000};
        while (g.running || g.active > 0) libusb_handle_events_timeout(g.ctx, &tv);
    });
}

static void stopStream() {
    g.running = false;
    for (auto* t : g.tr) libusb_cancel_transfer(t);
    if (g.th.joinable()) g.th.join();
    for (auto* t : g.tr) libusb_free_transfer(t);
    g.tr.clear();
    g.active = 0;
    g.streaming = false;
    g.configured = false;
    g.peakL = 0;
    g.peakR = 0;
    g.specLo = 0;
    g.specHi = 0;
    g.waveLo = 0x8080808080808080ULL;
    g.waveHi = 0x8080808080808080ULL;
    g.specPos = 0;
    std::lock_guard<std::mutex> l(g.mu);
    g.head = g.tail = g.count = 0;
}

static void closeAll() {
    stopStream();
    if (g.h) { libusb_close(g.h); g.h = nullptr; }
    if (g.ctx) { libusb_exit(g.ctx); g.ctx = nullptr; }
    g.alts.clear();
    g.acIntf = -1;
    g.clockId = -1;
    g.fuId = -1;
    g.hwMask = 0;
    g.hasHwVol = false;
    g.cur = Alt{};
}

static void push(const std::vector<uint8_t>& o) {
    if (g.ring.empty() || o.empty()) return;
    size_t off = 0;
    while (off < o.size() && !g.abort) {
        {
            std::unique_lock<std::mutex> l(g.mu);
            g.cv.wait_for(l, std::chrono::milliseconds(50), [] { return g.count < g.cap || g.abort; });
            size_t room = g.cap > g.count ? g.cap - g.count : 0;
            size_t m = std::min(room, o.size() - off);
            for (size_t i = 0; i < m;) {
                size_t c = std::min(m - i, g.ring.size() - g.tail);
                memcpy(&g.ring[g.tail], &o[off + i], c);
                g.tail = (g.tail + c) % g.ring.size();
                i += c;
            }
            g.count += m;
            off += m;
        }
        if (!g.streaming && g.count >= g.ring.size() / 5) begin();
    }
}

static void probeHwVol() {
    g.hasHwVol = false;
    if (!g.h || g.fuId < 0 || g.acIntf < 0 || !g.hwMask) return;
    int ch = (g.hwMask & 1) ? 0 : 1;
    uint16_t wVal = (uint16_t)((0x02 << 8) | ch), wIdx = (uint16_t)((g.fuId << 8) | g.acIntf);
    uint8_t b[16] = {0};
    std::lock_guard<std::mutex> ul(g.usbMu);
    if (libusb_control_transfer(g.h, 0xA1, 0x82, wVal, wIdx, b, 2, 250) == 2) {
        g.hwMin = (int16_t)(b[0] | (b[1] << 8));
        if (libusb_control_transfer(g.h, 0xA1, 0x83, wVal, wIdx, b, 2, 250) == 2) {
            g.hwMax = (int16_t)(b[0] | (b[1] << 8));
            if (libusb_control_transfer(g.h, 0xA1, 0x84, wVal, wIdx, b, 2, 250) == 2)
                g.hwRes = std::max<int16_t>(1, (int16_t)(b[0] | (b[1] << 8)));
            if (g.hwMax > g.hwMin) { g.hasHwVol = true; return; }
        }
    }
    if (libusb_control_transfer(g.h, 0xA1, 0x02, wVal, wIdx, b, sizeof(b), 250) >= 8 && (b[0] | (b[1] << 8)) >= 1) {
        g.hwMin = (int16_t)(b[2] | (b[3] << 8));
        g.hwMax = (int16_t)(b[4] | (b[5] << 8));
        g.hwRes = std::max<int16_t>(1, (int16_t)(b[6] | (b[7] << 8)));
        if (g.hwMax > g.hwMin) g.hasHwVol = true;
    }
}

static bool applyHwVol(int pct) {
    if (!g.hasHwVol || !g.h || g.fuId < 0 || g.acIntf < 0) return false;
    int32_t span = std::min<int32_t>((int32_t)g.hwMax - g.hwMin, 60 * 256);
    int32_t tgt = pct >= 100 ? g.hwMax : (pct <= 0 ? g.hwMin : g.hwMax - (int32_t)llround((1.0 - log10(1.0 + 9.0 * (pct / 100.0))) * span));
    if (g.hwRes > 1) tgt = g.hwMin + ((tgt - g.hwMin) / g.hwRes) * g.hwRes;
    tgt = std::max<int32_t>(g.hwMin, std::min<int32_t>(g.hwMax, tgt));
    uint8_t d[2] = {(uint8_t)(tgt & 0xff), (uint8_t)((tgt >> 8) & 0xff)};
    uint16_t wIdx = (uint16_t)((g.fuId << 8) | g.acIntf);
    std::lock_guard<std::mutex> ul(g.usbMu);
    bool ok = false;
    if (g.hwMask & 1) ok |= libusb_control_transfer(g.h, 0x21, 0x01, 0x0200, wIdx, d, 2, 250) == 2;
    if (g.hwMask & 6) {
        ok |= libusb_control_transfer(g.h, 0x21, 0x01, 0x0201, wIdx, d, 2, 250) == 2;
        ok |= libusb_control_transfer(g.h, 0x21, 0x01, 0x0202, wIdx, d, 2, 250) == 2;
    }
    return ok;
}

static void syncVol(int pct) {
    pct = std::max(0, std::min(100, pct));
    g.volPct = pct;
    if (g.hasHwVol && applyHwVol(pct)) g.gain = 1.0f;
    else { float v = pct / 100.0f; g.gain = pct == 100 ? 1.0f : (v * v); }
}

static inline int32_t doubleToInt32SoftLimit(double d) {
    // Soft-knee limiter above 0.92 full-scale so EQ boosts never harshly clip
    constexpr double FULL = 2147483647.0;
    constexpr double KNEE = 0.92;
    double norm = d / FULL;
    if (norm > KNEE) {
        double excess = norm - KNEE;
        norm = KNEE + (1.0 - KNEE) * std::tanh(excess / (1.0 - KNEE));
    } else if (norm < -KNEE) {
        double excess = -norm - KNEE;
        norm = -(KNEE + (1.0 - KNEE) * std::tanh(excess / (1.0 - KNEE)));
    }
    double scaled = norm * FULL;
    return scaled >= 2147483647.0 ? 2147483647 : (scaled <= -2147483648.0 ? (int32_t)0x80000000 : (int32_t)llrint(scaled));
}

static void writePcm(const uint8_t* raw, int len, int enc) {
    if (g.ring.empty() || !raw || len <= 0) return;
    int bps = enc == 2 ? 2 : (enc == 21 ? 3 : 4);
    int sc = g.srcCh, fbIn = bps * sc, frames = len / fbIn;
    if (frames <= 0) return;
    int sub = g.cur.sub;
    float gain = g.gain.load(std::memory_order_relaxed);
    bool useEq = g.eqEnabled.load(std::memory_order_relaxed);
    bool bp = (!useEq) && (gain >= 0.9999f);
    double dg = gain;
    std::vector<uint8_t> o((size_t)frames * g.fb);
    size_t k = 0;
    int maxL = 0, maxR = 0;

    auto read32 = [&](const uint8_t* p) -> int32_t {
        if (enc == 2) return ((int32_t)(int16_t)(p[0] | (p[1] << 8))) << 16;
        if (enc == 21) { int32_t v = p[0] | (p[1] << 8) | (p[2] << 16); if (v & 0x800000) v |= 0xFF000000; return v << 8; }
        if (enc == 22) return (int32_t)(p[0] | (p[1] << 8) | (p[2] << 16) | (p[3] << 24));
        float f; memcpy(&f, p, 4);
        double d = (double)f * 2147483648.0;
        return d >= 2147483647.0 ? 2147483647 : (d <= -2147483648.0 ? (int32_t)0x80000000 : (int32_t)llrint(d));
    };
    auto put32 = [&](int32_t s) {
        if (!bp && !useEq) {
            double d = (double)s * dg;
            s = d >= 2147483647.0 ? 2147483647 : (d <= -2147483648.0 ? (int32_t)0x80000000 : (int32_t)llrint(d));
        }
        if (sub == 2) { int16_t v = (int16_t)(s >> 16); o[k++] = v & 0xff; o[k++] = (v >> 8) & 0xff; }
        else if (sub == 3) { int32_t v = s >> 8; o[k++] = v & 0xff; o[k++] = (v >> 8) & 0xff; o[k++] = (v >> 16) & 0xff; }
        else { o[k++] = s & 0xff; o[k++] = (s >> 8) & 0xff; o[k++] = (s >> 16) & 0xff; o[k++] = (s >> 24) & 0xff; }
    };

    std::unique_lock<std::mutex> dl(g.dspMu, std::defer_lock);
    if (useEq) dl.lock();

    for (int f = 0; f < frames; f++) {
        const uint8_t* fp = raw + (size_t)f * fbIn;
        int32_t l = read32(fp);
        int32_t r = sc > 1 ? read32(fp + bps) : l;

        if (useEq) {
            double fl = (double)l * g.preampLin;
            double fr = (double)r * g.preampLin;
            for (int b = 0; b < EQ_BANDS; b++) {
                fl = g.filters[b].processL(fl);
                fr = g.filters[b].processR(fr);
            }
            l = doubleToInt32SoftLimit(fl * dg);
            r = doubleToInt32SoftLimit(fr * dg);
        }

        int al = std::abs(l >> 16);
        int ar = std::abs(r >> 16);
        if (al > maxL) maxL = al;
        if (ar > maxR) maxR = ar;

        float mono = ((float)(l >> 16) + (float)(r >> 16)) * (0.5f / 32768.0f);
        g.specWin[g.specPos++] = mono;
        if (g.specPos >= SPEC_N) {
            pushSpectrumWindow();
            g.specPos = 0;
        }

        put32(l);
        put32(r);
    }
    if (dl.owns_lock()) dl.unlock();

    int curL = g.peakL.load(std::memory_order_relaxed);
    while (maxL > curL && !g.peakL.compare_exchange_weak(curL, maxL, std::memory_order_relaxed)) {}
    int curR = g.peakR.load(std::memory_order_relaxed);
    while (maxR > curR && !g.peakR.compare_exchange_weak(curR, maxR, std::memory_order_relaxed)) {}
    push(o);
}

extern "C" {

JNIEXPORT jstring JNICALL Java_com_kngen_uac_Native_open(JNIEnv* e, jobject, jint fd) {
    closeAll();
    g.abort = false;
    libusb_set_option(nullptr, (libusb_option)2);
    int r = libusb_init(&g.ctx);
    if (r) return J(e, E("init", r));
    r = libusb_wrap_sys_device(g.ctx, (intptr_t)dup(fd), &g.h);
    if (r) return J(e, E("wrap", r));
    g.dev = libusb_get_device(g.h);
    g.speed = libusb_get_device_speed(g.dev);
    libusb_config_descriptor* cfg;
    r = libusb_get_active_config_descriptor(g.dev, &cfg);
    if (r) return J(e, E("config", r));
    parse(cfg);
    libusb_free_config_descriptor(cfg);
    if (g.alts.empty()) return J(e, "ERR tidak ada interface UAC streaming");
    if (g.acIntf >= 0) libusb_claim_interface(g.h, g.acIntf);
    probeHwVol();
    syncVol(g.volPct.load());
    return J(e, "OK");
}

JNIEXPORT jstring JNICALL Java_com_kngen_uac_Native_start(JNIEnv* e, jobject, jint rate, jint ch, jint srcBits) {
    int needSub = srcBits <= 16 ? 2 : (srcBits <= 24 ? 3 : 4);
    if (g.configured && g.rate == rate && g.cur.sub >= needSub) {
        g.srcCh = ch < 1 ? 1 : ch;
        g.srcBits = srcBits;
        return J(e, info());
    }
    stopStream();
    const Alt* best = nullptr;
    bool hasStereo = false;
    std::vector<int> order = srcBits <= 16 ? std::vector<int>{2, 3, 4} : std::vector<int>{3, 4, 2};
    for (int sub : order) {
        for (const Alt& a : g.alts) {
            if (a.ch != 2) continue;
            hasStereo = true;
            if (a.sub != sub) continue;
            int sh = std::min(std::max(a.interval - 1, 0), 15);
            int pps = std::max(1, (g.speed >= LIBUSB_SPEED_HIGH ? 8000 : 1000) >> sh);
            int need = ((rate + pps - 1) / pps) * (a.sub * 2);
            if (need <= a.maxpkt) { best = &a; break; }
        }
        if (best) break;
    }
    if (!hasStereo) return J(e, "ERR tidak ada alt stereo");
    if (!best) return J(e, "ERR rate " + std::to_string(rate) + " Hz terlalu tinggi untuk DAC ini");

    g.cur = *best;
    g.rate = rate;
    g.srcCh = ch < 1 ? 1 : ch;
    g.srcBits = srcBits;
    g.fb = g.cur.sub * 2;
    int sh = std::min(std::max(g.cur.interval - 1, 0), 15);
    g.pps = std::max(1, (g.speed >= LIBUSB_SPEED_HIGH ? 8000 : 1000) >> sh);
    g.np = std::max(1, g.pps / 200);
    initGoertzel(rate);
    updateAllFilters(rate);

    int r;
    {
        std::lock_guard<std::mutex> ul(g.usbMu);
        if (g.acIntf >= 0) libusb_claim_interface(g.h, g.acIntf);
        r = libusb_claim_interface(g.h, g.cur.intf);
        if (r) return J(e, E("claim", r));
        r = libusb_set_interface_alt_setting(g.h, g.cur.intf, g.cur.alt);
        if (r) return J(e, E("alt", r));
        if (g.clockId >= 0 && g.acIntf >= 0) {
            uint8_t d[4] = {(uint8_t)rate, (uint8_t)(rate >> 8), (uint8_t)(rate >> 16), (uint8_t)(rate >> 24)};
            uint16_t idx = (uint16_t)((g.clockId << 8) | g.acIntf);
            r = libusb_control_transfer(g.h, 0x21, 0x01, 0x0100, idx, d, 4, 1000);
            if (r < 0) return J(e, E("set rate", r));
            uint8_t q[4] = {0};
            r = libusb_control_transfer(g.h, 0xA1, 0x01, 0x0100, idx, q, 4, 1000);
            if (r == 4) {
                int got = q[0] | (q[1] << 8) | (q[2] << 16) | (q[3] << 24);
                if (got != rate) return J(e, "ERR DAC tidak support " + std::to_string(rate) + " Hz (aktual " + std::to_string(got) + ")");
            }
        } else {
            uint8_t d3[3] = {(uint8_t)rate, (uint8_t)(rate >> 8), (uint8_t)(rate >> 16)};
            libusb_control_transfer(g.h, 0x22, 0x01, 0x0100, (uint16_t)g.cur.ep, d3, 3, 500);
        }
    }
    syncVol(g.volPct.load());
    {
        std::lock_guard<std::mutex> l(g.mu);
        g.ring.assign((size_t)rate * g.fb, 0);
        g.cap = (size_t)(rate / 4) * g.fb;
        g.head = g.tail = g.count = 0;
    }
    g.configured = true;
    return J(e, info());
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_writeDirect(JNIEnv* e, jobject, jobject buf, jint off, jint len, jint enc) {
    auto* ptr = (uint8_t*)e->GetDirectBufferAddress(buf);
    if (ptr && len > 0) writePcm(ptr + off, len, enc);
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_writeBytes(JNIEnv* e, jobject, jbyteArray arr, jint len, jint enc) {
    if (!arr || len <= 0) return;
    jbyte* ptr = e->GetByteArrayElements(arr, nullptr);
    writePcm((const uint8_t*)ptr, len, enc);
    e->ReleaseByteArrayElements(arr, ptr, JNI_ABORT);
}

JNIEXPORT jint JNICALL Java_com_kngen_uac_Native_peaks(JNIEnv*, jobject) {
    int l = g.peakL.exchange(0, std::memory_order_relaxed) & 0xFFFF;
    int r = g.peakR.exchange(0, std::memory_order_relaxed) & 0xFFFF;
    return (jint)((r << 16) | l);
}

JNIEXPORT jlong JNICALL Java_com_kngen_uac_Native_spectrumLo(JNIEnv*, jobject) {
    return (jlong)g.specLo.exchange(0, std::memory_order_relaxed);
}

JNIEXPORT jlong JNICALL Java_com_kngen_uac_Native_spectrumHi(JNIEnv*, jobject) {
    return (jlong)g.specHi.exchange(0, std::memory_order_relaxed);
}

JNIEXPORT jlong JNICALL Java_com_kngen_uac_Native_waveformLo(JNIEnv*, jobject) {
    return (jlong)g.waveLo.load(std::memory_order_relaxed);
}

JNIEXPORT jlong JNICALL Java_com_kngen_uac_Native_waveformHi(JNIEnv*, jobject) {
    return (jlong)g.waveHi.load(std::memory_order_relaxed);
}

JNIEXPORT jint JNICALL Java_com_kngen_uac_Native_bufferPercent(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> l(g.mu);
    if (g.cap == 0) return 0;
    return (jint)std::min<size_t>(100, (g.count * 100) / g.cap);
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_setVolumePercent(JNIEnv*, jobject, jint pct) {
    syncVol(pct);
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_setEqEnabled(JNIEnv*, jobject, jboolean enabled) {
    bool en = (enabled == JNI_TRUE);
    if (en != g.eqEnabled.load()) {
        std::lock_guard<std::mutex> dl(g.dspMu);
        for (int i = 0; i < EQ_BANDS; i++) g.filters[i].reset();
        g.eqEnabled.store(en);
    }
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_setEqBand(JNIEnv*, jobject, jint band, jfloat gainDb) {
    float clamped = std::max(-15.0f, std::min(15.0f, gainDb));
    std::lock_guard<std::mutex> dl(g.dspMu);
    if (band >= 0 && band < EQ_BANDS) {
        g.eqDb[band] = clamped;
        rebuildBiquadLocked(band, g.rate);
    } else if (band == 12) {
        g.preampDb = clamped;
        g.preampLin = std::pow(10.0, (double)clamped / 20.0);
    }
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_flush(JNIEnv*, jobject) {
    {
        std::lock_guard<std::mutex> l(g.mu);
        g.head = g.tail = g.count = 0;
        g.cv.notify_all();
    }
    std::lock_guard<std::mutex> dl(g.dspMu);
    for (int i = 0; i < EQ_BANDS; i++) g.filters[i].reset();
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_drain(JNIEnv*, jobject) {
    if (!g.streaming && g.count > 0) begin();
    {
        std::unique_lock<std::mutex> l(g.mu);
        while (g.count > 0 && !g.abort) g.cv.wait_for(l, std::chrono::milliseconds(100));
    }
    if (!g.abort) usleep(150000);
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_abort(JNIEnv*, jobject) {
    g.abort = true;
    g.cv.notify_all();
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_stop(JNIEnv*, jobject) {
    stopStream();
    std::lock_guard<std::mutex> ul(g.usbMu);
    if (g.h && g.cur.ep != 0) libusb_set_interface_alt_setting(g.h, g.cur.intf, 0);
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_close(JNIEnv*, jobject) {
    closeAll();
}

}
