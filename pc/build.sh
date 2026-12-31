#!/usr/bin/env bash
# Składa tuya-pilot.jar: wspólny rdzeń i interfejs z aplikacji na Androida oraz program z tego folderu.
# Użycie: pc/build.sh WERSJA (wynik: build/pc/jar/tuya-pilot.jar)
set -euo pipefail
cd "$(dirname "$0")/.."
rm -rf build/pc && mkdir -p build/pc/classes/web build/pc/jar
javac --release 17 -encoding UTF-8 -d build/pc/classes \
  android/app/src/main/java/pl/zooolw/tuyapilot/core/*.java pc/src/pl/zooolw/tuyapilot/pc/*.java
cp android/app/src/main/assets/index.html pc/web/pc.js pc/web/pc.css build/pc/classes/web/
printf 'Main-Class: pl.zooolw.tuyapilot.pc.Main\nImplementation-Version: %s\n' "${1:-dev}" > build/pc/manifest.txt
jar --create --file build/pc/jar/tuya-pilot.jar --manifest build/pc/manifest.txt -C build/pc/classes .
