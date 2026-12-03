(ns vis-spel.parity
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [vis.extension :as vis]
            [vis-spel.core :as spel]
            [vis-spel.native :as native]
            [vis-spel.state :as state :refer [sql]]))

(defn wire [value]
  (cond (map? value) (into {} (map (fn [[k v]] [(if (keyword? k) (str/replace (name k) "-" "_") k) (wire v)])) value)
    (sequential? value) (mapv wire value)
    :else value))

(defn -main [home fixture-path]
  (let [{:strs [caller target version label profile native_response warnings script url endpoint steps]}
        (json/parse-string (slurp fixture-path))
        binary (str (fs/path home "fixture-spel"))
        owner (atom caller)
        output (atom [])
        add #(swap! output conj %)
        cli (fn [_ args {:keys [stdin]}]
              (cond (= args ["version"]) [0 (str "spel " version "\n") ""]
                (some #{"batch"} args) [0 (json/generate-string
                                            {"results" (mapv (fn [cmd] {"cmd" cmd "success" true "data" native_response "error" nil})
                                                         (json/parse-string-strict stdin))}) warnings]
                :else [0 (json/generate-string native_response) warnings]))]
    (binding [state/*home* (fs/path home)
              vis/*host-call* (fn [op _] (case op :caller {"session_id" @owner}))]
      (with-redefs [native/execute cli]
        (add (spel/installed))
        (add (spel/health {}))
        (spit binary "test executable")
        (state/query (sql "INSERT INTO installation VALUES (1,%s,%s,1);" version binary))
        (add (spel/installed))
        (add (spel/prepare-profile profile))
        (let [{id :id} (spel/reserve {:label label :profile profile})
              {cdp :id} (spel/reserve {:label "other"})
              normal (fn [row] (cond-> row (:id row) (assoc :id "ID") (:created row) (assoc :created 1)))
              call (fn [result] (add (assoc result :session "SESSION")))]
          (add (spel/health {}))
          (add (mapv normal (spel/reservations {:label label})))
          (spel/share id target)
          (reset! owner target)
          (add (mapv normal (spel/reservations {:profile profile})))
          (spel/unshare id target)
          (add (mapv normal (spel/reservations {:label label})))
          (spel/hand-over id target)
          (add (mapv normal (spel/reservations {:label label})))
          (call (spel/connect cdp endpoint))
          (call (spel/open id url {}))
          (call (spel/snapshot id {:selector "#main" :depth 2}))
          (call (spel/command id ["get" "title"] {}))
          (call (spel/evaluate id script {}))
          (call (spel/sci id "(+ 20 22)" {}))
          (call (spel/batch id steps {}))
          (call (spel/screenshot id (str (fs/path home "screen.png")) {:full-page false}))
          (call (spel/health {:session id}))
          (call (spel/cancel id "known-1"))
          (call (spel/logs id {}))
          (call (spel/release id))
          (call (spel/release cdp)))
        (add (spel/reservations {}))
        (add (spel/spec {:name "spel.snapshot"}))
        (add (spel/help {:name "spel.snapshot"}))))
    (println (json/generate-string (wire @output)))))
