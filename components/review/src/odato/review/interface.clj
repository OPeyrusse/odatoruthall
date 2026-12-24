(ns odato.review.interface
  "Automated reviews run by Owllie in a Claude cloud session, followed from
  here (specs/owldesk).

  The installation asks a launcher to start a session and hands it a request
  naming the pull request, the results repository and the branch. From then
  on it reads everything back from that branch. It keeps only the launch —
  asked for when, what the launcher answered — and what the operator thinks of
  the findings; both outlive the process. What the branches hold is read again
  after a restart.

  The system map carries, besides the store, the clock and the bus:

    :github          the GitHub client, with the operator's read credential
    :results-writer  a GitHub client that may delete branches of the results
                     repository, or nil
    :launchers       {:scheduled-task <launcher|nil> :claude-cli <launcher|nil>}
    :tune-launchers  the same, for the tuning (specs/owldesk/tuning.allium)
    :executor        where launches and readings run (inline without one)"
  (:require [odato.review.core :as core]
            [odato.review.diff :as diff]
            [odato.review.results :as results]
            [odato.review.settings :as settings]
            [odato.review.stack :as stack]
            [odato.review.tuning :as tuning]))

(def timing core/timing)
(def schema core/schema)
(def launchers settings/launchers)

(defn ensure-defaults! [sys] (results/ensure-defaults! sys))

;; ----------------------------------------------------------------- settings

(def settings-defaults settings/defaults)
(def settings-bounds settings/bounds)

