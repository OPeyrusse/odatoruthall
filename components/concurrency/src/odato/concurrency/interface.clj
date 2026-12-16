(ns odato.concurrency.interface
  "Calls made side by side, a bounded number at a time."
  (:import (java.util.concurrent ExecutionException Executors Semaphore)))

(defn bounded-map
  "`(mapv f coll)`, with at most `limit` calls of `f` running at once, each on
  its own virtual thread. The results come back in `coll`'s order. Every call
  runs to its end; if any threw, the first one's exception is thrown again."
  [limit f coll]
  (let [window (Semaphore. (int limit))]
    (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
      (let [futures (mapv (fn [x]
                            (.submit executor
                                     ^java.util.concurrent.Callable
                                     (fn []
                                       (.acquire window)
                                       (try (f x) (finally (.release window))))))
                          coll)]
        (mapv (fn [^java.util.concurrent.Future fut]
                (try (.get fut)
                     (catch ExecutionException e (throw (or (.getCause e) e)))))
              futures)))))

(defn in-parallel
  "Calls each of the thunks on its own virtual thread, and answers their
  results in order once all have ended. If any threw, the first one's
  exception is thrown again."
  [& thunks]
  (bounded-map (max 1 (count thunks)) #(%) thunks))
