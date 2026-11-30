// wr-capture: grabs the primary monitor with DXGI Desktop Duplication, scales/converts on the GPU,
// encodes H.264 with Media Foundation and writes frames to stdout.
// Frame format on stdout: [uint32 LE length][1 byte flags: 1 = keyframe][Annex-B H.264 data]   (length = 1 + data size)
// stdin: a line "K" forces a keyframe. Exits when stdin closes.
// Usage: wr-capture <width> <fps> <kbps> [gpu|cpu]   (gpu = try a hardware encoder first, falls back to the CPU encoder)
#include <windows.h>
#include <d3d11.h>
#include <dxgi1_2.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mferror.h>
#include <codecapi.h>
#include <wrl/client.h>
#include <io.h>
#include <fcntl.h>
#include <cstdio>
#include <cstring>
#include <vector>
#include <atomic>
#include <thread>
using Microsoft::WRL::ComPtr;

#define CHK(x) do { HRESULT _h = (x); if (FAILED(_h)) { fprintf(stderr, "%s failed: 0x%08lx\n", #x, (unsigned long)_h); ExitProcess(2); } } while (0)

static std::atomic<bool> g_key{false};
static ComPtr<IMFTransform> g_mft;
static ComPtr<ICodecAPI> g_api;
static ComPtr<IMFMediaEventGenerator> g_ev;   // only for asynchronous (hardware) encoders
static bool g_async = false;
static int g_need = 0;                        // NeedInput events received but not yet used
static UINT g_dw, g_dh;
static int g_fps, g_kbps;

// High-resolution millisecond clock (GetTickCount only ticks every ~16 ms).
static DWORD nowMs() {
    static LARGE_INTEGER f = [] { LARGE_INTEGER x; QueryPerformanceFrequency(&x); return x; }();
    LARGE_INTEGER c; QueryPerformanceCounter(&c);
    return (DWORD)(c.QuadPart * 1000 / f.QuadPart);
}

static void setU32(const GUID& g, ULONG val) {
    if (!g_api) return;
    VARIANT v; VariantInit(&v); v.vt = VT_UI4; v.ulVal = val;
    g_api->SetValue(&g, &v);
}

static void writeFrame(IMFSample* s) {
    UINT32 clean = 0; s->GetUINT32(MFSampleExtension_CleanPoint, &clean);
    ComPtr<IMFMediaBuffer> mb; if (FAILED(s->ConvertToContiguousBuffer(&mb))) return;
    BYTE* p = nullptr; DWORD len = 0;
    if (FAILED(mb->Lock(&p, nullptr, &len))) return;
    uint32_t total = len + 1; BYTE flag = clean ? 1 : 0;
    fwrite(&total, 4, 1, stdout); fwrite(&flag, 1, 1, stdout); fwrite(p, 1, len, stdout); fflush(stdout);
    mb->Unlock();
}

