@echo off
setlocal EnableExtensions

rem ASCII-only, CRLF-terminated build script for client-proxy (x86 d3d9.dll).

set "RC=0"
pushd "%~dp0" >nul 2>nul
if errorlevel 1 (
  echo [!] Cannot enter script directory
  set "RC=1"
  goto :done
)

set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if not exist "%VSWHERE%" (
  echo [!] vswhere.exe not found. Please install Visual Studio 2022 with C++ desktop tools.
  set "RC=1"
  goto :done
)

set "VSDIR="
for /f "usebackq delims=" %%I in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do (
  set "VSDIR=%%I"
)

if "%VSDIR%"=="" (
  echo [!] Visual Studio C++ x86/x64 toolset not found.
  set "RC=1"
  goto :done
)

call "%VSDIR%\VC\Auxiliary\Build\vcvarsall.bat" x86 >nul
if errorlevel 1 (
  echo [!] Failed to initialize x86 MSVC environment.
  set "RC=1"
  goto :done
)

if not exist "build" mkdir "build"
if not exist "dist" mkdir "dist"

echo [*] Building x86 d3d9.dll (Release, static CRT)...
cl /nologo /std:c++17 /O2 /MT /W4 /EHsc /utf-8 ^
   /DWIN32_LEAN_AND_MEAN /DNOMINMAX ^
   /Fo"build\\" /Fd"build\d3d9.pdb" ^
   src\dllmain.cpp ^
   src\config.cpp ^
   src\log.cpp ^
   src\d3d9_proxy.cpp ^
   src\features\integer_scale.cpp ^
   src\features\skip_intro.cpp ^
   src\features\auto_login.cpp ^
   /LD /Fe"dist\d3d9.dll" ^
   user32.lib ^
   /link /DEF:"d3d9.def" /IMPLIB:"build\d3d9.lib" /OPT:REF /OPT:ICF
if errorlevel 1 (
  echo [!] Build failed.
  set "RC=1"
  goto :done
)

copy /y "ca_proxy.ini" "dist\ca_proxy.ini" >nul
if errorlevel 1 (
  echo [!] Failed to copy ca_proxy.ini.
  set "RC=1"
  goto :done
)

echo.
echo [OK] Output: %~dp0dist\d3d9.dll
echo [OK] Config: %~dp0dist\ca_proxy.ini

:done
popd >nul 2>nul
endlocal & exit /b %RC%