(defn settings
  "`{:results-repository {:owner :name}|nil :brain-ref :launcher :keep-runs
  :closed-retention-ms :failed-retention-ms :updated-at}`."
  [sys]
  (settings/current sys))

(defn save-settings!
  "ReviewSettingsSaved: `{:ok true :settings ...}` or `{:ok false :fault ...}`.
  The proposal holds the repository and the brain ref as typed."
  [sys proposal]
  (settings/save! sys proposal))

(defn results-access
  "`:unchecked`, `:ready`, `:unreadable` or `:unmarked`."
  [sys]
  (settings/access-status sys))

(defn results-access-checked-at [sys] (settings/access-checked-at sys))

(defn check-results-repository!
  "Reads the results repository and looks for its marker. Answers the status."
  [sys]
  (settings/check-results-repository! sys))

(def marker settings/marker)

;; ---------------------------------------------------------------- launching

(defn launcher-available?
  "Whether `:scheduled-task` or `:claude-cli` is configured."
  [sys kind]
  (core/launcher-available? sys kind))

(defn fires-in-last-hour [sys] (core/fires-in-last-hour sys))

(defn launch!
  "OperatorRequestsReview `{:url :brain-ref}`: `{:ok true :run-id ...}` or
  `{:ok false :refusal ...}`."
  [sys request]
  (core/launch! sys request))

(defn launch-again!
  "Another run of the pull request the review `run-id` is of: answers as
  `launch!` does, or `{:ok false :refusal :no-such-review}`."
  [sys run-id brain-ref]
  (core/launch-again! sys run-id brain-ref))

(defn review-pull-request!
  "OperatorReviewsPullRequest `{:repository :number}`: answers as `launch!`
  does. A refusal is kept, until a review is asked for, as the `:refusal` of
  `with-reviews`."
  [sys pull-request]
  (core/review-pull-request! sys pull-request))

;; ------------------------------------------------------------------ reviews

(defn reviews
  "Every review, most recently asked for first. Each is `{:run-id
  :pull-request :title :state :asked-at :launch {...}|nil :run {...}|nil}`;
  `:state` is `:starting`, `:running`, `:stalled`, `:done`, `:failed`,
  `:never-started` or `:unreadable`. `:run` holds what the branch says:
  `:process`, `:status`, `:state`, `:updated-at`, `:error`, `:headline`,
  `:summary-step`, and `:steps`, each `{:phase :phase-title :id :title :file
  :type :state :result}`, `:type` `:blocks` or `:report` (a text with nothing
  to judge), `:state` among `:done :failed :skipped :running :pending
  :not-run :unreadable` and `:result` the step's file (`{:markdown ...}` for
  markdown)."
  [sys]
  (core/reviews sys))

(defn review [sys run-id] (core/review sys run-id))

(defn by-pull-request
  "`[{:pull-request ... :reviews [...]}]`, by repository then pull request."
  [sys]
  (core/by-pull-request sys))

(defn with-reviews
  "Each `{:pull-request {:repository :number} :head-sha :seen-at}`, the head
  commit being the one seen at that moment, with where its review stands:
  `:review` its latest one or nil, `:reviewed?`, `:in-review?`, `:outdated?`
  when the pull request moved since, and `:refusal`, why the last review asked
  for with `review-pull-request!` was refused."
  [sys lines]
  (core/with-reviews sys lines))

(defn active? [review] (core/active? review))

(defn pull-request-key [pull-request] (core/pull-request-key pull-request))

(defn tick!
  "Called every so often by the scheduler: reads the results branches when
  they are due, the tunings' pull requests while they are open, and the
  stacks that are due."
  [sys]
  (core/tick! sys (tuning/active? sys))
  (tuning/refresh-pull-requests! sys)
  (stack/refresh! sys))

(defn read-soon! [sys] (core/read-soon! sys))

(defn last-read
  "`{:at <ms|nil> :failure <kw|nil> :reading <bool>}`: when the branches were
  last read, why the last attempt failed if it did, and whether a reading is
  running now."
  [sys]
  (let [p (results/polling sys)]
    {:at (:results-polling/read-at p)
     :failure (:results-polling/failure p)
     :reading (boolean (:results-polling/reading p))}))

(defn read-results!
  "Reads the results branches now, on this thread."
  [sys]
  (results/read! sys))

(defn read-now!
  "What the operator's \"read now\" asks, on this thread: the results
  branches, then the states of the pull requests reviewed and the stacks,
  even those read within the hour."
  [sys]
  (core/read-all! sys {:force? true})
  (stack/refresh! sys {:force? true}))

(defn pull-request-state
  "What GitHub last said of a reviewed pull request: `{:state
  :open|:closed|:merged :closed-at}`, or nil before it was read. Read with the
  branches, at most once an hour, and never again once merged."
  [sys pull-request]
  (core/pull-request-state sys pull-request))

;; ------------------------------------------------------------------- stacks

(def first-layers stack/first-layers)

(defn stacks
  "Every stack followed, the most recently added first: `{:id :repository
  :number :base-ref :reading :read-at :added-at :layers}`, `:reading` being
  `:current`, `:failed` or `:gone`. Each layer, from the bottom up, is
  `{:position :number :pull-request :title :state :draft :head-sha :review
  :reviewed? :in-review? :outdated? :new? :refusal}`, `:review` the latest of its
  pull request and `:refusal` why the last one asked for here was refused."
  [sys]
  (stack/stacks sys))

(defn stack [sys id] (stack/stack sys id))

(defn add-stack!
  "OperatorAddsStack, from the link of any pull request of the stack: `{:ok
  true :id ...}` or `{:ok false :refusal ...}`. Its first open layers are
  reviewed at once, unless the stack was already there."
  [sys url]
  (stack/add! sys url))

(defn stack-id
  "The `:id` of a stack, from its `{:owner :name :number}`."
  [reference]
  (stack/stack-id reference))

(defn review-stack!
  "OperatorReviewsStack: adds the stack `id` through one of its pull requests,
  as `add-stack!` does. A refusal is kept, until it is asked for again, as its
  `stack-refusal`."
  [sys id pull-request]
  (stack/review! sys id pull-request))

(defn stack-refusal [sys id] (stack/stack-refusal sys id))

(defn review-layer!
  "Asks for a review of the pull request `number` of a stack: answers as
  `launch!` does."
  [sys id number]
  (stack/review-layer! sys id number))

(defn remove-stack!
  "Forgets a stack. The reviews of its pull requests stay."
  [sys id]
  (stack/remove! sys id))

(defn refresh-stack!
  "OperatorRefreshesStack: reads the stack again now, on this thread. Launches
  nothing."
  [sys id]
  (stack/read! sys id))

(defn read-stack-soon! [sys id] (stack/read-soon! sys id))

;; ----------------------------------------------------------------- findings

(defn findings
  "A review's findings by fingerprint, as its steps show them, the summary
  step's first."
  [review]
  (core/findings review))

(defn judgements [sys run-id] (core/judgements sys run-id))

(defn feedback
  "Every judgement kept, with its copy of the finding."
  [sys]
  (core/feedback sys))

(defn judge!
  "Marks a finding `:relevant` or `:false-positive`."
  [sys run-id fingerprint verdict]
  (core/judge! sys run-id fingerprint verdict))

(defn withdraw-judgement! [sys run-id fingerprint]
  (core/withdraw-judgement! sys run-id fingerprint))

;; ------------------------------------------------------------------ cleanup

(defn writer-available?
  "Whether branches of the results repository can be deleted."
  [sys]
  (core/writer-available? sys))

(defn refresh-pull-request-states!
  ([sys] (core/refresh-pull-request-states! sys))
  ([sys opts] (core/refresh-pull-request-states! sys opts)))

(defn cleanup-candidates
  "`[{:review ... :reasons #{...}}]`, reasons among `:beyond-kept`,
  `:pull-request-closed` and `:failed-long-ago`."
  [sys]
  (core/cleanup-candidates sys))

(defn remove!
  "Removes one review: `{:ok true}` or `{:ok false :fault ...}`."
  [sys run-id]
  (core/remove! sys run-id))

(defn clean-up!
  "Removes every candidate: `{:removed n :failed [...]}`."
  [sys]
  (core/clean-up! sys))

;; ------------------------------------------------------------------- tuning

(def tuning-timing tuning/timing)
(def tuning-limits tuning/limits)
(def remark-kinds tuning/kinds)
(def finding-remark-kinds tuning/finding-kinds)
(def severities tuning/severities)

(defn parse-remark-kind [s] (tuning/parse-kind s))

(defn diff-text
  "The diff a review read, as Owllie wrote it, or nil."
  [review]
  (tuning/diff-text review))

(defn review-diff
  "The diff a review read, parsed: `[{:file :old-file :hunks [{:header :lines
  [{:kind :add|:del|:ctx :old :new :text}]}]}]`, or nil."
  [review]
  (tuning/review-diff review))

(defn parse-diff [text] (diff/parse text))

(defn finding-excerpt
  "The lines of the review's diff around a finding, its own marked, or nil."
  [review finding]
  (tuning/finding-excerpt review finding))

(defn lines-excerpt
  "The lines of the review's diff around `{:file :side :line :end-line}`,
  those marked, or nil when they are not in it."
  [review lines]
  (tuning/lines-excerpt review lines))

(defn remarks
  "A review's remarks, in the order they were written: `{:id :kind :finding
  :lines :excerpt :quote :rule :note :proposed-severity :from-comment :status
  :batch ...}`."
  [sys review-run-id]
  (tuning/remarks sys review-run-id))

(defn remark [sys id] (tuning/remark sys id))

(defn draft-remark!
  "OperatorDraftsRemark: `{:ok true :remark-id ...}` or `{:ok false :fault ...}`."
  [sys review-run-id proposal]
  (tuning/draft! sys review-run-id proposal))

(defn edit-remark! [sys id proposal] (tuning/edit! sys id proposal))
(defn delete-remark! [sys id] (tuning/delete! sys id))
(defn redraft-remark! [sys id] (tuning/redraft! sys id))

(defn send-remarks!
  "OperatorSendsRemarks: `{:ok true :run-id ...}` or `{:ok false :refusal ...}`."
  [sys review-run-id]
  (tuning/send! sys review-run-id))

(defn tune-launcher-available? [sys kind] (tuning/launcher-available? sys kind))

(defn tunings
  "Every tuning, the most recent first: `{:run-id :review-run-id :launch :run
  :pull-request {:url :state :draft :mergeable-state} :state :active?
  :given-up? :title}`."
  [sys]
  (tuning/tunings sys))

(defn tuning [sys run-id] (tuning/tuning sys run-id))
(defn tunings-of [sys review-run-id] (tuning/tunings-of sys review-run-id))
(defn tuning-request-text [sys run-id] (tuning/request-text sys run-id))
(defn refresh-tuning-pull-requests! [sys] (tuning/refresh-pull-requests! sys))
(defn remove-tuning! [sys run-id] (tuning/remove! sys run-id))

(defn read-comments-soon! [sys review] (tuning/read-comments-soon! sys review))
(defn read-comments! [sys review] (tuning/read-comments! sys review))

(defn miss-candidates
  "Reviewers' comments that may point at misses of the review."
  [sys review]
  (tuning/candidates sys review))

(defn draft-from-comment! [sys review-run-id comment-id]
  (tuning/draft-from-comment! sys review-run-id comment-id))

(defn dismiss-comment! [sys review-run-id comment-id]
  (tuning/dismiss-comment! sys review-run-id comment-id))
