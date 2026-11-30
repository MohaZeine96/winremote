// wrphone.cpp - "Phone in This PC" Windows shell namespace extension (64-bit DLL, loaded by File Explorer)
//
//   This PC
//    +-- <phone name>               (phone icon; this DLL is the folder behind it)
//         +-- Internal storage      (drive icon + real capacity bar + "x GB free of y GB")
//         +-- SD card               (same)
//
// The Windows app (Electron) writes phone-state.txt next to this DLL every few seconds (names, free/total bytes and the
// \\127.0.0.1@8770\DavWWWRoot\<secret>\<storage> address of each storage). This DLL only READS that file; opening a storage
// hands Explorer the real WebDAV folder, so every file operation is done by Windows itself.
//
// Build: see build.bat (x64 Native Tools Command Prompt). Debug log: %TEMP%\wrphone.log

#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#define WIN32_LEAN_AND_MEAN
#define _CRT_SECURE_NO_WARNINGS
#include <windows.h>
#include <objbase.h>
#include <oleauto.h>
#include <shlobj.h>
#include <shlwapi.h>
#include <shobjidl.h>
#include <shellapi.h>
#include <propsys.h>
#include <commctrl.h>
#include <stdio.h>
#include <stdarg.h>
#include <wchar.h>
#include <string.h>
#include <string>
#include <vector>

#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "oleaut32.lib")
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "shlwapi.lib")
#pragma comment(lib, "uuid.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "user32.lib")

#ifndef SFVM_DEFVIEWMODE
#define SFVM_DEFVIEWMODE 27
#endif

// ---------------------------------------------------------------------------------------------------------------- ids
// {6D3A1E52-7B1C-4F2A-9E0D-4C5A8B7F1D23}
static const CLSID CLSID_WrPhone = { 0x6d3a1e52, 0x7b1c, 0x4f2a, { 0x9e, 0x0d, 0x4c, 0x5a, 0x8b, 0x7f, 0x1d, 0x23 } };
static const wchar_t* const CLSID_STR = L"{6D3A1E52-7B1C-4F2A-9E0D-4C5A8B7F1D23}";
static const wchar_t* const PROGID = L"WinRemote.Storage";

static const GUID FMTID_VOLUME = { 0x9B174B35, 0x40FF, 0x11D2, { 0xA2, 0x7E, 0x00, 0xC0, 0x4F, 0xC3, 0x08, 0x71 } };
static const GUID FMTID_STORAGE = { 0xB725F130, 0x47EF, 0x101A, { 0xA5, 0xF1, 0x02, 0x60, 0x8C, 0x9E, 0xEB, 0xAC } };
static const GUID FMTID_ITEMTYPE = { 0x28636AA6, 0x953D, 0x11D2, { 0xB5, 0xD6, 0x00, 0xC0, 0x4F, 0xD9, 0x18, 0xD0 } };
static const GUID FMTID_SUMMARY = { 0xF29F85E0, 0x4FF9, 0x1068, { 0xAB, 0x91, 0x08, 0x00, 0x2B, 0x27, 0xB3, 0xD9 } };
static const GUID FMTID_PROPLIST = { 0xC9944A21, 0xA406, 0x48FE, { 0x82, 0x25, 0xAE, 0xC7, 0xE2, 0x4C, 0x21, 0x1B } };
static const PROPERTYKEY K_Comment       = { FMTID_SUMMARY, 6 };    // System.Comment: a text property Explorer must ask THIS folder for (System.ItemTypeText it computes itself: "File folder")
static const PROPERTYKEY K_NameDisplay   = { FMTID_STORAGE, 10 };   // System.ItemNameDisplay
static const PROPERTYKEY K_ItemTypeText  = { FMTID_STORAGE, 4 };    // System.ItemTypeText
static const PROPERTYKEY K_ItemType      = { FMTID_ITEMTYPE, 11 };  // System.ItemType
static const PROPERTYKEY K_FreeSpace     = { FMTID_VOLUME, 2 };     // System.FreeSpace
static const PROPERTYKEY K_Capacity      = { FMTID_VOLUME, 3 };     // System.Capacity
static const PROPERTYKEY K_PercentFull   = { FMTID_VOLUME, 5 };     // System.PercentFull  (this one makes Explorer draw the bar)
static const PROPERTYKEY K_Decorated     = { FMTID_VOLUME, 7 };     // System.Computer.DecoratedFreeSpace ("x free of y")
// FMTID_ShellDetails is the same GUID as FMTID_ITEMTYPE above. Explorer asks for pid 9 (System.PerceivedType) before it
// decides which tile template to use; leaving it unanswered makes the storage look like a generic item, without a capacity bar.
static const PROPERTYKEY K_PerceivedType = { FMTID_ITEMTYPE, 9 };   // System.PerceivedType
static const PROPERTYKEY K_FileSystem    = { FMTID_VOLUME, 4 };     // System.Volume.FileSystem
static const PROPERTYKEY K_TileInfo      = { FMTID_PROPLIST, 3 };   // System.PropList.TileInfo

// Exactly the template Windows uses for its own drives in Tiles view (HKCR\Drive\TileInfo). Explorer asks the shell
// folder for this property; if it is missing, the storage falls back to a generic item and the capacity bar is wrong.
static const wchar_t* const TILE_INFO = L"prop:*System.PercentFull;System.Computer.DecoratedFreeSpace;System.Volume.FileSystem";

static HMODULE g_hMod = NULL;
static LONG g_objs = 0, g_locks = 0;
static CRITICAL_SECTION g_cs;

static bool SameKey(const PROPERTYKEY& a, const PROPERTYKEY& b) { return IsEqualGUID(a.fmtid, b.fmtid) && a.pid == b.pid; }

