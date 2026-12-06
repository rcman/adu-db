@echo off
rem Build dist\AduViewer.jar: the viewer with its two libraries inside, run with "java -jar".
rem Needs a JDK 21 or newer (https://adoptium.net). Libraries are downloaded once and checked by SHA-256.
setlocal
cd /d "%~dp0"

where javac >nul 2>nul || (echo A Java JDK 21 or newer is needed to build: https://adoptium.net & exit /b 1)
call :fetch flatlaf.jar https://repo1.maven.org/maven2/com/formdev/flatlaf/3.8/flatlaf-3.8.jar 8d8489dee6b9512a669be7670fd2d010f6a7dcfb23b622329ce3c61f8529e76b || exit /b 1
call :fetch sqlite-jdbc.jar https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.47.1.0/sqlite-jdbc-3.47.1.0.jar 4164d95347aeab42b754cabb7945b93e54f29ddb2eded967dbe979b4045cb685 || exit /b 1

if exist build\classes rmdir /s /q build\classes
if exist build\jar rmdir /s /q build\jar
mkdir build\classes build\jar 2>nul
if not exist ..\dist mkdir ..\dist
javac --release 21 -encoding UTF-8 -Xlint:none -d build\classes -cp "lib\flatlaf.jar;lib\sqlite-jdbc.jar" src\AduViewer.java src\PeopleFinder.java || exit /b 1
pushd build\jar
jar xf ..\..\lib\flatlaf.jar || (popd & exit /b 1)
jar xf ..\..\lib\sqlite-jdbc.jar || (popd & exit /b 1)
del /q META-INF\MANIFEST.MF
popd
xcopy /e /q /y build\classes build\jar\ >nul
(echo Main-Class: AduViewer& echo Multi-Release: true& echo Enable-Native-Access: ALL-UNNAMED)> build\manifest.txt
jar --create --file ..\dist\AduViewer.jar --manifest build\manifest.txt -C build\jar . || exit /b 1
echo Built dist\AduViewer.jar
exit /b 0

:fetch
if not exist lib mkdir lib
if not exist "lib\%~1" (
  echo Downloading %~1...
  curl -fsSL -o "lib\%~1" "%~2" || (echo Download failed: %~2 & exit /b 1)
)
certutil -hashfile "lib\%~1" SHA256 | findstr /i "%~3" >nul || (echo Checksum mismatch for lib\%~1 & del "lib\%~1" & exit /b 1)
exit /b 0
