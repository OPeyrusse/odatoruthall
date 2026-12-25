(ns odato.review.core
  "Reviews: launching one, what each one's state is, what the operator thinks
  of its findings, and removing the old ones."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [odato.access.interface :as access]
            [odato.config.interface :as config]
            [odato.db.interface :as db]
            [odato.events.interface :as events]
            [odato.github.interface :as github]
            [odato.owllie.interface :as owllie]
            [odato.review.results :as results]
            [odato.review.settings :as settings]
            [odato.time.interface :as t]))

(def timing
  "The spec's constants: when a launch that left no branch never started, when
  a silent run is stalled, and how often the branches are read."
  {:start-timeout-ms (t/minutes 5)
   :stall-after-ms (t/minutes 20)
   :active-read-interval-ms (t/minutes 1)
   :idle-read-interval-ms (t/minutes 10)
   :page-read-interval-ms 20000
   :fires-per-hour 30
   :pull-request-state-ttl-ms (t/hours 1)})

(def schema
  "The layout this installation reads. Another major version is shown with a
  warning: what can be read of it still is."
  "owllie-run/2")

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
                                             (log/warn e "a review task failed")))))
    (f)))

;; ------------------------------------------------------------------ reading

(defn- data [files path]
  (let [d (get-in files [path :data])]
    (when (map? d) d)))

(def ^:private step-statuses {"done" :done "failed" :failed "skipped" :skipped})

(defn- step-result
  "What a step's file says: `[:done|:failed|:skipped result]`, or nil when
  there is no file, or none that can be read."
  [files path]
  (let [d (get-in files [path :data])]
    (cond
      (string? d) [:done {:markdown d}]
      (map? d) [(get step-statuses (:status d) :done) d]
      :else nil)))

(defn- step-type
  "What a step's result is: `:report`, a text to read as it is, or `:blocks`
  when the process does not say, or says a type not known here."
  [step]
  (if (= "report" (:type step)) :report :blocks))

(def counted-severities
  "The severities counted step by step, the worst first: an info is not."
  ["blocker" "major" "minor"])

(defn- finding-counts
  "How many findings a step raised, by severity: `[{:severity :count}]`, the
  worst first, without the zeros. A finding merged into another counts for
  each step that raised it; one the checks rejected or dropped does not
  (specs/owldesk/review.allium, StepFindingsAreCounted)."
  [type result]
  (let [counts (when (not= :report type)
                 (frequencies
                  (for [block (:blocks result)
                        :when (and (map? block) (= "findings" (:type block)))
                        item (:items block)
                        :when (and (map? item)
                                   (contains? #{nil "kept" "merged"}
                                              (when (map? (:status item)) (:value (:status item)))))]
                    (:severity item))))]
    (vec (for [severity counted-severities
               :let [n (get counts severity)]
               :when n]
           {:severity severity :count n}))))

(defn steps
  "The steps of a process, phase by phase, each with the state read from its
  file and from where the run stands (specs/owldesk/review.allium,
  StepStatesAreReadFromTheirFiles)."
  [process files run-state]
  (let [phases (filter map? (:phases process))
        present? (fn [step] (some? (step-result files (:file step))))
        current (first (keep-indexed (fn [i phase] (when-not (every? present? (:steps phase)) i)) phases))]
    (vec
     (for [[i phase] (map-indexed vector phases)
           step (:steps phase)
           :when (map? step)
           :let [[result-state result] (step-result files (:file step))
                 file-there? (contains? files (:file step))]]
       {:phase (str (or (:id phase) i))
        :phase-title (or (:title phase) (:id phase))
        :id (str (:id step))
        :title (or (:title step) (:id step))
        :file (:file step)
        :type (step-type step)
        :result result
        :finding-counts (finding-counts (step-type step) result)
        :state (cond
                 result-state result-state
                 (= :running run-state) (if (= i current) :running :pending)
                 file-there? :unreadable
                 :else :not-run)}))))

(defn- run-state [status]
  (case (:state status) "running" :running "done" :done "failed" :failed nil))

