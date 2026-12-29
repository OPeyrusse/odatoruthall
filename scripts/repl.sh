#!/bin/sh
# An nREPL on the development classpath, for whoever works on the code from a
# shell; ./scripts/repl-eval.sh talks to it.
#
#   ./scripts/repl.sh          use the REPL already listening, or start one
#   ./scripts/repl.sh stop     stop the one this script started
#
# A REPL started here gets none of the variables of .env.example: no
# credential, and nothing to write to. nREPL comes in through -Sdeps rather
# than deps.edn, which would call for a new deps-lock.json.
set -eu

NREPL_VERSION=1.8.0

cd "$(dirname "$0")/.."
pid_file=target/nrepl.pid
log=target/nrepl.log

command -v bb >/dev/null || {
    echo "Babashka (bb) is needed: https://babashka.org" >&2
    exit 1
}

listening() {
    [ -s .nrepl-port ] &&
        bb -e "(.close (java.net.Socket. \"127.0.0.1\" $(cat .nrepl-port)))" >/dev/null 2>&1
}

case "${1:-start}" in
start) ;;
stop)
    if [ ! -s "$pid_file" ]; then
        echo "no REPL started by this script"
        exit 0
    fi
    pid=$(cat "$pid_file")
    # The pid may have been given to another process since.
    if ps -p "$pid" -o args= 2>/dev/null | grep -q nrepl.cmdline; then
        kill "$pid"
        rm -f .nrepl-port
        echo "stopped"
    fi
    rm -f "$pid_file"
    exit 0
    ;;
*)
    echo "usage: $0 [start|stop]" >&2
    exit 64
    ;;
esac

if listening; then
    echo "nREPL already on port $(cat .nrepl-port)"
    exit 0
fi

mkdir -p target
rm -f .nrepl-port
for name in $(sed -n 's/^\([A-Z0-9_]*\)=.*/\1/p' .env.example); do
    unset "$name"
done

# An alias of its own, listed last: the main options of :test would win over
# a -m on the command line.
nohup clojure -Sdeps "{:aliases {:nrepl {:extra-deps {nrepl/nrepl {:mvn/version \"$NREPL_VERSION\"}}
                                 :main-opts [\"-m\" \"nrepl.cmdline\"]}}}" \
    -M:dev:test:nrepl >"$log" 2>&1 </dev/null &
pid=$!
echo "$pid" >"$pid_file"

# The first start downloads the dependencies.
tries=0
while [ ! -s .nrepl-port ]; do
    tries=$((tries + 1))
    if ! kill -0 "$pid" 2>/dev/null || [ "$tries" -gt 180 ]; then
        echo "the REPL did not start:" >&2
        tail -n 20 "$log" >&2
        exit 1
    fi
    sleep 1
done
echo "nREPL started on port $(cat .nrepl-port), log in $log"
