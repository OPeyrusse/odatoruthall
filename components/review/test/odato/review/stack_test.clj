(ns odato.review.stack-test
  "Stacks, as specs/owldesk/stack.allium has them: adding one, its first
  layers reviewed, the next ones asked for, and reading it again."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [odato.github.interface :as github]
            [odato.owllie.interface :as owllie]
            [odato.review.interface :as review]
            [odato.testing :as testing]
            [odato.time.interface :as t]))

(def widget {:owner "acme" :name "widget"})
(def results {:owner "acme" :name "owllie-results"})
(def id "acme/widget/3")

(defn- url [number] (str "https://github.com/acme/widget/pull/" number))

(defn- layers [& specs]
  (vec (map-indexed (fn [i [number state sha]]
                      {:position (inc i) :number number :title (str "Layer " number)
                       :state (or state :open) :draft false :head-sha (or sha (str "sha" number))})
                    specs)))

(defn- stack-of [& specs] {:number 3 :base-ref "main" :layers (apply layers specs)})

(def six (stack-of [10 :merged] [11] [12] [13] [14] [15]))

(defn- system
  ([] (system [six]))
  ([stacks]
   (let [sys (testing/connected!
              {:github {:repositories {"acme/owllie-results" {:files #{".owllie-results"}} "acme/widget" {}}
                        :pull-request-details (into {} (for [n (range 10 20)]
                                                         [(str "acme/widget#" n) {:title (str "Layer " n) :state :open}]))
                        :stacks {"acme/widget" stacks}}})
         sys (assoc sys :launchers {:scheduled-task (owllie/mock-launcher (fn [_] {:session-url "s"}))})]
     (review/ensure-defaults! sys)
     (review/save-settings! sys {:results-repository "acme/owllie-results" :brain-ref ""
                                 :launcher :scheduled-task :keep-runs 3
                                 :closed-retention-ms (t/days 14) :failed-retention-ms (t/days 3)})
     (review/check-results-repository! sys)
     sys)))

(defn- launched [sys] (sort (map (comp :number :pull-request) (review/reviews sys))))

(defn- finish!
  "The latest review of a layer ends, having read `sha`."
  [sys number sha]
  (let [r (first (filter #(= number (get-in % [:pull-request :number])) (review/reviews sys)))]
    (github/mock-write-branch!
     (:github sys) results (get-in r [:launch :branch])
     {"owllie/process.json" (json/write-str {:schema "owllie-run/2" :pull_request {:head_sha sha} :phases []})
      "owllie/status.json" (json/write-str {:state "done" :updated_at "2026-09-15T10:40:00Z"})})
    (review/read-results! sys)))

(defn- layer [sys number]
  (first (filter #(= number (:number %)) (:layers (review/stack sys id)))))

(deftest adding-a-stack-reviews-its-first-open-layers
  (let [sys (system)]
    (testing "any pull request of the stack leads to it"
      (is (= {:ok true :id id} (review/add-stack! sys (url 14)))))
    (is (= [10 11 12 13 14 15] (map :number (:layers (review/stack sys id)))) "from the bottom up")
    (is (= [11 12 13] (launched sys)) "the merged one is passed over")
    (testing "added again, it launches nothing"
      (is (= {:ok true :id id} (review/add-stack! sys (url 11))))
      (is (= 1 (count (review/stacks sys))))
      (is (= [11 12 13] (launched sys))))))

(deftest a-layer-already-reviewed-is-not-reviewed-again
  (let [sys (system)]
    (review/launch! sys {:url (url 12)})
    (finish! sys 12 "sha12")
    (review/add-stack! sys (url 12))
    (is (= [11 12 13] (launched sys)) "and no layer further up takes its place")
    (is (:reviewed? (layer sys 12)))))

(deftest a-stack-that-cannot-be-added-records-nothing
  (let [sys (system)]
    (is (= :invalid-pull-request-url (:refusal (review/add-stack! sys "https://github.com/acme/widget"))))
    (is (= :pull-request-not-stacked (:refusal (review/add-stack! sys (url 19)))))
    (is (= :stack-unreadable
           (:refusal (review/add-stack! (system [(assoc six :failure :service-error)]) (url 11)))))
    (is (= :github-unavailable (:refusal (review/add-stack! (testing/system) (url 11)))))
    (is (empty? (review/stacks sys)))
    (is (empty? (launched sys)))))

(deftest the-next-layers-wait-for-the-operator
  (let [sys (system)]
    (review/add-stack! sys (url 11))
    (is (:ok (review/review-layer! sys id 15)) "in any order")
    (is (= [11 12 13 15] (launched sys)))
    (is (:in-review? (layer sys 15)))
    (testing "a refusal is kept on its layer"
      (is (= :already-reviewing (:refusal (review/review-layer! sys id 15))))
      (is (= :already-reviewing (:refusal (layer sys 15))))
      (is (nil? (:refusal (layer sys 14)))))
    (is (= :layer-not-open (:refusal (review/review-layer! sys id 10))))
    (is (= :no-such-layer (:refusal (review/review-layer! sys id 99))))
    (testing "one reviewed can be reviewed again, which clears the refusal"
      (finish! sys 15 "sha15")
      (is (:ok (review/review-layer! sys id 15)))
      (is (nil? (:refusal (layer sys 15)))))))

(deftest a-stack-with-no-launcher-is-followed-all-the-same
  (let [sys (assoc (system) :launchers {})]
    (is (:ok (review/add-stack! sys (url 11))))
    (is (empty? (launched sys)))
    (is (= [nil :launcher-unavailable :launcher-unavailable :launcher-unavailable nil nil]
           (map :refusal (:layers (review/stack sys id)))))))

(deftest a-stack-that-changes-launches-nothing
  (let [sys (system)]
    (review/add-stack! sys (url 11))
    (finish! sys 11 "sha11")
    (is (not (:outdated? (layer sys 11))))
    (github/mock-set-stacks! (:github sys) widget [(stack-of [11 :open "moved"] [13] [12] [16])])
    (testing "it is read again once an hour"
      (testing/tick! sys (t/minutes 30))
      (review/tick! sys)
      (is (= 6 (count (:layers (review/stack sys id)))))
      (testing/tick! sys (t/minutes 31))
      (review/tick! sys)
      (is (= [11 13 12 16] (map :number (:layers (review/stack sys id))))))
    (is (:outdated? (layer sys 11)))
    (is (= [11 12 13] (launched sys)))))

(deftest a-stack-refreshed-shows-what-was-added
  (let [sys (system)
        new-layers #(map :number (filter :new? (:layers (review/stack sys id))))]
    (review/add-stack! sys (url 11))
    (is (empty? (new-layers)) "nothing is new when the stack is added")
    (github/mock-set-stacks! (:github sys) widget
                             [(stack-of [10 :merged] [11] [12] [13] [14] [15] [16] [17])])
    (testing/tick! sys (t/minutes 1))
    (review/refresh-stack! sys id)
    (is (= [16 17] (new-layers)))
    (is (= [11 12 13] (launched sys)) "and wait for the operator")
    (testing "they stay new from one reading to the next, until reviewed"
      (testing/tick! sys (t/minutes 1))
      (review/refresh-stack! sys id)
      (review/review-layer! sys id 16)
      (is (= [17] (new-layers))))))

(deftest a-failed-reading-keeps-the-layers
  (let [sys (system)
        reading (fn [] (testing/tick! sys (t/hours 2)) (review/tick! sys)
                  ((juxt :reading (comp count :layers)) (review/stack sys id)))]
    (review/add-stack! sys (url 11))
    (github/mock-set-stacks! (:github sys) widget [(assoc six :failure :service-error)])
    (is (= [:failed 6] (reading)))
    (github/mock-set-stacks! (:github sys) widget [six])
    (is (= [:current 6] (reading)) "it is read again when next due")
    (github/mock-set-stacks! (:github sys) widget [])
    (is (= [:gone 6] (reading)))
    (testing "a stack gone is not read again on its own"
      (github/mock-set-stacks! (:github sys) widget [six])
      (is (= [:gone 6] (reading)))
      (review/read-now! sys)
      (is (= :current (:reading (review/stack sys id)))))))

(deftest a-stack-is-kept-until-it-is-removed
  (let [file (doto (java.io.File/createTempFile "stacks" ".edn") (.delete))
        sys (testing/connected! {:file (str file)
                                 :github {:stacks {"acme/widget" [six]}}})]
    (try
      (review/ensure-defaults! sys)
      (review/add-stack! sys (url 11))
      (let [again (testing/connected! {:file (str file)})]
        (is (= [10 11 12 13 14 15] (map :number (:layers (review/stack again (str/upper-case id)))))))
      (finally (.delete file))))
  (let [sys (system)]
    (review/add-stack! sys (url 11))
    (review/remove-stack! sys id)
    (is (empty? (review/stacks sys)))
    (is (= [11 12 13] (launched sys)) "its reviews stay")))
