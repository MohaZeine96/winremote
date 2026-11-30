@echo off
rem Run from "x64 Native Tools Command Prompt for VS" (Visual Studio Build Tools with the C++ workload).
if not exist ..\desktop\bin mkdir ..\desktop\bin
cl /nologo /O2 /EHsc /std:c++17 capture.cpp /Fe:..\desktop\bin\wr-capture.exe /link d3d11.lib dxgi.lib mfplat.lib mf.lib mfuuid.lib strmiids.lib ole32.lib oleaut32.lib