(defn branch-view
  "What a run's branch says, from the files read off it: `{:branch :head
  :read-at :files}`. Reviews and tunings are read the same way."
  [{:keys [branch head read-at files]}]
  (let [process (data files results/process-file)
        status (data files results/status-file)
        state (run-state status)]
    {:branch branch
     :head head
     :read-at read-at
     :process process
     :schema (:schema process)
     :status status
     :state state
     :updated-at (t/parse-instant (:updated_at status))
     :error (when (map? (:error status)) (:error status))
     :headline (filter map? (:headline status))
     :links (filter map? (:links status))
     :summary-step (:summary_step process)
     :steps (steps process files state)}))

(defn- run-view [run]
  (when run
    (let [files (:review-run/files run)
          process (data files results/process-file)
          status (data files results/status-file)
          state (run-state status)]
      {:branch (:review-run/branch run)
       :head (:review-run/head run)
       :read-at (:review-run/read-at run)
       :head-sha (get-in process [:pull_request :head_sha])
       :process process
       :schema (:schema process)
       :status status
       :state state
       :updated-at (t/parse-instant (:updated_at status))
       :error (when (map? (:error status)) (:error status))
       :headline (filter map? (:headline status))
       :summary-step (:summary_step process)
       :steps (steps process files state)})))

(defn- launch-view [row]
  (when row
    {:run-id (:review-launch/run-id row)
     :branch (:review-launch/branch row)
     :title (:review-launch/title row)
     :results-repository {:owner (:review-launch/results-owner row)
                          :name (:review-launch/results-name row)}
     :brain-ref (:review-launch/brain-ref row)
     :status (:review-launch/status row)
     :fired-at (:review-launch/fired-at row)
     :session-url (:review-launch/session-url row)
     :refusal (:review-launch/refusal row)}))

(defn state
  "What a review is, now: `:starting`, `:running`, `:stalled`, `:done`,
  `:failed`, `:never-started`, or `:unreadable` when its branch holds no
  status that can be read."
  [{:keys [launch run asked-at]} now-ms]
  (let [{:keys [start-timeout-ms stall-after-ms]} timing]
    (if run
      (let [heartbeat (or (:updated-at run) asked-at)]
        (case (:state run)
          :done :done
          :failed :failed
          :running (if (and heartbeat (<= (+ heartbeat stall-after-ms) now-ms)) :stalled :running)
          :unreadable))
      (cond
        (= :refused (:status launch)) :never-started
        (> (+ (:fired-at launch) start-timeout-ms) now-ms) :starting
        :else :never-started))))

(defn active? [review] (contains? #{:starting :running} (:state review)))

(defn- launches [sys]
  (into {} (map (juxt :review-launch/run-id identity))
        (db/all (db/db (durable sys)) :review-launch/run-id)))

(defn- review-of [now-ms run-id launch run]
  (let [launch-pr (when launch
                    {:repository {:owner (:review-launch/owner launch) :name (:review-launch/name launch)}
                     :number (:review-launch/number launch)})
        run-pr (when run
                 {:repository {:owner (:review-run/owner run) :name (:review-run/name run)}
                  :number (:review-run/number run)})
        review {:run-id run-id
                :launch (launch-view launch)
                :run (run-view run)
                :asked-at (owllie/run-id-instant run-id)
                :pull-request (or launch-pr run-pr)}
        title (get-in review [:run :process :title])]
    (assoc review
           :state (state review now-ms)
           :title (or (when (string? title) title) (get-in review [:launch :title])))))

(defn reviews
  "Every review the installation knows of — launched here, or found on a
  branch — the most recently asked for first."
  [sys]
  (let [launched (launches sys)
        read (results/runs sys)
        now-ms (now sys)]
    (->> (into (set (keys launched)) (keys read))
         (map #(review-of now-ms % (get launched %) (get read %)))
         (sort-by :run-id #(compare %2 %1))
         vec)))

(defn review [sys run-id]
  (let [launch (get (launches sys) run-id)
        run (get (results/runs sys) run-id)]
    (when (or launch run)
      (review-of (now sys) run-id launch run))))

(defn pull-request-key [{:keys [repository number]}]
  (str (str/lower-case (str (:owner repository))) "/"
       (str/lower-case (str (:name repository))) "#" number))

(defn by-pull-request
  "Reviews grouped by pull request: `[{:pull-request :reviews [...]}]`, by
  repository then number, each group's reviews most recent first."
  [sys]
  (->> (reviews sys)
       (group-by (comp pull-request-key :pull-request))
       (map (fn [[_ rs]] {:pull-request (:pull-request (first rs)) :reviews rs}))
       (sort-by (fn [{:keys [pull-request]}]
                  [(str/lower-case (str (get-in pull-request [:repository :owner])))
                   (str/lower-case (str (get-in pull-request [:repository :name])))
                   (- (long (or (:number pull-request) 0)))]))
       vec))

(defn latest-reviews
  "The most recent review of every pull request reviewed, by its key."
  [sys]
  (into {} (map (fn [{:keys [pull-request reviews]}]
                  [(pull-request-key pull-request) (first reviews)]))
        (by-pull-request sys)))

(defn- refusal-of [sys pull-request]
  (:review-refusal/reason (db/entity-map (db/db (volatile sys)) :review-refusal/pull-request
                                         (pull-request-key pull-request))))

(defn- keep-refusal!
  "Keeps why a review of the pull request was refused; nil forgets it."
  [sys pull-request reason]
  (db/put! (volatile sys) :review-refusal/pull-request (pull-request-key pull-request)
           {:review-refusal/reason reason}))

(defn with-reviews
  "Where the review of each pull request stands (ReviewablePullRequest,
  specs/gitdesk/pull-request-review.allium)."
  [sys lines]
  (let [latest (latest-reviews sys)]
    (mapv (fn [{:keys [pull-request head-sha seen-at] :as line}]
            (let [review (get latest (pull-request-key pull-request))
                  reviewed? (= :done (:state review))
                  read-sha (get-in review [:run :head-sha])]
              (assoc line
                     :review review
                     :reviewed? reviewed?
                     :in-review? (boolean (and review (active? review)))
                     ;; A head commit seen before the review was asked for may
                     ;; be older than the one the review read: it says nothing.
                     :outdated? (boolean (and reviewed? read-sha head-sha seen-at
                                              (> (long seen-at) (long (:asked-at review)))
                                              (not= read-sha head-sha)))
                     :refusal (refusal-of sys pull-request))))
          lines)))

;; ---------------------------------------------------------------- launchers

(defn launcher [sys kind] (get-in sys [:launchers kind]))

(defn launcher-available? [sys kind] (some? (launcher sys kind)))

(defn fires-in-last-hour [sys]
  (let [since (- (now sys) (t/hours 1))]
    (count (filter #(> (long (:review-launch/fired-at % 0)) since)
                   (vals (launches sys))))))

;; ---------------------------------------------------------------- launching

(defn- fire! [sys run-id]
  (let [row (get (launches sys) run-id)
        request {:pull-request {:repository {:owner (:review-launch/owner row)
                                             :name (:review-launch/name row)}
                                :number (:review-launch/number row)}
                 :results-repository {:owner (:review-launch/results-owner row)
                                      :name (:review-launch/results-name row)}
                 :branch (:review-launch/branch row)
                 :brain-ref (:review-launch/brain-ref row)}
        answer (owllie/fire! (launcher sys (:review-launch/launcher row))
                             (owllie/request-block request))]
    (if (:failure answer)
      (db/put! (durable sys) :review-launch/run-id run-id
               {:review-launch/status :refused
                :review-launch/refusal (:failure answer)})
      (db/put! (durable sys) :review-launch/run-id run-id
               {:review-launch/status :fired
                :review-launch/session-url (:session-url answer)
                :review-launch/session-id (:session-id answer)}))
    ;; The branch appears about a minute later: read it at the active pace.
    (db/put! (volatile sys) :results-polling/scope :installation
             {:results-polling/next-read-at (+ (now sys) (:active-read-interval-ms timing))})
    (emit! sys {:type :review/fired :run-id run-id :failure (:failure answer)})))

(defn launch!
  "OperatorRequestsReview. Answers `{:ok true :run-id ...}` once the request is
  handed to the launcher, or `{:ok false :refusal ...}` — and a refused review
  sends nothing and records nothing."
  [sys {:keys [url brain-ref]}]
  (let [pull-request (owllie/parse-pull-request-url url)
        in-force (settings/current sys)
        brain-ref (if (str/blank? (str brain-ref)) (:brain-ref in-force) (str/trim brain-ref))
        status (delay (if (= :unchecked (settings/access-status sys))
                        (settings/check-results-repository! sys)
                        (settings/access-status sys)))
        in-flight (delay (some #(and (active? %)
                                     (= (pull-request-key (:pull-request %))
                                        (pull-request-key pull-request)))
                               (reviews sys)))
        details (delay (let [answer (github/pull-request
                                     (:github sys)
                                     (assoc (:repository pull-request) :number (:number pull-request)))]
                         (settings/observe-budget! sys answer)
                         answer))
        refusal (cond
                  (nil? pull-request) :invalid-pull-request-url
                  (and brain-ref (not (owllie/ref-name? brain-ref))) :invalid-brain-ref
                  (not (access/usable? sys :github)) :github-unavailable
                  (nil? (:results-repository in-force)) :no-results-repository
                  (not= :ready @status) :results-repository-not-ready
                  (not (launcher-available? sys (:launcher in-force))) :launcher-unavailable
                  @in-flight :already-reviewing
                  (>= (fires-in-last-hour sys) (:fires-per-hour timing)) :fire-limit-reached
                  (:failure @details) :pull-request-not-found
                  :else nil)]
    (if refusal
      ;; Nothing is announced: a refused review changes nothing on screen
      ;; but the refusal the operator is shown.
      {:ok false :refusal refusal}
      (let [run-id (owllie/new-run-id (now sys))
            results-repository (:results-repository in-force)]
        (db/transact! (durable sys)
                      [(cond-> {:review-launch/run-id run-id
                                :review-launch/branch (owllie/branch-name pull-request run-id)
                                :review-launch/owner (get-in pull-request [:repository :owner])
                                :review-launch/name (get-in pull-request [:repository :name])
                                :review-launch/number (:number pull-request)
                                :review-launch/results-owner (:owner results-repository)
                                :review-launch/results-name (:name results-repository)
                                :review-launch/launcher (:launcher in-force)
                                :review-launch/status :firing
                                :review-launch/fired-at (now sys)}
                         (get-in @details [:pull-request :title])
                         (assoc :review-launch/title (get-in @details [:pull-request :title]))
                         brain-ref (assoc :review-launch/brain-ref brain-ref))])
        ;; Wherever it was asked for, it answers a refusal said earlier.
        (keep-refusal! sys pull-request nil)
        (emit! sys {:type :review/launched :run-id run-id})
        (submit! sys #(fire! sys run-id))
        {:ok true :run-id run-id}))))

(defn launch-again!
  "OperatorRequestsAnotherReview: another run of the pull request a review is
  of, refused like any other launch. Answers as `launch!` does, or `{:ok false
  :refusal :no-such-review}`."
  [sys run-id brain-ref]
  (if-let [r (review sys run-id)]
    (launch! sys {:url (owllie/pull-request-url (:pull-request r)) :brain-ref brain-ref})
    {:ok false :refusal :no-such-review}))

(defn review-pull-request!
  "OperatorReviewsPullRequest, from a list of pull requests: answers as
  `launch!` does, and keeps a refusal to be said on the pull request's line —
  except that one is in flight already, which the line says by itself."
  [sys pull-request]
  (let [{:keys [refusal] :as outcome} (launch! sys {:url (owllie/pull-request-url pull-request)})]
    (when (and refusal (not= :already-reviewing refusal))
      (keep-refusal! sys pull-request refusal)
      (emit! sys {:type :review/refused}))
    outcome))

;; ------------------------------------------------------------------ polling

(declare read-all!)

(defn tick!
  "ResultsReadDue: the branches are read at the active pace while a review —
  or, as `elsewhere-active?` says, a tuning — is in flight, and at the idle
  pace otherwise."
  [sys elsewhere-active?]
  (results/ensure-defaults! sys)
  (let [due (:results-polling/next-read-at (results/polling sys))]
    (when (<= (long (or due 0)) (now sys))
      (let [interval (if (or elsewhere-active? (some active? (reviews sys)))
                       (:active-read-interval-ms timing)
                       (:idle-read-interval-ms timing))]
        (db/put! (volatile sys) :results-polling/scope :installation
                 {:results-polling/next-read-at (+ (now sys) interval)})
        (submit! sys #(read-all! sys))))))

(defn read-soon!
  "Opening a review page asks for a reading, unless one happened just now."
  [sys]
  (results/ensure-defaults! sys)
  (let [read-at (:results-polling/read-at (results/polling sys))]
    (when (or (nil? read-at) (<= (+ read-at (:page-read-interval-ms timing)) (now sys)))
      (submit! sys #(read-all! sys)))))

;; ----------------------------------------------------------------- findings

(defn findings
  "Every finding a review's steps show, by fingerprint, as `{:fingerprint
  :severity :location :quote :body :tags :status :step}` — the summary step's
  first, so a finding judged reads the way the summary put it."
  [review]
  (let [summary-id (get-in review [:run :summary-step])
        ordered (sort-by #(if (= summary-id (:id %)) 0 1) (get-in review [:run :steps]))]
    (reduce (fn [m f] (if (contains? m (:fingerprint f)) m (assoc m (:fingerprint f) f)))
            {}
            (for [step ordered
                  block (get-in step [:result :blocks])
                  :when (and (map? block) (= "findings" (:type block)))
                  item (:items block)
                  :when (and (map? item) (string? (:fingerprint item)))]
              (assoc item :step (:id step))))))

(defn- feedback-id [run-id fingerprint] (str run-id "/" fingerprint))

(defn judgements
  "What the operator thought of a review's findings: fingerprint → verdict."
  [sys run-id]
  (into {} (for [f (db/all (db/db (durable sys)) :feedback/id)
                 :when (= run-id (:feedback/run-id f))]
             [(:feedback/fingerprint f) (:feedback/verdict f)])))

(defn feedback [sys] (db/all (db/db (durable sys)) :feedback/id))

(defn judge!
  "OperatorJudgesFinding: `verdict` is `:relevant` or `:false-positive`."
  [sys run-id fingerprint verdict]
  (let [r (review sys run-id)
        finding (when r (get (findings r) fingerprint))]
    (if (and finding (#{:relevant :false-positive} verdict))
      (do (db/put! (durable sys) :feedback/id (feedback-id run-id fingerprint)
                   {:feedback/run-id run-id
                    :feedback/fingerprint fingerprint
                    :feedback/pull-request (pull-request-key (:pull-request r))
                    :feedback/verdict verdict
                    :feedback/rule (str/join ", " (map str (:tags finding)))
                    :feedback/severity (some-> (:severity finding) str)
                    :feedback/file (some-> (get-in finding [:location :file]) str)
                    :feedback/line (get-in finding [:location :line])
                    :feedback/quote (some-> (:quote finding) str)
                    :feedback/observation (some-> (:body finding) str)
                    :feedback/agents (vec (or (some-> (get-in finding [:fields :agents]) str
                                                      (str/split #",\s*"))
                                              [(:step finding)]))
                    :feedback/judged-at (now sys)})
          (emit! sys {:type :review/judged :run-id run-id})
          {:ok true})
      {:ok false :fault :no-such-finding})))

(defn withdraw-judgement!
  "OperatorWithdrawsJudgement."
  [sys run-id fingerprint]
  (when-let [eid (db/lookup (db/db (durable sys)) :feedback/id (feedback-id run-id fingerprint))]
    (db/transact! (durable sys) [(db/retract-entity eid)])
    (emit! sys {:type :review/judged :run-id run-id}))
  {:ok true})

;; ------------------------------------------------------------------ cleanup

(defn writer-available? [sys] (some? (:results-writer sys)))

(defn pull-request-state
  "What GitHub last said of the pull request: `{:state :open|:closed|:merged
  :closed-at}`, or nil before it was read."
  [sys pull-request]
  (:review-pr/state (db/entity-map (db/db (volatile sys)) :review-pr/ident
                                   (pull-request-key pull-request))))

(defn- state-due? [row force? now-ms]
  (cond
    (nil? row) true
    (= :merged (get-in row [:review-pr/state :state])) false
    force? true
    :else (<= (+ (:review-pr/read-at row) (:pull-request-state-ttl-ms timing)) now-ms)))

(defn refresh-pull-request-states!
  "Reads, for every pull request reviewed, whether it is open, closed or
  merged. A state read within the hour is kept unless `force?`; a merged pull
  request is never read again."
  ([sys] (refresh-pull-request-states! sys {}))
  ([sys {:keys [force?]}]
   (when (and (access/usable? sys :github) (access/budget-available? sys))
     (let [changed (doall
                    (for [{:keys [pull-request]} (by-pull-request sys)
                          :let [k (pull-request-key pull-request)
                                row (db/entity-map (db/db (volatile sys)) :review-pr/ident k)]
                          :when (and (get-in pull-request [:repository :name])
                                     (state-due? row force? (now sys)))
                          :let [answer (github/pull-request (:github sys)
                                                            (assoc (:repository pull-request)
                                                                   :number (:number pull-request)))
                                _ (settings/observe-budget! sys answer)
                                pr (:pull-request answer)]
                          :when pr
                          :let [state {:state (:state pr) :closed-at (:closed-at pr)}]]
                      (do (db/put! (volatile sys) :review-pr/ident k
                                   {:review-pr/state state :review-pr/read-at (now sys)})
                          (not= state (:review-pr/state row)))))]
       (when (some true? changed)
         (emit! sys {:type :review/pull-request-states-read}))))))

(defn read-all!
  "The results branches, then the states of the pull requests reviewed."
  ([sys] (read-all! sys {}))
  ([sys opts]
   (let [outcome (results/read! sys)]
     (refresh-pull-request-states! sys opts)
     outcome)))

(defn cleanup-candidates
  "The reviews a cleanup would remove, each with why: `:beyond-kept`,
  `:pull-request-closed`, `:failed-long-ago`. Never a review in flight."
  [sys]
  (let [{:keys [keep-runs closed-retention-ms failed-retention-ms]} (settings/current sys)
        now-ms (now sys)]
    (vec
     (for [{:keys [pull-request reviews]} (by-pull-request sys)
           :let [pr-state (pull-request-state sys pull-request)
                 closed? (and pr-state (#{:closed :merged} (:state pr-state))
                              (:closed-at pr-state)
                              (<= (+ (:closed-at pr-state) closed-retention-ms) now-ms))]
           [index r] (map-indexed vector reviews)
           :when (not (active? r))
           :let [reasons (cond-> #{}
                           (>= index keep-runs) (conj :beyond-kept)
                           closed? (conj :pull-request-closed)
                           (and (#{:failed :stalled :never-started :unreadable} (:state r))
                                (:asked-at r)
                                (<= (+ (:asked-at r) failed-retention-ms) now-ms))
                           (conj :failed-long-ago))]
           :when (seq reasons)]
       {:review r :reasons reasons}))))

(defn remove!
  "OperatorRemovesReview: deletes its branch, if it has one, and forgets its
  launch. What the operator judged of its findings stays."
  [sys run-id]
  (let [r (review sys run-id)
        repository (:results-repository (settings/current sys))]
    (cond
      (nil? r) {:ok false :fault :no-such-review}
      (active? r) {:ok false :fault :review-in-flight}
      (and (:run r) (not (writer-available? sys))) {:ok false :fault :no-results-writer}
      :else
      (let [deleted (if (:run r)
                      (github/delete-branch (:results-writer sys)
                                            (assoc repository :branch (get-in r [:run :branch])))
                      {:deleted true})]
        (if (:failure deleted)
          {:ok false :fault :deletion-failed :failure (:failure deleted)}
          (do (results/forget-run! sys run-id)
              (when-let [eid (db/lookup (db/db (durable sys)) :review-launch/run-id run-id)]
                (db/transact! (durable sys) [(db/retract-entity eid)]))
              (emit! sys {:type :review/removed :run-id run-id})
              {:ok true}))))))

(defn clean-up!
  "OperatorConfirmsCleanup: removes every candidate. Answers how many went and
  which could not."
  [sys]
  (let [outcomes (for [{:keys [review]} (cleanup-candidates sys)]
                   (assoc (remove! sys (:run-id review)) :run-id (:run-id review)))
        outcomes (doall outcomes)]
    {:removed (count (filter :ok outcomes))
     :failed (vec (remove :ok outcomes))}))

(defn settings-repository-key [sys]
  (config/repository-key (:results-repository (settings/current sys))))
