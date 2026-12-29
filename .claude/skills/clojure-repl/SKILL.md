---
name: clojure-repl
description: Evaluate Clojure in a live REPL of odatoruthall. Use when writing, changing, debugging or testing its Clojure code, or to look at the state of the running application.
---

# The REPL

Run from the root of odatoruthall:

```sh
./scripts/repl.sh          # uses the REPL already listening, or starts one
./scripts/repl-eval.sh <<'EOF'
(require '[odato.repl :as r])
(r/start!)
EOF
```

`repl.sh` says which of the two it did:

- **started**: yours. It has the demo data and no credential. Stop it at the
  end with `./scripts/repl.sh stop`.
- **already**: maybe the user's own. It can hold their credentials and
  their real worklog. Only read from it, reload code and run tests. Ask before
  anything that writes to GitHub, Jira or the store, and before `r/stop!` or
  `r/restart!`. There, `r/start!` may answer `{:already-running :real-data}`:
  `r/system` is then their real system, not the demo.

## What to evaluate

| To | Evaluate |
|---|---|
| start the server on the demo data, port 7778 | `(r/start!)` |
| look at the state | `(count (odato.collector.interface/pull-requests (r/system)))` |
| see what just happened | `(map :type (odato.events.interface/recent (:bus (r/system))))` |
| reload a changed namespace | `(require 'odato.worklog.core :reload)` |
| run the tests of a namespace | `(r/test! 'odato.worklog.interface-test)` |
| get an installation to experiment on | `(odato.testing/configured!)`, after requiring `odato.testing` |

## The loop

1. Call the function as it is, on real-looking data, to see what it does.
2. Try the new version in the REPL, then write it into the file.
3. Reload the namespace, and call it again from the file's version.
4. Run its tests with `r/test!`.
5. Before a commit, run `clojure -M:dev:test`, in a fresh process.

## Traps

- **Never print the system or its `:settings`**: they hold the credentials, and
  half a megabyte of data. Select keys, count, or `(take 3 …)`.
- **An error still exits with 0.** Read the output; `(ex-data *e)` has more.
- **A missing parenthesis is repaired silently.** Check that the form that ran is
  the one you meant.
- **`:reload` reloads one namespace.** Most interfaces call `core` through its
  vars, so reloading `core` is enough. An interface that copies a value
  (`(def defaults core/defaults)`) has to be reloaded after it.
- **After a change to a `defprotocol` or a `defrecord`**, live instances keep the
  old class: "No implementation of method". Run `./scripts/repl.sh stop` and
  start again. `r/restart!` is enough for a change to what
  `odato.server.system/create` wires.
- **A deleted or renamed function stays defined.** `ns-unmap` it, or trust only
  the cold run.
- **A change to a `deps.edn`** needs a new REPL.
