#!/bin/bash
# Decompiles an APK one dex file at a time, so that it fits in little memory: 2 GB heap, 2 threads, and it
# stops when less than 6 GB of RAM is available. A run that was stopped goes on where it left off.
#
# Usage: decompile.sh <app.apk> <out-dir>
# Needs jadx in tools/apk-mine/jadx/ (https://github.com/skylot/jadx/releases). Put <out-dir> on disk (ref/),
# not under /tmp, which is RAM on many systems.
set -u
[ $# -eq 2 ] || { sed -n 2,7p "$0"; exit 2; }
here=$(cd "$(dirname "$0")" && pwd)
jadx=$here/jadx/bin/jadx
[ -x "$jadx" ] || { echo "jadx is not in $here/jadx"; exit 2; }
apk=$1
out=$2
mkdir -p "$out/dex" || exit 1
unzip -o -q "$apk" 'classes*.dex' -d "$out/dex" || exit 1
for d in "$out"/dex/classes*.dex; do
  n=$(basename "$d" .dex)
  [ -f "$out/$n.done" ] && continue
  avail=$(free -g | awk 'NR==2{print $7}')
  if [ "$avail" -lt 6 ]; then
    echo "stopped before $n: only $avail GB of RAM available"
    exit 3
  fi
  mkdir -p "$out/$n"
  # jadx exits with an error code when single methods fail to decompile; the rest is still written.
  JAVA_OPTS="-Xmx2g" timeout 900 "$jadx" -j 2 -q --no-res --rename-flags none -d "$out/$n" "$d" > "$out/$n.log" 2>&1
  echo "$n: $(find "$out/$n" -name '*.java' | wc -l) files"
  touch "$out/$n.done"
done
echo "done: $out"