// Pull every finished frame out of the encoder.
static void drain() {
    MFT_OUTPUT_STREAM_INFO si{}; g_mft->GetOutputStreamInfo(0, &si);
    for (;;) {
        MFT_OUTPUT_DATA_BUFFER ob{}; ComPtr<IMFSample> os;
        if (!(si.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
            MFCreateSample(&os); ComPtr<IMFMediaBuffer> b;
            MFCreateMemoryBuffer(si.cbSize ? si.cbSize : (1 << 20), &b);
            os->AddBuffer(b.Get()); ob.pSample = os.Get();
        }
        DWORD st = 0; HRESULT hr = g_mft->ProcessOutput(0, 1, &ob, &st);
        if (FAILED(hr)) break;                       // MF_E_TRANSFORM_NEED_MORE_INPUT is the normal exit
        writeFrame(ob.pSample);
        if (si.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES) ob.pSample->Release();
        if (ob.pEvents) ob.pEvents->Release();
    }
}

// Hardware encoders are asynchronous: they announce "need input" / "have output" as events.
static void pump() {
    if (!g_async) return;
    for (;;) {
        ComPtr<IMFMediaEvent> e;
        if (g_ev->GetEvent(MF_EVENT_FLAG_NO_WAIT, &e) != S_OK) return;
        MediaEventType t = 0; e->GetType(&t);
        if (t == METransformNeedInput) g_need++;
        else if (t == METransformHaveOutput) drain();
    }
}

static void encode(const std::vector<BYTE>& nv12, LONGLONG ts, LONGLONG dur, bool key) {
    if (key) setU32(CODECAPI_AVEncVideoForceKeyFrame, 1);
    ComPtr<IMFMediaBuffer> mb; MFCreateMemoryBuffer((DWORD)nv12.size(), &mb);
    BYTE* p; mb->Lock(&p, nullptr, nullptr); memcpy(p, nv12.data(), nv12.size()); mb->Unlock();
    mb->SetCurrentLength((DWORD)nv12.size());
    ComPtr<IMFSample> in; MFCreateSample(&in);
    in->AddBuffer(mb.Get()); in->SetSampleTime(ts); in->SetSampleDuration(dur);
    if (g_async) {
        pump();
        if (g_need <= 0) { Sleep(3); pump(); }
        if (g_need <= 0) return;                     // encoder busy: drop this frame
        g_need--;
        g_mft->ProcessInput(0, in.Get(), 0);
        pump();
    } else {
        if (SUCCEEDED(g_mft->ProcessInput(0, in.Get(), 0))) drain();
    }
}

static void fillType(IMFMediaType* t, const GUID& sub) {
    t->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video); t->SetGUID(MF_MT_SUBTYPE, sub);
    MFSetAttributeSize(t, MF_MT_FRAME_SIZE, g_dw, g_dh); MFSetAttributeRatio(t, MF_MT_FRAME_RATE, g_fps, 1);
    MFSetAttributeRatio(t, MF_MT_PIXEL_ASPECT_RATIO, 1, 1); t->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
}

// Tries to set one encoder up (low latency, CBR, no B-frames). Returns false if this encoder can't do it.
static bool configure(IMFTransform* t, bool hw) {
    g_async = false;
    if (hw) {
        ComPtr<IMFAttributes> a; if (FAILED(t->GetAttributes(&a))) return false;
        UINT32 isAsync = 0; a->GetUINT32(MF_TRANSFORM_ASYNC, &isAsync);
        if (isAsync && FAILED(a->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE))) return false;
        a->SetUINT32(MF_LOW_LATENCY, TRUE);
        g_async = isAsync != 0;
    }
    t->QueryInterface(IID_PPV_ARGS(&g_api));
    if (g_api) { VARIANT v; VariantInit(&v); v.vt = VT_BOOL; v.boolVal = VARIANT_TRUE; g_api->SetValue(&CODECAPI_AVLowLatencyMode, &v); }
    setU32(CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR);
    setU32(CODECAPI_AVEncCommonMeanBitRate, g_kbps * 1000);
    setU32(CODECAPI_AVEncMPVGOPSize, g_fps);          // keyframe about once per second
    setU32(CODECAPI_AVEncMPVDefaultBPictureCount, 0); // no B-frames: the phone decodes with minimal delay
    ComPtr<IMFMediaType> ot; MFCreateMediaType(&ot); fillType(ot.Get(), MFVideoFormat_H264);
    ot->SetUINT32(MF_MT_AVG_BITRATE, g_kbps * 1000); ot->SetUINT32(MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Base);
    if (FAILED(t->SetOutputType(0, ot.Get(), 0))) return false;
    ComPtr<IMFMediaType> it; MFCreateMediaType(&it); fillType(it.Get(), MFVideoFormat_NV12);
    if (FAILED(t->SetInputType(0, it.Get(), 0))) return false;
    t->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
    t->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
    if (g_async) {                                    // a working hardware encoder must ask for input within a second
        if (FAILED(t->QueryInterface(IID_PPV_ARGS(&g_ev)))) return false;
        for (int i = 0; i < 100; i++) {
            ComPtr<IMFMediaEvent> e;
            if (g_ev->GetEvent(MF_EVENT_FLAG_NO_WAIT, &e) == S_OK) {
                MediaEventType ty = 0; e->GetType(&ty);
                if (ty == METransformNeedInput) { g_need++; return true; }
            } else Sleep(10);
        }
        return false;
    }
    return true;
}

