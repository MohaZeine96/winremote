# Windows Remote

## PC app (Electron) — desktop/
    cd desktop
    npm install
    npm start          # run it
    npm run dist       # build an installer into desktop/dist (Windows)
Allow it through Windows Firewall (Private networks) on first launch. The window shows the PC's address and a 6-digit PIN.

## Android app (Java) — android/
Open the android/ folder in Android Studio, let it sync, press Run (or Build > Build APK).
The app finds PCs on your Wi-Fi automatically. Tap one and enter its PIN (remembered per PC). If your router blocks broadcasts, use "Add PC by address".
Screen tab has Low / Medium / High / Ultra quality presets.

## Fast screen view (H.264) — capture/
The Screen tab streams real H.264 video when `desktop/bin/wr-capture.exe` exists; otherwise it falls back to JPEG.
Build it once on Windows: install "Visual Studio Build Tools" (C++ workload), open "x64 Native Tools Command Prompt",
then `cd capture` and run `build.bat`. The exe lands in desktop/bin and is bundled by `npm run dist`.

GPU encoding: tick "Use GPU encoding" in the Windows app (on by default). The helper uses your graphics card's H.264 encoder
(NVIDIA / AMD / Intel) and falls back to the CPU encoder if none works. The helper prints which one it picked ("encoder: ... (GPU)")
in the console when you run `npm start`.

## Stream settings
Screen tab > "Settings" on the phone: format (H.264 / JPEG), preset, resolution, fps, bitrate, JPEG quality and encoder (Auto / GPU / CPU).
They are saved on the phone and applied each time streaming starts.

## Files and clipboard
Phone: More tab > "Browse and transfer files". Browse the PC (Desktop, Documents, Downloads, drives...), tap a file to download it to
Downloads/WinRemote, long-press for Open on PC / Delete (goes to the Recycle Bin), "Upload here" to send phone files to the open folder
(from the start page they land in Downloads\WinRemote on the PC). Clipboard: More tab > Phone -> PC / PC -> Phone.
PC: drop files on the "Files" card (or click it) to send them to the phone; the phone asks whether to save them.
"Allow file access" in the Windows app turns all of this off. Anyone with the PIN can read and write files on the PC while it is on.

## Browsing the phone from the PC
Phone: More tab > turn on "Let the PC browse this phone's files" (Android asks for "All files access" the first time; keep the app open).
PC: Files card > Phone files > Browse. You can open folders, download files (Save dialog), upload by button or drag-and-drop, make folders, delete.
It shows the phone's shared storage only (the internal storage folder). Anyone with the PIN can read and change those files while sharing is on.
Interrupted uploads and downloads (both directions) resume where they stopped.

## Live drive capacity
Windows app: "Storage" card shows free/total space and a usage bar for C:, D:, E: ... (updates every 3 s; bar turns orange at 85% and red at 95%).
Phone: Files > start page lists each drive with its free space and a live usage bar (updates every 5 s).
The Phone files window on the PC shows the phone's free/total storage the same way.

## Phone as a drive in This PC
Phone: More tab > "Let the PC browse this phone's files" (keep the app open).
PC: Files card > "Show phone in This PC" > Add drive. The phone appears in File Explorer under This PC (Network locations) with a drive
letter and a capacity bar; open it, copy, rename, delete and drag files like any drive. "Remove" disconnects it.
It works through Windows' WebDAV client, so the "WebClient" service must be running (it starts on demand on normal Windows 10/11).
Windows limits WebDAV file copies to about 50 MB by default. To lift that (run once as Administrator, then restart the WebClient service):
    reg add HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters /v FileSizeLimitInBytes /t REG_DWORD /d 4294967295 /f
    net stop webclient && net start webclient
The drive is only reachable from this PC (127.0.0.1, secret address) and only works while the phone is connected and sharing.

## Live data activity (phone)
More tab > "Live data activity": latency to the PC, download/upload speed, session totals, the screen stream (picture size, fps, video data rate)
and every file transfer in either direction with progress and speed (including the PC browsing or copying files from the phone).
Screen tab: a small "30 fps . 4.1 Mbps . 18 ms" label shows on the picture (switch it off in Settings > "Show live stats").

