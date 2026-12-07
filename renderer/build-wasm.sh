#!/bin/sh
set -eu

renderer_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$renderer_dir"
output=${1:-"$renderer_dir/build/wasm"}
bindgen=${WASM_BINDGEN:-wasm-bindgen}
if [ "$("$bindgen" --version)" != "wasm-bindgen 0.2.130" ]; then
    echo "wasm-bindgen 0.2.130 is required (matching Cargo.lock)" >&2
    exit 1
fi

"${CARGO:-cargo}" rustc --locked --lib --release --target wasm32-unknown-unknown \
    --crate-type cdylib -- -C strip=none -C link-arg=--max-memory=536870912
"$bindgen" "${CARGO_TARGET_DIR:-target}/wasm32-unknown-unknown/release/nativekit_renderer.wasm" \
    --target web --out-dir "$output" --out-name renderer
