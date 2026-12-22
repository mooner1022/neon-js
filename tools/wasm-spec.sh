#!/usr/bin/env bash
# The WebAssembly spec tests for NeonWasm (neonwasm's SpecTest, docs/NEONWASM.md): the core tests of WebAssembly/spec
# at CI's revision (WASM_SPEC_COMMIT in .github/workflows/ci.yml) in third_party/wasm-spec, its SIMD tests
# (test/core/simd) among them, and the tail call proposal's two files of WebAssembly/tail-call
# (WASM_TAIL_CALL_COMMIT) in third_party/wasm-spec-tail-call, converted by `wasm-tools json-from-wast` into
# build/wasm-spec/<name>/ (<name>.json and its modules). Converted again when a revision or wasm-tools' version
# changes. Without wasm-tools, says so and converts nothing (SpecTest then skips).
#
# Environment: WASM_TOOLS (default: wasm-tools on the PATH; `cargo install wasm-tools --locked`, or a release binary
# as CI takes, at WASM_TOOLS_VERSION in ci.yml)
set -euo pipefail

cd "$(dirname "$0")/.."
SPEC=third_party/wasm-spec
TAIL=third_party/wasm-spec-tail-call
OUT=build/wasm-spec
WASM_TOOLS=${WASM_TOOLS:-wasm-tools}
commit=${WASM_SPEC_COMMIT:-$(sed -n 's/^ *WASM_SPEC_COMMIT: *//p' .github/workflows/ci.yml)}
tail_commit=${WASM_TAIL_CALL_COMMIT:-$(sed -n 's/^ *WASM_TAIL_CALL_COMMIT: *//p' .github/workflows/ci.yml)}

# fetch <directory> <repository> <commit>: the repository's test/core at the commit
fetch() {
  if [ "$(git -C "$1" rev-parse HEAD 2>/dev/null || true)" != "$3" ]; then
    echo "$2's tests at $3 into $1"
    rm -rf "$1"
    git init -q "$1"
    git -C "$1" sparse-checkout set test/core
    git -C "$1" fetch -q --depth 1 --filter=blob:none "https://github.com/$2.git" "$3"
    git -C "$1" checkout -q FETCH_HEAD
  fi
}
fetch "$SPEC" WebAssembly/spec "$commit"
fetch "$TAIL" WebAssembly/tail-call "$tail_commit"

if ! command -v "$WASM_TOOLS" >/dev/null 2>&1; then
  echo "(no $WASM_TOOLS: the WebAssembly spec tests are not converted; neonwasm's SpecTest skips them)"
  exit 0
fi
stamp="$commit $tail_commit simd $("$WASM_TOOLS" --version)"
if [ -f "$OUT/.stamp" ] && [ "$(cat "$OUT/.stamp")" = "$stamp" ]; then exit 0; fi

rm -rf "$OUT"
# (test/core's own files and those of its simd/ directory; of the proposal, the files that are its own)
for f in "$SPEC"/test/core/*.wast "$SPEC"/test/core/simd/*.wast "$TAIL"/test/core/return_call.wast "$TAIL"/test/core/return_call_indirect.wast; do
  n=$(basename "$f" .wast)
  mkdir -p "$OUT/$n"
  "$WASM_TOOLS" json-from-wast "$f" -o "$OUT/$n/$n.json" --wasm-dir "$OUT/$n"
done
echo "$stamp" > "$OUT/.stamp"
echo "WebAssembly spec tests converted into $OUT ($(ls "$OUT" | wc -l) files)"
