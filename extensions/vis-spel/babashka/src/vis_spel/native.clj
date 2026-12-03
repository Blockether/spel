(ns vis-spel.native
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [vis-spel.state :as state :refer [fail]])
  (:import [java.util.concurrent TimeUnit]))

(defn version-at-least? [actual minimum]
  (and actual
    (let [parts (mapv parse-long (str/split actual #"\."))]
      (and (= 3 (count parts)) (every? some? parts) (not (neg? (compare parts minimum)))))))

(defn execute [binary args {:keys [stdin timeout] :or {timeout 60}}]
  (let [out (fs/create-temp-file) err (fs/create-temp-file)]
    (try
      (let [p (proc/process (into [binary] args) {:in (or stdin "") :out (fs/file out) :err (fs/file err)
                                                  :extra-env {"SPEL_SESSION_IDLE_TIMEOUT" "900000"}})]
        (try
          (when-not (.waitFor (:proc p) (long (* timeout 1000)) TimeUnit/MILLISECONDS)
            (fail "Spel command timed out; not retried. Inspect health and cancel its in-flight command before continuing."))
          (when (some #(> (fs/size %) (* 4 1024 1024)) [out err])
            (fail "Spel output exceeded 4 MiB. Scope the snapshot or JavaScript result; the command was not retried."))
          [(:exit @p) (slurp (fs/file out) :encoding "UTF-8") (slurp (fs/file err) :encoding "UTF-8")]
          (finally
            ;; Stop only this CLI process, not its daemon. An action can still be in flight.
            (when (.isAlive (:proc p)) (proc/destroy p)))))
      (finally (fs/delete-if-exists out) (fs/delete-if-exists err)))))

(defn result [session action data warnings]
  {:session session :action action :data data :warnings warnings})

(defn run-command! [id args {:keys [stdin timeout diagnostic] :or {timeout 60}}]
  (when-not (and (number? timeout) (< 0 timeout) (<= timeout 900))
    (fail "timeout must be in (0, 900] seconds"))
  (let [{:keys [name browser headed cdp profile undetected channel version executable]} (state/reservation id)
        budget (long (* timeout 1000))
        extended? (and (> budget 25000) (version-at-least? version [0 9 56]))
        flags (cond-> ["--session" name "--json" "--content-boundaries"
                       (if (= "lightpanda" browser) "--engine" "--browser") browser "--no-stealth"]
                (state/flag? headed) (conj "--headed")
                cdp (into ["--cdp" cdp])
                profile (into ["--profile" profile])
                (state/flag? undetected) (conj "--undetected")
                (and channel (not cdp)) (into ["--channel" channel])
                extended? (into ["--command-budget" (str budget)]))
        action (first args)
        _ (when-not diagnostic (state/query (state/sql "UPDATE reservations SET started=1 WHERE id=%s;" id)))
        [code out warnings] (execute executable (into flags args) {:stdin stdin :timeout (if extended? (+ timeout 10) timeout)})
        trimmed (str/trim warnings)
        stderr (cond-> (subs trimmed (max 0 (- (count trimmed) 2000))) (seq trimmed) (#(str "Stderr: " %)))
        data (try (when-not (str/blank? out) (json/parse-string-strict out false))
               (catch Exception _
                 (fail (str action " returned non-JSON output (exit " code "). Check (spel/logs session {}) before retrying."
                         (when (seq stderr) (str " " stderr))))))]
    (when (and (not (zero? code))
            (not (and (map? data) (or (and diagnostic (= action "health") (contains? data "status"))
                                    (and (= action "batch") (contains? data "results"))))))
      (let [{:strs [error_code hint error]} (when (map? data) data)
            message (str action " failed (exit " code ")" (when error_code (str " [" error_code "]"))
                      (cond error (str ": " error) (nil? data) ": no JSON output"))]
        (fail (str (str/join ". " (map #(str/replace (str/trim %) #"\.+$" "")
                                    (remove str/blank? [message (or hint "Check (spel/logs session {}) before retrying") stderr]))) "."))))
    (result name action data warnings)))