// ---------------------------------------------------------------------------------------------------------------- log
static void Log(const wchar_t* fmt, ...) {
  wchar_t tmp[MAX_PATH];
  if (!GetTempPathW(MAX_PATH, tmp)) return;
  std::wstring p = std::wstring(tmp) + L"wrphone.log";
  wchar_t msg[512];
  va_list ap; va_start(ap, fmt); _vsnwprintf(msg, 511, fmt, ap); va_end(ap); msg[511] = 0;
  HANDLE h = CreateFileW(p.c_str(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
  if (h == INVALID_HANDLE_VALUE) return;
  LARGE_INTEGER sz;
  if (GetFileSizeEx(h, &sz) && sz.QuadPart > 400000) { CloseHandle(h); DeleteFileW(p.c_str()); return; }
  SYSTEMTIME t; GetLocalTime(&t);
  wchar_t line[700];
  int n = _snwprintf(line, 699, L"%02d:%02d:%02d.%03d [%lu] %s\r\n", t.wHour, t.wMinute, t.wSecond, t.wMilliseconds, GetCurrentThreadId(), msg);
  if (n < 0) n = 699;
  char out[2800];
  int m = WideCharToMultiByte(CP_UTF8, 0, line, n, out, (int)sizeof(out), NULL, NULL);
  DWORD w = 0;
  if (m > 0) WriteFile(h, out, (DWORD)m, &w, NULL);
  CloseHandle(h);
}

static LONG g_diagCount = 0;                       // log only the first calls of each kind, so the log stays small
static bool DiagOk() { return InterlockedIncrement(&g_diagCount) < 400; }
static std::wstring GuidStr(REFGUID g) { wchar_t b[64]; if (!StringFromGUID2(g, b, 64)) return L"?"; return b; }

// ---------------------------------------------------------------------------------------------------------------- state file
struct Vol { std::wstring name, unc; ULONGLONG total, free; bool removable; };
struct State { std::wstring phone; std::vector<Vol> vols; };

static std::wstring ModulePath() { wchar_t p[MAX_PATH]; DWORD n = GetModuleFileNameW(g_hMod, p, MAX_PATH); if (!n || n >= MAX_PATH) return L""; return p; }
static std::wstring ModuleDir() { wchar_t p[MAX_PATH]; DWORD n = GetModuleFileNameW(g_hMod, p, MAX_PATH); if (!n || n >= MAX_PATH) return L""; PathRemoveFileSpecW(p); return p; }

static bool ReadFileUtf8(const std::wstring& path, std::wstring& out) {
  HANDLE h = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
  if (h == INVALID_HANDLE_VALUE) return false;
  DWORD sz = GetFileSize(h, NULL);
  if (sz == INVALID_FILE_SIZE || sz > (1u << 20)) { CloseHandle(h); return false; }
  std::string buf(sz, '\0');
  DWORD got = 0;
  BOOL ok = TRUE;
  if (sz) ok = ReadFile(h, &buf[0], sz, &got, NULL);
  CloseHandle(h);
  if (!ok) return false;
  buf.resize(got);
  out.clear();
  if (buf.empty()) return true;
  int n = MultiByteToWideChar(CP_UTF8, 0, buf.data(), (int)buf.size(), NULL, 0);
  if (n <= 0) return false;
  out.assign((size_t)n, L'\0');
  MultiByteToWideChar(CP_UTF8, 0, buf.data(), (int)buf.size(), &out[0], n);
  return true;
}

static std::vector<std::wstring> Split(const std::wstring& s, wchar_t sep) {
  std::vector<std::wstring> r;
  size_t a = 0;
  while (true) {
    size_t b = s.find(sep, a);
    if (b == std::wstring::npos) { r.push_back(s.substr(a)); break; }
    r.push_back(s.substr(a, b - a));
    a = b + 1;
  }
  return r;
}

static void ParseState(const std::wstring& text, State& st) {
  st.phone.clear(); st.vols.clear();
  std::vector<std::wstring> lines = Split(text, L'\n');
  for (size_t i = 0; i < lines.size(); i++) {
    std::wstring l = lines[i];
    while (!l.empty() && (l[l.size() - 1] == L'\r')) l.erase(l.size() - 1);
    if (l.empty()) continue;
    std::vector<std::wstring> f = Split(l, L'\t');
    if (f[0] == L"phone" && f.size() >= 2) st.phone = f[1];
    else if (f[0] == L"vol" && f.size() >= 6) {
      Vol v;
      v.name = f[1];
      v.total = _wcstoui64(f[2].c_str(), NULL, 10);
      v.free = _wcstoui64(f[3].c_str(), NULL, 10);
      v.removable = (f[4] == L"1");
      v.unc = f[5];
      if (v.free > v.total) v.free = v.total;          // bad data must never show more free space than the disk has
      if (!v.name.empty() && v.name.size() < 200) st.vols.push_back(v);
    }
  }
}

static State g_state;
static DWORD g_stateTick = 0;
static bool g_stateLoaded = false;
static PIDLIST_ABSOLUTE g_folderPidl = NULL;  // the phone folder's own id, so Explorer can be told when its numbers change

static bool SameVols(const State& a, const State& b) {
  if (a.vols.size() != b.vols.size()) return false;
  for (size_t i = 0; i < a.vols.size(); i++) {
    const Vol& x = a.vols[i]; const Vol& y = b.vols[i];
    if (x.name != y.name || x.total != y.total || x.free != y.free || x.removable != y.removable || x.unc != y.unc) return false;
  }
  return true;
}

static void GetState(State& out) {            // the file is re-read at most once a second
  bool changed = false;
  PIDLIST_ABSOLUTE folder = NULL;
  EnterCriticalSection(&g_cs);
  DWORD now = GetTickCount();
  if (!g_stateLoaded || now - g_stateTick > 2000) {  // re-read phone-state.txt every 2 seconds
    std::wstring text;
    State fresh;
    // keep the last good state if the file is briefly unreadable (the app may be rewriting it)
    if (ReadFileUtf8(ModuleDir() + L"\\phone-state.txt", text)) {
      ParseState(text, fresh);
      changed = g_stateLoaded && !SameVols(g_state, fresh);
      g_state = fresh;
    }
    g_stateTick = now; g_stateLoaded = true;
  }
  out = g_state;
  if (changed && g_folderPidl) folder = ILClone(g_folderPidl);
  LeaveCriticalSection(&g_cs);
  // Explorer caches the numbers it drew, so without this the bar and "free of" text stay on the old values.
  // Notify only when the real numbers changed, so the view does not flicker on every poll.
  if (folder) {
    Log(L"State changed, refreshing phone folder view");
    SHChangeNotify(SHCNE_UPDATEDIR, SHCNF_IDLIST | SHCNF_FLUSH, folder, NULL);
    ILFree(folder);
  }
}

static bool FindVol(const std::wstring& name, Vol& out) {
  State s; GetState(s);
  for (size_t i = 0; i < s.vols.size(); i++) if (_wcsicmp(s.vols[i].name.c_str(), name.c_str()) == 0) { out = s.vols[i]; return true; }
  return false;
}

// ---------------------------------------------------------------------------------------------------------------- pidls
// One item id per storage: { cb, signature, NUL-terminated name }
#pragma pack(push, 1)
struct WRID { USHORT cb; USHORT sig; WCHAR name[1]; };
#pragma pack(pop)
static const USHORT WR_SIG = 0x5257;

static LPITEMIDLIST MakePidl(const std::wstring& name) {
  size_t n = name.size() + 1;
  size_t cb = 4 + n * 2;
  BYTE* mem = (BYTE*)CoTaskMemAlloc(cb + 2);
  if (!mem) return NULL;
  WRID* id = (WRID*)mem;
  id->cb = (USHORT)cb; id->sig = WR_SIG;
  memcpy(id->name, name.c_str(), n * 2);
  *(USHORT*)(mem + cb) = 0;
  return (LPITEMIDLIST)mem;
}
static bool PidlName(LPCITEMIDLIST pidl, std::wstring& out) {
  if (!pidl || pidl->mkid.cb < 6) return false;
  const WRID* id = (const WRID*)pidl;
  if (id->sig != WR_SIG) return false;
  size_t chars = (size_t)(id->cb - 4) / 2;
  out.assign(id->name, wcsnlen(id->name, chars));
  return true;
}

// ---------------------------------------------------------------------------------------------------------------- helpers
static std::wstring FmtSize(ULONGLONG b) { wchar_t t[64]; StrFormatByteSizeW((LONGLONG)b, t, 64); return t; }
static HRESULT SetBstr(VARIANT* pv, const std::wstring& s) { pv->vt = VT_BSTR; pv->bstrVal = SysAllocString(s.c_str()); return pv->bstrVal ? S_OK : E_OUTOFMEMORY; }
static HRESULT ToStrRet(const wchar_t* s, STRRET* psr) {         // text -> STRRET (allocated with CoTaskMemAlloc, the shell frees it)
  if (!psr) return E_POINTER;
  psr->uType = STRRET_WSTR;
  return SHStrDupW(s, &psr->pOleStr);
}
// System.PercentFull is a whole percentage here: Windows' own drives return 99 for a 99%-full disk (verified with
// FolderItem.ExtendedProperty), and Explorer uses that same 0..100 value for the capacity bar. Sending 0..10000 makes
// every storage look completely full because the value is clamped.
static UINT PercentFull(const Vol& v) {
  if (!v.total) return 0;
  ULONGLONG free = v.free > v.total ? v.total : v.free;
  ULONGLONG used = v.total - free;
  ULONGLONG pct = (used * 100 + v.total / 2) / v.total;   // rounded to nearest percent
  return (UINT)(pct > 100 ? 100 : pct);
}

// The line under the name (like Windows' own drives): "40.2 GB free of 119 GB". Shown through System.ItemTypeText, a plain text
// property Explorer always draws; System.Computer.DecoratedFreeSpace needs a special numeric pair that Explorer silently drops here.
static std::wstring FreeText(const Vol& v) {
  if (!v.total) return v.removable ? L"Removable Disk" : L"Local Disk";
  return FmtSize(v.free) + L" free of " + FmtSize(v.total);
}

// The phone item in This PC represents every storage together, just like the WebDAV drive itself. Explorer asks the
// namespace extension for these numbers (not the WebDAV PROPFIND), so the root item needs its own aggregated Vol.
static Vol RootVol() {
  State s; GetState(s);
  Vol v;
  v.name = s.phone.empty() ? L"Phone" : s.phone;
  for (size_t i = 0; i < s.vols.size(); i++) {
    v.total += s.vols[i].total;
    v.free += s.vols[i].free > s.vols[i].total ? s.vols[i].total : s.vols[i].free;
  }
  if (v.free > v.total) v.free = v.total;
  return v;
}

static bool IsRootPidl(PCUITEMID_CHILD pidl) { return !pidl || pidl->mkid.cb == 0; }

// True only if the phone's WebDAV folder answers right now. When it doesn't (phone unplugged, app closed), Explorer falls
// back to Documents, so we check first and tell the user instead.
static bool StorageReachable(const std::wstring& unc) {
  DWORD a = GetFileAttributesW(unc.c_str());
  return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY) != 0;
}
static void ShowNotConnected(HWND owner, const std::wstring& name) {
  std::wstring msg = name + L" is not reachable right now.\r\n\r\n"
                     L"Check that the phone is connected and the Windows app is running, then try again.";
  MessageBoxW(owner, msg.c_str(), L"Phone", MB_OK | MB_ICONWARNING | MB_SETFOREGROUND);
}

// ---------------------------------------------------------------------------------------------------------------- property store
// Explorer's tile/capacity renderer reads the Windows property system, not just the legacy IShellFolder2 columns.
// A shell item made from a namespace-extension PIDL asks its folder for IPropertyStore, so expose the live numbers there too.
static HRESULT SetPropBstr(PROPVARIANT* pv, const std::wstring& s) {
  pv->vt = VT_BSTR;
  pv->bstrVal = SysAllocString(s.c_str());
  return pv->bstrVal ? S_OK : E_OUTOFMEMORY;
}

class CPropStore : public IPropertyStoreCache {   // IPropertyStoreCache already derives from IPropertyStore
  LONG m_ref;
  bool m_root;
  Vol m_v;
public:
  explicit CPropStore(bool root, const Vol& v = Vol()) : m_ref(1), m_root(root), m_v(v) { InterlockedIncrement(&g_objs); }
  ~CPropStore() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IPropertyStore) *ppv = static_cast<IPropertyStore*>(this);
    else if (riid == IID_IPropertyStoreCache) *ppv = static_cast<IPropertyStoreCache*>(this);
    else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }

  STDMETHODIMP GetCount(DWORD* pcProps) {
    if (!pcProps) return E_POINTER;
    *pcProps = 11;
    return S_OK;
  }
  STDMETHODIMP GetAt(DWORD iProp, PROPERTYKEY* pKey) {
    if (!pKey || iProp >= 11) return E_INVALIDARG;
    static const PROPERTYKEY keys[11] = {
      K_NameDisplay, K_ItemType, K_ItemTypeText, K_Comment, K_Capacity,
      K_FreeSpace, K_PercentFull, K_Decorated, K_PerceivedType,
      K_FileSystem, K_TileInfo
    };
    *pKey = keys[iProp];
    return S_OK;
  }
  STDMETHODIMP GetValue(REFPROPERTYKEY key, PROPVARIANT* pv) {
    if (!pv) return E_POINTER;
    PropVariantInit(pv);
    Vol v = m_root ? RootVol() : m_v;
    if (SameKey(key, K_NameDisplay)) return SetPropBstr(pv, v.name);
    if (SameKey(key, K_ItemType)) return SetPropBstr(pv, PROGID);
    if (SameKey(key, K_ItemTypeText) || SameKey(key, K_Comment)) return SetPropBstr(pv, FreeText(v));
    if (SameKey(key, K_Capacity)) { pv->vt = VT_UI8; pv->uhVal.QuadPart = v.total; return S_OK; }
    if (SameKey(key, K_FreeSpace)) { pv->vt = VT_UI8; pv->uhVal.QuadPart = v.free; return S_OK; }
    if (SameKey(key, K_PercentFull)) { pv->vt = VT_UI4; pv->ulVal = PercentFull(v); return S_OK; }
    if (SameKey(key, K_PerceivedType)) { pv->vt = VT_I4; pv->lVal = PERCEIVED_TYPE_FOLDER; return S_OK; }
    if (SameKey(key, K_FileSystem)) return SetPropBstr(pv, L"Phone storage");
    if (SameKey(key, K_TileInfo)) return SetPropBstr(pv, TILE_INFO);
    if (SameKey(key, K_Decorated)) {
      SAFEARRAYBOUND b; b.cElements = 2; b.lLbound = 0;
      SAFEARRAY* sa = SafeArrayCreate(VT_UI8, 1, &b);
      if (!sa) return E_OUTOFMEMORY;
      ULONGLONG* d = NULL;
      if (FAILED(SafeArrayAccessData(sa, (void**)&d)) || !d) { SafeArrayDestroy(sa); return E_FAIL; }
      d[0] = v.free; d[1] = v.total;
      SafeArrayUnaccessData(sa);
      pv->vt = VT_ARRAY | VT_UI8; pv->parray = sa;
      return S_OK;
    }
    return HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
  }
  STDMETHODIMP SetValue(REFPROPERTYKEY, REFPROPVARIANT) { return STG_E_ACCESSDENIED; }
  STDMETHODIMP Commit() { return S_OK; }
  // IPropertyStoreCache: Explorer asks for this first when it renders a tile.
  STDMETHODIMP GetState(REFPROPERTYKEY, PSC_STATE* ps) { if (!ps) return E_POINTER; *ps = PSC_NORMAL; return S_OK; }
  STDMETHODIMP GetValueAndState(REFPROPERTYKEY key, PROPVARIANT* pv, PSC_STATE* ps) {
    HRESULT hr = GetValue(key, pv);
    if (SUCCEEDED(hr) && ps) *ps = PSC_NORMAL;
    return hr;
  }
  STDMETHODIMP SetState(REFPROPERTYKEY, PSC_STATE) { return STG_E_ACCESSDENIED; }
  STDMETHODIMP SetValueAndState(REFPROPERTYKEY, const PROPVARIANT*, PSC_STATE) { return STG_E_ACCESSDENIED; }
};

