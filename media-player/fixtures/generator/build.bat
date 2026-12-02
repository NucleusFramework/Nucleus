@echo off
REM Builds gen_fixtures.exe and regenerates media-player/fixtures/ (`build.bat audio`: only the
REM audio-format fixtures; `hls`, `id3`, `tracks`, `dash` likewise). Windows only (Media Foundation).
setlocal
set "SCRIPT_DIR=%~dp0"
for /f "usebackq tokens=*" %%i in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -prerelease -products * -property installationPath`) do set "VS=%%i"
call "%VS%\VC\Auxiliary\Build\vcvarsall.bat" x64 >nul || exit /b 1
pushd "%SCRIPT_DIR%"
cl /nologo /O2 /EHsc /std:c++17 /DUNICODE /D_UNICODE gen_fixtures.cpp /Fe:"%TEMP%\gen_fixtures.exe" /Fo:"%TEMP%\\" || (popd & exit /b 1)
popd
"%TEMP%\gen_fixtures.exe" "%SCRIPT_DIR%.." %1
endlocal
