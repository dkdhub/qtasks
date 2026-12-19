(ns qtasks.core-test
  (:require [clojure.test :refer :all]
            [qtasks.core :as qtasks]
            [qtasks.impl.core]
            [qtasks.test-utils :refer [async-res with-scheduler *scheduler*]])
  (:import (org.quartz SchedulerException)
           (org.quartz.spi TriggerFiredBundle)
           (org.quartz.impl.matchers AndMatcher EverythingMatcher OrMatcher)))

(qtasks/defjob simple-job
               [scheduler first-name last-name]
               nil)

(qtasks/defjob stateful-job
               [scheduler state]
               (str state "(.)"))

(qtasks/defjob check-listeners-job
               [scheduler]
               (.setResult
                 (:qtasks/execution-context scheduler)
                 (set (keys scheduler))))

(use-fixtures :each with-scheduler)

(deftest defjob-test
  (testing "Simple job"
    (let [listener (qtasks/add-listener *scheduler*
                                        {:key ["test-suite" "task-1"]} :to-be-executed)]
      (simple-job *scheduler* ["Petru" "Yanovicy"]
                  :job {:identity "task-1"
                        :group    "test-suite"})
      (let [res (async-res listener)
            data-map (-> (.getJobDetail res) (.getJobDataMap))]
        (is (= ["Petru" "Yanovicy"] (get data-map "arguments")))
        (is (= nil (get data-map "state"))))))

  (testing "Stateful job"
    (let [listener (qtasks/add-listener *scheduler*
                                        {:key ["test-suite" "task-2"]} :was-executed)]
      (stateful-job *scheduler* []
                    :job {:identity "task-2"
                          :group    "test-suite"
                          :state    "(.)(.)"})

      (let [res (async-res listener)
            data-map (-> (.getJobDetail res) (.getJobDataMap))]
        (is (= "(.)(.)(.)" (get data-map "state"))))))

  (testing "named jobs"
    (is (false? (qtasks/check-job-exists *scheduler* "task-3")))
    (simple-job *scheduler* ["Petru" "Yanovicy"]
                :job {:identity "task-3"}
                :trigger {:cron "*/10 * * * * ?"})
    (is (true? (qtasks/check-job-exists *scheduler* "task-3")))
    (qtasks/delete-job *scheduler* "task-3")
    (is (false? (qtasks/check-job-exists *scheduler* "task-3")))))

(deftest remove-listener-test
  (testing "Remove a listener"
    (println "T (remove-listener-test) <I> >>>>>" (-> *scheduler* :qtasks/listeners))
    (let [listener (qtasks/add-listener *scheduler*
                                        {:everything true} :to-be-executed)]
      (println "T (remove-listener-test) <II> >>>>" (-> *scheduler* :qtasks/listeners))
      (qtasks/remove-listener *scheduler* listener)
      (println "T (remove-listener-test) <III> >>>" (-> *scheduler* :qtasks/listeners))
      (is (empty? (-> *scheduler* :qtasks/listeners deref))))))

(deftest listeners-available
  (testing "Listeners are available inside job"

    (let [listener (qtasks/add-listener *scheduler*
                                        {:key ["test-suite" "task-listener"]} :was-executed)]
      (check-listeners-job *scheduler* []
                           :job {:identity "task-listener" :group "test-suite"})
      (let [res (async-res listener)
            job-result (.getResult res)]
        (is (:qtasks/listeners job-result))))))

(deftest make-job-options-test
  (testing "durably and recovery flags"
    (let [job (qtasks/make-job {:ns "a" :name "b" :durably true :recovery true})]
      (is (true? (.isDurable job)))
      (is (true? (.requestsRecovery job)))))
  (testing "flags are off by default"
    (let [job (qtasks/make-job {:ns "a" :name "b"})]
      (is (false? (.isDurable job)))
      (is (false? (.requestsRecovery job))))))

(deftest make-trigger-options-test
  (testing "cron map without misfire handling"
    (is (= "0 0 3 * * ?"
           (.getCronExpression (qtasks/make-trigger {:cron {:expression "0 0 3 * * ?"}})))))
  (testing "cron map with misfire handling"
    (is (some? (qtasks/make-trigger {:cron {:expression       "0 0 3 * * ?"
                                            :misfire-handling :do-nothing}}))))
  (testing "calendar"
    (is (= "holidays"
           (.getCalendarName (qtasks/make-trigger {:modified-by-calendars ["holidays"]
                                                   :priority              3}))))))

(deftest matcher-test
  (testing "everything, in both spellings"
    (is (instance? EverythingMatcher (qtasks/matcher {:everything true})))
    (is (instance? EverythingMatcher (qtasks/matcher :everything))))
  (testing "and/or with more than two operands"
    (let [specs [{:name [:contains "a"]} {:name [:contains "b"]} {:name [:contains "c"]}]
          abc (qtasks/job-key "abc")
          ab (qtasks/job-key "ab")]
      (is (instance? AndMatcher (qtasks/matcher {:and specs})))
      (is (true? (.isMatch (qtasks/matcher {:and specs}) abc)))
      (is (false? (.isMatch (qtasks/matcher {:and specs}) ab)))
      (is (instance? OrMatcher (qtasks/matcher {:or specs})))
      (is (true? (.isMatch (qtasks/matcher {:or specs}) ab)))))
  (testing "scope is kept inside combinators"
    (is (true? (.isMatch (qtasks/matcher {:not {:key ["g" "n"]}} :job)
                         (qtasks/job-key "g" "other")))))
  (testing "docstring"
    (is (string? (:doc (meta #'qtasks/matcher))))))

(deftest default-scheduler-test
  (testing "scheduler can be created without any properties"
    (let [scheduler (qtasks/start (qtasks/make-scheduler))]
      (try
        (is (.isStarted (:qtasks/quartz scheduler)))
        (finally (qtasks/stop scheduler))))))

(deftest job-factory-test
  (testing "job namespace is loaded on demand"
    (remove-ns 'qtasks.lazy-job)
    (dosync (alter @#'clojure.core/*loaded-libs* disj 'qtasks.lazy-job))
    (let [listener (qtasks/add-listener *scheduler*
                                        {:key ["test-suite" "task-lazy"]} :was-executed)]
      (.scheduleJob (:qtasks/quartz *scheduler*)
                    (qtasks/make-job {:ns "qtasks.lazy-job" :name "lazy-job"
                                      :identity "task-lazy" :group "test-suite"
                                      :arguments [41]})
                    #{(qtasks/make-trigger {})} false)
      (is (= 42 (.getResult (async-res listener))))))
  (testing "unresolvable job keeps the cause"
    (let [factory (qtasks.impl.core/make-job-factory *scheduler*)
          job (qtasks/make-job {:ns "no.such.ns" :name "f"})
          bundle (TriggerFiredBundle. job (qtasks/make-trigger {}) nil false
                                      nil nil nil nil)
          e (try (.newJob factory bundle nil) nil
                 (catch SchedulerException e e))]
      (is (some? e))
      (is (some? (.getCause e))))))
