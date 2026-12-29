#!/bin/bash
# Assembles the rules folder that sits next to the game: Forge, our table host, card scripts and a small Java.
# bash engine/build.sh FORGE_DIR OUT_DIR      FORGE_DIR is an unpacked Forge 2.0.16 desktop release.
# Needs an OpenJDK 21 such as Eclipse Temurin on the PATH or in JDK. Its Java goes out with the game, so Oracle's own JDK won't do.
set -e
forge=$(cd "$1" && pwd); mkdir -p "$2"; out=$(cd "$2" && pwd); here=$(cd "$(dirname "$0")" && pwd)
win() { cygpath -w "$1" 2>/dev/null || echo "$1"; }
tmp=$(mktemp -d)
jar=$(ls "$forge"/forge-gui-desktop-*-jar-with-dependencies.jar)
export PATH="${JDK:+$JDK/bin:}$PATH"
javac --release 17 -Xlint:none -cp "$(win "$jar")" -sourcepath "$(win "$here/src")" -d "$(win "$tmp")" "$here"/src/table/*.java
jar --create --file "$(win "$out/table.jar")" -C "$(win "$tmp")" .
rm -rf "$out/source"; mkdir -p "$out/source"; cp -r "$here/src" "$here/build.sh" "$out/source/"; cp "$here/NOTICE.txt" "$here/brackets.txt" "$out/"; cp "$here/brackets.txt" "$out/source/"
list() { java -Djava.awt.headless=true -cp "$(win "$out/table.jar")$([ -n "$WINDIR" ] && echo ';' || echo ':')$(win "$out/forge.jar")" table.Index "$(win "$out")"; rm -rf "$out/data" "$out/engine.log" "$out/forge.profile.properties"; }
[ "$3" = quick ] && exit 0
cp "$jar" "$out/forge.jar"
mkdir -p "$out/res/languages" "$out/res/quest"
for part in ai blockdata cardsfolder cube defaults editions effects formats lists setlookup skins tokenscripts licenses draft puzzle; do
	[ -e "$forge/res/$part" ] && cp -r "$forge/res/$part" "$out/res/"
done
rm -rf "$out/res/skins"/*/ 2>/dev/null; mkdir -p "$out/res/skins"; cp -r "$forge/res/skins/default" "$out/res/skins/" 2>/dev/null || true
cp "$forge"/res/languages/en-US.properties "$out/res/languages/"
cp -r "$forge/res/quest/commanderprecons" "$out/res/quest/"
cp "$forge/LICENSE.txt" "$out/LICENSE.txt"
[ -e "$out/java" ] || jlink --add-modules java.base,java.desktop,java.logging,java.xml,java.naming,java.sql,java.management,java.net.http,java.prefs,java.instrument,jdk.unsupported,jdk.crypto.ec,jdk.zipfs --strip-debug --no-header-files --no-man-pages --compress zip-6 --output "$(win "$out/java")"
# Every card with its colors and limits, for checking decks.
list
du -sh "$out" "$out"/*
