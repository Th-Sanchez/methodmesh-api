@echo off
setlocal

set "SCRIPT_DIR=%~dp0"
set "JAR_PATH=%SCRIPT_DIR%..\target\methodmesh-standalone.jar"

if not exist "%JAR_PATH%" (
    echo [MethodMesh] Standalone JAR not found at "%JAR_PATH%".
    echo Run "%SCRIPT_DIR%build-standalone.ps1" first to build it.
    exit /b 1
)

set "TARGET_PROJECT=%~1"
if "%TARGET_PROJECT%"=="" set "TARGET_PROJECT=."
shift

set "PORT=8080"
:parse_args
if "%~1"=="" goto run_app
if /I "%~1"=="--port" (
    set "PORT=%~2"
    shift
    shift
    goto parse_args
)
if /I "%~1"=="-p" (
    set "PORT=%~2"
    shift
    shift
    goto parse_args
)
shift
goto parse_args

:run_app
for %%I in ("%TARGET_PROJECT%") do set "ABS_PROJECT=%%~fI"
echo [MethodMesh] Starting on http://localhost:%PORT% for "%ABS_PROJECT%"
java -jar "%JAR_PATH%" --server.port=%PORT% --methodmesh.project="%ABS_PROJECT%" --methodmesh.open-browser=true
