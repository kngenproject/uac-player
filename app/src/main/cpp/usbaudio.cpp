#include <jni.h>
#include <libusb.h>
#include <unistd.h>
#include <sys/resource.h>
#include <cmath>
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

struct Alt { int intf, alt, ep, maxpkt, interval, sub, bits, ch; };

static struct {
    libusb_context* ctx = nullptr;
    libusb_device_handle* h = nullptr;
    libusb_device* dev = nullptr;
    int acIntf = -1, clockId = -1, speed = 0;
    int fuId = -1;
    int hwChMask = 0;
    int16_t hwMin = 0, hwMax = 0, hwRes = 256;
    bool hasHwVol = false;
    std::vector<Alt> alts;
    Alt cur{};
    int rate = 0, srcCh = 2, srcBits = 16, pps = 1000, np = 4, fb = 4, acc = 0;
    std::vector<uint8_t> ring;
    size_t head = 0, tail = 0, count = 0, cap = 0;
    std::mutex mu;
    std::mutex usbMu;
    std::condition_variable cv;
    std::vector<libusb_transfer*> tr;
    std::atomic<int> active{0};
    std::atomic<int> underruns{0};
    std::atomic<bool> running{false};
    std::atomic<bool> abort{false};
    std::atomic<float> gain{1.0f};
    std::atomic<int> volPct{100};
    bool streaming = false;
    bool configured = false;
    std::thread th;
} g;

static jstring J(JNIEnv* e, const std::string& s) { return e->NewStringUTF(s.c_str()); }
static std::string E(const char* w, int r) { return std::string("ERR ") + w + ": " + libusb_error_name(r); }

