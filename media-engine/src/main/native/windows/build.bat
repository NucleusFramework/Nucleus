@echo off
REM Builds nucleus_mediaplayer.dll (IMFMediaEngine + D3D11 shared textures, and the demuxed sessions' sample
REM renderer), media-engine's Windows backend.
REM
REM Outputs:
REM   - nucleus_mediaplayer.dll -> resources/nucleus/native/win32-{x64,aarch64}/

setlocal enabledelayedexpansion

set "SCRIPT_DIR=%~dp0"
set "RESOURCE_DIR=%SCRIPT_DIR%..\..\resources\nucleus\native"
set "OUT_DIR_X64=%RESOURCE_DIR%\win32-x64"
set "OUT_DIR_ARM64=%RESOURCE_DIR%\win32-aarch64"

set "SOURCES=mediaplayer_windows.cpp sample_renderer_windows.cpp"
set "DEFINES=/DWIN32_LEAN_AND_MEAN /DNOMINMAX /D_UNICODE /DUNICODE"
set "CFLAGS=/LD /O2 /Oi /GR- /EHsc /std:c++17 /nologo /MT /W4 /permissive- /Zc:__cplusplus /Zc:preprocessor /wd4245 /wd4505"
set "LIBS=mfplat.lib mfuuid.lib mfreadwrite.lib ole32.lib oleaut32.lib d3d11.lib dxgi.lib shell32.lib"

REM ---- JAVA_HOME check ----
if "%JAVA_HOME%"=="" (
    echo ERROR: JAVA_HOME is not set. >&2
    exit /b 1
)
if not exist "%JAVA_HOME%\include\jni.h" (
    echo ERROR: JNI headers not found at %JAVA_HOME%\include >&2
    exit /b 1
)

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
    echo ERROR: Could not locate vcvarsall.bat. >&2
    exit /b 1
)
echo Using vcvarsall.bat: %VCVARSALL%

if not exist "%OUT_DIR_X64%" mkdir "%OUT_DIR_X64%"
if not exist "%OUT_DIR_ARM64%" mkdir "%OUT_DIR_ARM64%"

REM ===========================================================================
REM x64
REM ===========================================================================

setlocal
call "%VCVARSALL%" x64 >nul
if errorlevel 1 (
    echo ERROR: vcvarsall x64 failed >&2
    exit /b 1
)

echo.
echo === Building nucleus_mediaplayer.dll (x64) ===
pushd "%SCRIPT_DIR%"
cl %CFLAGS% %DEFINES% ^
    /I"%JAVA_HOME%\include" /I"%JAVA_HOME%\include\win32" ^
    %SOURCES% ^
    /Fe:"%OUT_DIR_X64%\nucleus_mediaplayer.dll" ^
    /link %LIBS%
set "CL_RC=%ERRORLEVEL%"
popd
if not "%CL_RC%"=="0" (
    echo ERROR: x64 compilation failed >&2
    exit /b 1
)
del /q "%OUT_DIR_X64%\*.obj" "%OUT_DIR_X64%\*.lib" "%OUT_DIR_X64%\*.exp" 2>nul
del /q "%SCRIPT_DIR%*.obj" "%SCRIPT_DIR%*.lib" "%SCRIPT_DIR%*.exp" 2>nul
endlocal

REM ===========================================================================
REM ARM64
REM ===========================================================================

setlocal
call "%VCVARSALL%" x64_arm64 >nul
if errorlevel 1 (
    echo WARNING: vcvarsall x64_arm64 failed - skipping ARM64 >&2
    endlocal
    goto :done
)

echo.
echo === Building nucleus_mediaplayer.dll (ARM64) ===
pushd "%SCRIPT_DIR%"
cl %CFLAGS% %DEFINES% ^
    /I"%JAVA_HOME%\include" /I"%JAVA_HOME%\include\win32" ^
    %SOURCES% ^
    /Fe:"%OUT_DIR_ARM64%\nucleus_mediaplayer.dll" ^
    /link %LIBS%
set "CL_RC=%ERRORLEVEL%"
popd
if not "%CL_RC%"=="0" (
    echo WARNING: ARM64 compilation failed >&2
    endlocal
    goto :done
)
del /q "%OUT_DIR_ARM64%\*.obj" "%OUT_DIR_ARM64%\*.lib" "%OUT_DIR_ARM64%\*.exp" 2>nul
del /q "%SCRIPT_DIR%*.obj" "%SCRIPT_DIR%*.lib" "%SCRIPT_DIR%*.exp" 2>nul
endlocal

:done
echo.
echo Built artifacts:
if exist "%OUT_DIR_X64%\nucleus_mediaplayer.dll"   echo   %OUT_DIR_X64%\nucleus_mediaplayer.dll
if exist "%OUT_DIR_ARM64%\nucleus_mediaplayer.dll" echo   %OUT_DIR_ARM64%\nucleus_mediaplayer.dll

endlocal
