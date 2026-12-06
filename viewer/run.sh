#!/usr/bin/env bash
# Compile (if needed) and launch the ADU DB viewer.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
JAR="$HERE/lib/sqlite-jdbc.jar"
LAF="$HERE/lib/flatlaf.jar"

if [[ ! -f "$JAR" ]]; then
  mkdir -p "$HERE/lib"
  SRC=$(ls ~/.m2/repository/org/xerial/sqlite-jdbc/*/sqlite-jdbc-*.jar 2>/dev/null | sort -V | tail -1 || true)
  if [[ -n "$SRC" ]]; then
    cp "$SRC" "$JAR"
  else
    echo "Downloading SQLite JDBC driver..."
    curl -fsSL -o "$JAR" https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.47.1.0/sqlite-jdbc-3.47.1.0.jar
  fi
fi

if [[ ! -f "$LAF" ]]; then
  SRC=$(ls ~/.m2/repository/com/formdev/flatlaf/*/flatlaf-[0-9]*.jar 2>/dev/null | grep -v sources | sort -V | tail -1 || true)
  if [[ -n "$SRC" ]]; then
    cp "$SRC" "$LAF"
  else
    echo "Downloading FlatLaf theme..."
    curl -fsSL -o "$LAF" https://repo1.maven.org/maven2/com/formdev/flatlaf/3.8/flatlaf-3.8.jar
  fi
fi

if [[ ! -f "$HERE/build/AduViewer.class" || -n "$(find "$HERE/src" -name "*.java" -newer "$HERE/build/AduViewer.class")" ]]; then
  javac -d "$HERE/build" -cp "$JAR:$LAF" "$HERE"/src/*.java
fi

exec java --enable-native-access=ALL-UNNAMED -cp "$HERE/build:$JAR:$LAF" AduViewer "$ROOT/data/adu.db" "$ROOT/web" "$@"
