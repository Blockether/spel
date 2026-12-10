(ns vis-spel.parity
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [vis.extension :as vis]
            [vis-spel.native :as native]
            [vis-spel.state :as state :refer [sql]]))

(defn wire [value]
  (cond (map? value) (into {} (map (fn [[k v]] [(if (keyword? k) (str/replace (name k) "-" "_") k) (wire v)])) value)
    (sequential? value) (mapv wire value)
    :else value))

(defn- declared-tools []
  (let [contract (json/parse-string (slurp "../vis-extension.json" :encoding "UTF-8") true)
        [entry ns-name] (str/split (get-in contract [:implementations :babashka]) #"#" 2)]
    (load-file (str "../" entry))
    (into {}
          (for [{:keys [namespace methods]} (:groups contract)
                {:keys [id]} methods
                :let [id (str/replace id "_" "-")
                      handler-var (ns-resolve (symbol ns-name) (symbol (str namespace "--" id)))]]
            [(keyword id) (fn [& args] @(apply handler-var args))]))))

(defn -main [home fixture-path]
  (let [{:keys [installed health prepare-profile reserve reservations share unshare
                hand-over connect open snapshot command evaluate sci
                batch screenshot cancel logs release spec help]}
        (declared-tools)
        {:strs [caller target version label profile native_response warnings script url endpoint steps]}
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
        (add (installed))
        (add (health {}))
        (spit binary "test executable")
        (state/query (sql "INSERT INTO installation VALUES (1,%s,%s,1);" version binary))
        (add (installed))
        (add (prepare-profile profile))
        (let [{id :id} (reserve {:label label :profile profile})
              {cdp :id} (reserve {:label "other"})
              normal (fn [row] (cond-> row (:id row) (assoc :id "ID") (:created row) (assoc :created 1)))
              call (fn [result] (add (assoc result :session "SESSION")))]
          (add (health {}))
          (add (mapv normal (reservations {:label label})))
          (share id target)
          (reset! owner target)
          (add (mapv normal (reservations {:profile profile})))
          (unshare id target)
          (add (mapv normal (reservations {:label label})))
          (hand-over id target)
          (add (mapv normal (reservations {:label label})))
          (call (connect cdp endpoint))
          (call (open id url {}))
          (call (snapshot id {:selector "#main" :depth 2}))
          (call (command id ["get" "title"] {}))
          (call (evaluate id script {}))
          (call (sci id "(+ 20 22)" {}))
          (call (batch id steps {}))
          (call (screenshot id (str (fs/path home "screen.png")) {:full-page false}))
          (call (health {:session id}))
          (call (cancel id "known-1"))
          (call (logs id {}))
          (call (release id))
          (call (release cdp)))
        (add (reservations {}))
        (add (spec {:name "spel.snapshot"}))
        (add (help {:name "spel.snapshot"}))))
    (println (json/generate-string (wire @output)))))