static bool setupEncoder(bool hw) {
    MFT_REGISTER_TYPE_INFO tin{MFMediaType_Video, MFVideoFormat_NV12}, tout{MFMediaType_Video, MFVideoFormat_H264};
    IMFActivate** acts = nullptr; UINT32 n = 0;
    UINT32 flags = (hw ? MFT_ENUM_FLAG_HARDWARE : MFT_ENUM_FLAG_SYNCMFT) | MFT_ENUM_FLAG_SORTANDFILTER;
    if (FAILED(MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER, flags, &tin, &tout, &acts, &n)) || !n) return false;
    bool ok = false;
    for (UINT32 i = 0; i < n && !ok; i++) {
        g_mft.Reset(); g_api.Reset(); g_ev.Reset(); g_async = false; g_need = 0;
        ComPtr<IMFTransform> t;
        if (FAILED(acts[i]->ActivateObject(IID_PPV_ARGS(&t)))) continue;
        if (configure(t.Get(), hw)) {
            g_mft = t; ok = true;
            WCHAR name[128] = L"?"; char nm[256] = "?";
            acts[i]->GetString(MFT_FRIENDLY_NAME_Attribute, name, 128, nullptr);
            WideCharToMultiByte(CP_UTF8, 0, name, -1, nm, sizeof nm, nullptr, nullptr);
            fprintf(stderr, "encoder: %s (%s)\n", nm, hw ? "GPU" : "CPU");
        } else acts[i]->ShutdownObject();
    }
    for (UINT32 i = 0; i < n; i++) acts[i]->Release();
    CoTaskMemFree(acts);
    if (!ok) { g_mft.Reset(); g_api.Reset(); g_ev.Reset(); g_async = false; g_need = 0; }
    return ok;
}

