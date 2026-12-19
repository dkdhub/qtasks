(ns qtasks.lazy-job)

(defn lazy-job
  [scheduler n]
  (.setResult (:qtasks/execution-context scheduler) (inc n)))
