#!/bin/bash
# usage: bench/micro.sh [NAME...]
# Runs the benchmarks of bench/micro.js (all of them, or the ones named), each in a process of its own, on NeonJS in
# adaptive mode without the optimizing tier, on NeonJS as it is by default (with it), and on node where there is one:
# "name adaptive t2 node", ns/op.
# Environment: NEONJS (default: the CLI's install), NODE (default: node), TARGET_MS (default 500), PIN (a taskset CPU
# list: more than one CPU, the JIT compiles on other threads).
set -u
cd "$(dirname "$0")/.."
NEONJS=${NEONJS:-neonjs-cli/build/install/neonjs/bin/neonjs}
NODE=${NODE:-node}
MS=${TARGET_MS:-500}
pin() { if [ -n "${PIN:-}" ]; then taskset -c "$PIN" "$@"; else "$@"; fi; }
names=("$@")
if [ ${#names[@]} -eq 0 ]; then
  mapfile -t names < <(sed -n 's/^B\.\([A-Za-z0-9]*\) = .*/\1/p' bench/micro.js)
fi
printf '%-20s %10s %10s %10s\n' name adaptive t2 node
for b in "${names[@]}"; do
  a=$(JAVA_OPTS="-Dneonjs.jit.tier2=false" pin "$NEONJS" --adaptive -e "var ONLY='$b',TARGET_MS=$MS" bench/micro.js 2>&1 | tail -1 | awk '{print $NF}')
  t=$(pin "$NEONJS" --adaptive -e "var ONLY='$b',TARGET_MS=$MS" bench/micro.js 2>&1 | tail -1 | awk '{print $NF}')
  v=-
  if command -v "$NODE" >/dev/null 2>&1; then v=$(pin "$NODE" bench/micro.js "$b" 2>&1 | tail -1 | awk '{print $NF}'); fi
  printf '%-20s %10s %10s %10s\n' "$b" "$a" "$t" "$v"
done
