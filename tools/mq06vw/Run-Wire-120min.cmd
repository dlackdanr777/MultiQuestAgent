@echo off
setlocal EnableExtensions
if not defined JAVA_HOME (
    echo Set JAVA_HOME to the Android build JDK.
    exit /b 2
)
if not exist "%JAVA_HOME%\bin\javac.exe" exit /b 2
pushd "%~dp0..\.." || exit /b 2
set "out=%TEMP%\MQVW-%RANDOM%-%RANDOM%-%RANDOM%"
mkdir "%out%" || (popd & exit /b 3)
set "src=app\src\main\java\tdg\oculuswirelessadb"
set "tests=app\src\test\java\tdg\oculuswirelessadb"
set "rc=1"
"%JAVA_HOME%\bin\javac.exe" -encoding UTF-8 -d "%out%" "%src%\rtsp\InterleavedH264Writer.java" "%src%\rtsp\SingleAvcNal.java" "%src%\agent\StoppedLockPolicy.java" "%tests%\agent\StoppedLockChecks.java" "%tests%\rtsp\PowerWireChecks.java"
if errorlevel 1 goto cleanup
"%JAVA_HOME%\bin\java.exe" -Xmx96m -cp "%out%" tdg.oculuswirelessadb.agent.StoppedLockChecks
if errorlevel 1 goto cleanup
"%JAVA_HOME%\bin\java.exe" -Xmx96m -cp "%out%" tdg.oculuswirelessadb.rtsp.PowerWireChecks --soak
set "rc=%errorlevel%"
:cleanup
rmdir /s /q "%out%"
popd
exit /b %rc%
