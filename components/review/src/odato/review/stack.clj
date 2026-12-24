(ns odato.review.stack
  "Stacks of pull requests (specs/owldesk/stack.allium): added from the link
  of any of their pull requests, their first layers reviewed at once and the
  others one at a time, on the operator's word.

  A stack and the layers last read outlive the process. The reviews are not
  the stack's: a layer finds its own by its pull request."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [odato.access.interface :as access]
            [odato.db.interface :as db]
            [odato.events.interface :as events]
            [odato.github.interface :as github]
            [odato.owllie.interface :as owllie]
            [odato.review.core :as core]
            [odato.review.settings :as settings]
            [odato.time.interface :as t]))

(def timing
  "The spec's constants, and how soon opening a stack's page reads it again."
  {:read-interval-ms (t/hours 1)
   :page-read-interval-ms 20000})

(def first-layers
  "How many open layers, from the bottom, are reviewed without being asked
  for."
  3)

(defn- durable [sys] (db/durable (:store sys)))
(defn- volatile [sys] (db/volatile* (:store sys)))
(defn- now [sys] (t/now-ms (:clock sys)))
(defn- emit! [sys event] (events/publish! (:bus sys) event))

(defn- submit!
  "Runs `f` on the installation's executor, or here when there is none (a
  test)."
  [sys f]
  (if-let [executor ^java.util.concurrent.ExecutorService (:executor sys)]
    (.submit executor ^Runnable (fn []
                                  (try (f) (catch Throwable e
                                             (log/warn e "a stack task failed")))))
    (f)))

(defn stack-id
  "What a stack is kept under: `owner/name/number`, in lower case."
  [{:keys [owner name number]}]
  (str/lower-case (str owner "/" name "/" number)))

;; ------------------------------------------------------------------ reading

(defn- rows [sys] (db/all (db/db (durable sys)) :stack/id))

(defn- row [sys id] (db/entity-map (db/db (durable sys)) :stack/id id))

(defn- refusal-id [id pull-request] (str id " " (core/pull-request-key pull-request)))

(defn- refusal-of [sys id pull-request]
  (:stack-refusal/reason (db/entity-map (db/db (volatile sys)) :stack-refusal/id
                                        (refusal-id id pull-request))))

(defn- layer-view [sys id repository added-at latest layer]
  (let [pull-request {:repository repository :number (:number layer)}
        review (get latest (core/pull-request-key pull-request))
        reviewed? (= :done (:state review))
        read-sha (get-in review [:run :head-sha])]
    (assoc layer
           :pull-request pull-request
           :review review
           :reviewed? reviewed?
           :in-review? (boolean (and review (core/active? review)))
           :new? (boolean (and (nil? review) (:found-at layer) (> (:found-at layer) added-at)))
           :outdated? (boolean (and reviewed? read-sha (:head-sha layer)
                                    (not= read-sha (:head-sha layer))))
           :refusal (refusal-of sys id pull-request))))

