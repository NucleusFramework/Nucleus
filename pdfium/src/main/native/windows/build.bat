@echo off
REM Builds nucleus_pdfium.dll (a JNI forwarder per PDFium function + PdfiumMemory) for x64 and ARM64, next
REM to the bblanchon pdfium.dll it links (a sidecar, loaded from the same directory).
REM
REM Prerequisites: Visual Studio Build Tools (MSVC) with ARM64 support, a JDK (JAVA_HOME),
REM curl.exe and tar.exe (shipped with Windows 10 1803+) for the PDFium download.
REM Usage: build.bat

setlocal enabledelayedexpansion

set "SCRIPT_DIR=%~dp0"
set "SHARED=%SCRIPT_DIR%..\shared"
set "NATIVE_COMMON=%SCRIPT_DIR%..\..\..\..\..\native-common"
set "RESOURCE_DIR=%SCRIPT_DIR%..\..\resources\nucleus\native"
set "OUT_DIR_X64=%RESOURCE_DIR%\win32-x64"
set "OUT_DIR_ARM64=%RESOURCE_DIR%\win32-aarch64"

if "%JAVA_HOME%"=="" (
    echo ERROR: JAVA_HOME is not set. >&2
    exit /b 1
)
if not exist "%JAVA_HOME%\include\jni.h" (
    echo ERROR: JNI headers not found at %JAVA_HOME%\include >&2
    exit /b 1
)

REM ---- PDFium release pinned in pdfium.version, cached under <module>\build\pdfium\<build> ----
set /p PDFIUM_VERSION=<"%SHARED%\pdfium.version"
for /f "tokens=2 delims=/" %%b in ("%PDFIUM_VERSION%") do set "PDFIUM_BUILD=%%b"
if "%PDFIUM_BASE_URL%"=="" set "PDFIUM_BASE_URL=https://github.com/bblanchon/pdfium-binaries/releases/download/%PDFIUM_VERSION%"
set "PDFIUM_CACHE=%SCRIPT_DIR%..\..\..\..\build\pdfium\%PDFIUM_BUILD%"
call :fetch pdfium-win-x64 || exit /b 1
call :fetch pdfium-win-arm64 || exit /b 1

REM ---- Locate vcvarsall.bat ----
set "VCVARSALL="
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if exist "%VSWHERE%" (
    for /f "usebackq tokens=*" %%i in (`"%VSWHERE%" -latest -prerelease -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do (
        if exist "%%i\VC\Auxiliary\Build\vcvarsall.bat" set "VCVARSALL=%%i\VC\Auxiliary\Build\vcvarsall.bat"
    )
)
if "%VCVARSALL%"=="" (
    for %%v in (18 2022 2019 2017) do (
        for %%e in (Enterprise Professional Community BuildTools) do (
            if exist "C:\Program Files\Microsoft Visual Studio\%%v\%%e\VC\Auxiliary\Build\vcvarsall.bat" (
                set "VCVARSALL=C:\Program Files\Microsoft Visual Studio\%%v\%%e\VC\Auxiliary\Build\vcvarsall.bat"
                goto :found_vc
            )
            if exist "C:\Program Files (x86)\Microsoft Visual Studio\%%v\%%e\VC\Auxiliary\Build\vcvarsall.bat" (
                set "VCVARSALL=C:\Program Files (x86)\Microsoft Visual Studio\%%v\%%e\VC\Auxiliary\Build\vcvarsall.bat"
                goto :found_vc
            )
        )
    )
)
:found_vc
if "%VCVARSALL%"=="" (
    echo ERROR: Could not locate vcvarsall.bat. Install Visual Studio Build Tools. >&2
    exit /b 1
)

call :build x64 pdfium-win-x64 "%OUT_DIR_X64%" || exit /b 1
call :build x64_arm64 pdfium-win-arm64 "%OUT_DIR_ARM64%" || exit /b 1

echo.
echo Built:
dir /b "%OUT_DIR_X64%\*pdf*.dll" "%OUT_DIR_ARM64%\*pdf*.dll"
exit /b 0

REM ---- :fetch <archive> ----
:fetch
if exist "%PDFIUM_CACHE%\%1\.complete" exit /b 0
if not exist "%PDFIUM_CACHE%" mkdir "%PDFIUM_CACHE%"
if exist "%PDFIUM_CACHE%\%1" rmdir /s /q "%PDFIUM_CACHE%\%1"
mkdir "%PDFIUM_CACHE%\%1"
curl.exe --fail --silent --show-error --location --retry 3 -o "%PDFIUM_CACHE%\%1.tgz" "%PDFIUM_BASE_URL%/%1.tgz"
if errorlevel 1 (
    echo ERROR: PDFium download failed: %PDFIUM_BASE_URL%/%1.tgz >&2
    exit /b 1
)
tar.exe -xzf "%PDFIUM_CACHE%\%1.tgz" -C "%PDFIUM_CACHE%\%1"
if errorlevel 1 exit /b 1
del /q "%PDFIUM_CACHE%\%1.tgz"
type nul > "%PDFIUM_CACHE%\%1\.complete"
exit /b 0

REM ---- :build <vcvars arch> <archive> <out dir> ----
:build
setlocal
set "PDFIUM=%PDFIUM_CACHE%\%2"
set "OUT=%~3"
if not exist "%OUT%" mkdir "%OUT%"
call "%VCVARSALL%" %1 >nul
if errorlevel 1 (
    echo ERROR: vcvarsall %1 failed >&2
    exit /b 1
)
copy /Y "%PDFIUM%\bin\pdfium.dll" "%OUT%\pdfium.dll" >nul
cl /LD /O2 /std:c11 /nologo /W3 ^
    /I"%SHARED%" /I"%NATIVE_COMMON%" /I"%PDFIUM%\include" /I"%JAVA_HOME%\include" /I"%JAVA_HOME%\include\win32" ^
    "%SHARED%\pdfium_jni_generated.c" "%SHARED%\pdfium_jni.c" "%SHARED%\pdfium_callbacks_generated.c" ^
    /Fo"%OUT%\\" /Fe:"%OUT%\nucleus_pdfium.dll" ^
    /link "%PDFIUM%\lib\pdfium.dll.lib" /DELAYLOAD:pdfium.dll delayimp.lib
if errorlevel 1 (
    echo ERROR: %1 compilation failed >&2
    exit /b 1
)
del /q "%OUT%\*.obj" "%OUT%\nucleus_pdfium.lib" "%OUT%\nucleus_pdfium.exp" 2>nul
endlocal
exit /b 0
