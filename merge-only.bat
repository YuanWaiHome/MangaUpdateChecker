@echo off
REM Merge downloaded chapter slices to vertical strip (reads manga-download.json)
chcp 65001 >nul 2>&1
setlocal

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

if not exist manga-download.json (
    echo [hint] manga-download.json not found.
    goto :err
)

echo Running merge-only (no re-download)...
echo.
java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar --merge-only %*
set EXITCODE=%ERRORLEVEL%

echo.
echo ============================================
echo  Merge finished. Exit code: %EXITCODE%
echo  Press any key to close...
echo ============================================
pause >nul
exit /b %EXITCODE%

:err
echo.
pause >nul
exit /b 1
