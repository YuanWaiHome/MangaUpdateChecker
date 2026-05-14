@echo off
REM Switch console to UTF-8 so Java log / Chinese text display correctly (use TrueType font, not Raster)
chcp 65001 >nul 2>&1
setlocal

set "ARGS=%*"
if "%ARGS%"=="" set "ARGS=--days=3"

if not exist target\manga-update-checker.jar (
    echo [build] manga-update-checker.jar not found, running Maven...
    call mvnw.cmd -q -DskipTests package
    if errorlevel 1 goto :err
)

REM Pass -Dfile.encoding on the java command line (more reliable than JAVA_TOOL_OPTIONS for this window)
echo Running: java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar %ARGS%
echo.
java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar %ARGS%
set EXITCODE=%ERRORLEVEL%

echo.
echo ============================================
echo  MangaUpdateChecker finished. Exit code: %EXITCODE%
echo  Press any key to close this window...
echo ============================================
pause >nul
exit /b %EXITCODE%

:err
echo Build failed.
echo Press any key to close...
pause >nul
exit /b 1
