@echo off
chcp 65001 >nul 2>&1
setlocal

if not exist target\manga-update-checker.jar (
    echo [build] manga-update-checker.jar not found, running Maven...
    call mvnw.cmd -q -DskipTests package
    if errorlevel 1 goto :err
)

REM --keep-open --delay=3000 ; add --no-mail to skip Gmail for this run
set "EXTRA=--keep-open --delay=3000"
echo Running: java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar %EXTRA% %*
echo.
java -Dfile.encoding=UTF-8 -jar target\manga-update-checker.jar %EXTRA% %*
set EXITCODE=%ERRORLEVEL%

echo.
echo ============================================
echo  Debug run finished. Exit code: %EXITCODE%
echo  Press any key to close...
echo ============================================
pause >nul
exit /b %EXITCODE%

:err
echo Build failed.
pause >nul
exit /b 1
