@echo off
rem Windows entry point for linux-native-verify-docker.sh: verifies the Linux native code in Docker containers.
rem Needs Docker Desktop, Git for Windows (for bash) and compiled classes: mvn -B -q -DskipTests test-compile
rem Options are passed through; see linux-native-verify-docker.sh --help.
setlocal
set "GITBASH="
for /f "delims=" %%G in ('git --exec-path 2^>nul') do set "GITEXEC=%%G"
if defined GITEXEC for %%B in ("%GITEXEC%\..\..\..\bin\bash.exe") do if exist "%%~fB" set "GITBASH=%%~fB"
if not defined GITBASH if exist "%ProgramFiles%\Git\bin\bash.exe" set "GITBASH=%ProgramFiles%\Git\bin\bash.exe"
if not defined GITBASH (
    echo Git for Windows bash was not found.
    exit /b 2
)
cd /d "%~dp0.."
rem A checkout on Windows may give the script CRLF line ends, which bash rejects, so it is piped in without them.
"%GITBASH%" -c "tr -d '\r' < scripts/linux-native-verify-docker.sh | bash -s -- \"$@\"" bash %*
exit /b %ERRORLEVEL%
