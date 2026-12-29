(ns odato.repl
  "Driving the application from a REPL, on the demo data.

  A running system holds the settings, credentials included, and prints to half
  a megabyte: only `system` answers it, the others say something short."
  (:require [clojure.test :as test]
            [odato.server.main :as main]))

(defn system
  "The running system, or nil. Read a part of it, never print it whole."
  []
  (:sys @@#'main/running))

(defn start!
  "Starts the server on the scripted data, whatever the environment says: no
  credential is read, and the store stays in memory. A server already running
  in this process is left alone, and the answer says which data it is on."
  ([] (start! {}))
  ([{:keys [port] :or {port 7778}}]
   (if-let [sys (system)]
     {:already-running (if (:demo (:settings sys)) :demo-data :real-data)}
     (do (main/start! {:port port :demo true})
         {:started (str "http://localhost:" port)}))))

(defn stop! []
  (main/stop!)
  :stopped)

(defn restart!
  "Needed after a change to a protocol, a record, or what `create` wires."
  ([] (restart! {}))
  ([options]
   (stop!)
   (start! options)))

(defn test!
  "Reloads test namespaces and runs them: `(test! 'odato.worklog.interface-test)`.
  The code under test is not reloaded; `require` it with `:reload` first."
  [& nss]
  (doseq [n nss] (require n :reload))
  (select-keys (apply test/run-tests nss) [:test :pass :fail :error]))
