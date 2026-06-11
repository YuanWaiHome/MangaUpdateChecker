@echo off
REM Download manga images per manga-download.json
chcp 65001 >nul 2>&1
setlocal

set "ARGS=--download %*"

if not exist target\manga-update-checker.jar (
    echo [build] manga-update-checker.jar not found, running Maven...
    call mvnw.cmd -q -DskipTests package
    if errorlevel 1 goto :err
)

if not exist manga-download.json (
    echo [hint] manga-download.json not found.
    echo        Copy manga-download.json.example to manga-download.json and edit it.
    echo.
    if exist manga-download.json.example (
        echo        Example: copy manga-download.json.example manga-download.json
    )
    goto :err
)

echo Running: java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar %ARGS%
echo.
java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar %ARGS%
set EXITCODE=%ERRORLEVEL%

echo.
echo ============================================
echo  Download finished. Exit code: %EXITCODE%
echo  Press any key to close...
echo ============================================
pause >nul
exit /b %EXITCODE%

:err
echo.
echo Press any key to close...
pause >nul
exit /b 1