int main(int argc, char** argv) {
    int W = argc > 1 ? atoi(argv[1]) : 1280, FPS = argc > 2 ? atoi(argv[2]) : 30, KBPS = argc > 3 ? atoi(argv[3]) : 4000;
    if (FPS < 1) FPS = 30;
    _setmode(_fileno(stdout), _O_BINARY);
    std::thread([] { char l[16]; while (fgets(l, sizeof l, stdin)) if (l[0] == 'K') g_key = true; ExitProcess(0); }).detach();
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    CHK(MFStartup(MF_VERSION));

    // --- capture device on the adapter that drives the primary monitor ---
    ComPtr<IDXGIFactory1> fac; CHK(CreateDXGIFactory1(IID_PPV_ARGS(&fac)));
    ComPtr<IDXGIAdapter1> ad; CHK(fac->EnumAdapters1(0, &ad));
    ComPtr<IDXGIOutput> o0; CHK(ad->EnumOutputs(0, &o0));
    ComPtr<IDXGIOutput1> out; CHK(o0.As(&out));
    ComPtr<ID3D11Device> dev; ComPtr<ID3D11DeviceContext> ctx;
    CHK(D3D11CreateDevice(ad.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                          nullptr, 0, D3D11_SDK_VERSION, &dev, nullptr, &ctx));
    ComPtr<IDXGIOutputDuplication> dup;
    for (int i = 0;; i++) { HRESULT h = out->DuplicateOutput(dev.Get(), &dup); if (SUCCEEDED(h)) break; if (i > 20) CHK(h); Sleep(500); }
    DXGI_OUTDUPL_DESC dd; dup->GetDesc(&dd);
    UINT sw = dd.ModeDesc.Width, sh = dd.ModeDesc.Height;
    if ((UINT)W > sw) W = sw;
    UINT dw = W & ~1u, dh = ((UINT)((double)dw * sh / sw)) & ~1u;

    auto mk = [&](DXGI_FORMAT f, UINT w, UINT h, D3D11_USAGE u, UINT bind, UINT cpu) {
        D3D11_TEXTURE2D_DESC d{}; d.Width = w; d.Height = h; d.MipLevels = 1; d.ArraySize = 1; d.Format = f;
        d.SampleDesc.Count = 1; d.Usage = u; d.BindFlags = bind; d.CPUAccessFlags = cpu;
        ComPtr<ID3D11Texture2D> t; CHK(dev->CreateTexture2D(&d, nullptr, &t)); return t; };
    auto src = mk(DXGI_FORMAT_B8G8R8A8_UNORM, sw, sh, D3D11_USAGE_DEFAULT, D3D11_BIND_SHADER_RESOURCE, 0);
    auto nv  = mk(DXGI_FORMAT_NV12, dw, dh, D3D11_USAGE_DEFAULT, D3D11_BIND_RENDER_TARGET, 0);
    auto stg = mk(DXGI_FORMAT_NV12, dw, dh, D3D11_USAGE_STAGING, 0, D3D11_CPU_ACCESS_READ);

    // --- GPU scale + BGRA->NV12 ---
    ComPtr<ID3D11VideoDevice> vdev; CHK(dev.As(&vdev));
    ComPtr<ID3D11VideoContext> vctx; CHK(ctx.As(&vctx));
    D3D11_VIDEO_PROCESSOR_CONTENT_DESC cd{}; cd.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
    cd.InputWidth = sw; cd.InputHeight = sh; cd.OutputWidth = dw; cd.OutputHeight = dh; cd.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
    ComPtr<ID3D11VideoProcessorEnumerator> ven; CHK(vdev->CreateVideoProcessorEnumerator(&cd, &ven));
    ComPtr<ID3D11VideoProcessor> vp; CHK(vdev->CreateVideoProcessor(ven.Get(), 0, &vp));
    D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC ovd{}; ovd.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
    ComPtr<ID3D11VideoProcessorOutputView> ov; CHK(vdev->CreateVideoProcessorOutputView(nv.Get(), ven.Get(), &ovd, &ov));
    D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC ivd{}; ivd.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
    ComPtr<ID3D11VideoProcessorInputView> iv; CHK(vdev->CreateVideoProcessorInputView(src.Get(), ven.Get(), &ivd, &iv));

    // --- H.264 encoder: GPU first (if asked), CPU as fallback ---
    g_dw = dw; g_dh = dh; g_fps = FPS; g_kbps = KBPS;
    bool wantGpu = argc > 4 ? strcmp(argv[4], "gpu") == 0 : true;
    if (!(wantGpu && setupEncoder(true)) && !setupEncoder(false)) { fprintf(stderr, "no H.264 encoder\n"); return 3; }

    // --- main loop: wait for a screen change, convert it, and send it as soon as the frame rate allows.
    // A frame that arrives too early is kept (newer ones replace it) and sent at its turn, so the picture is never stale.
    const DWORD interval = 1000 / FPS; DWORD t0 = nowMs(), last = 0;
    std::vector<BYTE> buf(dw * dh * 3 / 2); bool have = false, pend = false;
    for (;;) {
        pump();                                       // collect finished frames from a hardware encoder
        DWORD since = nowMs() - last;
        DWORD timeout = pend ? (since >= interval ? 0 : interval - since) : 50;
        ComPtr<IDXGIResource> res; DXGI_OUTDUPL_FRAME_INFO fi{};
        HRESULT h = dup->AcquireNextFrame(timeout, &fi, &res);
        if (h == S_OK) {
            if (fi.LastPresentTime.QuadPart != 0) {
                ComPtr<ID3D11Texture2D> t; res.As(&t);
                ctx->CopyResource(src.Get(), t.Get());
                D3D11_VIDEO_PROCESSOR_STREAM st{}; st.Enable = TRUE; st.pInputSurface = iv.Get();
                vctx->VideoProcessorBlt(vp.Get(), ov.Get(), 0, 1, &st);
                ctx->CopyResource(stg.Get(), nv.Get());
                D3D11_MAPPED_SUBRESOURCE m;
                if (SUCCEEDED(ctx->Map(stg.Get(), 0, D3D11_MAP_READ, 0, &m))) {
                    for (UINT y = 0; y < dh; y++) memcpy(&buf[y * dw], (BYTE*)m.pData + y * m.RowPitch, dw);
                    BYTE* uv = (BYTE*)m.pData + (size_t)m.RowPitch * dh;
                    for (UINT y = 0; y < dh / 2; y++) memcpy(&buf[dw * dh + y * dw], uv + y * m.RowPitch, dw);
                    ctx->Unmap(stg.Get(), 0); pend = have = true;
                }
            }
            dup->ReleaseFrame();
        } else if (h != DXGI_ERROR_WAIT_TIMEOUT) return 2;   // access lost (resolution change, lock screen): Electron restarts us
        bool key = g_key.exchange(false);
        bool due = nowMs() - last >= interval;
        if (!((pend && due) || (key && have))) continue;
        last = nowMs(); pend = false;
        encode(buf, (LONGLONG)(nowMs() - t0) * 10000, 10000000LL / FPS, key);
    }
}