(defn- view [sys latest row]
  (let [id (:stack/id row)
        repository {:owner (:stack/owner row) :name (:stack/name row)}]
    {:id id
     :repository repository
     :number (:stack/number row)
     :base-ref (:stack/base-ref row)
     :reading (:stack/reading row)
     :read-at (:stack/read-at row)
     :added-at (:stack/added-at row)
     :layers (mapv #(layer-view sys id repository (:stack/added-at row) latest %) (:stack/layers row))}))

(defn stacks
  "Every stack, the most recently added first."
  [sys]
  (let [latest (core/latest-reviews sys)]
    (->> (rows sys)
         (map #(view sys latest %))
         (sort-by (juxt (comp - :added-at) :id))
         vec)))

(defn stack [sys id]
  (when-let [r (row sys (str/lower-case (str id)))]
    (view sys (core/latest-reviews sys) r)))

;; ---------------------------------------------------------------- launching

(defn- launch-layer!
  "Asks for a review of one layer, and keeps the refusal, if it is one, to be
  said on the layer."
  [sys id pull-request]
  (let [outcome (core/review-pull-request! sys pull-request)]
    (db/put! (volatile sys) :stack-refusal/id (refusal-id id pull-request)
             {:stack-refusal/reason (:refusal outcome)})
    outcome))

(defn- launch-first-layers!
  "FirstLayersReviewed: the lowest open layers, those already reviewed or in
  review passed over without another taking their place."
  [sys id]
  (doseq [layer (->> (:layers (stack sys id))
                     (filter #(= :open (:state %)))
                     (take first-layers))
          :when (not (or (:reviewed? layer) (:in-review? layer)))]
    (launch-layer! sys id (:pull-request layer)))
  (emit! sys {:type :review/stack-changed :stack id}))

(defn review-layer!
  "OperatorReviewsLayer: `{:ok true :run-id ...}` or `{:ok false :refusal
  ...}`, as for any launch."
  [sys id number]
  (let [s (stack sys id)
        layer (first (filter #(= number (:number %)) (:layers s)))
        outcome (cond
                  (nil? layer) {:ok false :refusal :no-such-layer}
                  (not= :open (:state layer)) {:ok false :refusal :layer-not-open}
                  :else (launch-layer! sys (:id s) (:pull-request layer)))]
    (emit! sys {:type :review/stack-changed :stack (:id s)})
    outcome))

;; ------------------------------------------------------------------ reading

(defn- fetch
  "Asks GitHub for a stack: `{:stack ...}`, `{:gone true}`, or
  `{:failure ...}` when it did not answer."
  [sys repository number]
  (let [answer (github/stack (:github sys) (assoc repository :stack-number number))]
    (settings/observe-budget! sys answer)
    (cond
      (:stack answer) answer
      (= :not-found (:failure answer)) {:gone true}
      :else {:failure (or (:failure answer) :budget-spent)})))

(defn- facts
  "What a reading makes of a stack. A layer among `known` keeps when it was
  first found."
  [sys known read]
  {:stack/base-ref (:base-ref read)
   :stack/layers (let [found-at (into {} (map (juxt :number :found-at)) known)]
                   (mapv #(assoc % :found-at (get found-at (:number %) (now sys))) (:layers read)))
   :stack/reading :current
   :stack/read-at (now sys)})

(defn read!
  "Reads one stack again, on this thread. A reading that fails leaves the
  layers last read. Nothing is read without a credential or a budget."
  [sys id]
  (when (and (access/usable? sys :github) (access/budget-available? sys))
    (when-let [r (row sys id)]
      (let [answer (fetch sys {:owner (:stack/owner r) :name (:stack/name r)} (:stack/number r))]
        ;; Removed while GitHub was answering: it stays removed.
        (when (row sys id)
          (db/put! (durable sys) :stack/id id
                   (cond
                     (:stack answer) (facts sys (:stack/layers r) (:stack answer))
                     (:gone answer) {:stack/reading :gone :stack/read-at (now sys)}
                     :else {:stack/reading :failed :stack/read-at (now sys)}))
          (emit! sys {:type :review/stack-changed :stack id}))))))

(defn- due? [sys r]
  (and (not= :gone (:stack/reading r))
       (some #(= :open (:state %)) (:stack/layers r))
       (<= (+ (:stack/read-at r) (:read-interval-ms timing)) (now sys))))

(defn refresh!
  "StackReadDue: reads the stacks that are due, or every one with `force?`."
  ([sys] (refresh! sys {}))
  ([sys {:keys [force?]}]
   (doseq [r (rows sys) :when (or force? (due? sys r))]
     (read! sys (:stack/id r)))))

(defn read-soon!
  "Opening a stack's page reads it again, unless that happened just now."
  [sys id]
  (when-let [r (row sys (str/lower-case (str id)))]
    (when (<= (+ (:stack/read-at r) (:page-read-interval-ms timing)) (now sys))
      (submit! sys #(read! sys (:stack/id r))))))

;; ------------------------------------------------------------------- adding

(defn add!
  "OperatorAddsStack, from the link of any of its pull requests: `{:ok true
  :id ...}`, or `{:ok false :refusal ...}` and nothing is recorded. A stack
  already there is read again, and launches nothing."
  [sys url]
  (let [pull-request (owllie/parse-pull-request-url url)]
    (cond
      (nil? pull-request) {:ok false :refusal :invalid-pull-request-url}
      (not (access/usable? sys :github)) {:ok false :refusal :github-unavailable}
      :else
      (let [{:keys [repository number]} pull-request
            found (github/stack-of (:github sys) (assoc repository :number number))
            _ (settings/observe-budget! sys found)
            stack-number (:stack-number found)
            id (when stack-number (stack-id (assoc repository :number stack-number)))]
        (cond
          (or (:failure found) (:retry found)) {:ok false :refusal :stack-unreadable}
          (nil? stack-number) {:ok false :refusal :pull-request-not-stacked}
          (row sys id) (do (read! sys id) {:ok true :id id})
          :else
          (let [answer (fetch sys repository stack-number)]
            (cond
              (:gone answer) {:ok false :refusal :pull-request-not-stacked}
              (:failure answer) {:ok false :refusal :stack-unreadable}
              :else
              (do (db/put! (durable sys) :stack/id id
                           (merge (facts sys nil (:stack answer))
                                  {:stack/owner (:owner repository)
                                   :stack/name (:name repository)
                                   :stack/number stack-number
                                   :stack/added-at (now sys)}))
                  (launch-first-layers! sys id)
                  {:ok true :id id}))))))))

(defn stack-refusal
  "Why the stack was not added when `review!` asked for it, or nil."
  [sys id]
  (:stack-refusal/reason (db/entity-map (db/db (volatile sys)) :stack-refusal/id id)))

(defn review!
  "OperatorReviewsStack, from a list of pull requests: adds the stack `id`
  through one of its pull requests, as `add!` does, and keeps the refusal, if
  it is one, to be said on the stack."
  [sys id pull-request]
  (let [{:keys [refusal] :as outcome} (add! sys (owllie/pull-request-url pull-request))]
    (db/put! (volatile sys) :stack-refusal/id id {:stack-refusal/reason refusal})
    (when refusal (emit! sys {:type :review/refused}))
    outcome))

(defn remove!
  "OperatorRemovesStack: forgets the listing. Its reviews stay."
  [sys id]
  (when-let [eid (db/lookup (db/db (durable sys)) :stack/id (str/lower-case (str id)))]
    (db/transact! (durable sys) [(db/retract-entity eid)])
    (emit! sys {:type :review/stack-changed :stack id}))
  {:ok true})