// Explorer also asks the bound folder for a factory. Returning our own factory means the tile reads our live numbers
// instead of whatever the WebDAV namespace provider cached for the underlying folder.
class CPropStoreFactory : public IPropertyStoreFactory {
  LONG m_ref; bool m_root; Vol m_v;
public:
  CPropStoreFactory(bool root, const Vol& v) : m_ref(1), m_root(root), m_v(v) { InterlockedIncrement(&g_objs); }
  ~CPropStoreFactory() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IPropertyStoreFactory) *ppv = static_cast<IPropertyStoreFactory*>(this);
    else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }
  STDMETHODIMP GetPropertyStore(GETPROPERTYSTOREFLAGS, IUnknown*, REFIID riid, void** ppv) {
    CPropStore* p = new CPropStore(m_root, m_v);
    HRESULT hr = p->QueryInterface(riid, ppv);
    p->Release(); return hr;
  }
  STDMETHODIMP GetPropertyStoreForKeys(const PROPERTYKEY*, UINT, GETPROPERTYSTOREFLAGS, REFIID riid, void** ppv) {
    return GetPropertyStore(GPS_DEFAULT, NULL, riid, ppv);
  }
};

// ---------------------------------------------------------------------------------------------------------------- icons
class CExtractIcon : public IExtractIconW, public IExtractIconA {
  LONG m_ref; bool m_removable;
  void Where(wchar_t* file, UINT cch, int* idx) {
    SHSTOCKICONINFO sii; ZeroMemory(&sii, sizeof(sii)); sii.cbSize = sizeof(sii);   // Windows' own drive icon (the grey drive, like Local Disk)
    if (SUCCEEDED(SHGetStockIconInfo(SIID_DRIVEFIXED, SHGSI_ICONLOCATION, &sii)) && sii.szPath[0]) {
      wcsncpy_s(file, cch, sii.szPath, _TRUNCATE); *idx = sii.iIcon;
    } else {
      std::wstring p = ModuleDir() + L"\\phonedev.ico";
      wcsncpy_s(file, cch, p.c_str(), _TRUNCATE); *idx = 0;
    }
  }
public:
  explicit CExtractIcon(bool removable) : m_ref(1), m_removable(removable) { InterlockedIncrement(&g_objs); }
  ~CExtractIcon() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IExtractIconW) *ppv = static_cast<IExtractIconW*>(this);
    else if (riid == IID_IExtractIconA) *ppv = static_cast<IExtractIconA*>(this);
    else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }
  // IExtractIconW
  STDMETHODIMP GetIconLocation(UINT, PWSTR pszIconFile, UINT cchMax, int* piIndex, UINT* pwFlags) {
    Where(pszIconFile, cchMax, piIndex); *pwFlags = 0; return S_OK;
  }
  STDMETHODIMP Extract(PCWSTR, UINT, HICON*, HICON*, UINT) { return S_FALSE; }
  // IExtractIconA
  STDMETHODIMP GetIconLocation(UINT, PSTR pszIconFile, UINT cchMax, int* piIndex, UINT* pwFlags) {
    wchar_t w[MAX_PATH]; Where(w, MAX_PATH, piIndex);
    WideCharToMultiByte(CP_ACP, 0, w, -1, pszIconFile, (int)cchMax, NULL, NULL);
    *pwFlags = 0; return S_OK;
  }
  STDMETHODIMP Extract(PCSTR, UINT, HICON*, HICON*, UINT) { return S_FALSE; }
};

