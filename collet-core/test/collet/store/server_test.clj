(ns collet.store.server-test
  "Runs the same Store calls on an embedded database and on a stock Datalevin
   server. The server is a separate process without any Collet code."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [collet.store :as store]
   [collet.store.datalevin :as datalevin]
   [datalevin.core :as d])
  (:import
   [clojure.lang ExceptionInfo]
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]
   [java.util.concurrent CyclicBarrier TimeUnit]))


(def ^:private password "server-test-password")


(def ^:private server-code
  '(do
    (require 'datalevin.server)
    (let
     [server (datalevin.server/create {:host "127.0.0.1" :port 0 :root (System/getProperty "user.dir") :verbose false})]
     (datalevin.server/start server)
     (println "port" (.getLocalPort (.socket (.-server_socket ^datalevin.server.Server server))))
     @(promise))))


(defn- with-directory [f]
  (let [root (.toFile (Files/createTempDirectory "collet-server-" (make-array FileAttribute 0)))]
    (try
      (f root)
      (finally
       (run! io/delete-file (reverse (file-seq root)))))))


(defn- with-server
  "Call f with the address of a server that keeps its data in root."
  [root f]
  (let [log     (io/file root "server.log")
        version (get-in (edn/read-string (slurp "deps.edn")) [:deps 'org.datalevin/datalevin-embedded])
        command ["clojure"
                 "-J--add-opens=java.base/java.nio=ALL-UNNAMED"
                 "-J--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                 "-J--enable-native-access=ALL-UNNAMED"
                 "-Sdeps" (pr-str {:deps {'datalevin/datalevin version}})
                 "-M" "-e" (pr-str server-code)]
        builder (doto (ProcessBuilder. ^java.util.List command)
                  (.directory root)
                  (.redirectErrorStream true)
                  (.redirectOutput log))
        _ (.put (.environment builder) "DATALEVIN_DEFAULT_PASSWORD" password)
        process (.start builder)]
    (try
      ;; The server logs rejected writes. An unread pipe would fill up and block it.
      (let [port (loop [attempts 1200]
                   (or (second (re-find #"(?m)^port (\d+)$" (slurp log)))
                       (if (and (pos? attempts) (.isAlive process))
                         (do (Thread/sleep 100) (recur (dec attempts)))
                         (throw (ex-info "The Datalevin server did not start." {:output (slurp log)})))))]
        (f (str "dtlv://datalevin:" password "@127.0.0.1:" port "/collet")))
      (finally
       (run! #(.destroy ^java.lang.ProcessHandle %) (iterator-seq (.iterator (.descendants process))))
       (.destroy process)
       (when-not (.waitFor process 10 TimeUnit/SECONDS)
         (.destroyForcibly process))))))


(def ^:private run-id #uuid "00000000-0000-0000-0000-000000000001")


(def ^:private fetch-id #uuid "00000000-0000-0000-0000-000000000002")


(def ^:private load-id #uuid "00000000-0000-0000-0000-000000000003")


(def ^:private artifact-id #uuid "00000000-0000-0000-0000-000000000004")


(def ^:private run
  {:run/id         run-id
   :run/pipeline   {:pipeline/name :orders :pipeline/version 1}
   :run/status     :running
   :run/created-at 1
   :run/started-at 2})


(def ^:private tasks
  [{:task/id fetch-id :task/name :fetch :task/status :waiting :task/created-at 1}
   {:task/id load-id :task/name :load :task/status :waiting :task/created-at 1 :task/inputs [fetch-id]}])


(defn- save-pipeline!
  "Write the pipeline directly. `store/save-pipeline!` doesn't work on a server yet."
  [db]
  (d/transact! (:conn db)
    [{:pipeline/name       :orders
      :pipeline/version    1
      :pipeline/plan       {:name :orders :version 1 :tasks []}
      :pipeline/created-at 1}]))


(defn- result-of
  "Return the result of f, or the message and data of its error."
  [f]
  (try (f) (catch ExceptionInfo e [(ex-message e) (ex-data e)])))


(defn- both-at-once [f g]
  (let [gate  (CyclicBarrier. 2)
        start (fn [action] (future (.await gate 5 TimeUnit/SECONDS) (result-of action)))]
    (mapv #(deref % 10000 :timeout) [(start f) (start g)])))


(defn- max-tx [db]
  (:max-tx (d/db (:conn db))))


(defn- unchanged? [db f]
  (let [before (max-tx db)]
    (f)
    (= before (max-tx db))))


(defn- exercise
  "Check run and task writes through two clients of one database. Return what each call returned."
  [a b]
  (save-pipeline! a)
  (let [created     (store/create-run! a run tasks)
        duplicate   (result-of #(store/create-run! b run tasks))
        no-pipeline (result-of #(store/create-run! b
                                                   (assoc run
                                                     :run/id (random-uuid)
                                                     :run/pipeline {:pipeline/name :orders :pipeline/version 2})
                                                   []))
        updated     (store/update-run! a run-id {:run/status :paused :run/started-at nil :run/error {:message "stop"}})
        started     (store/update-task! b fetch-id {:task/status :running :task/started-at 3})
        completed   (store/complete-task! a
                                          fetch-id
                                          {:task/status      :completed
                                           :task/outcome     :computed
                                           :task/finished-at 4
                                           :artifact         {:artifact/id     artifact-id
                                                              :artifact/run-id run-id
                                                              :artifact/kind   :scalar
                                                              :artifact/schema {:value nil}}
                                           :output           {:output/ref [:artifact/id artifact-id]}})
        output      (store/get-task-output b fetch-id)
        kept        (store/finalize-run! b run-id {} [fetch-id])
        finalized   (store/finalize-run! b run-id {:run/status :done :run/finished-at 5} [])
        results     {:created     created
                     :duplicate   duplicate
                     :no-pipeline no-pipeline
                     :updated     updated
                     :started     started
                     :completed   completed
                     :output      output
                     :kept        kept
                     :finalized   finalized
                     :run         (store/get-run b run-id)
                     :tasks       (set (store/get-task-runs b run-id))
                     :missing     (result-of #(store/update-run! a load-id {:run/status :failed}))}]

    (testing "a write that changes nothing isn't committed"
      (is (unchanged? a #(store/finalize-run! a run-id {} []))))

    (testing "a rejected write changes nothing and its error doesn't repeat the write"
      (let [before (store/get-run a run-id)
            error  (try (store/update-run! a run-id {:run/status "private-value"})
                        (catch Exception e e))]
        (is (instance? Exception error))
        (is (not (contains? (ex-data error) :args)))
        (is (= before (store/get-run a run-id)))))

    (testing "a write that raced with another one starts again"
      (let [transact! d/transact!
            attempts  (atom 0)
            result    (with-redefs [d/transact! (fn [conn tx]
                                                  (when (= 1 (swap! attempts inc))
                                                    (transact! (:conn b) [{:db/id [:task/id load-id] :task/retry-count 7}]))
                                                  (transact! conn tx))]
                        (store/update-task! a load-id {:task/status :running}))]
        (is (= 2 @attempts))
        (is (= [:running 7] ((juxt :task/status :task/retry-count) result)))))

    (testing "simultaneous updates of one run both succeed"
      (dotimes [n 25]
        (let [[left right] (both-at-once #(store/update-run! a run-id {:run/started-at n})
                                         #(store/update-run! b run-id {:run/finished-at n}))]
          (is (= n (:run/started-at left)))
          (is (= n (:run/finished-at right)))
          (is (= [n n] ((juxt :run/started-at :run/finished-at) (store/get-run a run-id)))))))

    (testing "only one of two clients creates a run"
      (dotimes [_ 25]
        (let [new-run (assoc run :run/id (random-uuid))
              results (both-at-once #(store/create-run! a new-run []) #(store/create-run! b new-run []))]
          (is (= #{new-run
                   ["Run already exists."
                    {:collet.error/type :collet.error/run-already-exists :run-id (:run/id new-run)}]}
                 (set results))))))
    results))


(defn- embedded-results []
  (with-directory
   (fn [root]
     (let [db (datalevin/store {:dir (str root "/db")})]
       (try (exercise db db) (finally (store/close! db)))))))


(deftest ^:integration run-and-task-writes-match-on-a-server
  (with-directory
   (fn [root]
     (let [installed (atom nil)]
       (with-server
        root
        (fn [uri]
          (let [a (datalevin/store {:uri uri})
                b (datalevin/store {:uri uri})]
            (try
              (is (= (embedded-results) (exercise a b)))
              (testing "the password stays hidden"
                (is (not (str/includes? (pr-str a) password)))
                (is (not (str/includes? (pr-str (Throwable->map
                                                 (try (datalevin/store {:uri (str/replace uri "@" "-wrong@")})
                                                      (catch Exception e e))))
                                        password))))
              (reset! installed (max-tx a))
              (finally
               (store/close! a)
               (store/close! b))))))

       (testing "writes work after a server restart, without installing the functions again"
         (with-server
          root
          (fn [uri]
            (let [db (datalevin/store {:uri uri})]
              (try
                (is (= @installed (max-tx db)))
                (is (= :failed (:run/status (store/update-run! db run-id {:run/status :failed}))))
                (finally (store/close! db)))))))))))
