#!/bin/sh
# Opt-in desktop simulator for card-initialization tests: builds jCardSim and the pinned
# SatochipApplet outside the repository. Nothing here enters product code,
# check-all, or the release dependency graph. Simulator results never replace
# real-card evidence (docs/en/development/testing/hardware-card-testing.md, section 2).
set -eu
here=$(cd "$(dirname "$0")" && pwd)
sim=${OMS_SATOCHIP_SIM_DIR:-/tmp/pigeon-satochip-sim}
maven=https://repo1.maven.org/maven2
jcardsim_commit=41511ec2a3d3dfa7a5fe2d07f5b4e56bc9c8dd56
sdk_commit=700ec80afdda210a0e62fb6a151a9cddc1acd244
applet_commit=c3baeb6b1b84f5bdd05b47bbf2dd9cf8631c11ef

command -v java >/dev/null && command -v javac >/dev/null && command -v git >/dev/null && command -v curl >/dev/null || {
    echo "FAIL: java, javac, git and curl are required" >&2
    exit 1
}
mkdir -p "$sim/jars" "$sim/src"

fetch() { # url file sha256
    if [ ! -f "$2" ] || [ "$(shasum -a 256 "$2" | cut -d' ' -f1)" != "$3" ]; then
        curl -fsSL -o "$2.part" "$1"
        mv "$2.part" "$2"
    fi
    actual=$(shasum -a 256 "$2" | cut -d' ' -f1)
    [ "$actual" = "$3" ] || { echo "FAIL: SHA-256 mismatch for $2: $actual" >&2; exit 1; }
}

while read -r path sha; do
    fetch "$maven/$path" "$sim/jars/$(basename "$path")" "$sha"
done <<LIST
org/bouncycastle/bcprov-jdk14/1.71/bcprov-jdk14-1.71.jar 2041fc101596c7c56bd1b457205d51701e65c076644d1cb0ced51c91091671e1
com/esotericsoftware/kryo/5.6.2/kryo-5.6.2.jar 4e8b1d2f4977187af8a51a957329722dc1cdc56a7c94fbb5a791e82897629cff
com/esotericsoftware/reflectasm/1.11.9/reflectasm-1.11.9.jar 712b44da79a5b7f47a28cbfcb3d8ecfc872fae349c48aa4d3e38a5d69956afce
com/esotericsoftware/minlog/1.3.1/minlog-1.3.1.jar 5d4d632cfbebfe0a7644501cc303570b691406181bee65e9916b921c767d7c72
org/objenesis/objenesis/3.4/objenesis-3.4.jar 95488102feaf2e2858adf6b299353677dac6c15294006f8ed1c5556f8e3cd251
org/ow2/asm/asm/7.2/asm-7.2.jar 7e6cc9e92eb94d04e39356c6d8144ca058cda961c344a7f62166a405f3206672
org/ow2/asm/asm-commons/7.2/asm-commons-7.2.jar 0e86b8b179c5fb223d1a880a0ff4960b6978223984b94e62e71135f2d8ea3558
org/ow2/asm/asm-tree/7.2/asm-tree-7.2.jar c063f5a67fa03cdc9bd79fd1c2ea6816cc4a19473ecdfbd9e9153b408c6f2656
org/ow2/asm/asm-util/7.2/asm-util-7.2.jar 6e24913b021ffacfe8e7e053d6e0ccc731941148cfa078d4f1ed3d96904530f8
org/ow2/asm/asm-analysis/7.2/asm-analysis-7.2.jar be922aae60ff1ff1768e8e6544a38a7f92bd0a6d6b0b9791f94955d1bd453de2
LIST
# Oracle Java Card 3.0.5 API classes (Oracle licence); kept outside the repository.
fetch "https://raw.githubusercontent.com/martinpaljak/oracle_javacard_sdks/$sdk_commit/jc305u4_kit/lib/api_classic.jar" \
    "$sim/jars/api_classic-3.0.5.jar" c4308dbee192dc3f12509121660d071b46fabd4423c4bf97147e039c1d162ed8

checkout() { # url dir commit
    [ -d "$2/.git" ] || git clone --quiet "$1" "$2"
    git -C "$2" cat-file -e "$3^{commit}" 2>/dev/null || git -C "$2" fetch --quiet origin
    git -C "$2" checkout --quiet --detach "$3"
    [ "$(git -C "$2" rev-parse HEAD)" = "$3" ] || { echo "FAIL: $2 is not at $3" >&2; exit 1; }
    [ -z "$(git -C "$2" status --porcelain)" ] || { echo "FAIL: $2 has local changes" >&2; exit 1; }
}
checkout https://github.com/licel/jcardsim.git "$sim/src/jcardsim" "$jcardsim_commit"
# AGPL applet: run only, never copied into this repository.
checkout https://github.com/Toporin/SatochipApplet.git "$sim/src/SatochipApplet" "$applet_commit"
card_edge=$(shasum -a 256 "$sim/src/SatochipApplet/src/org/satochip/applet/CardEdge.java" | cut -d' ' -f1)
[ "$card_edge" = 469d752a475deb046acf440103b0bae86ab21ed7f5e1ee076d2d544c2d6e8d5b ] || {
    echo "FAIL: CardEdge.java digest differs from test-vectors/satochip/sources.json" >&2
    exit 1
}

deps=$(ls "$sim"/jars/*.jar | tr '\n' ':')
out="$sim/classes"
rm -rf "$out" && mkdir -p "$out/jcardsim" "$out/applet" "$out/bridge"
find "$sim/src/jcardsim/src/main/java" -name '*.java' > "$sim/jcardsim-sources.txt"
# ASM 7.2 in JavaCardApiProcessor reads class files up to Java 11.
javac -nowarn -encoding UTF-8 -source 11 -target 11 \
    --add-exports java.base/sun.reflect.generics.reflectiveObjects=ALL-UNNAMED \
    -cp "$deps" -d "$out/jcardsim" @"$sim/jcardsim-sources.txt" >"$sim/build.log" 2>&1
(cd "$out/jcardsim" && unzip -q -o "$sim/jars/api_classic-3.0.5.jar" -x 'java/*' 'META-INF/*')
java -cp "$out/jcardsim:$deps" com.licel.jcardsim.utils.JavaCardApiProcessor "$out/jcardsim" >>"$sim/build.log" 2>&1
javac -nowarn -encoding UTF-8 -source 11 -target 11 -cp "$out/jcardsim" -d "$out/applet" \
    "$sim"/src/SatochipApplet/src/org/satochip/applet/*.java >>"$sim/build.log" 2>&1
javac -nowarn -encoding UTF-8 -cp "$out/jcardsim:$deps" -d "$out/bridge" "$here/SatochipSimBridge.java" "$here/SatochipSimRsaCipher.java" >>"$sim/build.log" 2>&1
printf '%s\n' "$out/bridge:$out/applet:$out/jcardsim:$deps" > "$sim/classpath.txt"
echo "Satochip simulator ready: OMS_SATOCHIP_SIM_CLASSPATH=\$(cat $sim/classpath.txt)"