// ---------------------------------------------------------------------------------------------------------------- enumerator
class CEnum : public IEnumIDList {
  LONG m_ref; std::vector<std::wstring> m_names; size_t m_pos;
public:
  CEnum(const std::vector<std::wstring>& names, size_t pos) : m_ref(1), m_names(names), m_pos(pos) { InterlockedIncrement(&g_objs); }
  ~CEnum() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IEnumIDList) *ppv = static_cast<IEnumIDList*>(this); else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }
  STDMETHODIMP Next(ULONG celt, PITEMID_CHILD* rgelt, ULONG* pceltFetched) {
    ULONG got = 0;
    while (got < celt && m_pos < m_names.size()) {
      LPITEMIDLIST p = MakePidl(m_names[m_pos]);
      if (!p) break;
      rgelt[got++] = p; m_pos++;
    }
    if (pceltFetched) *pceltFetched = got;
    return got == celt ? S_OK : S_FALSE;
  }
  STDMETHODIMP Skip(ULONG celt) { m_pos += celt; if (m_pos > m_names.size()) { m_pos = m_names.size(); return S_FALSE; } return S_OK; }
  STDMETHODIMP Reset() { m_pos = 0; return S_OK; }
  STDMETHODIMP Clone(IEnumIDList** ppenum) { if (!ppenum) return E_POINTER; *ppenum = new CEnum(m_names, m_pos); return S_OK; }
};

// ---------------------------------------------------------------------------------------------------------------- view callback (opens the folder in Tiles view)
class CViewCB : public IShellFolderViewCB {
  LONG m_ref;
public:
  CViewCB() : m_ref(1) { InterlockedIncrement(&g_objs); }
  ~CViewCB() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IShellFolderViewCB) *ppv = static_cast<IShellFolderViewCB*>(this); else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }
  STDMETHODIMP MessageSFVCB(UINT uMsg, WPARAM, LPARAM lParam) {
    if (uMsg == SFVM_DEFVIEWMODE && lParam) { *(FOLDERVIEWMODE*)lParam = FVM_TILE; return S_OK; }
    return E_NOTIMPL;
  }
};

