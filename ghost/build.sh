#!/bin/sh
# ghost.c から src/main/resources/ghost.wasm を作り直します。clang 18 と wasm-ld が要ります。
# Mac では brew install llvm lld で入り、CC=$(brew --prefix llvm)/bin/clang を付けて実行します。
set -eu
cd "$(dirname "$0")"
"${CC:-clang}" --target=wasm32 -mcpu=mvp -O2 -Wall -Wextra -Werror -nostdlib -fno-builtin \
  -Wl,--no-entry -Wl,--strip-all -Wl,-z,stack-size=16384 \
  -o ../src/main/resources/ghost.wasm ghost.c