## If "Add drive" fails (System error 67 and similar)
Error 67 usually means Windows' WebClient service is stopped. The app now starts it for you (you may see one Windows "allow changes" prompt).
If it still fails: open services.msc, set "WebClient" to Manual, click Start; make sure the phone app shows sharing as ON; turn off any proxy/VPN.
You can also test by hand in a Command Prompt:  net use * "\\127.0.0.1@8770\DavWWWRoot\<secret>"  (the secret is in settings.json in the app's data folder).

## Internal and external storage, with the phone's name
The phone shares every mounted drive: "Internal storage" plus any SD card or USB drive. The PC shows them by name with live capacity
(Phone storage card, Phone files window, and as top-level folders of the This PC drive), all labelled with the phone's own name
(Settings > About phone > Device name). In File Explorer the drive is named after the phone, e.g. "Pixel 7 (Z:)".
Android 10 and older allow reading an SD card but not writing to it; on Android 11+ with "All files access" both work.

## Web browser view
"In web browser" (main window and phone window) opens the phone's storage in your default browser: tiles with free/total space, folders, download, upload, new folder, delete. It is served on this PC only (127.0.0.1) at a secret address.

## Connection fixes
- The phone app now reconnects by itself for about a minute if the connection drops (it no longer closes the screen on the first glitch).
- The Windows app logs unexpected errors to log.txt (in %APPDATA%\windows-remote) instead of crashing, and asks the phone for each folder only once at a time.

## Data cable, exactly like a USB phone (native extension: shellext/)
If `desktop/bin/wrphone.dll` exists, Data cable uses a real Windows shell extension instead of the drive letters below:
This PC gets ONE item with the phone icon and the phone's name. Open it and Internal storage / SD card appear as drives with real
capacity bars and "x GB free of y GB" (the same look as a phone connected by cable). Open a storage and you are in the phone's files.
Build it once (needs "Visual Studio Build Tools" with the C++ workload, the same as capture/build.bat):
    open "x64 Native Tools Command Prompt for VS", then:  cd shellext  &&  build.bat
It writes desktop/bin/wrphone.dll (64-bit). Restart the Windows app, switch Data cable off and on. No administrator rights needed:
the app copies the DLL to %APPDATA%\windows-remote\shellext, registers it for your user only, and writes phone-state.txt next to it every 3 s.
If the extension cannot be installed the app silently uses the drive-letter layout described below.
Debug log of the extension: %TEMP%\wrphone.log . Remove it completely: `regsvr32 /u /s <that dll>` (or delete the HKCU keys under
Software\Classes\CLSID\{6D3A1E52-7B1C-4F2A-9E0D-4C5A8B7F1D23} and ...\MyComputer\NameSpace\{6D3A1E52-...}).
If File Explorer ever misbehaves: Task Manager > restart "Windows Explorer", switch Data cable off in the app.
Rebuilding: switch Data cable off first (Explorer may keep the old DLL loaded for a while; the app always uses a fresh copy, so that is fine).

## Data cable
Switch "Data cable" on in the Windows app and your phone appears in This PC as THREE entries, like plugging in a cable:
1. the phone drive - phone icon, named after the phone (open it to see the storages as folders, with block-character bars in their names)
2. "<phone> - Internal storage" - its own drive letter, phone icon, a REAL capacity bar like C: and D:
3. "<phone> - SD card" (or USB drive) - its own drive letter, SD icon, a real capacity bar
While the switch is on the drives connect by themselves whenever the phone connects and sharing is on, and go away ~10 s after the phone leaves.
In the phone window, "Open in File Explorer" on a storage tile opens that storage's own drive; "Eject phone" removes all of them.
Windows only draws real bars on drive letters (not on folders inside a drive), which is why each storage is its own drive.
If you insert an SD card later, press "Open in File Explorer" on its tile (or switch Data cable off and on) to connect it.
Needs Windows' WebClient service (the app tries to start it). Turning the switch off also removes drives created by older versions of this app.

## If the phone disconnects
The phone app now reconnects by itself for about a minute and, if it gives up, tells you why (e.g. "closed 1006" or "SocketTimeoutException").
The Windows app writes every phone connection close and unexpected error to log.txt in %APPDATA%\windows-remote. Send those lines if it keeps happening.

## Bars inside the phone drive
Inside the phone drive (entry 1) each storage folder still shows its bar and numbers in its name (refresh with F5):
"Internal storage - ████████░░  12.3 GB free of 128 GB". The real graphic bars are on the storage drives (entries 2 and 3).