// ---------------------------------------------------------------------------------------------------------------- "Open" command
// Double-click / Enter on a storage opens the phone's real files in a File Explorer window (Windows reads the WebDAV folder itself).
class CContextMenu : public IContextMenu {
  LONG m_ref; std::wstring m_unc;
public:
  explicit CContextMenu(const std::wstring& unc) : m_ref(1), m_unc(unc) { InterlockedIncrement(&g_objs); }
  ~CContextMenu() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IContextMenu) *ppv = static_cast<IContextMenu*>(this); else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }
  STDMETHODIMP QueryContextMenu(HMENU hmenu, UINT indexMenu, UINT idCmdFirst, UINT idCmdLast, UINT) {
    if (!hmenu || idCmdFirst > idCmdLast) return E_INVALIDARG;
    MENUITEMINFOW mii; ZeroMemory(&mii, sizeof(mii));
    mii.cbSize = sizeof(mii);
    mii.fMask = MIIM_ID | MIIM_STRING | MIIM_STATE;
    mii.wID = idCmdFirst;
    mii.dwTypeData = (LPWSTR)L"Open";
    mii.fState = MFS_ENABLED | MFS_DEFAULT;
    if (!InsertMenuItemW(hmenu, indexMenu, TRUE, &mii)) return HRESULT_FROM_WIN32(GetLastError());
    return MAKE_HRESULT(SEVERITY_SUCCESS, 0, 1);
  }
  STDMETHODIMP InvokeCommand(CMINVOKECOMMANDINFO* pici) {
    if (!pici) return E_INVALIDARG;
    bool ok;
    LPCSTR verbA = pici->lpVerb;
    LPCWSTR verbW = NULL;
    if (pici->cbSize >= sizeof(CMINVOKECOMMANDINFOEX) && (pici->fMask & CMIC_MASK_UNICODE)) verbW = ((const CMINVOKECOMMANDINFOEX*)pici)->lpVerbW;
    if (verbW && !IS_INTRESOURCE(verbW)) ok = (lstrcmpiW(verbW, L"open") == 0);
    else if (!IS_INTRESOURCE(verbA)) ok = (lstrcmpiA(verbA, "open") == 0);
    else ok = (LOWORD((UINT_PTR)verbA) == 0);
    if (!ok) return E_INVALIDARG;
    if (!StorageReachable(m_unc)) {
      Log(L"Open '%s' -> not reachable, showing message", m_unc.c_str());
      ShowNotConnected(pici->hwnd, L"This storage");
      return S_OK;                                   // handled: the message is the answer, no second error box
    }
    std::wstring args = L"\"" + m_unc + L"\"";
    HINSTANCE r = ShellExecuteW(pici->hwnd, L"open", L"explorer.exe", args.c_str(), NULL, SW_SHOWNORMAL);
    Log(L"Open '%s' -> ShellExecute %lld", m_unc.c_str(), (long long)(INT_PTR)r);
    return ((INT_PTR)r > 32) ? S_OK : E_FAIL;
  }
  STDMETHODIMP GetCommandString(UINT_PTR idCmd, UINT uType, UINT*, CHAR* pszName, UINT cchMax) {
    if (idCmd != 0) return E_INVALIDARG;
    switch (uType) {
      case GCS_VERBW: wcsncpy_s((wchar_t*)pszName, cchMax, L"open", _TRUNCATE); return S_OK;
      case GCS_VERBA: strncpy_s(pszName, cchMax, "open", _TRUNCATE); return S_OK;
      case GCS_HELPTEXTW: wcsncpy_s((wchar_t*)pszName, cchMax, L"Open this storage", _TRUNCATE); return S_OK;
      case GCS_HELPTEXTA: strncpy_s(pszName, cchMax, "Open this storage", _TRUNCATE); return S_OK;
    }
    return E_NOTIMPL;
  }
};

// ---------------------------------------------------------------------------------------------------------------- the folder
class CPhoneFolder : public IShellFolder2, public IPersistFolder2, public IPropertyStore {
  LONG m_ref; LPITEMIDLIST m_pidl;
public:
  CPhoneFolder() : m_ref(1), m_pidl(NULL) { InterlockedIncrement(&g_objs); }
  ~CPhoneFolder() { if (m_pidl) ILFree(m_pidl); InterlockedDecrement(&g_objs); }

