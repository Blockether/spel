(ns vis-spel-host-test
  "Crosses Vis registration, the trusted Python worker and the native browser."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [com.blockether.vis.internal.python.extensions-test :as fixtures]
            [lazytest.experimental.interfaces.clojure-test :refer [deftest is]]))

;; Vis #203: spec/help used to be absent from the actual registered browser namespace.
(deftest catalog-through-trusted-worker
  (let [package (.getParentFile (.getParentFile (io/file (io/resource "vis_spel_host_test.clj"))))
        paths ["extension.py" "pyproject.toml" "uv.lock" "README.md"
               "vis-extension.json" "babashka/extension.bb"
               "src/vis_spel/__init__.py" "src/vis_spel/install.py"]
        sources (into {} (for [path paths] [(str "vis-spel/current/" path) (slurp (io/file package path))]))]
    (#'fixtures/with-shared-packages
     (fn [_]
       (#'fixtures/with-fresh-loaded
        sources
        (fn [loaded _]
          (is (= 1 (:loaded loaded)) (pr-str loaded))
          (is (zero? (:failed loaded)))
          (let [ext (#'fixtures/registered "vis-spel")
                spec ((#'fixtures/symbol-fn ext 'spel.spec) "spel.snapshot")
                help ((#'fixtures/symbol-fn ext 'spel.help) "spel.snapshot")
                command-help ((#'fixtures/symbol-fn ext 'spel.help) "spel.command")
                listing ((#'fixtures/symbol-fn ext 'spel.help))
                releases ((#'fixtures/symbol-fn ext 'spel.releases))]
            (is (:success? spec) (pr-str spec))
            (is (= "spel.snapshot" (get-in spec [:result "__vis_attrs__" "name"])))
            (is (= "observation" (get-in spec [:result "__vis_attrs__" "tag"])))
            (is (:success? releases) (pr-str releases))
            (is (= 1 (get-in releases [:result "__vis_attrs__" "page"])))
            ;; Page 1 holds the newest releases, so check the shape, not one version.
            (is (re-find #"\d+\.\d+\.\d+" (pr-str (:result releases))))
            (is (:success? help) (pr-str help))
            (is (re-find #"spel.snapshot" (:result help)))
            ;; Regression, issue #137: the help tool did not document browser actions.
            (is (:success? command-help) (pr-str command-help))
            (is (re-find #"set viewport <width> <height>" (:result command-help)))
            ;; Regression, user report 2026-11: spel.help() without a name raised TypeError.
            (is (:success? listing) (pr-str listing))
            (is (re-find #"(?m)^spel\.snapshot — " (:result listing))))))))))

(deftest native-browser-through-trusted-worker
  (let [package (.getParentFile (.getParentFile (io/file (io/resource "vis_spel_host_test.clj"))))
        sources (into {} (for [path ["extension.py" "pyproject.toml" "uv.lock" "README.md"
                                     "vis-extension.json" "babashka/extension.bb"
                                     "src/vis_spel/__init__.py" "src/vis_spel/install.py"]]
                           [(str "vis-spel/current/" path) (slurp (io/file package path))]))]
    (#'fixtures/with-shared-packages
     (fn [_]
       (#'fixtures/with-fresh-loaded
        sources
        (fn [loaded _]
          (is (= 1 (:loaded loaded)))
          (is (zero? (:failed loaded)))
          (let [ext (#'fixtures/registered "vis-spel")
                invoke (fn [sym & args]
                         (let [result (apply (#'fixtures/symbol-fn ext sym) args)]
                           (is (:success? result) (pr-str result))
                           (:result result)))
                installation (invoke 'spel.installed)]
            ;; The installed binary changes with each upgrade, so check only the minimum.
            (let [version (get-in installation ["__vis_attrs__" "version"])]
              (is (>= (compare (mapv parse-long (str/split (str version) #"\."))
                               [0 9 33])
                    0)
                (pr-str version)))
            (let [lease (invoke 'spel.reserve)
                  id (get-in lease ["__vis_attrs__" "id"])]
              (is (string? id))
              (try
                (invoke 'spel.open id "data:text/html,<title>Vis Spel host</title><button>Owned fixture</button>")
                (is (re-find #"Owned fixture" (pr-str (invoke 'spel.snapshot id))))
                (is (= "Vis Spel host"
                      (get-in (invoke 'spel.evaluate id "document.title")
                        ["__vis_attrs__" "data" "result"])))
                (is (= "ok" (get-in (invoke 'spel.health id)
                              ["__vis_attrs__" "data" "status"])))
                (finally (invoke 'spel.release id)))))))))))
