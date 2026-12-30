(ns standalone-writer-probe
  "Run from the root with clojure -J-Xmx384m -M:dev dev/standalone_writer_probe.clj."
  (:require [collet.actions.slicer :as slicer]
            [collet.runtime :as runtime]
            [collet.schema :as schema]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [java.lang.management ManagementFactory]
           [java.lang.ref WeakReference]
           [java.util ArrayList]))


(defn- checkpoint [kind ^ArrayList markers done?]
  (System/gc)
  (let [used (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean)))
        live (count (remove #(.refersTo ^WeakReference % nil) markers))]
    (prn kind (if done? :done (.size markers)) :post-gc-MiB (quot used 1048576) :live-batches live)
    (assert (if done? (zero? live) (<= live 2)) "Standalone writer retained consumed batches")))


(defn- source [kind ^ArrayList markers]
  (let [columns (schema/infer [{:id 1 :tags ["old"]}])
        sample  (fn [i]
                  (when (zero? (mod i 128)) (checkpoint kind markers false))
                  (let [marker (byte-array 262144)
                        batch  (vary-meta (ds/->dataset {:id (range (* 16 i) (* 16 (inc i))) :tags (repeat 16 ["old"])})
                                          stream/schema-meta
                                          columns)
                        data   (case kind
                                 :batch batch
                                 :mapped (slicer/do-map-with batch {:with (fn [{:keys [id]}] {:extra (inc id)})})
                                 :late (slicer/do-map-with batch {:with (fn [_] (if (>= i 16) {:tags ["new"]} {}))}))]
                    ;; The only strong reference to this payload belongs to its batch.
                    (.add markers (WeakReference. marker))
                    (vary-meta data assoc ::marker marker)))]
    (stream/view #(iteration (fn [i] (when (< i 512) i)) :initk 0 :kf inc :vf sample) {})))


(doseq [kind [:batch :mapped :late]]
  (let [markers (ArrayList.)]
    (stream/with-resources
     (let [out (runtime/handle-task-result :check (source kind markers) {:use-arrow true :keep-result true})]
       (try
         (assert (= 8192 (reduce + (map ds/row-count (runtime/arrow->dataset out)))))
         (finally (stream/delete-file! (.-file ^collet.runtime.ArrowTaskResult out))))))
    (checkpoint kind markers true)))


(shutdown-agents)