  // IUnknown
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IShellFolder || riid == IID_IShellFolder2) *ppv = static_cast<IShellFolder2*>(this);
    else if (riid == IID_IPersist || riid == IID_IPersistFolder || riid == IID_IPersistFolder2) *ppv = static_cast<IPersistFolder2*>(this);
    else if (riid == IID_IPropertyStore) *ppv = static_cast<IPropertyStore*>(this);   // the phone item itself
    else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }

  // IPersist / IPersistFolder / IPersistFolder2
  STDMETHODIMP GetClassID(CLSID* p) { if (!p) return E_POINTER; *p = CLSID_WrPhone; return S_OK; }
  STDMETHODIMP Initialize(PCIDLIST_ABSOLUTE pidl) {
    if (m_pidl) { ILFree(m_pidl); m_pidl = NULL; }
    if (pidl) { m_pidl = ILClone(pidl); if (!m_pidl) return E_OUTOFMEMORY; }
    EnterCriticalSection(&g_cs);
    if (g_folderPidl) { ILFree(g_folderPidl); g_folderPidl = NULL; }
    if (pidl) g_folderPidl = ILClone(pidl);
    LeaveCriticalSection(&g_cs);
    return S_OK;
  }
  STDMETHODIMP GetCurFolder(PIDLIST_ABSOLUTE* ppidl) {
    if (!ppidl) return E_POINTER;
    *ppidl = m_pidl ? ILClone(m_pidl) : NULL;
    return *ppidl ? S_OK : S_FALSE;
  }

  // IPropertyStore (the phone folder itself in This PC)
  STDMETHODIMP GetCount(DWORD* pcProps) { CPropStore p(true); return p.GetCount(pcProps); }
  STDMETHODIMP GetAt(DWORD iProp, PROPERTYKEY* pKey) { CPropStore p(true); return p.GetAt(iProp, pKey); }
  STDMETHODIMP GetValue(REFPROPERTYKEY key, PROPVARIANT* pv) { CPropStore p(true); return p.GetValue(key, pv); }
  STDMETHODIMP SetValue(REFPROPERTYKEY key, REFPROPVARIANT pv) { CPropStore p(true); return p.SetValue(key, pv); }
  STDMETHODIMP Commit() { CPropStore p(true); return p.Commit(); }

  // IShellFolder
  STDMETHODIMP ParseDisplayName(HWND, IBindCtx*, PWSTR pszName, ULONG* pchEaten, PIDLIST_RELATIVE* ppidl, ULONG* pdwAttributes) {
    if (!pszName || !ppidl) return E_INVALIDARG;
    *ppidl = NULL;
    std::wstring n = pszName;
    size_t cut = n.find(L'\\');
    if (cut != std::wstring::npos) n = n.substr(0, cut);
    Vol v;
    if (!FindVol(n, v)) return HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND);
    *ppidl = (PIDLIST_RELATIVE)MakePidl(v.name);
    if (!*ppidl) return E_OUTOFMEMORY;
    if (pchEaten) *pchEaten = (ULONG)n.size();
    if (pdwAttributes) *pdwAttributes &= (SFGAO_FOLDER | SFGAO_BROWSABLE | SFGAO_HASSUBFOLDER);
    return S_OK;
  }
  STDMETHODIMP EnumObjects(HWND, SHCONTF grfFlags, IEnumIDList** ppenum) {
    if (!ppenum) return E_POINTER;
    std::vector<std::wstring> names;
    if (grfFlags & SHCONTF_FOLDERS) {
      State s; GetState(s);
      for (size_t i = 0; i < s.vols.size(); i++) names.push_back(s.vols[i].name);
    }
    Log(L"EnumObjects flags=0x%x -> %u items", (unsigned)grfFlags, (unsigned)names.size());
    *ppenum = new CEnum(names, 0);
    return S_OK;
  }
  STDMETHODIMP BindToObject(PCUIDLIST_RELATIVE pidl, IBindCtx* pbc, REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    std::wstring n; Vol v;
    if (!PidlName(pidl, n) || !FindVol(n, v)) { Log(L"BindToObject: unknown item"); return HRESULT_FROM_WIN32(ERROR_PATH_NOT_FOUND); }
    // Tile/property rendering binds the child PIDL before opening it. Answer those interfaces here so Explorer uses
    // the numbers from phone-state.txt instead of the WebDAV folder's cached (often 100%-full) property store.
    if (riid == IID_IPropertyStore || riid == IID_IPropertyStoreCache || riid == IID_IPropertyStoreFactory) {
      if (riid == IID_IPropertyStoreFactory) {
        CPropStoreFactory* f = new CPropStoreFactory(false, v);
        HRESULT hr = f->QueryInterface(riid, ppv);
        f->Release();
        return hr;
      }
      CPropStore* p = new CPropStore(false, v);
      HRESULT hr = p->QueryInterface(riid, ppv);
      p->Release();
      return hr;
    }
    if (!StorageReachable(v.unc)) {
      Log(L"BindToObject '%s' -> not reachable, showing message", v.name.c_str());
      ShowNotConnected(NULL, v.name);
      return HRESULT_FROM_WIN32(ERROR_CANCELLED);    // user-level stop: Explorer stays where it is
    }
    // hand the caller the real folder
    LPITEMIDLIST target = NULL;
    HRESULT hr = SHParseDisplayName(v.unc.c_str(), NULL, &target, 0, NULL);
    if (FAILED(hr) || !target) { Log(L"BindToObject: cannot parse '%s' (0x%08x)", v.unc.c_str(), (unsigned)hr); return FAILED(hr) ? hr : E_FAIL; }
    hr = SHBindToObject(NULL, target, pbc, riid, ppv);
    Log(L"BindToObject '%s' direct -> 0x%08x", v.name.c_str(), (unsigned)hr);
    CoTaskMemFree(target);
    return hr;
  }
  STDMETHODIMP BindToStorage(PCUIDLIST_RELATIVE, IBindCtx*, REFIID, void**) { return E_NOTIMPL; }
  STDMETHODIMP CompareIDs(LPARAM, PCUIDLIST_RELATIVE pidl1, PCUIDLIST_RELATIVE pidl2) {
    std::wstring a, b;
    if (!PidlName(pidl1, a) || !PidlName(pidl2, b)) return E_INVALIDARG;
    int c = _wcsicmp(a.c_str(), b.c_str());
    return MAKE_HRESULT(SEVERITY_SUCCESS, 0, (USHORT)(c < 0 ? -1 : (c > 0 ? 1 : 0)));
  }
  STDMETHODIMP CreateViewObject(HWND, REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IShellView) {
      CViewCB* cb = new CViewCB();
      SFV_CREATE sfv; ZeroMemory(&sfv, sizeof(sfv));
      sfv.cbSize = sizeof(sfv); sfv.pshf = static_cast<IShellFolder*>(static_cast<IShellFolder2*>(this)); sfv.psvOuter = NULL; sfv.psfvcb = cb;
      IShellView* psv = NULL;
      HRESULT hr = SHCreateShellFolderView(&sfv, &psv);
      cb->Release();
      if (SUCCEEDED(hr) && psv) { hr = psv->QueryInterface(riid, ppv); psv->Release(); }
      Log(L"CreateViewObject(IShellView) -> 0x%08x", (unsigned)hr);
      return hr;
    }
    return E_NOINTERFACE;
  }
  STDMETHODIMP GetAttributesOf(UINT cidl, PCUITEMID_CHILD_ARRAY, SFGAOF* rgfInOut) {
    if (!rgfInOut) return E_POINTER;
    // Both the phone and every storage are folders. Reporting no attributes for the storages makes Explorer treat them as
    // ordinary items, which is why the tile/capability template (and its capacity bar) can be skipped.
    SFGAOF a = SFGAO_FOLDER | SFGAO_BROWSABLE | SFGAO_HASSUBFOLDER;
    *rgfInOut &= a;
    return S_OK;
  }
  STDMETHODIMP GetUIObjectOf(HWND, UINT cidl, PCUITEMID_CHILD_ARRAY apidl, REFIID riid, UINT*, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (DiagOk()) Log(L"GetUIObjectOf cidl=%u riid=%s", cidl, GuidStr(riid).c_str());
    if (riid == IID_IPropertyStore) {
      if (cidl == 0) { CPropStore* p = new CPropStore(true); HRESULT hr = p->QueryInterface(riid, ppv); p->Release(); return hr; }
      if (cidl == 1) {
        std::wstring pn; Vol pv;
        if (PidlName(apidl[0], pn) && FindVol(pn, pv)) { CPropStore* p = new CPropStore(false, pv); HRESULT hr = p->QueryInterface(riid, ppv); p->Release(); return hr; }
      }
      return E_NOINTERFACE;
    }
    if (riid == IID_IDataObject) return SHCreateDataObject(m_pidl, cidl, apidl, NULL, riid, ppv);
    std::wstring n; Vol v;
    if (cidl == 1 && PidlName(apidl[0], n)) {
      bool removable = FindVol(n, v) ? v.removable : false;
      if (riid == IID_IContextMenu && FindVol(n, v)) {
        CContextMenu* cm = new CContextMenu(v.unc);
        HRESULT hr = cm->QueryInterface(riid, ppv); cm->Release(); return hr;
      }
      if (riid == IID_IExtractIconW || riid == IID_IExtractIconA) {
        CExtractIcon* ei = new CExtractIcon(removable);
        HRESULT hr = ei->QueryInterface(riid, ppv); ei->Release(); return hr;
      }
      if (riid == IID_IQueryAssociations) {
        ASSOCIATIONELEMENT el; ZeroMemory(&el, sizeof(el));
        el.ac = ASSOCCLASS_PROGID_STR; el.hkClass = NULL; el.pszClass = PROGID;
        return AssocCreateForClasses(&el, 1, riid, ppv);
      }
    }
    return E_NOINTERFACE;
  }
  STDMETHODIMP GetDisplayNameOf(PCUITEMID_CHILD pidl, SHGDNF, STRRET* pName) {
    std::wstring n;
    if (!pName || !PidlName(pidl, n)) return E_INVALIDARG;
    return ToStrRet(n.c_str(), pName);
  }
  STDMETHODIMP SetNameOf(HWND, PCUITEMID_CHILD, PCWSTR, SHGDNF, PITEMID_CHILD*) { return E_NOTIMPL; }

  // IShellFolder2
  STDMETHODIMP GetDefaultSearchGUID(GUID*) { return E_NOTIMPL; }
  STDMETHODIMP EnumSearches(IEnumExtraSearch**) { return E_NOTIMPL; }
  STDMETHODIMP GetDefaultColumn(DWORD, ULONG* pSort, ULONG* pDisplay) { if (pSort) *pSort = 0; if (pDisplay) *pDisplay = 0; return S_OK; }
  STDMETHODIMP GetDefaultColumnState(UINT iColumn, SHCOLSTATEF* pcsFlags) {
    if (iColumn > 5 || !pcsFlags) return E_INVALIDARG;
    if (iColumn <= 3) *pcsFlags = (iColumn >= 2 ? SHCOLSTATE_TYPE_INT : SHCOLSTATE_TYPE_STR) | SHCOLSTATE_ONBYDEFAULT;
    else *pcsFlags = (iColumn == 4 ? SHCOLSTATE_TYPE_INT : SHCOLSTATE_TYPE_STR) | SHCOLSTATE_SECONDARYUI;   // used for the tile lines
    return S_OK;
  }
  STDMETHODIMP GetDetailsEx(PCUITEMID_CHILD pidl, const SHCOLUMNID* pscid, VARIANT* pv) {
    if (!pscid || !pv) return E_INVALIDARG;
    VariantInit(pv);
    if (DiagOk()) Log(L"GetDetailsEx %s,%lu", GuidStr(pscid->fmtid).c_str(), (unsigned long)pscid->pid);
    std::wstring n; Vol v;
    bool root = IsRootPidl(pidl);
    if (root) v = RootVol();
    else if (!PidlName(pidl, n) || !FindVol(n, v)) return E_FAIL;
    if (SameKey(*pscid, K_NameDisplay)) return SetBstr(pv, v.name);
    if (SameKey(*pscid, K_ItemType)) return SetBstr(pv, PROGID);
    if (SameKey(*pscid, K_ItemTypeText)) return SetBstr(pv, FreeText(v));
    if (SameKey(*pscid, K_Comment)) { std::wstring t = FreeText(v); Log(L"Comment '%s' -> %s", v.name.c_str(), t.c_str()); return SetBstr(pv, t); }
    if (SameKey(*pscid, K_Capacity)) { pv->vt = VT_UI8; pv->ullVal = v.total; return S_OK; }
    if (SameKey(*pscid, K_FreeSpace)) { pv->vt = VT_UI8; pv->ullVal = v.free; return S_OK; }
    if (SameKey(*pscid, K_PercentFull)) { Log(L"PercentFull '%s' total=%I64u free=%I64u -> %u%%", v.name.c_str(), v.total, v.free, PercentFull(v)); pv->vt = VT_UI4; pv->ulVal = PercentFull(v); return S_OK; }
    if (SameKey(*pscid, K_PerceivedType)) { pv->vt = VT_I4; pv->lVal = PERCEIVED_TYPE_FOLDER; return S_OK; }
    if (SameKey(*pscid, K_FileSystem)) return SetBstr(pv, L"Phone storage");
    if (SameKey(*pscid, K_TileInfo)) { Log(L"TileInfo '%s' -> drive template", v.name.c_str()); return SetBstr(pv, TILE_INFO); }
    if (SameKey(*pscid, K_Decorated)) {                       // (logged once per ask)
      Log(L"Decorated '%s'", v.name.c_str());
      // "x GB free of y GB": the shell formats the pair {free, total}
      SAFEARRAYBOUND b; b.cElements = 2; b.lLbound = 0;
      SAFEARRAY* sa = SafeArrayCreate(VT_UI8, 1, &b);
      if (!sa) return E_OUTOFMEMORY;
      ULONGLONG* d = NULL;
      if (FAILED(SafeArrayAccessData(sa, (void**)&d)) || !d) { SafeArrayDestroy(sa); return E_FAIL; }
      d[0] = v.free; d[1] = v.total;
      SafeArrayUnaccessData(sa);
      pv->vt = VT_ARRAY | VT_UI8; pv->parray = sa;
      return S_OK;
    }
    return HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
  }
  STDMETHODIMP GetDetailsOf(PCUITEMID_CHILD pidl, UINT iColumn, SHELLDETAILS* psd) {
    if (!psd) return E_INVALIDARG;
    if (DiagOk()) Log(L"GetDetailsOf col=%u item=%d", iColumn, pidl ? 1 : 0);
    ZeroMemory(psd, sizeof(*psd));
    if (iColumn > 5) return E_INVALIDARG;
    psd->fmt = (iColumn >= 2 && iColumn <= 4) ? LVCFMT_RIGHT : LVCFMT_LEFT;
    psd->cxChar = 20;
    if (!pidl) {
      static const wchar_t* const heads[6] = { L"Name", L"Type", L"Total size", L"Free space", L"% full", L"Free of total" };
      return ToStrRet(heads[iColumn], &psd->str);
    }
    std::wstring n; Vol v;
    if (!PidlName(pidl, n) || !FindVol(n, v)) return E_FAIL;
    std::wstring s;
    if (iColumn == 0) s = v.name;
    else if (iColumn == 1) s = FreeText(v);
    else if (iColumn == 2) s = FmtSize(v.total);
    else if (iColumn == 3) s = FmtSize(v.free);
    else if (iColumn == 4) { wchar_t t[16]; _snwprintf(t, 15, L"%u%%", PercentFull(v)); t[15] = 0; s = t; }
    else s = FmtSize(v.free) + L" free of " + FmtSize(v.total);
    return ToStrRet(s.c_str(), &psd->str);
  }
  STDMETHODIMP MapColumnToSCID(UINT iColumn, SHCOLUMNID* pscid) {
    if (!pscid) return E_POINTER;
    switch (iColumn) {
      case 0: *pscid = K_NameDisplay; return S_OK;
      case 1: *pscid = K_ItemTypeText; return S_OK;
      case 2: *pscid = K_Capacity; return S_OK;
      case 3: *pscid = K_FreeSpace; return S_OK;
      case 4: *pscid = K_PercentFull; return S_OK;
      case 5: *pscid = K_Decorated; return S_OK;
    }
    return E_INVALIDARG;
  }
};

