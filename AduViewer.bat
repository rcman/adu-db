@echo off
rem Double-click to open the viewer on Windows. Builds dist\AduViewer.jar the first time.
rem After changing the Java source, run viewer\build.bat again (or delete dist\AduViewer.jar).
cd /d "%~dp0"
if not exist dist\AduViewer.jar (
  call viewer\build.bat || (pause & exit /b 1)
)
where javaw >nul 2>nul || (echo Java 21 or newer is needed: https://adoptium.net & pause & exit /b 1)
start "" javaw --enable-native-access=ALL-UNNAMED -jar dist\AduViewer.jar %*