static std::string info() {
    int outBits = g.cur.bits > 0 ? g.cur.bits : (g.cur.sub * 8);
    int slotBits = g.cur.sub * 8;
    long long kbps = ((long long)g.rate * 2 * outBits + 500) / 1000;
    bool bp = (g.gain.load() >= 0.9999f) && (outBits >= g.srcBits);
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
                bool isUac2 = (d.bInterfaceProtocol == 0x20);
                for (int p = 0; p + 2 < d.extra_length;) {
                    const uint8_t* x = d.extra + p;
                    int l = x[0];
                    if (l < 3) break;
                    if (x[1] == 0x24) {
                        // Clock Source (UAC2)
                        if (x[2] == 0x0A && l >= 4) g.clockId = x[3];
                        // Feature Unit (0x06) untuk Hardware Volume
                        if (x[2] == 0x06 && l >= 6) {
                            int unitId = x[3];
                            int mask = 0;
                            if (isUac2 && l >= 10) {
                                // UAC2: bControlSize = 4 byte per channel
                                uint32_t m0 = x[6] | (x[7] << 8) | (x[8] << 16) | (x[9] << 24);
                                uint32_t m1 = (l >= 14) ? (x[10] | (x[11] << 8) | (x[12] << 16) | (x[13] << 24)) : 0;
                                if ((m0 & 0x0C) != 0) mask |= 1;      // Master channel 0
                                if ((m1 & 0x0C) != 0) mask |= 6;      // Left (1) & Right (2)
                            } else if (!isUac2 && l >= 7) {
                                // UAC1: bControlSize = x[5]
                                int cs = x[5];
                                if (cs > 0 && 6 + cs <= l) {
                                    uint32_t m0 = 0;
                                    for (int b = 0; b < std::min(cs, 4); b++) m0 |= (x[6 + b] << (8 * b));
                                    if (m0 & 0x02) mask |= 1;
                                    if (6 + 2 * cs <= l) {
                                        uint32_t m1 = 0;
                                        for (int b = 0; b < std::min(cs, 4); b++) m1 |= (x[6 + cs + b] << (8 * b));
                                        if (m1 & 0x02) mask |= 6;
                                    }
                                }
                            }
                            if (mask != 0) {
                                g.fuId = unitId;
                                g.hwChMask = mask;
                            }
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

static bool probeHwVolume() {
    g.hasHwVol = false;
    if (!g.h || g.fuId < 0 || g.acIntf < 0 || g.hwChMask == 0) return false;
    int ch = (g.hwChMask & 1) ? 0 : 1;
    uint16_t wValue = (uint16_t)((0x02 << 8) | ch); // FU_VOLUME_CONTROL (0x02)
    uint16_t wIndex = (uint16_t)((g.fuId << 8) | g.acIntf);
    uint8_t buf[2] = {0};

    std::lock_guard<std::mutex> ul(g.usbMu);
    // UAC1: GET_MIN=0x82, GET_MAX=0x83, GET_RES=0x84
    if (libusb_control_transfer(g.h, 0xA1, 0x82, wValue, wIndex, buf, 2, 300) == 2) {
        g.hwMin = (int16_t)(buf[0] | (buf[1] << 8));
        if (libusb_control_transfer(g.h, 0xA1, 0x83, wValue, wIndex, buf, 2, 300) == 2) {
            g.hwMax = (int16_t)(buf[0] | (buf[1] << 8));
            if (libusb_control_transfer(g.h, 0xA1, 0x84, wValue, wIndex, buf, 2, 300) == 2) {
                g.hwRes = (int16_t)(buf[0] | (buf[1] << 8));
                if (g.hwRes <= 0) g.hwRes = 1;
            }
            if (g.hwMax > g.hwMin) {
                g.hasHwVol = true;
                return true;
            }
        }
    }

    // UAC2: RANGE (bRequest = 0x02) mengembalikan wNumSubRanges (2B) + min(2B) + max(2B) + res(2B)
    uint8_t rbuf[16] = {0};
    int r = libusb_control_transfer(g.h, 0xA1, 0x02, wValue, wIndex, rbuf, sizeof(rbuf), 300);
    if (r >= 8) {
        uint16_t nSub = rbuf[0] | (rbuf[1] << 8);
        if (nSub >= 1) {
            g.hwMin = (int16_t)(rbuf[2] | (rbuf[3] << 8));
            g.hwMax = (int16_t)(rbuf[4] | (rbuf[5] << 8));
            g.hwRes = (int16_t)(rbuf[6] | (rbuf[7] << 8));
            if (g.hwRes <= 0) g.hwRes = 1;
            if (g.hwMax > g.hwMin) {
                g.hasHwVol = true;
                return true;
            }
        }
    }
    return false;
}

static bool applyHwVolumePct(int pct) {
    if (!g.hasHwVol || !g.h || g.fuId < 0 || g.acIntf < 0) return false;
    pct = std::max(0, std::min(100, pct));

    // Konversi persentase ke skala dB logaritmik DAC (rentang 0..60 dB atau sesuai hwMin..hwMax)
    int32_t span = (int32_t)g.hwMax - (int32_t)g.hwMin;
    int32_t maxDrop = std::min<int32_t>(span, 60 * 256); // 60 dB (1/256 dB per step)
    int32_t target;
    if (pct == 100) {
        target = g.hwMax;
    } else if (pct == 0) {
        target = g.hwMin;
    } else {
        double norm = log10(1.0 + 9.0 * (pct / 100.0)); // Kurva logaritmik alami telinga manusia
        target = g.hwMax - (int32_t)llround((1.0 - norm) * maxDrop);
    }

    if (g.hwRes > 1) {
        target = g.hwMin + ((target - g.hwMin) / g.hwRes) * g.hwRes;
    }
    target = std::max<int32_t>(g.hwMin, std::min<int32_t>(g.hwMax, target));

    int16_t val = (int16_t)target;
    uint8_t data[2] = {(uint8_t)(val & 0xff), (uint8_t)((val >> 8) & 0xff)};
    uint16_t wIndex = (uint16_t)((g.fuId << 8) | g.acIntf);

    std::lock_guard<std::mutex> ul(g.usbMu);
    bool ok = false;
    if (g.hwChMask & 1) {
        int r = libusb_control_transfer(g.h, 0x21, 0x01, (uint16_t)((0x02 << 8) | 0), wIndex, data, 2, 300);
        if (r == 2) ok = true;
    }
    if (g.hwChMask & 6) {
        int r1 = libusb_control_transfer(g.h, 0x21, 0x01, (uint16_t)((0x02 << 8) | 1), wIndex, data, 2, 300);
        int r2 = libusb_control_transfer(g.h, 0x21, 0x01, (uint16_t)((0x02 << 8) | 2), wIndex, data, 2, 300);
        if (r1 == 2 || r2 == 2) ok = true;
    }
    return ok;
}

static void syncVolumeState(int pct) {
    pct = std::max(0, std::min(100, pct));
    g.volPct = pct;
    if (g.hasHwVol && applyHwVolumePct(pct)) {
        // DAC mengurus attenuasi volume secara hardware -> PCM tetap 1.0f (Bit-Perfect!)
        g.gain = 1.0f;
    } else {
        float v = pct / 100.0f;
        g.gain = (pct == 100) ? 1.0f : (v * v);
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
        if (bytes > take) {
            memset(p + take, 0, bytes - take);
            if (g.streaming && g.count == 0) g.underruns++;
        }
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
    g.hwChMask = 0;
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

static void processPcm(const uint8_t* raw, int byteLen, int encoding) {
    if (g.ring.empty() || !raw || byteLen <= 0) return;
    int bps = (encoding == 2) ? 2 : (encoding == 21 ? 3 : 4);
    int sc = g.srcCh;
    int frameBytes = bps * sc;
    int frames = byteLen / frameBytes;
    if (frames <= 0) return;

    int sub = g.cur.sub;
    float gain = g.gain.load();
    bool bitPerfect = (gain >= 0.9999f);
    double dGain = (double)gain;

    std::vector<uint8_t> o((size_t)frames * g.fb);
    size_t k = 0;

    auto readSample32 = [&](const uint8_t* p) -> int32_t {
        if (encoding == 2) {
            int16_t v16 = (int16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
            return ((int32_t)v16) << 16;
        } else if (encoding == 21) {
            int32_t v24 = (int32_t)((uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16));
            if (v24 & 0x800000) v24 |= 0xFF000000;
            return v24 << 8;
        } else if (encoding == 22) {
            return (int32_t)((uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24));
        } else {
            float f;
            memcpy(&f, p, 4);
            double d = (double)f * 2147483648.0;
            if (d >= 2147483647.0) return 2147483647;
            if (d <= -2147483648.0) return (int32_t)0x80000000;
            return (int32_t)llrint(d);
        }
    };

    auto writeSample = [&](int32_t s32) {
        if (!bitPerfect) {
            double scaled = (double)s32 * dGain;
            if (scaled >= 2147483647.0) s32 = 2147483647;
            else if (scaled <= -2147483648.0) s32 = (int32_t)0x80000000;
            else s32 = (int32_t)llrint(scaled);
        }
        if (sub == 2) {
            int16_t v16 = (int16_t)(s32 >> 16);
            o[k++] = (uint8_t)(v16 & 0xff);
            o[k++] = (uint8_t)((v16 >> 8) & 0xff);
        } else if (sub == 3) {
            int32_t v24 = s32 >> 8;
            o[k++] = (uint8_t)(v24 & 0xff);
            o[k++] = (uint8_t)((v24 >> 8) & 0xff);
            o[k++] = (uint8_t)((v24 >> 16) & 0xff);
        } else {
            o[k++] = (uint8_t)(s32 & 0xff);
            o[k++] = (uint8_t)((s32 >> 8) & 0xff);
            o[k++] = (uint8_t)((s32 >> 16) & 0xff);
            o[k++] = (uint8_t)((s32 >> 24) & 0xff);
        }
    };

    for (int f = 0; f < frames; f++) {
        const uint8_t* fp = raw + (size_t)f * frameBytes;
        int32_t l = readSample32(fp);
        int32_t r = (sc > 1) ? readSample32(fp + bps) : l;
        writeSample(l);
        writeSample(r);
    }
    push(o);
}

extern "C" {

JNIEXPORT jstring JNICALL Java_com_kngen_uac_Native_open(JNIEnv* e, jobject, jint fd) {
    closeAll();
    g.abort = false;
    g.underruns = 0;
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
    probeHwVolume();
    syncVolumeState(g.volPct.load());

    return J(e, g.hasHwVol ? "OK|HW" : "OK|DSP");
}

JNIEXPORT jstring JNICALL Java_com_kngen_uac_Native_start(JNIEnv* e, jobject, jint rate, jint ch, jint srcBits) {
    int targetSub = (srcBits <= 16) ? 2 : (srcBits <= 24 ? 3 : 4);
    if (g.configured && g.rate == rate && g.cur.sub >= targetSub) {
        g.srcCh = ch < 1 ? 1 : ch;
        g.srcBits = srcBits;
        return J(e, info());
    }
    stopStream();
    const Alt* best = nullptr;
    bool hasStereo = false;

    std::vector<int> subOrder = (srcBits <= 16) ? std::vector<int>{2, 3, 4} : std::vector<int>{3, 4, 2};
    for (int sub : subOrder) {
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
    if (!best) return J(e, "ERR rate " + std::to_string(rate) + " Hz melebihi bandwidth DAC");

    g.cur = *best;
    g.rate = rate;
    g.srcCh = ch < 1 ? 1 : ch;
    g.srcBits = srcBits;
    g.fb = g.cur.sub * 2;
    int sh = std::min(std::max(g.cur.interval - 1, 0), 15);
    g.pps = std::max(1, (g.speed >= LIBUSB_SPEED_HIGH ? 8000 : 1000) >> sh);
    g.np = std::max(1, g.pps / 200);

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
                if (got != rate) return J(e, "ERR DAC menolak " + std::to_string(rate) + " Hz (aktual " + std::to_string(got) + ")");
            }
        } else {
            uint8_t d3[3] = {(uint8_t)rate, (uint8_t)(rate >> 8), (uint8_t)(rate >> 16)};
            libusb_control_transfer(g.h, 0x22, 0x01, 0x0100, (uint16_t)g.cur.ep, d3, 3, 500);
        }
    }

    syncVolumeState(g.volPct.load());

    {
        std::lock_guard<std::mutex> l(g.mu);
        g.ring.assign((size_t)rate * g.fb, 0);
        g.cap = (size_t)(rate / 4) * g.fb;
        g.head = g.tail = g.count = 0;
    }
    g.underruns = 0;
    g.configured = true;
    return J(e, info());
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_writeDirect(JNIEnv* e, jobject, jobject buf, jint off, jint len, jint encoding) {
    uint8_t* ptr = (uint8_t*)e->GetDirectBufferAddress(buf);
    if (!ptr || len <= 0) return;
    processPcm(ptr + off, len, encoding);
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_writeBytes(JNIEnv* e, jobject, jbyteArray arr, jint len, jint encoding) {
    if (!arr || len <= 0) return;
    jbyte* ptr = e->GetByteArrayElements(arr, nullptr);
    processPcm((const uint8_t*)ptr, len, encoding);
    e->ReleaseByteArrayElements(arr, ptr, JNI_ABORT);
}

JNIEXPORT jstring JNICALL Java_com_kngen_uac_Native_stats(JNIEnv* e, jobject) {
    std::lock_guard<std::mutex> l(g.mu);
    int fillPct = g.cap > 0 ? (int)((g.count * 100) / g.cap) : 0;
    if (fillPct > 100) fillPct = 100;
    return J(e, std::to_string(fillPct) + "|" + std::to_string(g.underruns.load()));
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_setVolumePercent(JNIEnv*, jobject, jint pct) {
    syncVolumeState(pct);
}

JNIEXPORT jboolean JNICALL Java_com_kngen_uac_Native_hasHwVolume(JNIEnv*, jobject) {
    return g.hasHwVol ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_kngen_uac_Native_flush(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> l(g.mu);
    g.head = g.tail = g.count = 0;
    g.cv.notify_all();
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