// ---------------------------------------------------------------------------------------------------------------- class factory + COM entry points
class CFactory : public IClassFactory {
  LONG m_ref;
public:
  CFactory() : m_ref(1) { InterlockedIncrement(&g_objs); }
  ~CFactory() { InterlockedDecrement(&g_objs); }
  STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (riid == IID_IUnknown || riid == IID_IClassFactory) *ppv = static_cast<IClassFactory*>(this); else return E_NOINTERFACE;
    AddRef(); return S_OK;
  }
  STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&m_ref); }
  STDMETHODIMP_(ULONG) Release() { LONG r = InterlockedDecrement(&m_ref); if (!r) delete this; return (ULONG)r; }
  STDMETHODIMP CreateInstance(IUnknown* outer, REFIID riid, void** ppv) {
    if (!ppv) return E_POINTER;
    *ppv = NULL;
    if (outer) return CLASS_E_NOAGGREGATION;
    CPhoneFolder* f = new CPhoneFolder();
    HRESULT hr = f->QueryInterface(riid, ppv);
    f->Release();
    Log(L"CreateInstance -> 0x%08x", (unsigned)hr);
    return hr;
  }
  STDMETHODIMP LockServer(BOOL lock) { if (lock) InterlockedIncrement(&g_locks); else InterlockedDecrement(&g_locks); return S_OK; }
};

