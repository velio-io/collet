(ns partition-replay-probe
  "Run from the root with clojure -J-Xmx384m -M:dev dev/partition_replay_probe.clj."
  (:require [collet.actions.slicer :as slicer]
            [collet.stream :as stream]
            [tech.v3.dataset :as ds])
  (:import [java.lang.management ManagementFactory]
           [java.lang.ref WeakReference]
           [java.util ArrayList]))


(defn- checkpoint [^ArrayList markers]
  (System/gc)
  (let [used (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean)))
        live (count (remove #(.refersTo ^WeakReference % nil) markers))]
    (prn :groups (.size markers) :post-gc-MiB (quot used 1048576) :live-tails live)))


(defn- cell [^ArrayList markers id]
  ;; Only the first item beyond the sample is large. The source never
  ;; retains that string, so each live marker belongs to a consumed group.
  (eduction
   (map (fn [index]
          (if (= index 200)
            (let [tail (str id (.repeat "x" 262144))]
              (.add markers (WeakReference. tail))
              tail)
            "a")))
   (range 201)))


(stream/with-resources
 (let [markers (ArrayList.)
       ids     (range 512)
       source  (ds/->dataset {:id ids :tags (mapv (partial cell markers) ids)})
       output  (slicer/prep-dataset {:sequence [source] :apply [[:partition {:size 1 :as :group}]]})
       consume (fn [id batch]
                 (let [row  (first (first (:group batch)))
                       tags (:tags row)]
                   (assert (= id (:id row)))
                   (assert (= 201 (count tags)))
                   (assert (.startsWith ^String (nth tags 200) (str id)))
                   (assert (= (.size markers) (inc id)))
                   (when (#{32 128 200 256 384 512} (inc id))
                     (checkpoint markers))
                   (inc id)))]
   (assert (= 512 (stream/reduce-batches consume 0 output)))))


(shutdown-agents)
