(ns com.blockether.spel.platform-test
  "Tests for the process-tree helper. They start real `/bin/sh` trees, so
   they run on POSIX hosts only."
  (:require
   [clojure.string :as str]
   [com.blockether.spel.allure :refer [defdescribe it expect]]
   [com.blockether.spel.config]
   [com.blockether.spel.daemon :as daemon]
   [com.blockether.spel.driver]
   [com.blockether.spel.logging :as log]
   [com.blockether.spel.vault]
   [com.blockether.spel.platform :as sut])
  (:import
   [java.lang ProcessHandle]
   [java.nio.file Path]))

(defn- windows?
  []
  (str/includes? (str/lower-case (System/getProperty "os.name")) "win"))

(defn- start-tree
  "Starts `/bin/sh -c script` and returns [process descendants] after the
   children had time to spawn."
  [script]
  (let [proc (.start (ProcessBuilder. ^java.util.List (vector "/bin/sh" "-c" script)))]
    (Thread/sleep 200)
    [proc (vec (.toArray (.descendants (.toHandle proc))))]))

(defn- alive-count
  [^Process proc descendants]
  (count (filter (fn [^ProcessHandle ph] (.isAlive ph))
           (conj descendants (.toHandle proc)))))

(defdescribe terminate-tree-test
  ;; Regression: a child that ignored the polite terminate was killed but not
  ;; awaited, so the call returned while that child still ran.
  (it "returns only after a child that ignores TERM is gone"
    (when-not (windows?)
      (let [[^Process proc descendants] (start-tree "(trap '' TERM; sleep 300) & sleep 300")]
        (try
          (expect (pos? (count descendants)))
          (expect (true? (sut/terminate-tree! (.toHandle proc) {:grace-ms 100})))
          (expect (zero? (alive-count proc descendants)))
          (finally
            (run! (fn [^ProcessHandle ph] (.destroyForcibly ph)) descendants)
            (.destroyForcibly proc))))))

  (it "kills at once when no grace period is given"
    (when-not (windows?)
      (let [[^Process proc descendants] (start-tree "trap '' TERM; (sleep 300) & sleep 300")
            started (System/currentTimeMillis)]
        (try
          (expect (true? (sut/terminate-tree! (.toHandle proc) {})))
          (expect (zero? (alive-count proc descendants)))
          (expect (< (- (System/currentTimeMillis) started) 2000))
          (finally
            (run! (fn [^ProcessHandle ph] (.destroyForcibly ph)) descendants)
            (.destroyForcibly proc)))))))

(defdescribe env-path-properties-test
  (it "maps HOME to user.home and TMPDIR to java.io.tmpdir"
    (expect (= {"user.home" "/p/home" "java.io.tmpdir" "/p/tmp"}
              (sut/env-path-properties {"HOME" "/p/home" "TMPDIR" "/p/tmp"}))))

  (it "strips trailing slashes from TMPDIR but keeps the root"
    (expect (= {"java.io.tmpdir" "/p/tmp"} (sut/env-path-properties {"TMPDIR" "/p/tmp//"})))
    (expect (= {"java.io.tmpdir" "/"} (sut/env-path-properties {"TMPDIR" "/"}))))

  (it "skips missing and empty values"
    (expect (= {} (sut/env-path-properties {})))
    (expect (= {} (sut/env-path-properties {"HOME" "" "TMPDIR" ""}))))

  (it "gives a child the paths of this process, also when they differ from the environment"
    (expect (= {"user.home"      (System/getProperty "user.home")
                "java.io.tmpdir" (str/replace (System/getProperty "java.io.tmpdir") #"(?<=.)/+$" "")}
              (sut/env-path-properties (sut/path-env))))))

(defn- with-properties
  "Calls `f` with the system properties of `props` set, then restores them."
  [props f]
  (let [old (into {} (map (fn [k] [k (System/getProperty k)])) (keys props))]
    (try
      (doseq [[k v] props] (System/setProperty k v))
      (f)
      (finally
        (doseq [[k v] old]
          (if v (System/setProperty k v) (System/clearProperty k)))))))

(defn- under?
  "True when `path` lies under the directory `dir`, on any platform."
  [dir path]
  (.startsWith (.normalize (Path/of (str path) (into-array String [])))
    (Path/of ^String dir (into-array String []))))

(defdescribe env-paths-follow-properties-test
  (it "puts spel state under the private home and tmp"
    (with-properties {"user.home" "/p/home" "java.io.tmpdir" "/p/tmp"}
      (fn []
        (expect (under? "/p/home/.cache/spel" (#'com.blockether.spel.driver/cache-dir)))
        (expect (under? "/p/home/.spel" (#'com.blockether.spel.config/user-config-path)))
        (expect (under? "/p/home/.spel" (#'com.blockether.spel.vault/spel-config-root)))
        (expect (under? "/p/tmp" (log/log-file-path "s1")))
        (expect (under? "/p/tmp" (daemon/pid-file-path "s1")))
        (expect (under? "/p/tmp" (daemon/socket-path "s1")))))))
