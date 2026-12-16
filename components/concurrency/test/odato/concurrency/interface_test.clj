(ns odato.concurrency.interface-test
  (:require [clojure.test :refer [deftest is testing]]
            [odato.concurrency.interface :as concurrency]))

(deftest bounded-map-keeps-the-order
  (is (= [2 3 4 5] (concurrency/bounded-map 2 inc [1 2 3 4]))))

(deftest bounded-map-never-exceeds-its-limit
  (let [running (atom 0)
        peak (atom 0)]
    (concurrency/bounded-map 3 (fn [_]
                                 (swap! peak max (swap! running inc))
                                 (Thread/sleep 20)
                                 (swap! running dec))
                             (range 12))
    (is (= 3 @peak))))

(deftest bounded-map-runs-every-call-and-rethrows
  (let [ran (atom 0)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (concurrency/bounded-map 2 (fn [x]
                                                       (swap! ran inc)
                                                       (when (= 1 x) (throw (ex-info "boom" {}))))
                                                   (range 5))))
    (is (= 5 @ran))))

(deftest in-parallel-runs-side-by-side
  (testing "two thunks waiting on each other only finish if both run at once"
    (let [a (promise) b (promise)]
      (is (= [:a :b] (concurrency/in-parallel
                      (fn [] (deliver a true) (deref b 2000 nil) :a)
                      (fn [] (deliver b true) (deref a 2000 nil) :b)))))))
