@echo off
REM Merge downloaded chapter slices to vertical strip (reads manga-download.json)
chcp 65001 >nul 2>&1
setlocal

if not exist target\manga-update-checker.jar (
    echo [build] manga-update-checker.jar not found, running Maven...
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
