(ns consumer-boundary-probe
  "Run from the root with clojure -J-Xmx384m -M:dev dev/consumer_boundary_probe.clj."
  (:require [collet.actions.slicer :as slicer]
            [collet.core :as collet]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [java.lang.management ManagementFactory]
           [java.lang.ref Reference WeakReference]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))


(defn- checkpoint [label markers]
  (System/gc)
  (let [used (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean)))
        live (count (remove #(.refersTo ^WeakReference % nil) markers))]
    (prn label :created (count markers) :live live :post-gc-MiB (quot used 1048576))
    live))


(defn- prefix-check [managed?]
  (let [markers (volatile! [])]
    (letfn [(items [i]
              (if (= i 256)
                (do
                  (assert (<= (checkpoint (if managed? :managed-prefix :prefix) @markers) 2))
                  (list [{:id 1}]))
                (let [node (lazy-seq (cons nil (items (inc i))))]
                  (vswap! markers conj (WeakReference. node))
                  node)))]
      (let [{:keys [shape data]} (stream/classify-input
                                  (cond-> (items 0) managed? (with-meta {:collet/close (fn [])})))]
        (try
          (assert (= :batches shape))
          (assert (= [[{:id 1}]] data))
          (finally (stream/close! data)))))))


(defn- eager-check [operation]
  (let [markers (volatile! [])
        reads   (volatile! 0)
        batch   (fn [id]
                  (when (zero? (mod id 128))
                    (assert (<= (checkpoint operation @markers) 2)))
                  (let [marker (byte-array 1048576)
                        cell   (eduction (map (fn [x]
                                                (vswap! reads inc)
                                                (str x (aget marker 0))))
                                         [id])]
                    (vswap! markers conj (WeakReference. marker))
                    (ds/->dataset {:id [id] :tags [cell]})))
        source  (stream/view #(iteration (fn [i] (when (< i 512) i)) :initk 0 :kf inc :vf batch) {})
        result  (case operation
                  :order (slicer/do-order-by source {:by :id :comp compare})
                  :fold (slicer/do-fold-by source {:by :id :columns {:n :row-count}}))]
    (assert (= 512 (ds/row-count result)))
    (assert (zero? (checkpoint operation @markers)))
    (when (= operation :order)
      (dotimes [_ 2]
        (assert (= (mapv #(vector (str % 0)) (range 512)) (vec (:tags result))))))
    (assert (= (if (= operation :order) 512 0) @reads))
    (Reference/reachabilityFence result)))


(def ^:private retained-markers (atom []))


(defn retained-input []
  (let [marker (byte-array 8388608)
        cell   (eduction (map (fn [x] (str x (aget marker 0)))) (range 401))]
    (swap! retained-markers conj (WeakReference. marker))
    (ds/->dataset {:id (range 4097) :tags (conj (vec (repeat 4096 ["a"])) cell)})))


(defn- retained-check [directory]
  (let [ctx (collet/context {:data-dir (str directory)})]
    (try
      (let [pipeline (collet/compile-pipeline
                      {:name  :lookup
                       :tasks [{:name       :load
                                :keep-state true
                                :actions    [{:name   :source
                                              :type   :custom
                                              :fn     'consumer-boundary-probe/retained-input
                                              :params []}]}]})
            runs     (mapv (fn [_]
                             (let [run (collet/start ctx pipeline {})]
                               (assert (= :done (:run/status @run)) (str (:run/error @run)))
                               run))
                           (range 8))]
        (assert (zero? (checkpoint :before-lookup @retained-markers)))
        (doseq [run runs
                _ (range 2)]
          (let [dataset (:load run)]
            (assert (= 4097 (ds/row-count dataset)))
            (assert (= (mapv #(str % 0) (range 401)) (last (:tags dataset))))))
        (assert (zero? (checkpoint :after-lookup @retained-markers)))
        (Reference/reachabilityFence runs))
      (finally (collet/close ctx)))))


(let [directory (Files/createTempDirectory "consumer-boundaries-" (make-array FileAttribute 0))]
  (try
    (run! prefix-check [false true])
    (run! eager-check [:fold :order])
    (retained-check directory)
    (finally
     (stream/delete-tree! directory)
     (shutdown-agents))))
