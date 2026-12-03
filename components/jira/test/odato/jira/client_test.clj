(ns odato.jira.client-test
  "What the real client does when Jira Cloud throttles the account."
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [odato.jira.interface :as jira]
            [odato.time.interface :as t])
  (:import (com.sun.net.httpserver HttpHandler HttpServer)
           (java.net InetSocketAddress)))

(def today (t/parse-day "2026-09-15"))

(defn- serving
  "Runs `f` with a client against a local Jira that gives the answers in
  `answers` in turn, the last one to every call after it. Answers `f`'s result
  and the number of calls Jira saw."
  [answers retry f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        calls (atom 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [n (dec (swap! calls inc))
                              {:keys [status headers body]} (nth answers n (last answers))
                              bytes (.getBytes (json/write-str (or body {})) "UTF-8")]
                          (doseq [[k v] (assoc headers "content-type" "application/json")]
                            (.add (.getResponseHeaders exchange) k v))
                          (.sendResponseHeaders exchange status (count bytes))
                          (doto (.getResponseBody exchange) (.write bytes) (.close))))))
    (.start server)
    (try
      [(f (jira/client {:base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
                        :email "ada@acme.test" :token "t" :timeout-ms 5000
                        :retry retry}))
       @calls]
      (finally (.stop server 0)))))

(defn- write [client]
  (jira/write-worklog client {:issue "ABC-1" :started-at today
                              :duration-ms (t/hours 1)}))

(deftest a-throttled-write-is-made-again-once-jira-allows-it
  (testing "after the seconds Jira asks for"
    (let [[answer calls] (serving [{:status 429 :headers {"retry-after" "0"}}
                                   {:status 429 :headers {"retry-after" "0"}}
                                   {:status 201 :body {:id 77}}]
                                  nil write)]
      (is (= {:worklog-id "77"} answer))
      (is (= 3 calls))))
  (testing "or after a growing wait when Jira does not say"
    (let [[answer calls] (serving [{:status 429}
                                   {:status 201 :body {:id 78}}]
                                  {:base-backoff-ms 1} write)]
      (is (= {:worklog-id "78"} answer))
      (is (= 2 calls)))))

(deftest a-write-jira-keeps-throttling-is-given-up
  (let [[answer calls] (serving [{:status 429 :headers {"retry-after" "0"}}]
                                {:max-retries 2} write)]
    (is (= {:failure :worklog-refused} answer))
    (is (= 3 calls) "the first call and two more")))

(deftest a-refusal-is-not-made-again
  (let [[answer calls] (serving [{:status 400}] nil write)]
    (is (= {:failure :worklog-refused} answer))
    (is (= 1 calls))))
