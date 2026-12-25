(ns odato.server.owldesk-test
  "owldesk through its routes: the list, launching, one review, judging,
  the review settings and the cleanup."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [odato.collector.interface :as collector]
            [odato.demo.reviews :as demo]
            [odato.fixtures :as fix]
            [odato.github.interface]
            [odato.owllie.interface :as owllie]
            [odato.review.interface :as review]
            [odato.server.handler :as handler]
            [odato.testing :as testing]
            [odato.time.interface :as t]))

(def now (t/parse-instant testing/default-instant))
(def pr-412 {:owner "acme" :name "widget" :number 412 :author "ada" :title "Cache the snapshot"})
(def done-id (demo/run-id (- now (t/hours 3)) "a412"))

(defn- installation []
  (let [sys (testing/connected!
             {:github {:repositories {"activeviam/owllie-results" {:files #{".owllie-results"}}}
                       :pull-request-details {"acme/widget#412" {:title "Cache the snapshot"
                                                                 :author "ada" :state :open}}
                       :branches {"activeviam/owllie-results"
                                  {(demo/branch pr-412 done-id)
                                   (demo/done-run pr-412 done-id (- now (t/hours 3)))}}}})
        sys (assoc sys :launchers {:scheduled-task (owllie/mock-launcher
                                                    (fn [_] {:session-url "https://claude.ai/code/session_x"}))}
                   :tune-launchers {:scheduled-task (owllie/mock-launcher
                                                     (fn [_] {:session-url "https://claude.ai/code/session_t"}))}
                   :results-writer (:github sys))]
    (review/ensure-defaults! sys)
    sys))

(defn- GET [sys uri]
  (let [[path query] (str/split uri #"\?" 2)]
    (handler/handle sys {:request-method :get :uri path :query-string query :headers {}})))

(defn- POST
  ([sys uri body] (POST sys uri body {"datastar-request" "true"}))
  ([sys uri body headers]
   (handler/handle sys {:request-method :post :uri uri
                        :headers (merge {"content-type" "application/x-www-form-urlencoded"} headers)
                        :body body})))

(def settings-form
  "results-repository=activeviam%2Fowllie-results&brain-ref=&launcher=scheduled-task&keep-runs=3&closed-days=14&failed-days=3")

(deftest the-review-settings-are-saved-and-checked
  (let [sys (installation)]
    (testing "without a results repository, the form says so"
      (is (str/includes? (:body (GET sys "/owldesk")) "No results repository is set")))
    (let [response (POST sys "/settings/owldesk" settings-form)]
      (is (= "text/event-stream" (get-in response [:headers "content-type"])))
      (is (str/includes? (:body response) "Review settings saved"))
      (is (= :ready (review/results-access sys))))
    (testing "a refused save says why, and a plain post gets the whole page"
      (let [response (POST sys "/settings/owldesk" "results-repository=nope&keep-runs=3&closed-days=14&failed-days=3" {})]
        (is (str/includes? (:body response) "the results repository must be owner/name"))
        (is (str/includes? (:body response) "Collection settings"))))))

(deftest a-review-is-launched-and-followed
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (testing "a refusal is shown in place"
      (is (str/includes? (:body (POST sys "/owldesk/launch" "url=acme%2Fwidget%23412"))
                         "not a link to a GitHub pull request")))
    (let [body (:body (POST sys "/owldesk/launch"
                            "url=https%3A%2F%2Fgithub.com%2Facme%2Fwidget%2Fpull%2F412"))
          run-id (second (re-find #"/owldesk/review/([^\"']+)" body))]
      (is (str/includes? body "Review asked for"))
      (is (str/includes? (:body (GET sys (str "/owldesk/review/" run-id))) "Waiting for its branch")))
    (testing "the branches read, the list and the review show what they hold"
      (review/read-results! sys)
      (let [list-body (:body (GET sys "/owldesk"))]
        (is (str/includes? list-body "Cache the snapshot"))
        (is (str/includes? list-body "2 runs") "the run just asked for, and the one its branch holds"))
      (let [page (:body (GET sys (str "/owldesk/review/" done-id)))]
        (is (str/includes? page "Verdict") "the summary step opens the page")
        (is (str/includes? page "1 blocker"))
        (is (str/includes? page "False positive")))
      (is (str/includes? (:body (GET sys (str "/owldesk/review/" done-id "/general-rules")))
                         "rejected"))
      (is (str/includes? (:body (GET sys (str "/owldesk/review/" done-id "/inputs")))
                         "Description") "a markdown block is shown as markdown")
      (is (= 404 (:status (GET sys (str "/owldesk/review/" done-id "/nobody")))))
      (is (= 404 (:status (GET sys "/owldesk/review/20200101T0000Z-0000")))))))

(deftest a-report-is-read-as-text
  (let [sys (installation)
        page (fn [] (:body (GET sys (str "/owldesk/review/" done-id "/test-changes"))))
        steps-path "owllie/steps/test-changes.json"
        write! (fn [step]
                 (odato.github.interface/mock-write-branch!
                  (:github sys) {:owner "activeviam" :name "owllie-results"}
                  (demo/branch pr-412 done-id) {steps-path (json/write-str step)})
                 (review/read-results! sys))]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (testing "its markdown, without what the step says about itself"
      (is (str/includes? (page) "SnapshotCacheTest"))
      (is (str/includes? (page) "Disabled (1)"))
      (is (not (str/includes? (page) "sonnet")))
      (is (not (str/includes? (page) "Findings"))))
    (testing "only its markdown is shown: nothing to judge"
      (write! {:status "done" :blocks [{:type "markdown" :text "Only text."}
                                       {:type "findings" :items [{:severity "major" :fingerprint "f1"}]}]})
      (is (str/includes? (page) "Only text."))
      (is (not (str/includes? (page) "False positive"))))
    (testing "a report that failed says so, and why"
      (write! {:status "failed" :blocks [{:type "markdown" :text "**Failed:** no valid answer"}]})
      (is (re-find #"(?s)>failed</span>.*no valid answer" (page))))))

(deftest the-list-says-whether-each-pull-request-is-merged
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (testing "before its state is read, nothing is said of it"
      (is (not (str/includes? (:body (GET sys "/owldesk")) ">open</span>"))))
    (testing "reading now reads it, and the line shows it"
      (review/read-now! sys)
      (is (str/includes? (:body (GET sys "/owldesk")) ">open</span>")))))

(deftest findings-are-judged-through-a-post
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (let [fingerprint (key (first (review/findings (review/review sys done-id))))]
      (is (= 204 (:status (POST sys (str "/owldesk/review/" done-id "/judge")
                                (str "fingerprint=" fingerprint "&verdict=false-positive")))))
      (is (= {fingerprint :false-positive} (review/judgements sys done-id)))
      (POST sys (str "/owldesk/review/" done-id "/judge") (str "fingerprint=" fingerprint "&verdict=none"))
      (is (empty? (review/judgements sys done-id))))))

(deftest a-review-is-removed-and-old-ones-cleaned-up
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (is (str/includes? (:body (GET sys "/owldesk/cleanup")) "Nothing to clean up"))
    (let [response (POST sys (str "/owldesk/review/" done-id "/remove") "" {})]
      (is (= 303 (:status response)))
      (is (nil? (review/review sys done-id))))))

(deftest the-summary-charts-the-findings-of-each-step
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (let [page (:body (GET sys (str "/owldesk/review/" done-id)))
          chart (re-find #"(?s)<vega-chart.*</vega-chart>" page)
          step (fn [id] (str "href=\"/owldesk/review/" done-id "/" id "\""))]
      (is (str/includes? page "/js/vega-chart.js"))
      (is (str/includes? chart "vega-lite/v6.json"))
      (testing "a step that found something leads to its page, with its counts as text"
        (is (str/includes? chart (step "concurrency")))
        (is (str/includes? chart ": 1 blocker, 1 minor")))
      (testing "neither a report nor a step with nothing to count has a bar"
        (is (not (str/includes? chart (step "test-changes"))))
        (is (not (str/includes? chart (step "naming")))))
      (is (str/includes? page "Skipped: Spring"))
      (is (not (str/includes? (:body (GET sys (str "/owldesk/review/" done-id "/naming"))) "<vega-chart"))
          "only the summary has it"))
    (is (not (str/includes? (:body (GET sys "/owldesk")) "/js/vega-chart.js")))))

(deftest steps-are-in-the-menu-of-their-phase
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (let [page (:body (GET sys (str "/owldesk/review/" done-id "/naming")))
          nav (re-find #"(?s)<nav class=\"flex flex-wrap.*?</nav>" page)]
      (is (= ["phase-prepare" "phase-phase1" "phase-phase2"]
             (map second (re-seq #"popovertarget=\"([^\"]+)\"" nav)))
          "one menu per phase, none for the summary's")
      (is (< (str/index-of nav ">Summary<") (str/index-of nav ">Diff<") (str/index-of nav "Preparation")))
      (is (str/includes? nav "Phase 1 · Naming") "the menu names the step on screen")
      (is (str/includes? nav (str "/owldesk/review/" done-id "/test-changes")) "a report is in its phase's menu"))))

(deftest a-running-review-shows-its-process
  (let [sys (installation)
        stalled-id (demo/run-id (- now (t/hours 1)) "c412")]
    (POST sys "/settings/owldesk" settings-form)
    (odato.github.interface/mock-write-branch! (:github sys) {:owner "activeviam" :name "owllie-results"}
                                               (demo/branch pr-412 stalled-id)
                                               (demo/stalled-run pr-412 stalled-id (- now (t/minutes 10))))
    (review/read-results! sys)
    (let [page (:body (GET sys (str "/owldesk/review/" stalled-id)))]
      (is (str/includes? page "Progress"))
      (is (str/includes? page "Phase 2"))
      (is (str/includes? page "pending")))))

;; ------------------------------------------------------------- remarks

(defn- location [response] (get-in response [:headers "location"]))

(defn- form [& kvs]
  (str/join "&" (for [[k v] (partition 2 kvs)]
                  (str k "=" (java.net.URLEncoder/encode (str v) "UTF-8")))))

(deftest the-code-is-shown-as-the-review-read-it
  (let [sys (installation)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (let [summary (:body (GET sys (str "/owldesk/review/" done-id)))]
      (testing "a finding shows the lines around it, and offers a remark"
        (is (str/includes? summary "byKey.containsKey(key)"))
        (is (str/includes? summary "Remark for Owllie"))
        (is (str/includes? summary "Remarks for Owllie")))
    (testing "the diff has a tab of its own, file by file, each line offering a missed remark"
      (let [diff (:body (GET sys (str "/owldesk/review/" done-id "/diff")))
            inputs (:body (GET sys (str "/owldesk/review/" done-id "/inputs")))]
        (is (str/includes? summary (str "/owldesk/review/" done-id "/diff")) "every page offers the tab")
        (is (str/includes? diff "src/main/java/acme/widget/SnapshotCache.java"))
        (is (str/includes? diff "private Snapshot last;"))
        (is (str/includes? diff (str "/owldesk/review/" done-id "/remark?file=src%2Fmain%2Fjava%2Facme%2Fwidget%2FRenderer.java&amp;side=old&amp;line=11")))
        (is (not (str/includes? inputs "private Snapshot last;")) "the inputs step no longer holds it")
        (is (str/includes? inputs "shown in the Diff tab"))))
    (testing "code is text, never markup"
      (is (not (str/includes? (:body (GET sys (str "/owldesk/review/" done-id "/diff"))) "<String>")))
      (is (str/includes? (:body (GET sys (str "/owldesk/review/" done-id "/diff"))) "Map&lt;String, Snapshot&gt;"))))))

(deftest remarks-are-written-gathered-and-sent
  (let [sys (installation)
        base (str "/owldesk/review/" done-id)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (let [fingerprint (some (fn [[fp f]] (when (= 52 (get-in f [:location :line])) fp))
                            (review/findings (review/review sys done-id)))]
      (testing "the form of a remark on a finding"
        (let [page (:body (GET sys (str base "/remark?fingerprint=" fingerprint)))]
          (is (str/includes? page "A remark on a finding"))
          (is (str/includes? page "False positive"))
          (is (str/includes? page "Wrong severity"))))
      (testing "a refused remark keeps what was typed and says why"
        (let [response (POST sys (str base "/remarks")
                             (form "fingerprint" fingerprint "kind" "wrong-severity" "proposed-severity" "blocker"
                                   "note" "Typed with care") {})]
          (is (= 200 (:status response)))
          (is (str/includes? (:body response) "propose a severity other than the finding"))
          (is (str/includes? (:body response) "Typed with care"))
          (is (empty? (review/remarks sys done-id)))))
      (testing "a remark is kept as a draft and listed"
        (let [response (POST sys (str base "/remarks")
                             (form "fingerprint" fingerprint "kind" "false-positive" "note" "Request scoped.") {})]
          (is (= 303 (:status response)))
          (is (= (str base "#remarks") (location response))))
        (let [response (POST sys (str base "/remarks")
                             (form "file" "src/main/java/acme/widget/SnapshotCache.java" "side" "new" "line" "27"
                                   "end-line" "29" "kind" "missed" "note" "Magic number.") {})]
          (is (= 303 (:status response))))
        (let [page (:body (GET sys base))]
          (is (str/includes? page "2 drafts"))
          (is (str/includes? page "Magic number."))
          (is (str/includes? page "Send 2 drafts to Owllie"))))
      (testing "a draft is changed on its own page"
        (let [missed (second (review/remarks sys done-id))
              path (str base "/remarks/" (:id missed))]
          (is (str/includes? (:body (GET sys path)) "Change a draft"))
          (is (= 303 (:status (POST sys path (form "note" "A magic number, twice.") {}))))
          (is (= "A magic number, twice." (:note (review/remark sys (:id missed)))))))
      (testing "sending answers in place, and the tuning can be followed"
        (let [response (POST sys (str base "/send") "")
              tune-id (:batch (first (review/remarks sys done-id)))]
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (str/includes? (:body response) "Remarks sent to Owllie"))
          (is (some? tune-id))
          (is (str/includes? (:body (GET sys (str "/owldesk/tuning/" tune-id))) "Waiting for its branch"))
          (is (str/includes? (:body (GET sys base)) "Batches sent"))))
      (is (= 404 (:status (GET sys "/owldesk/tuning/20200101T0000Z-0000")))))))

(deftest the-runs-of-a-pull-request-are-chosen-from-its-review
  (let [sys (installation)
        earlier-at (- now (t/days 1))
        earlier-id (demo/run-id earlier-at "e412")]
    (POST sys "/settings/owldesk" settings-form)
    (odato.github.interface/mock-write-branch! (:github sys) {:owner "activeviam" :name "owllie-results"}
                                               (demo/branch pr-412 earlier-id)
                                               (demo/failed-run pr-412 earlier-id earlier-at))
    (review/read-results! sys)
    (testing "the list has one line per pull request: its latest run, and how many it had"
      (let [body (:body (GET sys "/owldesk"))]
        (is (str/includes? body "2 runs"))
        (is (str/includes? body (str "/owldesk/review/" done-id)))
        (is (not (str/includes? body earlier-id)) "the earlier runs are chosen from the review page")))
    (testing "a review page says when its run was asked for, and offers every run of the pull request"
      (let [page (:body (GET sys (str "/owldesk/review/" earlier-id)))
            option (fn [id] (re-find (re-pattern (str "<option[^>]*value=\"" id "\"[^>]*>[^<]*")) page))]
        (is (str/includes? page (t/format-minute earlier-at)))
        (is (str/includes? (option earlier-id) "selected"))
        (is (str/includes? (option earlier-id) "failed"))
        (is (not (str/includes? (option done-id) "selected")))
        (is (str/includes? (option done-id) "(latest)"))
        (is (str/includes? (option done-id) "1 blocker") "with what each run found")))
    (testing "without scripts, the picker's form leads to the run chosen"
      (let [response (handler/handle sys {:request-method :get :uri "/owldesk/review"
                                          :query-string (str "run=" earlier-id) :headers {}})]
        (is (= 303 (:status response)))
        (is (= (str "/owldesk/review/" earlier-id) (get-in response [:headers "location"]))))
      (is (= 404 (:status (handler/handle sys {:request-method :get :uri "/owldesk/review"
                                               :query-string "run=nope" :headers {}})))))
    (testing "another run is asked for from a review page, and its page is shown"
      (let [response (POST sys (str "/owldesk/review/" earlier-id "/run-again") "brain-ref=" {})
            location (get-in response [:headers "location"])
            new-id (last (str/split (str location) #"/"))]
        (is (= 303 (:status response)))
        (is (= :starting (:state (review/review sys new-id))))
        (let [page (:body (GET sys location))]
          (is (str/includes? page "Waiting for its branch"))
          (is (str/includes? page "3 runs"))
          (is (re-find #"<button[^>]*disabled[^>]*>Run again" page)
              "no other run while this one is in flight"))
        (testing "and while it is in flight, another is refused with the reason"
          (let [refused (POST sys (str "/owldesk/review/" done-id "/run-again") "" {})]
            (is (= 200 (:status refused)))
            (is (str/includes? (:body refused) "already starting or running"))))))
    (is (= 404 (:status (POST sys "/owldesk/review/20200101T0000Z-0000/run-again" "" {}))))))

(deftest reviews-and-tunings-are-listed-apart
  (testing "with nothing to list, no panel is shown, but the reading is said"
    (let [sys (testing/connected! {:github {:repositories {"activeviam/owllie-results" {:files #{".owllie-results"}}}}})
          sys (assoc sys :launchers {} :tune-launchers {})
          _ (review/ensure-defaults! sys)
          page (:body (GET sys "/owldesk"))]
      (is (not (str/includes? page ">Reviews<")))
      (is (not (str/includes? page "Owllie tunings")))
      (is (str/includes? page "Read the branches now"))))
  (let [sys (installation)
        base (str "/owldesk/review/" done-id)]
    (POST sys "/settings/owldesk" settings-form)
    (review/read-results! sys)
    (testing "reviews only: no tunings panel"
      (let [page (:body (GET sys "/owldesk"))]
        (is (str/includes? page ">Reviews<"))
        (is (not (str/includes? page "Owllie tunings")))))
    (POST sys (str base "/remarks") (form "kind" "general" "note" "Too verbose.") {})
    (POST sys (str base "/send") "")
    (let [tune-id (:batch (first (review/remarks sys done-id)))
          branch (str "tune/" tune-id)
          pr-url "https://github.com/acme/owllie/pull/7"]
      (odato.github.interface/mock-write-branch!
       (:github sys) {:owner "activeviam" :name "owllie-results"} branch
       (assoc (demo/tuning-files tune-id 1 5)
              "owllie/status.json"
              (json/write-str (demo/tuning-status "done" now [{:label "Pull request" :url pr-url
                                                                            :kind "pull_request"}]))))
      (review/read-results! sys)
      (let [page (:body (GET sys "/owldesk"))
            tunings (subs page (str/index-of page "Owllie tunings"))]
        (testing "the tuning has a panel of its own, below the reviews"
          (is (< (str/index-of page ">Reviews<") (str/index-of page "Owllie tunings")))
          (is (str/includes? tunings (str "/owldesk/tuning/" tune-id)))
          (is (str/includes? tunings "remarks on acme/widget #412"))
          (is (str/includes? tunings pr-url)))
        (testing "and is not listed among the reviews"
          (is (not (str/includes? (subs page 0 (str/index-of page "Owllie tunings"))
                                  (str "/owldesk/tuning/" tune-id))))
          (is (= [done-id] (map :run-id (review/reviews sys))))))
      (testing "a tuning deleted from the list goes back to the list"
        (let [response (POST sys (str "/owldesk/tuning/" tune-id "/remove") "back=%2Fowldesk" {})]
          (is (= 303 (:status response)))
          (is (= "/owldesk" (get-in response [:headers "location"])))
          (is (not (str/includes? (:body (GET sys "/owldesk")) "Owllie tunings"))))))))

(deftest a-stack-is-followed-from-its-page
  (let [pull (fn [n] {:title (str "Layer " n) :author "ada" :state :open})
        sys (testing/connected!
             {:github {:repositories {"activeviam/owllie-results" {:files #{".owllie-results"}}}
                       :pull-request-details (into {} (for [n (range 1 6)] [(str "acme/widget#" n) (pull n)]))
                       :stacks {"acme/widget"
                                [{:number 7 :base-ref "main"
                                  :layers (vec (for [n (range 1 6)]
                                                 {:position n :number n :title (str "Layer <" n ">")
                                                  :state :open :draft false :head-sha "a"}))}]}}})
        sys (assoc sys :launchers {:scheduled-task (owllie/mock-launcher (fn [_] {:session-url "s"}))})
        page #(:body (GET sys "/owldesk/stack/acme/widget/7"))
        buttons #(re-seq #"/owldesk/stack/acme/widget/7/review/(\d)\"" (page))]
    (review/ensure-defaults! sys)
    (POST sys "/settings/owldesk" settings-form)
    (testing "a refusal is said on the owldesk page"
      (is (str/includes? (:body (POST sys "/owldesk/stacks" "url=https%3A%2F%2Fgithub.com%2Facme%2Fwidget%2Fpull%2F9" {}))
                         "no stack holding that pull request")))
    (is (= 404 (:status (GET sys "/owldesk/stack/acme/widget/7"))))
    (is (= "/owldesk/stack/acme/widget/7"
           (get-in (POST sys "/owldesk/stacks" "url=https%3A%2F%2Fgithub.com%2Facme%2Fwidget%2Fpull%2F4" {})
                   [:headers "location"])))
    (is (= ["4" "5"] (distinct (map second (buttons)))) "the first three are in review")
    (is (str/includes? (page) "Layer &lt;1&gt;"))
    (is (= 204 (:status (POST sys "/owldesk/stack/acme/widget/7/review/4" ""))))
    (is (= ["5"] (distinct (map second (buttons)))))
    (is (str/includes? (:body (GET sys "/owldesk")) "4 in review"))
    (testing "refreshing it reads it from GitHub, and shows what was added"
      (odato.github.interface/mock-set-stacks!
       (:github sys) {:owner "acme" :name "widget"}
       [{:number 7 :base-ref "main"
         :layers (vec (for [n (range 1 7)] {:position n :number n :title (str "Layer " n)
                                            :state :open :draft false :head-sha "a"}))}])
      (testing/tick! sys 1000)
      (is (= 204 (:status (POST sys "/owldesk/stack/acme/widget/7/refresh" ""))))
      (is (= ["5" "6"] (distinct (map second (buttons)))))
      (is (str/includes? (page) ">new<"))
      (is (= 404 (:status (POST sys "/owldesk/stack/acme/widget/8/refresh" "")))))
    (is (= 404 (:status (POST sys "/owldesk/stack/acme/widget/8/review/4" ""))))
    (POST sys "/owldesk/stack/acme/widget/7/remove" "" {})
    (is (= 404 (:status (GET sys "/owldesk/stack/acme/widget/7"))))))

(defn- row
  "The line of a page listing the pull request titled `title`."
  [body title]
  (first (filter #(str/includes? % title) (re-seq #"<li [^>]*>(?:(?!</li>).)*</li>" body))))

(deftest a-pull-request-is-reviewed-from-my-lists
  (let [observed (fn [number author title sha]
                   (fix/observation {:number number :author author :title title :assignees #{"ada"}
                                     :updated-at now :opened-at (- now (t/days 1))
                                     :commits [{:sha sha :committed-at (- now (t/days 1))
                                                :check-rollup :success}]}))
        pulls [(observed 1 "ada" "Mine" "sha1") (observed 2 "grace" "Theirs" "sha2")]
        sys (testing/configured!
             {:github {:login "ada"
                       :pull-requests {:repository-pull-requests {"acme/widget" pulls}
                                       :mentions [] :recently-merged []}
                       :repositories {"activeviam/owllie-results" {:files #{".owllie-results"}}}
                       :pull-request-details {"acme/widget#1" {:title "Mine" :author "ada" :state :open}
                                              "acme/widget#2" {:title "Theirs" :author "grace" :state :open}}}})
        sys (assoc sys :launchers {:scheduled-task (owllie/mock-launcher (fn [_] {:session-url "s"}))})
        page #(:body (GET sys (str "/gitdesk/my/" %)))
        ask (fn [number slug] (str "/gitdesk/pull-request/acme/widget/" number "/review/" slug))
        finish! (fn [sha]
                  (let [branch (get-in (first (review/reviews sys)) [:launch :branch])]
                    (odato.github.interface/mock-write-branch!
                     (:github sys) {:owner "activeviam" :name "owllie-results"} branch
                     {"owllie/process.json" (json/write-str {:schema "owllie-run/2" :phases []
                                                             :pull_request {:head_sha sha}})
                      "owllie/status.json" (json/write-str {:state "done" :updated_at (t/format-instant now)})})
                    (review/read-results! sys)))]
    (review/ensure-defaults! sys)
    (collector/collect! sys :manual)
    (testing "while nothing could launch a review, the button says why"
      (is (re-find #"<button[^>]* disabled=\"" (row (page "assigned") "Theirs")))
      (is (str/includes? (row (page "assigned") "Theirs") "No results repository is set"))
      (testing "and a review asked for all the same is refused on its line, on that line only"
        (is (= 204 (:status (POST sys (ask 2 "assigned") ""))))
        (is (str/includes? (row (page "assigned") "Theirs") "Review refused."))
        (is (not (str/includes? (row (page "authored") "Mine") "Review refused.")))))
    (POST sys "/settings/owldesk" settings-form)
    (testing "until the branches are first read, a review may exist already"
      (is (re-find #"<button[^>]* disabled=\"" (row (page "assigned") "Theirs")))
      (review/read-results! sys)
      (is (not (re-find #"<button[^>]* disabled=\"" (row (page "assigned") "Theirs")))))
    (testing "each list has a button per pull request, the others none"
      (is (str/includes? (row (page "authored") "Mine") (ask 1 "authored")))
      (is (str/includes? (row (page "assigned") "Theirs") (ask 2 "assigned")))
      (is (str/includes? (page "to-continue") "Mine"))
      (is (not (str/includes? (page "to-continue") "/review/")))
      (is (not (str/includes? (:body (GET sys "/gitdesk/member/ada")) "/review/"))))
    (testing "a page that leads to no review, or a pull request not collected, launches nothing"
      (is (= 404 (:status (POST sys (ask 1 "to-continue") ""))))
      (is (= 404 (:status (POST sys (ask 9 "authored") ""))))
      (is (empty? (review/reviews sys))))
    (testing "without scripts, the click comes back to the list"
      (let [response (POST sys (ask 2 "assigned") "" {})]
        (is (= [303 "/gitdesk/my/assigned"] [(:status response) (get-in response [:headers "location"])]))))
    (testing "in flight, the line leads to the review and has no button; the refusal is gone"
      (let [line (row (page "assigned") "Theirs")]
        (is (str/includes? line (str "/owldesk/review/" (:run-id (first (review/reviews sys))))))
        (is (str/includes? line "starting"))
        (is (not (str/includes? line "<button")))
        (is (not (str/includes? line "Review refused.")))))
    (testing "a second click launches nothing and adds nothing to the line"
      (POST sys (ask 2 "assigned") "")
      (is (= 1 (count (review/reviews sys))))
      (is (not (str/includes? (row (page "assigned") "Theirs") "Review refused."))))
    (testing "done, having read a commit newer than the snapshot: not marked"
      (testing/tick! sys (t/minutes 2))
      (finish! "sha3")
      (let [line (row (page "assigned") "Theirs")]
        (is (str/includes? line "Open the review"))
        (is (not (str/includes? line "changed since its review")))
        (is (not (str/includes? line "<button")))))
    (testing "collected since, on another commit: marked, and the button is back"
      (collector/collect! sys :manual)
      (let [line (row (page "assigned") "Theirs")]
        (is (str/includes? line "Open the review"))
        (is (str/includes? line "changed since its review"))
        (is (str/includes? line "Review again"))))
    (testing "a review that never started leaves the button and the way to it"
      (POST sys (ask 1 "authored") "")
      (testing/tick! sys (t/minutes 6))
      (let [line (row (page "authored") "Mine")]
        (is (str/includes? line "never started"))
        (is (str/includes? line "Open the review"))
        (is (str/includes? line "Review again"))))))

(deftest a-stack-is-reviewed-from-my-lists
  (let [observed (fn [number position more]
                   (fix/observation (merge {:number number :author "ada" :title (str "Layer " number)
                                            :updated-at now :opened-at (- now (t/days 1))
                                            :stack {:number 7 :position position}}
                                           more)))
        numbers (range 1 6)
        sys (testing/configured!
             {:github {:login "ada"
                       :pull-requests {:repository-pull-requests
                                       ;; The bottom one is not the operator's, the next is a draft.
                                       {"acme/widget" [(observed 1 1 {:author "grace"})
                                                       (observed 2 2 {:is-draft true})
                                                       (observed 3 3 nil) (observed 4 4 nil)
                                                       (observed 9 1 {:stack {:number 8 :position 1}})
                                                       (observed 10 1 {:stack nil})]}
                                       :mentions [] :recently-merged []}
                       :repositories {"activeviam/owllie-results" {:files #{".owllie-results"}}}
                       :pull-request-details (into {} (for [n numbers]
                                                        [(str "acme/widget#" n) {:title (str "Layer " n) :state :open}]))
                       :stacks {"acme/widget"
                                [{:number 7 :base-ref "main"
                                  :layers (vec (for [n numbers]
                                                 {:position n :number n :title (str "Layer " n)
                                                  :state :open :draft (= 2 n) :head-sha "a"}))}]}}})
        sys (assoc sys :launchers {:scheduled-task (owllie/mock-launcher (fn [_] {:session-url "s"}))})
        page #(:body (GET sys "/gitdesk/my/authored"))
        ask (fn [number] (str "/gitdesk/pull-request/acme/widget/" number "/review-stack/authored"))
        asked #(set (map second (re-seq #"action=\"([^\"]*/review-stack/[^\"]*)\"" (page))))]
    (review/ensure-defaults! sys)
    (collector/collect! sys :manual)
    (is (re-find #"<button[^>]* disabled=\"[^>]*>Review the stack" (row (page) "Layer 3"))
        "while nothing could launch a review")
    (POST sys "/settings/owldesk" settings-form)
    (is (= #{(ask 3) (ask 9)} (asked)) "one button per stack, on its lowest row that is not a draft")
    (is (not (str/includes? (:body (GET sys "/gitdesk/member/ada")) "review-stack")))
    (testing "a pull request in no stack, and a page that leads to no review, launch nothing"
      (is (= 404 (:status (POST sys (ask 10) ""))))
      (is (= 404 (:status (POST sys "/gitdesk/pull-request/acme/widget/3/review-stack/addressed" ""))))
      (is (empty? (review/reviews sys))))
    (testing "a stack GitHub does not give is said on its row, which keeps its button"
      (is (= 204 (:status (POST sys (ask 9) ""))))
      (is (str/includes? (row (page) "Layer 9") "no stack holding that pull request"))
      (is (not (str/includes? (row (page) "Layer 3") "no stack holding")))
      (is (contains? (asked) (ask 9))))
    (testing "asked for, its first open layers are reviewed and the link takes the button's place"
      (let [response (POST sys (ask 3) "" {})]
        (is (= [303 "/gitdesk/my/authored"] [(:status response) (get-in response [:headers "location"])])))
      (is (= #{1 2 3} (set (map (comp :number :pull-request) (review/reviews sys)))))
      (is (= #{(ask 9)} (asked)))
      (is (str/includes? (row (page) "Layer 3") "/owldesk/stack/acme/widget/7"))
      (is (str/includes? (row (page) "Layer 3") "0/5 reviewed"))
      (is (str/includes? (row (page) "Layer 3") "starting"))
      (is (str/includes? (row (page) "Layer 4") "not reviewed")))))

(deftest a-stack-s-refused-review-is-said-on-the-lists-too
  (let [pulls (vec (for [n [1 2]]
                     (fix/observation {:number n :author "ada" :title (str "Layer " n)
                                       :updated-at now :stack {:number 7 :position n}})))
        sys (testing/configured!
             {:github {:login "ada"
                       :pull-requests {:repository-pull-requests {"acme/widget" pulls}
                                       :mentions [] :recently-merged []}
                       :repositories {"activeviam/owllie-results" {:files #{".owllie-results"}}}
                       ;; GitHub no longer shows the second one.
                       :pull-request-details {"acme/widget#1" {:title "Layer 1" :state :open}}
                       :stacks {"acme/widget"
                                [{:number 7 :base-ref "main"
                                  :layers (vec (for [n [1 2]]
                                                 {:position n :number n :title (str "Layer " n)
                                                  :state :open :draft false :head-sha "a"}))}]}}})
        sys (assoc sys :launchers {:scheduled-task (owllie/mock-launcher (fn [_] {:session-url "s"}))})]
    (review/ensure-defaults! sys)
    (collector/collect! sys :manual)
    (POST sys "/settings/owldesk" settings-form)
    (POST sys "/gitdesk/pull-request/acme/widget/1/review-stack/authored" "")
    (let [body (:body (GET sys "/gitdesk/my/authored"))]
      (is (not (str/includes? (row body "Layer 1") "Review refused.")))
      (is (str/includes? (row body "Layer 2") "GitHub does not show that pull request")))))
