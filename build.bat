@echo off
if exist "%~dp0jdk17\bin\javac.exe" (
    set "JAVA_HOME=%~dp0jdk17"
) else (
    set "JAVA_HOME=%~dp0jdk"
)
echo Building AI Chat mod...
echo JAVA_HOME=%JAVA_HOME%
call gradlew.bat build
echo.
echo Done. The jar is in build\libs\ if there was no error above.
pause
