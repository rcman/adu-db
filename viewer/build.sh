#!/usr/bin/env bash
# Build dist/AduViewer.jar: the viewer with its two libraries inside, run with `java -jar`.
# Needs a JDK 21 or newer. Libraries are downloaded from Maven Central once and checked by SHA-256.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
cd "$HERE"

fetch() {   # name url sha256
  local f="lib/$1"
  if [[ ! -f "$f" ]]; then
    mkdir -p lib
    echo "Downloading $1..."
    curl -fsSL -o "$f" "$2"
  fi
  local got
  got=$( (sha256sum "$f" 2>/dev/null || shasum -a 256 "$f") | cut -d' ' -f1)
  [[ "$got" == "$3" ]] || { echo "Checksum mismatch for $f"; rm -f "$f"; exit 1; }
}
fetch flatlaf.jar https://repo1.maven.org/maven2/com/formdev/flatlaf/3.8/flatlaf-3.8.jar \
  8d8489dee6b9512a669be7670fd2d010f6a7dcfb23b622329ce3c61f8529e76b
fetch sqlite-jdbc.jar https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.47.1.0/sqlite-jdbc-3.47.1.0.jar \
  4164d95347aeab42b754cabb7945b93e54f29ddb2eded967dbe979b4045cb685

rm -rf build/classes build/jar
mkdir -p build/classes build/jar "$ROOT/dist"
javac --release 21 -encoding UTF-8 -Xlint:none -d build/classes -cp lib/flatlaf.jar:lib/sqlite-jdbc.jar src/*.java
(cd build/jar && jar xf ../../lib/flatlaf.jar && jar xf ../../lib/sqlite-jdbc.jar && rm -f META-INF/MANIFEST.MF)
cp -r build/classes/. build/jar/
printf 'Main-Class: AduViewer\nMulti-Release: true\nEnable-Native-Access: ALL-UNNAMED\n' > build/manifest.txt
jar --create --file "$ROOT/dist/AduViewer.jar" --manifest build/manifest.txt -C build/jar .
echo "Built $ROOT/dist/AduViewer.jar"
