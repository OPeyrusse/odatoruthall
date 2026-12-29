# odatoruthall

- `README.md`: how to run, test and build, and the bricks of the workspace.
- `specs/README.md`: read it before changing behaviour. The spec changes with the code.

## Working on the Clojure code

- Work from the REPL, with the `clojure-repl` skill: try a function before
  writing it into a file, look at the running system rather than guess its
  state, reload what changed, run the tests of that namespace.
- Before a commit, run the whole suite cold: `clojure -M:dev:test`. A REPL
  still holds what the files no longer define.
