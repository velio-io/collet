(ns collet.build-test
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.tools.build.api :as b]
   [collet.build :as build])
  (:import
   [clojure.lang LispReader$Resolver]
   [java.io PushbackReader StringReader]))


(defn- write-edn! [path value]
  (fs/create-dirs (fs/parent path))
  (spit (str path) (pr-str value)))


(defn- git! [root & args]
  (let [{:keys [exit err]} (apply shell/sh "git" "-C" (str root) args)]
    (when-not (zero? exit)
      (throw (ex-info "git failed" {:args args :error err})))))


(defn- tag-all! [root version]
  (doseq [package '[example/pkg-a example/pkg-b example/pkg-cli]]
    (git! root "tag" (str package "@" version))))


(defn- change! [root package message]
  (let [path (fs/path root
                      (name package)
                      "src"
                      "example"
                      (str (name package) ".clj"))]
    (fs/create-dirs (fs/parent path))
    (spit (str path) (str ";; " message "\n"))
    (git! root "add" "-A")
    (git! root
          "-c"
          "user.name=Collet Test"
          "-c"
          "user.email=collet@example.test"
          "commit"
          "-m" message)))


(defn- change-file! [root package relative message]
  (let [path (fs/path root (name package) relative)]
    (fs/create-dirs (fs/parent path))
    (spit (str path) message)
    (git! root "add" "-A")
    (git! root
          "-c"
          "user.name=Collet Test"
          "-c"
          "user.email=collet@example.test"
          "commit"
          "-m" message)))


(defn- with-workspace [f]
  (let [root     (fs/create-temp-dir {:prefix "collet-build-test-"})
        artifact (fn [description kind]
                   {:description       description
                    :public-namespaces []
                    :publish?          (not= :distribution kind)
                    :kind              kind})]
    (try
      (write-edn!
       (fs/path root "deps.edn")
       {:kmono/workspace {:group          'example
                          :packages       "pkg-*/*"
                          :ignore-changes ["^test/" ".*\\.md$"]}
        :collet/project  {:url     "https://example.test/collet"
                          :license {:name "Test" :url "https://example.test/license"}
                          :scm     {:url                  "https://example.test/collet"
                                    :connection           "scm:git:https://example.test/collet.git"
                                    :developer-connection "scm:git:ssh://example.test/collet.git"}}})
      (write-edn! (fs/path root "pkg-a" "deps.edn")
                  {:paths           ["src"]
                   :collet/artifact (artifact "A" :library)})
      (write-edn! (fs/path root "pkg-b" "deps.edn")
                  {:paths           ["src"]
                   :deps            {'example/pkg-a {:local/root "../pkg-a"}}
                   :collet/artifact (assoc (artifact "B" :uberjar)
                                      :main 'example.b
                                      :outputs {:uberjar "target/b.jar"})})
      (write-edn! (fs/path root "pkg-cli" "deps.edn")
                  {:paths           ["src"]
                   :deps            {'example/pkg-b {:local/root "../pkg-b"}}
                   :collet/artifact (assoc (artifact "CLI" :distribution)
                                      :main 'example.cli
                                      :outputs {:uberjar "target/cli.jar"
                                                :archive "target/cli.tar.gz"
                                                :root    "cli"
                                                :files   []})})
      (git! root "init" "-b" "main")
      (git! root "add" ".")
      (git! root
            "-c"
            "user.name=Collet Test"
            "-c"
            "user.email=collet@example.test"
            "commit"
            "-m" "feat: initial workspace")
      (f (str root))
      (finally
       (fs/delete-tree root)))))


(deftest root-workspace-ignores-non-package-change-paths
  (is (= #{"^test/" "^test-resources/" "^dev/" "^configs/" ".*\\.md$"}
         (set (get-in (edn/read-string (slurp "deps.edn"))
                      [:kmono/workspace :ignore-changes])))))


(deftest integration-tests-prefetch-git-dependencies-before-parallel-packages
  (let [init-form (:init (:tasks (edn/read-string (slurp "bb.edn"))))
        task-form (some #(when (and (seq? %)
                                    (= 'defn (first %))
                                    (= 'test-integration! (second %)))
                           %)
                        (rest init-form))]
    (is (= '((shell "clojure" "-P" "-X:build-test")
             (shell
              "clojure"
              "-M:kmono"
              "run"
              "--M"
              ":test:integration"
              "--"
              "-i"
              ":integration"))
           (take-last 2 (drop 3 task-form))))))


(deftest load-packages-bootstraps-the-full-workspace-at-0-2-8
  (with-workspace
   (fn [root]
     (let [packages (build/load-packages {:dir root :changes? true})]
       (is (= #{'example/pkg-a 'example/pkg-b 'example/pkg-cli}
              (set (keys packages))))
       (is (= #{"0.2.8"} (set (map :version (vals packages)))))
       (is (= (set (keys packages))
              (set (keys (build/release-packages packages)))))
       (is (= :distribution
              (get-in packages
                      ['example/pkg-cli :deps-edn
                       :collet/artifact :kind])))))))


(deftest load-packages-delegates-conventional-bumps-and-dependent-bumps-to-kmono
  (doseq [[message expected] [["fix: correct A" "1.2.4"]
                              ["feat: extend A" "1.3.0"]
                              ["fix!: replace A API" "2.0.0"]]]
    (testing message
      (with-workspace
       (fn [root]
         (tag-all! root "1.2.3")
         (change! root :pkg-a message)
         (let [packages (build/load-packages {:dir root :changes? true})
               releases (build/release-packages packages)]
           (is (= expected (get-in releases ['example/pkg-a :version])))
           (is (= "1.2.4" (get-in releases ['example/pkg-b :version])))
           (is (= "1.2.4" (get-in releases ['example/pkg-cli :version])))))))))


(deftest breaking-changes-stay-below-1-0-until-a-stable-release
  (doseq [[message expected] [["fix: correct A" "0.2.9"]
                              ["feat!: replace A API" "0.3.0"]
                              ["fix: correct A\n\nBREAKING CHANGE: replace A API" "0.3.0"]]]
    (testing message
      (with-workspace
       (fn [root]
         (tag-all! root "0.2.8")
         (change! root :pkg-a message)
         (let [releases (build/release-packages (build/load-packages {:dir root :changes? true}))]
           (is (= expected (get-in releases ['example/pkg-a :version])))
           (is (= "0.2.9" (get-in releases ['example/pkg-b :version])))))))))


(deftest newly-declared-package-can-bootstrap-without-a-fabricated-tag
  (with-workspace
   (fn [root]
     (git! root "tag" "example/pkg-a@1.2.3")
     (git! root "tag" "example/pkg-b@1.2.3")
     (is (thrown-with-msg? clojure.lang.ExceptionInfo
                           #"tags are incomplete"
                           (build/load-packages {:dir root})))
     (let [path (fs/path root "pkg-cli" "deps.edn")]
       (write-edn! path
                   (assoc-in (edn/read-string (slurp (str path)))
                    [:collet/artifact :initial-release?]
                    true)))
     (is (= "0.2.8" (get-in (build/load-packages {:dir root}) ['example/pkg-cli :version])))
     (is (get-in (build/load-packages {:dir root :changes? true}) ['example/pkg-cli :release?]))
     (testing "the package can choose its first version"
       (let [path (fs/path root "pkg-cli" "deps.edn")]
         (write-edn! path
                     (assoc-in (edn/read-string (slurp (str path)))
                      [:collet/artifact :initial-version]
                      "0.3.0"))
         (doseq [changes? [false true]]
           (is (= "0.3.0"
                  (get-in (build/load-packages {:dir root :changes? changes?}) ['example/pkg-cli :version])))))))))


(deftest runtime-changes-require-a-release-producing-commit
  (with-workspace
   (fn [root]
     (tag-all! root "1.2.3")
     (change! root :pkg-a "docs: explain A")
     (is (thrown-with-msg?
          clojure.lang.ExceptionInfo
          #"Package changes require a release-producing conventional commit"
          (build/load-packages {:dir root :changes? true}))))))


(deftest ignored-test-and-markdown-files-do-not-release
  (with-workspace
   (fn [root]
     (tag-all! root "1.2.3")
     (change-file! root :pkg-a "test/example/a_test.clj" "fix: stabilize tests")
     (change-file! root :pkg-a "README.md" "fix: correct package docs")
     (is (empty? (build/release-packages
                  (build/load-packages {:dir root :changes? true})))))))


(deftest explicit-versions-support-gitless-docker-builds
  (with-workspace
   (fn [root]
     (fs/delete-tree (fs/path root ".git"))
     (let [versions {'example/pkg-a   "2.1.0"
                     'example/pkg-b   "3.2.1"
                     'example/pkg-cli "4.0.0"}
           packages (build/load-packages {:dir      root
                                          :versions (dissoc versions 'example/pkg-b)
                                          :compatibility-versions {'example/pkg-b "3.2.1" 'example/external "5.0.0"}})]
       (is (= versions (into {} (map (juxt key (comp :version val))) packages)))))))


(deftest module-build-runs-the-requested-dependency-closure-in-order
  (with-workspace
   (fn [root]
     (let [calls (atom [])]
       (with-redefs-fn
         {(ns-resolve 'collet.build 'build-package!)
          (fn [_ package _]
            (swap! calls conj
              [(:fqn package)
               (.getCanonicalPath (b/resolve-path "."))])
            {:package (:fqn package)})}
         #(build/build {:dir root :module :pkg-b}))
       (is (= ['example/pkg-a 'example/pkg-b] (mapv first @calls)))
       (is (every? #(str/ends-with? (second %) (name (first %))) @calls))))))


(defn- declared-action-type [ns-name form]
  (when (seq? form)
    (let [[op name arg] form]
      (cond
        (= 'action/defaction op)
        (let [[_ declared-name] (macroexpand-1 (cons 'clojure.core/defn (rest form)))]
          (get (meta declared-name) :collet.action/type (keyword (str ns-name) (str name))))

        (and (= 'defmethod op)
             ('#{action/action-fn action/prep action/expand} name)
             (keyword? arg))
        arg))))


(defn- declared-action-types [reader]
  (binding [*read-eval* false]
    (let [eof         (Object.)
          options     {:eof eof :read-cond :allow}
          [_ ns-name] (read (assoc options :eof nil) reader)]
      (binding [*reader-resolver* (reify
                                   LispReader$Resolver
                                   (currentNS [_] ns-name)
                                   (resolveAlias [_ alias] (if (= alias 'action) 'collet.action alias))
                                   (resolveClass [_ _] nil)
                                   (resolveVar [_ _] nil))]
        (into []
              (keep #(declared-action-type ns-name %))
              (take-while #(not (identical? eof %))
                          (repeatedly #(read options reader))))))))


(deftest catalogue-action-type-comes-from-the-attr-map
  (let
    [source
     "(ns example.actions (:require [collet.action :as action]))
                (action/defaction ^:private write-file
                  \"Write a file.\"
                  {:example {::action/type ::nested} ::action/type ::sink}
                  [params] params)
                (action/defaction default-type [params] params)
                (action/defaction multi
                  {::action/type ::leading}
                  ([] nil)
                  ([params] params)
                  {:example {::action/type ::nested} ::action/type ::trailing})
                (defmethod action/prep ::legacy [params] params)"]
    (with-open [reader (PushbackReader. (StringReader. source))]
      (is (= [:example.actions/sink :example.actions/default-type :example.actions/trailing :example.actions/legacy]
             (declared-action-types reader))))))


(deftest package-catalogues-match-action-dispatch-types
  (let [modules (filter #(or (= "collet-core" (str (fs/file-name %)))
                             (str/starts-with? (str (fs/file-name %)) "collet-action-"))
                        (map fs/parent (fs/glob "." "collet-*/deps.edn")))
        root    (str (fs/absolutize "."))
        context (#'build/context {:dir root})
        output  (fs/create-temp-dir {:prefix "collet-catalogue-test-"})]
    (try
      (is (= 12 (count modules)))
      (doseq [module modules
              :let   [directory (str (fs/file-name module))
                      catalogue (fs/path output "collet" "catalogue" (str directory ".edn"))
                      declared  (into #{}
                                      (mapcat (fn [path]
                                                (with-open [reader (PushbackReader. (io/reader (str path)))]
                                                  (declared-action-types reader))))
                                      (fs/glob (fs/path module "src") "**.clj"))]]
        (#'build/stage-catalogue! context directory (str output))
        (is (fs/exists? catalogue) directory)
        (let [entries (edn/read-string (slurp (str catalogue)))]
          (is (= declared (set (map :type entries))) directory)
          (doseq [descriptor entries]
            (is (= (str "io.velio/" directory) (:coordinate descriptor)))
            (is (= (:type descriptor) (:type (edn/read-string (:example descriptor))))))))
      (finally (fs/delete-tree output)))))


(deftest compatibility-manifest-uses-independent-package-versions
  (let [app      {:version "1.2.3"}
        packages {'io.velio/collet-core {:version "2.3.4"}}]
    (is (= {"io.velio/collet-core" {:version "2.3.4"} "io.velio/collet-action-http" {:version "3.4.5"}}
           (:packages (build/compatibility-manifest packages {'io.velio/collet-action-http "3.4.5"} app ["collet-core" "collet-action-http"]))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Missing catalogue compatibility"
                          (build/compatibility-manifest packages {} app ["collet-action-http"])))))


(deftest source-workbench-preparation-does-not-build-packages
  (with-workspace
   (fn [root]
     (let [app-root (fs/path root "collet-app")
           index    "resources/collet/knowledge/index.edn"
           packages {'io.velio/collet-app         {:version       "1.2.3"
                                                   :absolute-path (str app-root)
                                                   :deps-edn      {:collet/artifact {:knowledge {:index index}}}}
                     'io.velio/collet-core        {:version "2.3.4"}
                     'io.velio/collet-action-http {:version "3.4.5"}}]
       (write-edn! (fs/path app-root index) {:catalogues ["collet-core" "collet-action-http"]})
       (with-redefs-fn {#'build/build-package!   (fn [& _] (throw (ex-info "Must not build" {})))
                        #'build/stage-catalogue! (fn [_ module class-dir]
                                                   (write-edn! (fs/path class-dir (str module ".edn")) []))}
         (fn []
           (let [result   (build/prepare-workbench {:dir root :packages packages})
                 manifest (edn/read-string (slurp (:manifest result)))]
             (is (= (str (fs/path root "target/workbench-knowledge/collet/knowledge/compatibility.edn")) (:manifest result)))
             (is (= {:version "1.2.3" :distribution "source"} (:build manifest)))
             (is (= {"io.velio/collet-core" {:version "2.3.4"} "io.velio/collet-action-http" {:version "3.4.5"}} (:packages manifest)))
             (is (fs/exists? (fs/path root "target/workbench-knowledge/collet-action-http.edn")))
             (is (not (fs/exists? (fs/path app-root "target")))))))))))
