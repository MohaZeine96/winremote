@echo off
rem Builds the "phone in This PC" shell extension. Works from ANY window (double-click it, or run it in cmd / PowerShell / Git Bash with ./build.bat).
rem It finds the Visual Studio C++ compiler by itself. Output: ..\desktop\bin\wrphone.dll (64-bit, static runtime so Explorer needs nothing else).
setlocal
if /i "%~1"=="/nopause" set "NOPAUSE=1"
cd /d "%~dp0"
where cl >nul 2>nul && goto build
set "VSW=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if not exist "%VSW%" goto novs
for /f "usebackq delims=" %%i in (`"%VSW%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VSDIR=%%i"
if not defined VSDIR goto novs
echo Using Visual Studio at: %VSDIR%
call "%VSDIR%\VC\Auxiliary\Build\vcvars64.bat" >nul
:build
if not exist ..\desktop\bin mkdir ..\desktop\bin
cl /nologo /LD /O2 /EHsc /MT /W3 /DUNICODE /D_UNICODE wrphone.cpp /Fe..\desktop\bin\wrphone.dll /link /DEF:wrphone.def ole32.lib oleaut32.lib shell32.lib shlwapi.lib uuid.lib advapi32.lib user32.lib
if errorlevel 1 goto failed
echo.
echo OK: ..\desktop\bin\wrphone.dll was built.
goto done
:failed
echo.
echo BUILD FAILED - copy the error lines above and send them to me.
set "BUILDERR=1"
goto done
:novs
echo.
echo The Visual Studio C++ compiler was not found. Install "Build Tools for Visual Studio 2022" with the
echo "Desktop development with C++" workload, then run this file again.
set "BUILDERR=1"
goto done
:done
del wrphone.obj wrphone.lib wrphone.exp 2>nul
echo.
if not defined NOPAUSE pause
if defined BUILDERR exit /b 1
exit /b 0
