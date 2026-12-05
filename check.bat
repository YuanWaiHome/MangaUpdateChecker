@echo off
REM Switch console to UTF-8 so Java log / Chinese text display correctly (use TrueType font, not Raster)
chcp 65001 >nul 2>&1
setlocal

set "ARGS=%*"
if "%ARGS%"=="" set "ARGS=--days=3"

REM Rebuild when the jar is missing OR older than any file under src\ / pom.xml (avoids running a stale jar)
set "NEED_BUILD="
if not exist target\manga-update-checker.jar set "NEED_BUILD=1"
if not defined NEED_BUILD powershell -NoProfile -Command "$j=(Get-Item 'target\manga-update-checker.jar').LastWriteTime; $s=(Get-ChildItem 'src','pom.xml' -Recurse -File | Measure-Object -Property LastWriteTime -Maximum).Maximum; if ($s -gt $j) { exit 1 }" >nul 2>&1
if not defined NEED_BUILD if errorlevel 1 set "NEED_BUILD=1"
if defined NEED_BUILD (
    echo [build] jar missing or older than source, running Maven...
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
