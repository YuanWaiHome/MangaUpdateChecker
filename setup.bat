@echo off
chcp 65001 >nul
echo ====================================
echo  MangaUpdateChecker - Setup
echo ====================================
echo.
echo [1/2] Build (download Maven dependencies, package fat jar)
call mvnw.cmd -q -DskipTests package
if errorlevel 1 (
    echo.
    echo [Error] Maven build failed.
    pause
    exit /b 1
)

if not exist target\manga-update-checker.jar (
    echo [Error] target\manga-update-checker.jar not found after build.
    pause
    exit /b 1
)

echo.
echo [2/2] Download Chromium for Playwright (~150 MB, first run only)
java -cp target\manga-update-checker.jar com.microsoft.playwright.CLI install chromium
if errorlevel 1 (
    echo.
    echo [Error] Failed to install Chromium.
    pause
    exit /b 1
)

echo.
echo ====================================
echo  Setup complete.
echo  Edit manga-list.json or manga-list.txt,
echo  then run check.bat to start.
echo ====================================
pause
