(ns qtasks.thread-pool-test
  "Behavioural contract of qtasks.QtasksThreadPool. The pool is a public part of
  the library (clients select it via :threadPool.class), so these tests pin down
  everything a client can observe."
  (:require [clojure.set]
            [clojure.test :refer :all]
            [qtasks.core :as qtasks])
  (:import (java.util.concurrent CountDownLatch TimeUnit)
           (org.quartz SchedulerConfigException)
           (org.quartz.spi ThreadPool)
           (qtasks QtasksThreadPool)))

(def ^:private wait-ms 5000)
(def ^:private settle-ms 300)

(defn- unique-name [] (str "tp-" (subs (str (random-uuid)) 0 8)))

(defn- new-pool
  "Unconfigured pool with a unique scheduler name, so that its threads can be
  told apart from threads of other tests."
  ^QtasksThreadPool [n]
  (doto (QtasksThreadPool.)
    (.setThreadCount n)
    (.setInstanceName (unique-name))))

(defmacro ^:private with-pool
  [[sym pool] & body]
  `(let [~(with-meta sym {:tag `QtasksThreadPool}) ~pool]
     (.initialize ~sym)
     (try
       ~@body
       (finally (.shutdown ~sym false)))))

(defn- await-latch [^CountDownLatch latch]
  (.await latch wait-ms TimeUnit/MILLISECONDS))

(defn- wait-for
  "Polls pred until it is truthy or the timeout expires."
  [pred]
  (let [deadline (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (or (pred)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 10)
            (recur))))))