BOOL WINAPI DllMain(HINSTANCE h, DWORD reason, LPVOID) {
  if (reason == DLL_PROCESS_ATTACH) { g_hMod = h; DisableThreadLibraryCalls(h); InitializeCriticalSection(&g_cs); }
  return TRUE;
}
STDAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID* ppv) {
  if (!ppv) return E_POINTER;
  *ppv = NULL;
  if (!IsEqualCLSID(rclsid, CLSID_WrPhone)) return CLASS_E_CLASSNOTAVAILABLE;
  CFactory* f = new CFactory();
  HRESULT hr = f->QueryInterface(riid, ppv);
  f->Release();
  return hr;
}
STDAPI DllCanUnloadNow() { return (g_objs == 0 && g_locks == 0) ? S_OK : S_FALSE; }

// ---------------------------------------------------------------------------------------------------------------- registration (current user only: no administrator rights needed)
static LONG SetStr(const std::wstring& sub, const wchar_t* name, const std::wstring& val) {
  HKEY k;
  LONG r = RegCreateKeyExW(HKEY_CURRENT_USER, sub.c_str(), 0, NULL, 0, KEY_SET_VALUE, NULL, &k, NULL);
  if (r != ERROR_SUCCESS) return r;
  r = RegSetValueExW(k, name, 0, REG_SZ, (const BYTE*)val.c_str(), (DWORD)((val.size() + 1) * sizeof(wchar_t)));
  RegCloseKey(k);
  return r;
}
static LONG SetDw(const std::wstring& sub, const wchar_t* name, DWORD val) {
  HKEY k;
  LONG r = RegCreateKeyExW(HKEY_CURRENT_USER, sub.c_str(), 0, NULL, 0, KEY_SET_VALUE, NULL, &k, NULL);
  if (r != ERROR_SUCCESS) return r;
  r = RegSetValueExW(k, name, 0, REG_DWORD, (const BYTE*)&val, sizeof(val));
  RegCloseKey(k);
  return r;
}
// The root item in This PC is identified by the CLSID, while the storages inside it carry the ProgID. Both need the
// same property lists: without the CLSID copy, the phone item has no Percent Full / free-space values at all.
static LONG SetCapacityLists(const std::wstring& sub) {
  // Mirror HKCR\Drive so Explorer renders storage folders exactly like real drives. The WebDAV server supplies the
  // quota properties that back System.PercentFull and System.Computer.DecoratedFreeSpace.
  LONG r = SetStr(sub, L"TileInfo", TILE_INFO);
  if (r == ERROR_SUCCESS) r = SetStr(sub, L"PreviewDetails", L"prop:*System.PercentFull;System.FreeSpace;System.Capacity;System.Volume.FileSystem");
  if (r == ERROR_SUCCESS) r = SetStr(sub, L"FullDetails", L"prop:System.ItemNameDisplay;*System.PercentFull;System.Comment");
  if (r == ERROR_SUCCESS) r = SetStr(sub, L"InfoTip", L"prop:System.FreeSpace;System.Capacity");
  return r;
}

STDAPI DllRegisterServer() {
  std::wstring dll = ModulePath(), dir = ModuleDir();
  if (dll.empty()) return E_FAIL;
  std::wstring base = std::wstring(L"Software\\Classes\\CLSID\\") + CLSID_STR;
  LONG r = SetStr(base, NULL, L"Phone");
  if (r == ERROR_SUCCESS) r = SetStr(base + L"\\InprocServer32", NULL, dll);
  if (r == ERROR_SUCCESS) r = SetStr(base + L"\\InprocServer32", L"ThreadingModel", L"Both");
  if (r == ERROR_SUCCESS) r = SetStr(base + L"\\DefaultIcon", NULL, dir + L"\\phonedev.ico");
  if (r == ERROR_SUCCESS) r = SetDw(base + L"\\ShellFolder", L"Attributes", 0x28000000u);   // folder, browsable
  if (r == ERROR_SUCCESS) r = SetDw(base, L"System.IsPinnedToNameSpaceTree", 1);
  if (r == ERROR_SUCCESS) r = SetStr(base, L"ProgID", PROGID);
  std::wstring prog = std::wstring(L"Software\\Classes\\") + PROGID;
  if (r == ERROR_SUCCESS) r = SetStr(prog, NULL, L"Phone storage");
  // the lines under each item's name in Tiles view: "*" = draw System.PercentFull as a capacity bar, then "x GB free of y GB"
  if (r == ERROR_SUCCESS) r = SetCapacityLists(base);
  if (r == ERROR_SUCCESS) r = SetCapacityLists(prog);
  SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, NULL, NULL);
  return r == ERROR_SUCCESS ? S_OK : HRESULT_FROM_WIN32(r);
}
STDAPI DllUnregisterServer() {
  SHDeleteKeyW(HKEY_CURRENT_USER, (std::wstring(L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\MyComputer\\NameSpace\\") + CLSID_STR).c_str());
  SHDeleteKeyW(HKEY_CURRENT_USER, (std::wstring(L"Software\\Classes\\CLSID\\") + CLSID_STR).c_str());
  SHDeleteKeyW(HKEY_CURRENT_USER, (std::wstring(L"Software\\Classes\\") + PROGID).c_str());
  SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, NULL, NULL);
  return S_OK;
}

// rundll32 wrphone.dll,WrNotify  -> asks Explorer to re-read This PC (after the app added/removed the phone's entry)
extern "C" void CALLBACK WrNotify(HWND, HINSTANCE, LPSTR, int) {
  PIDLIST_ABSOLUTE pidl = NULL;
  if (SUCCEEDED(SHGetKnownFolderIDList(FOLDERID_ComputerFolder, 0, NULL, &pidl)) && pidl) {
    SHChangeNotify(SHCNE_UPDATEDIR, SHCNF_IDLIST | SHCNF_FLUSH, pidl, NULL);
    CoTaskMemFree(pidl);
  }
}
