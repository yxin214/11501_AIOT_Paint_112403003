@echo off
setlocal
REM Online Paint demo setup
REM emulator-5554 = Server, other emulators = Clients
REM Forward host port 6200 to the Server emulator so Clients can use 10.0.2.2:6200

set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"

if not exist "%ADB%" (
    echo [ERROR] adb not found: "%ADB%"
    echo Please install Android SDK Platform-Tools.
    pause
    exit /b 1
)

echo.
echo === Step 1: connected devices ===
"%ADB%" devices

echo.
echo === Step 2: AVD name of emulator-5554 (this one must run Paint Server) ===
"%ADB%" -s emulator-5554 emu avd name
if errorlevel 1 (
    echo [ERROR] emulator-5554 is not running. Start the Server emulator first.
    pause
    exit /b 1
)

echo.
echo === Step 3: forward tcp:6200 to emulator-5554 ===
"%ADB%" -s emulator-5554 forward tcp:6200 tcp:6200
if errorlevel 1 (
    echo [ERROR] adb forward failed.
    pause
    exit /b 1
)

echo.
echo === Step 4: current forward list ===
"%ADB%" forward --list

echo.
echo Done. Press START SERVER on emulator-5554,
echo then connect each Client to 10.0.2.2 port 6200.
echo.
pause
endlocal
