#!/bin/sh
# Evaluates Clojure in the REPL named by .nrepl-port. Needs Babashka.
#
#   ./scripts/repl-eval.sh '(+ 1 2)'
#   ./scripts/repl-eval.sh <<'EOF'     several forms, no shell quoting
#   ...
#   EOF
set -eu

cd "$(dirname "$0")/.."

if [ ! -s .nrepl-port ]; then
    echo "no REPL here: run ./scripts/repl.sh first" >&2
    exit 1
fi

# clojure-mcp-light v0.2.3
exec bb -Sdeps '{:deps {io.github.bhauman/clojure-mcp-light
                        {:git/url "https://github.com/bhauman/clojure-mcp-light.git"
                         :git/sha "aa29071c5932f5e79210d391d7397249f1435e82"}}}' \
    -m clojure-mcp-light.nrepl-eval --port "$(cat .nrepl-port)" "$@"
