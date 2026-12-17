@echo off
setlocal EnableExtensions

rem Single-project standalone APK builder for AutoLua2.
rem Works in both cmd.exe and PowerShell without changing PowerShell ExecutionPolicy.

set "PROJECT="
set "APP_NAME="
set "APP_ID="
set "VERSION_NAME="
set "VERSION_CODE="
set "ABIS="
set "BUILD_TYPE=Debug"
set "BUILD_TYPE_LOWER=debug"
set "AUTO_RUN="
set "SHOW_UI="
set "LAUNCH_MODE="
set "ICON="
set "SPLASH="
set "FLOAT_ICON="
set "INCLUDE_OCR="
set "OFFLINE="
set "DO_INSTALL="
set "DO_LAUNCH="
set "DEVICE="
set "PROXY="

if "%~1"=="" goto :usage

:parse_args
if "%~1"=="" goto :args_done
if /I "%~1"=="-h" goto :usage
if /I "%~1"=="--help" goto :usage
if "%~1"=="/?" goto :usage
if /I "%~1"=="-p" (
    set "PROJECT=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--project" (
    set "PROJECT=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--app-name" (
    set "APP_NAME=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--app-id" (
    set "APP_ID=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--version-name" (
    set "VERSION_NAME=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--version-code" (
    set "VERSION_CODE=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--abis" (
    set "ABIS=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--device" (
    set "DEVICE=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--proxy" (
    set "PROXY=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--release" (
    set "BUILD_TYPE=Release"
    set "BUILD_TYPE_LOWER=release"
    shift
    goto :parse_args
)
if /I "%~1"=="--show-ui" (
    set "SHOW_UI=true"
    shift
    goto :parse_args
)
if /I "%~1"=="--no-auto-run" (
    set "AUTO_RUN=false"
    shift
    goto :parse_args
)
if /I "%~1"=="--launch-mode" (
    set "LAUNCH_MODE=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--icon" (
    set "ICON=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--splash" (
    set "SPLASH=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--float-icon" (
    set "FLOAT_ICON=%~2"
    shift
    shift
    goto :parse_args
)
if /I "%~1"=="--include-ocr" (
    set "INCLUDE_OCR=true"
    shift
    goto :parse_args
)
if /I "%~1"=="--offline" (
    set "OFFLINE=1"
    shift
    goto :parse_args
)
if /I "%~1"=="--install" (
    set "DO_INSTALL=1"
    shift
    goto :parse_args
)
if /I "%~1"=="--launch" (
    set "DO_INSTALL=1"
    set "DO_LAUNCH=1"
    shift
    goto :parse_args
)
if not defined PROJECT (
    set "PROJECT=%~1"
    shift
    goto :parse_args
)
echo [ERROR] Unknown argument: %~1
exit /b 1

:args_done
if not defined PROJECT (
    echo [ERROR] Missing project path ^(directory or .zip^).
    goto :usage_err
)
if not exist "%PROJECT%" (
    echo [ERROR] Project path not found: %PROJECT%
    exit /b 1
)
for %%I in ("%PROJECT%") do set "PROJECT=%%~fI"

rem Populate user-level JAVA_HOME / ANDROID_HOME when running from an older shell.
if not defined JAVA_HOME (
    for /f "tokens=2,*" %%A in ('reg query "HKCU\Environment" /v JAVA_HOME 2^>nul') do set "JAVA_HOME=%%B"
)
if not defined ANDROID_HOME (
    for /f "tokens=2,*" %%A in ('reg query "HKCU\Environment" /v ANDROID_HOME 2^>nul') do set "ANDROID_HOME=%%B"
)
if defined ANDROID_HOME if not defined ANDROID_SDK_ROOT set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
if defined JAVA_HOME set "PATH=%JAVA_HOME%\bin;%PATH%"
if defined ANDROID_HOME set "PATH=%ANDROID_HOME%\platform-tools;%PATH%"

set "TASK_NAME=:app:assembleStandalone%BUILD_TYPE%"
set "GRADLE_ARGS=%TASK_NAME% --no-daemon "-PstandaloneProject=%PROJECT%""

if defined AUTO_RUN set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneAutoRun=%AUTO_RUN%""
if defined SHOW_UI set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneShowUi=%SHOW_UI%""
if defined LAUNCH_MODE set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneLaunchMode=%LAUNCH_MODE%""
if defined ICON set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneIcon=%ICON%""
if defined SPLASH set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneSplash=%SPLASH%""
if defined FLOAT_ICON set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneFloatIcon=%FLOAT_ICON%""

if defined APP_NAME set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneAppName=%APP_NAME%""
if defined APP_ID set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneAppId=%APP_ID%""
if defined VERSION_NAME set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneVersionName=%VERSION_NAME%""
if defined VERSION_CODE set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneVersionCode=%VERSION_CODE%""
if defined ABIS set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneAbis=%ABIS%""
if defined INCLUDE_OCR set "GRADLE_ARGS=%GRADLE_ARGS% "-PstandaloneIncludeOcr=%INCLUDE_OCR%""
if defined OFFLINE set "GRADLE_ARGS=%GRADLE_ARGS% --offline"

if defined PROXY (
    for /f "tokens=1,2 delims=:" %%A in ("%PROXY%") do (
        if not "%%A"=="" if not "%%B"=="" (
            set "GRADLE_ARGS=%GRADLE_ARGS% "-Dhttp.proxyHost=%%A" "-Dhttp.proxyPort=%%B" "-Dhttps.proxyHost=%%A" "-Dhttps.proxyPort=%%B""
        )
    )
)

echo === Building Standalone APK ===
echo Project : %PROJECT%
echo Task    : %TASK_NAME%
echo AutoRun : %AUTO_RUN% ^| ShowUi: %SHOW_UI%

pushd "%~dp0"
call ".\gradlew.bat" %GRADLE_ARGS%
if errorlevel 1 (
    echo [ERROR] Gradle build failed with exit code %ERRORLEVEL%.
    popd
    exit /b 1
)

set "APK_DIR=%~dp0app\build\outputs\apk\standalone\%BUILD_TYPE_LOWER%"
set "APK_FILE="
for /f "delims=" %%F in ('dir /b /o-d /a-d "%APK_DIR%\*.apk" 2^>nul') do (
    set "APK_FILE=%APK_DIR%\%%F"
    goto :found_apk
)

echo [ERROR] No APK found under %APK_DIR%
popd
exit /b 1

:found_apk
echo.
echo === Build Succeeded ===
echo APK: %APK_FILE%

if defined DO_INSTALL (
    set "ADB_OPT="
    if defined DEVICE set "ADB_OPT=-s %DEVICE%"
    adb start-server >nul 2>&1
    call adb %%ADB_OPT%% wait-for-device
    echo Installing APK to device...
    call adb %%ADB_OPT%% install -r -t "%APK_FILE%"
    if errorlevel 1 (
        echo [ERROR] ADB install failed.
        popd
        exit /b 1
    )
)

if defined DO_LAUNCH (
    set "PKG_ID=%APP_ID%"
    if not defined PKG_ID if defined ANDROID_HOME (
        for /f "delims=" %%D in ('dir /b /o-n /ad "%ANDROID_HOME%\build-tools" 2^>nul') do (
            if exist "%ANDROID_HOME%\build-tools\%%D\aapt2.exe" (
                for /f "tokens=2 delims='" %%P in ('"%ANDROID_HOME%\build-tools\%%D\aapt2.exe" dump badging "%APK_FILE%" 2^>nul ^| findstr /b /c:"package: name="') do (
                    set "PKG_ID=%%P"
                    goto :got_pkg
                )
            )
        )
    )
)
:got_pkg
if defined DO_LAUNCH (
    if not defined PKG_ID (
        echo [WARN] Could not determine applicationId automatically; pass --app-id to launch.
    ) else (
        echo Launching %PKG_ID%...
        call adb %%ADB_OPT%% shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "%PKG_ID%/com.autolua.autolua2.activity.SplashActivity"
    )
)

popd
exit /b 0

:usage
call :print_usage
exit /b 0

:usage_err
call :print_usage
exit /b 1

:print_usage
echo Usage:
echo   build_standalone.bat ^<project_dir_or_zip^> [options]
echo.
echo Options:
echo   -p, --project ^<path^>       Project directory or .zip archive ^(required^)
echo   --app-name ^<name^>          Launcher / notification app name
echo   --app-id ^<id^>              Android applicationId
echo   --version-name ^<ver^>       APK versionName
echo   --version-code ^<num^>       APK versionCode ^(integer^)
echo   --abis ^<list^>              Comma-separated ABIs, e.g. x86,armeabi-v7a
echo   --release                  Build standaloneRelease instead of standaloneDebug
echo   --show-ui                  Open ui/main.lua on launch
echo   --no-auto-run              Do not auto-run script on launch
echo   --include-ocr              Bundle ML Kit Chinese OCR model (default: off)
echo   --offline                  Pass --offline to Gradle
echo   --install                  Install built APK via adb
echo   --launch                   Install and launch built APK via adb
echo   --device ^<serial^>          Target adb device serial
echo   --proxy ^<host:port^>        HTTP/HTTPS proxy for Gradle
echo   -h, --help                 Show this help
echo.
echo Examples:
echo   .\build_standalone.bat "C:\path\to\my_project" --offline
echo   .\build_standalone.bat "C:\path\to\my_project" --abis arm64-v8a --offline --install --launch
echo   .\build_standalone.bat "C:\path\to\my_project.zip" --show-ui --no-auto-run
exit /b 0