(defn- live-threads
  "Names of live threads whose name starts with prefix."
  [prefix]
  (->> (keys (Thread/getAllStackTraces))
       (filter #(.isAlive ^Thread %))
       (map #(.getName ^Thread %))
       (filter #(.startsWith ^String % prefix))
       (set)))

(defn- run-and-wait
  "Runs f in the pool and returns its result."
  [^QtasksThreadPool pool f]
  (let [res (promise)]
    (is (true? (.runInThread pool ^Runnable (fn [] (deliver res (f))))))
    (deref res wait-ms ::timeout)))

(defn- occupy
  "Starts n runnables that record their thread and then block until the
  returned :release latch is counted down."
  [^QtasksThreadPool pool n]
  (let [started (CountDownLatch. n)
        release (CountDownLatch. 1)
        finished (CountDownLatch. n)
        threads (atom [])]
    (dotimes [_ n]
      (.runInThread pool ^Runnable (fn []
                                     (swap! threads conj (Thread/currentThread))
                                     (.countDown started)
                                     (await-latch release)
                                     (.countDown finished))))
    (is (await-latch started) "all runnables started")
    {:release release :finished finished :threads threads}))

(deftest configuration-test
  (testing "it is a Quartz thread pool"
    (is (instance? ThreadPool (QtasksThreadPool.))))
  (testing "pool size is the configured thread count"
    (is (= 3 (.getPoolSize (new-pool 3))))
    (is (= 3 (.getPoolSize (QtasksThreadPool. 3 Thread/NORM_PRIORITY)))))
  (testing "thread count must be positive"
    (is (thrown? SchedulerConfigException (.initialize (QtasksThreadPool.))))
    (is (thrown? SchedulerConfigException (.initialize (new-pool 0)))))
  (testing "thread priority must be between 1 and 9"
    (doseq [prio [0 10]]
      (is (thrown? SchedulerConfigException
                   (.initialize (doto (new-pool 1) (.setThreadPriority prio)))))))
  (testing "null runnable is rejected"
    (with-pool [pool (new-pool 1)]
      (is (false? (.runInThread pool nil))))))

(deftest worker-threads-test
  (testing "defaults"
    (let [pool (new-pool 3)]
      (with-pool [pool pool]
        (let [{:keys [release threads]} (occupy pool 3)
              names (set (map #(.getName ^Thread %) @threads))
              base (-> ^String (first names) (.replaceAll "-\\d+$" ""))]
          (.countDown ^CountDownLatch release)
          (is (.endsWith ^String base "_Worker") "named after the scheduler")
          (is (= #{(str base "-1") (str base "-2") (str base "-3")} names)
              "every runnable got its own numbered worker")
          (is (every? #(= Thread/NORM_PRIORITY (.getPriority ^Thread %)) @threads))
          (is (not-any? #(.isDaemon ^Thread %) @threads) "workers are not daemons")
          (is (every? #(= (.getThreadGroup (Thread/currentThread)) (.getThreadGroup ^Thread %))
                      @threads)
              "workers live in the group of the initializing thread")))))
  (testing "custom name prefix and priority"
    (let [prefix (unique-name)]
      (with-pool [pool (doto (new-pool 2)
                         (.setThreadNamePrefix prefix)
                         (.setThreadPriority 3))]
        (let [{:keys [release threads]} (occupy pool 2)]
          (.countDown ^CountDownLatch release)
          (is (= #{(str prefix "-1") (str prefix "-2")}
                 (set (map #(.getName ^Thread %) @threads))))
          (is (every? #(= 3 (.getPriority ^Thread %)) @threads))))))
  (testing "dedicated thread group"
    ;; the pool looks for the \"main\" group, which is where tests normally run
    (when (some #(= "main" (.getName ^ThreadGroup %))
                (take-while some? (iterate #(.getParent ^ThreadGroup %)
                                           (.getThreadGroup (Thread/currentThread)))))
      (let [pool (doto (new-pool 1) (.setThreadsInheritGroupOfInitializingThread false))]
        (with-pool [pool pool]
          (let [group (run-and-wait pool #(.getName (.getThreadGroup (Thread/currentThread))))]
            (is (.endsWith ^String group "-QtasksThreadPool")))))))
  (testing "context class loader of the initializing thread"
    (let [thread (Thread/currentThread)
          original (.getContextClassLoader thread)
          loader (clojure.lang.DynamicClassLoader. original)]
      (try
        (.setContextClassLoader thread loader)
        (with-pool [pool (doto (new-pool 1)
                           (.setThreadsInheritContextClassLoaderOfInitializingThread true))]
          (is (identical? loader
                          (run-and-wait pool #(.getContextClassLoader (Thread/currentThread))))))
        (finally
          (.setContextClassLoader thread original))))))

(deftest fixed-size-test
  (let [prefix (unique-name)]
    (with-pool [pool (doto (new-pool 2) (.setThreadNamePrefix prefix))]
      (testing "all workers are created up front"
        (is (= 2 (count (live-threads prefix))))
        (is (= 2 (.blockForAvailableThreads pool))))
      (testing "initializing twice does not add workers"
        (.initialize pool)
        (is (= 2 (count (live-threads prefix)))))
      (let [{:keys [release finished]} (occupy pool 2)
            third-ran (promise)
            handoff (future (.runInThread pool ^Runnable (fn [] (deliver third-ran (.getName (Thread/currentThread))))))]
        (testing "a runnable waits when every worker is busy"
          (is (= ::pending (deref handoff settle-ms ::pending)))
          (is (not (realized? third-ran)))
          (is (= 2 (count (live-threads prefix))) "the pool does not grow"))
        (testing "and runs on a pooled worker as soon as one is free"
          (.countDown ^CountDownLatch release)
          (is (true? (deref handoff wait-ms ::timeout)))
          (is (contains? #{(str prefix "-1") (str prefix "-2")}
                         (deref third-ran wait-ms ::timeout)))
          (is (await-latch finished))))
      (testing "workers return to the pool"
        (is (wait-for #(= 2 (.blockForAvailableThreads pool))))
        (is (= 2 (count (live-threads prefix))) "the pool does not shrink")))))

(deftest worker-resilience-test
  (with-pool [pool (new-pool 1)]
    (let [worker (run-and-wait pool #(Thread/currentThread))]
      (testing "an exception in a runnable does not kill the worker"
        (is (true? (.runInThread pool ^Runnable (fn [] (throw (RuntimeException. "expected in test"))))))
        (is (identical? worker (run-and-wait pool #(Thread/currentThread)))))
      (testing "an Error in a runnable does not kill the worker"
        (is (true? (.runInThread pool ^Runnable (fn [] (throw (AssertionError. "expected in test"))))))
        (is (identical? worker (run-and-wait pool #(Thread/currentThread)))))
      (testing "thread priority is restored after a runnable changed it"
        (run-and-wait pool #(.setPriority (Thread/currentThread) Thread/MIN_PRIORITY))
        (is (= Thread/NORM_PRIORITY (run-and-wait pool #(.getPriority (Thread/currentThread))))))
      (testing "a runnable leaving the interrupt flag set does not break the worker"
        (run-and-wait pool #(.interrupt (Thread/currentThread)))
        (is (identical? worker (run-and-wait pool #(Thread/currentThread))))
        (is (false? (run-and-wait pool #(.isInterrupted (Thread/currentThread)))))))))

(deftest shutdown-test
  (testing "shutting down a pool that was never initialized is harmless"
    (is (nil? (.shutdown (new-pool 1))))
    (is (nil? (.shutdown (new-pool 1) false))))
  (testing "idle workers terminate"
    (let [prefix (unique-name)
          pool (doto (new-pool 3) (.setThreadNamePrefix prefix))]
      (.initialize pool)
      (is (= 3 (count (live-threads prefix))))
      (.shutdown pool true)
      (is (empty? (live-threads prefix)))
      (is (zero? (.blockForAvailableThreads pool)) "no threads are offered after shutdown")))
  (testing "shutdown(true) waits for running jobs"
    (let [pool (doto (new-pool 1) (.initialize))
          {:keys [release finished threads]} (occupy pool 1)
          shutdown (future (.shutdown pool true) ::done)]
      (is (= ::pending (deref shutdown settle-ms ::pending)))
      (.countDown ^CountDownLatch release)
      (is (= ::done (deref shutdown wait-ms ::timeout)))
      (is (zero? (.getCount ^CountDownLatch finished)) "the job ran to completion")
      (is (not (.isAlive ^Thread (first @threads))))))
  (testing "shutdown(false) does not wait, and the running job still completes"
    (let [pool (doto (new-pool 1) (.initialize))
          {:keys [release finished threads]} (occupy pool 1)
          shutdown (future (.shutdown pool false) ::done)]
      (is (= ::done (deref shutdown wait-ms ::timeout)))
      (is (= 1 (.getCount ^CountDownLatch finished)) "the job is still running")
      (.countDown ^CountDownLatch release)
      (is (await-latch finished))
      (is (wait-for #(not (.isAlive ^Thread (first @threads)))))))
  (testing "a runnable handed over during shutdown runs in an extra thread"
    (let [pool (doto (new-pool 1) (.initialize))
          {:keys [release finished]} (occupy pool 1)
          last-job (promise)
          handoff (future (.runInThread pool ^Runnable (fn [] (deliver last-job (.getName (Thread/currentThread))))))
          _ (is (= ::pending (deref handoff settle-ms ::pending)))
          shutdown (future (.shutdown pool true) ::done)]
      (is (= "WorkerThread-LastJob" (deref last-job wait-ms ::timeout)))
      (is (true? (deref handoff wait-ms ::timeout)))
      (is (= ::pending (deref shutdown settle-ms ::pending)) "still waiting for the first job")
      (.countDown ^CountDownLatch release)
      (is (= ::done (deref shutdown wait-ms ::timeout)))
      (is (await-latch finished)))))

(deftest review-edge-cases-test
  (testing "dedicated thread group when there is no \"main\" group above the caller"
    (let [root (last (take-while some? (iterate #(.getParent ^ThreadGroup %)
                                                (.getThreadGroup (Thread/currentThread)))))
          outside (ThreadGroup. ^ThreadGroup root (unique-name))
          pool (doto (new-pool 1) (.setThreadsInheritGroupOfInitializingThread false))
          error (promise)
          init (doto (Thread. outside ^Runnable (fn []
                                                  (try (.initialize pool)
                                                       (deliver error nil)
                                                       (catch Throwable e (deliver error e)))))
                 (.start))]
      (.join init wait-ms)
      (try
        (is (nil? (deref error 0 ::timeout)) "initialize does not fail")
        (let [^ThreadGroup group (run-and-wait pool #(.getThreadGroup (Thread/currentThread)))]
          (is (.endsWith (.getName group) "-QtasksThreadPool"))
          (is (identical? root (.getParent group)) "falls back to the root group"))
        (finally (.shutdown pool false)))))
  (testing "shutdown(true) called from inside a job does not wait for itself"
    (let [pool (doto (new-pool 2) (.initialize))
          {:keys [release finished threads]} (occupy pool 1)
          entered (promise)
          returned (promise)
          inner (promise)]
      (.runInThread pool ^Runnable (fn []
                                     (deliver inner (Thread/currentThread))
                                     (deliver entered true)
                                     (.shutdown pool true)
                                     (deliver returned true)))
      (is (true? (deref entered wait-ms ::timeout)))
      (is (= ::pending (deref returned settle-ms ::pending)) "still waits for the other job")
      (.countDown ^CountDownLatch release)
      (is (true? (deref returned wait-ms ::timeout)))
      (is (await-latch finished))
      (is (wait-for #(not (.isAlive ^Thread (first @threads)))))
      (is (wait-for #(not (.isAlive ^Thread @inner))) "the calling worker terminates as well")))
  (testing "a pool that was never initialized refuses runnables instead of hanging"
    (let [pool (new-pool 1)
          ran (promise)]
      (is (false? (deref (future (.runInThread pool ^Runnable (fn [] (deliver ran true))))
                         wait-ms ::timeout)))
      (.shutdown pool)
      (is (false? (deref (future (.runInThread pool ^Runnable (fn [] (deliver ran true))))
                         wait-ms ::timeout)))
      (is (not (realized? ran))))))

(deftest handoff-before-shutdown-test
  (testing "a runnable handed to a worker is not lost when shutdown is signalled
            before the worker notices the runnable"
    ;; The interleaving cannot be forced through the public API, so the worker
    ;; is driven directly: hand over, signal shutdown, and only then let it run.
    (let [pool (new-pool 1)
          worker-class (Class/forName "qtasks.QtasksThreadPool$WorkerThread")
          ctor (doto (.getDeclaredConstructor
                      worker-class
                      (into-array Class [QtasksThreadPool QtasksThreadPool ThreadGroup
                                         String Integer/TYPE]))
                 (.setAccessible true))
          hand-over (doto (.getDeclaredMethod worker-class "run" (into-array Class [Runnable]))
                      (.setAccessible true))
          signal-shutdown (doto (.getDeclaredMethod worker-class "shutdown" (into-array Class []))
                            (.setAccessible true))
          ^Thread worker (.newInstance ctor (object-array
                                             [pool pool (.getThreadGroup (Thread/currentThread))
                                              (unique-name) (int Thread/NORM_PRIORITY)]))
          ran (promise)]
      (.invoke hand-over worker (object-array [(fn [] (deliver ran true))]))
      (.invoke signal-shutdown worker (object-array 0))
      (.start worker)
      (.join worker wait-ms)
      (is (not (.isAlive worker)) "the worker still terminates")
      (is (true? (deref ran 0 false)) "the runnable was executed"))))

(deftest load-test
  (testing "every runnable runs exactly once and concurrency never exceeds the pool size"
    (let [size 4
          producers 3
          per-producer 500
          total (* producers per-producer)
          prefix (unique-name)
          running (atom 0)
          peak (atom 0)
          runs (atom {})
          names (atom #{})
          done (CountDownLatch. total)]
      (with-pool [pool (doto (new-pool size) (.setThreadNamePrefix prefix))]
        (let [submitters (doall
                          (for [p (range producers)]
                            (future
                              (dotimes [i per-producer]
                                (.blockForAvailableThreads pool)
                                (.runInThread pool
                                              ^Runnable
                                              (fn []
                                                (let [now (swap! running inc)]
                                                  (swap! peak max now))
                                                (swap! names conj (.getName (Thread/currentThread)))
                                                (swap! runs update [p i] (fnil inc 0))
                                                (when (zero? (mod i 50)) (Thread/sleep 1))
                                                (swap! running dec)
                                                (.countDown done)))))))]
          (is (.await done 30 TimeUnit/SECONDS))
          (run! deref submitters)
          (is (= total (count @runs)))
          (is (every? #(= 1 %) (vals @runs)))
          (is (<= @peak size))
          (is (clojure.set/subset? @names (set (map #(str prefix "-" %) (range 1 (inc size)))))
              "only pooled workers are used"))))))

(def ^:private job-thread (atom nil))

(defn record-thread-job
  [_scheduler]
  (let [thread (Thread/currentThread)]
    (deliver @job-thread {:name     (.getName thread)
                          :priority (.getPriority thread)
                          :daemon   (.isDaemon thread)})))

(deftest quartz-integration-test
  (testing "Quartz configures the pool from scheduler properties"
    (reset! job-thread (promise))
    (let [prefix (unique-name)
          scheduler (-> (qtasks/make-scheduler {:threadPool.class            "qtasks.QtasksThreadPool"
                                                :threadPool.threadCount      2
                                                :threadPool.threadPriority   3
                                                :threadPool.threadNamePrefix prefix})
                        (qtasks/start))]
      (try
        (is (= 2 (-> (:qtasks/quartz scheduler) (.getMetaData) (.getThreadPoolSize))))
        (is (= QtasksThreadPool (-> (:qtasks/quartz scheduler) (.getMetaData) (.getThreadPoolClass))))
        (qtasks/schedule-job scheduler #'record-thread-job [])
        (let [{:keys [name priority daemon]} (deref @job-thread wait-ms nil)]
          (is (contains? #{(str prefix "-1") (str prefix "-2")} name))
          (is (= 3 priority))
          (is (false? daemon)))
        (finally
          (qtasks/stop scheduler)))
      (is (empty? (live-threads prefix)) "stopping the scheduler terminates the workers")))
  (testing "default worker names carry the scheduler name"
    (reset! job-thread (promise))
    (let [scheduler-name (unique-name)
          scheduler (-> (qtasks/make-scheduler {:threadPool.class       "qtasks.QtasksThreadPool"
                                                :threadPool.threadCount 1}
                                               {:name scheduler-name})
                        (qtasks/start))]
      (try
        (qtasks/schedule-job scheduler #'record-thread-job [])
        (is (= (str scheduler-name "_Worker-1") (:name (deref @job-thread wait-ms nil))))
        (finally
          (qtasks/stop scheduler))))))
