(ns vis-spel.core
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [vis-spel.catalog :as catalog]
            [vis-spel.install :as installer]
            [vis-spel.native :as native]
            [vis-spel.state :as state :refer [fail sql]])
  (:import [java.net URI]
           [java.util UUID]))

(defn spec [opts] (catalog/spec opts))

(defn help [opts] (catalog/help opts))

(defn releases [opts] (installer/releases opts))

(defn install [opts] (installer/install opts))

(defn installed [] (installer/installed))

(defn prepare-profile [name]
  (let [path (state/profile-path name)]
    (state/private-dir! (fs/parent path))
    (state/private-dir! path)
    (state/profile-path name)
    {:name name :path (str path)}))

(def ^:private channels ["chrome" "chrome-beta" "chrome-dev" "chrome-canary"
                         "msedge" "msedge-beta" "msedge-dev" "msedge-canary"])

(def ^:private browsers #{"chromium" "firefox" "webkit" "lightpanda"})

(defn- lease [row] (select-keys row [:id :name :label]))

(defn- basename [path] (when path (str (fs/file-name path))))

(defn- shared [row] (json/parse-string (:shared row)))

(def ^:private shares-column
  "(SELECT json_group_array(session) FROM (SELECT session FROM shares WHERE reservation=reservations.id ORDER BY rowid)) AS shared")

(defn- conflict [label profile path caller]
  (let [row (first (state/query (sql (str "SELECT *, " shares-column " FROM reservations WHERE label=%s OR profile=%s ORDER BY label=%s DESC LIMIT 1;")
                                  label (some-> path str) label)))
        what (if (and label (= label (:label row))) (str "Label '" label "'") (str "Profile '" profile "'"))
        head (str what " is already reserved as '" (:label row) "'")]
    (fail
      (cond
        (nil? row) "The label or profile was released while this reservation ran. Reserve again."
        (= (:owner row) caller) (str what " is already reserved by this session as '" (:label row) "', id " (:id row) ". Use that id, or release it before you reserve again.")
        (some #{caller} (shared row)) (str head " and shared with this session, id " (:id row) ". Use that id; agree with the other sessions who drives the page.")
        (nil? (:owner row)) (str head " and has no owner session. Find its ID with (spel/reservations {}) and take it with (spel/hand-over id \"" caller "\"). Do not prepare a second profile for the same sign-in.")
        :else (str head " by Vis session " (:owner row) ". Ask the holder to share, hand over or release it. Do not prepare a second profile for the same sign-in.")))))

(defn reserve [{:keys [label browser headed profile undetected channel]
                :or {browser "chromium" headed false undetected false}}]
  (when-not (browsers browser) (fail "browser must be chromium, firefox, webkit or lightpanda"))
  (when (and (= "lightpanda" browser) headed) (fail "Lightpanda is headless; omit :headed true"))
  (when (and label (or (not (string? label)) (not (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]{0,79}" label)) (= "default" label)))
    (fail "label must be 1–80 letters, digits, underscores or hyphens; not default"))
  (let [chromium? (= "chromium" browser)
        path (when profile
               (when-not chromium? (fail "Persistent profiles require Chromium. Use :browser \"chromium\" or omit :profile."))
               (let [p (state/profile-path profile)]
                 (when-not (fs/directory? p) (fail "Call (spel/prepare-profile name) before reserving it"))
                 p))]
    (when (and undetected (not chromium?)) (fail "Undetected mode requires Chromium. Use :browser \"chromium\" or omit :undetected."))
    (when channel
      (when-not chromium? (fail "A browser channel requires Chromium. Use :browser \"chromium\" or omit :channel."))
      (when-not (some #{channel} channels) (fail (str "channel must be one of " (str/join ", " channels)))))
    (let [{:keys [executable version]} (or (installer/installation false) (fail "Spel is not installed. Call (spel/install {}) explicitly first."))]
      (doseq [[use? minimum description] [[path [0 9 40] "Managed profiles"]
                                          [(= "lightpanda" browser) [0 9 41] "Lightpanda"]
                                          [undetected [0 9 47] "Undetected mode"]]]
        (when (and use? (not (native/version-at-least? version minimum)))
          (fail (str description " require Spel " (str/join "." minimum) " or newer. Install a supported release with (spel/install {})."))))
      (let [id (str/replace (str (UUID/randomUUID)) "-" "")
            created (quot (System/currentTimeMillis) 1000)
            name (str "agent-" created "-" (subs id 0 12))
            caller (state/caller)
            label (or label name)]
        (when-not (= 1 (:changed (first (state/query
                                          (sql (str "INSERT INTO reservations (id,name,label,executable,browser,headed,profile,undetected,channel,owner,created,version) "
                                                 "VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s) ON CONFLICT DO NOTHING; SELECT changes() AS changed;")
                                            id name label executable browser headed (some-> path str) undetected channel caller created version)))))
          (conflict label profile path caller))
        {:id id :name name :label label}))))

(defn- reservation-state [{:keys [started executable name]}]
  (if-not (state/flag? started)
    {:status "reserved" :stop-reason nil}
    (let [report (try
                   (let [[_ out _] (native/execute executable ["--session" name "--json" "health"] {:timeout 8})]
                     (json/parse-string-strict out true))
                   (catch Exception _ nil))
          connected (get-in report [:browser :connected])
          down? (contains? #{"down" "stale" "stopped"} (:status report))]
      {:status (cond down? "stopped" (true? connected) "running" (false? connected) "stopped" :else "unknown")
       :stop-reason (when (and down? (string? (:last_exit report))
                            (str/starts-with? (:last_exit report) "session idle timeout")) "idle_timeout")})))

(defn reservations [{:keys [label profile]}]
  (let [caller (state/caller)
        filters (cond-> ["1=1"] label (conj (sql "label=%s" label))
                  profile (conj (sql "profile=%s" (str (state/profile-path profile)))))
        rows (state/query (str "SELECT *, " shares-column " FROM reservations WHERE " (str/join " AND " filters) " ORDER BY label;"))]
    (mapv (fn [{:keys [label browser profile started created owner id] :as row}]
            (let [people (shared row) owned (= caller owner)]
              (merge (reservation-state row) {:label label :browser browser :profile (basename profile) :started (state/flag? started)
               :created created :owner owner :is-owned owned :shared people
               :id (when (or owned (nil? owner) (some #{caller} people)) id)}))) rows)))

(defn hand-over [session to]
  (let [target (state/session-id to) row (state/reservation session)]
    (state/query (sql "UPDATE reservations SET owner=%s WHERE id=%s; DELETE FROM shares WHERE reservation=%s AND session=%s;" target session session target))
    (lease row)))

(defn share [session to]
  (let [target (state/session-id to) row (state/reservation session)]
    (state/query (sql (str "INSERT OR IGNORE INTO shares (reservation,session) "
                        "SELECT id,%s FROM reservations WHERE id=%s AND owner IS NOT %s;") target session target))
    (lease row)))

(defn unshare [session to]
  (let [target (state/session-id to) row (state/reservation session)]
    (state/query (sql "DELETE FROM shares WHERE reservation=%s AND session=%s;" session target))
    (lease row)))

(defn connect [session endpoint]
  (let [url (try (URI. endpoint) (catch Exception _ nil))]
    (when-not (and url (#{"http" "https" "ws" "wss"} (some-> (.getScheme url) str/lower-case))
                (.getHost url) (nil? (.getUserInfo url)) (nil? (.getRawQuery url)) (nil? (.getRawFragment url)))
      (fail "Use an explicit HTTP(S)/WS(S) CDP endpoint without credentials, query or fragment")))
  (let [{:keys [browser profile]} (state/reservation session)]
    (when-not (= browser "chromium") (fail "CDP requires a Chromium reservation. Reserve with :browser \"chromium\"."))
    (when profile (fail "CDP cannot use a managed profile; reserve without profile"))
    (when-not (= 1 (:changed (first (state/query (sql "UPDATE reservations SET cdp=%s, started=1 WHERE id=%s AND started=0; SELECT changes() AS changed;" endpoint session)))))
      (fail "Reservation already used. Reserve a new session to connect."))
    (native/run-command! session ["open" "about:blank"] {})))

(defn- check-url [url]
  (when-not (and (string? url) (re-find #"(?i)^\s*(https?|file|data|about):" url))
    (fail "Supply an explicit http(s), file, data or about URL")))

(defn open [session url {:keys [timeout] :or {timeout 60}}]
  (check-url url)
  (when-not (and (number? timeout) (<= 0.001 timeout 895)) (fail "timeout must be in [0.001, 895] seconds"))
  (let [{:keys [version browser executable started cdp channel headed profile undetected]} (state/reservation session)
        args (cond-> ["open" url] (native/version-at-least? version [0 9 58])
               (into ["--load-timeout" (str (long (* timeout 1000)))]))]
    (when (and (= browser "chromium") (not-any? state/flag? [started headed undetected])
            (not (or cdp channel profile)) (not (installer/chromium-installed? executable)))
      (fail (str "Headless Chromium for Spel " version " is missing. Run the pinned executable with install chromium.")))
    (native/run-command! session args {:timeout (+ timeout 5)})))

(def ^:private protected
  #{"--session" "--cdp" "--cdp-url" "--auto-connect" "--auto-launch" "--browser" "--provider" "--profile" "--user-data-dir"
    "--executable-path" "--channel" "--undetected" "--no-undetected" "--args" "--headed" "--headless" "--interactive"
    "--json" "--content-boundaries" "--command-budget" "--max-output" "--all-sessions" "--all" "--daemon"})

(def ^:private actions
  #{"click" "dblclick" "fill" "type" "press" "keydown" "keyup" "hover" "mouse" "select" "check" "uncheck" "focus" "clear"
    "scroll" "scrollintoview" "drag" "upload" "back" "forward" "reload" "wait" "get" "is" "find" "tab" "frame" "set"
    "console" "errors" "network" "trace" "annotate" "unannotate" "diff" "cookies" "storage" "download"})

(def ^:private dedicated
  {"open" "open" "goto" "open" "navigate" "open" "eval" "evaluate" "eval-js" "evaluate" "evaluate" "evaluate" "js" "evaluate"
   "eval-sci" "sci" "sci" "sci" "close" "release" "quit" "release" "snapshot" "snapshot"
   "screenshot" "screenshot" "health" "health" "cancel" "cancel"})

(defn- validate-argv [args]
  (doseq [arg args]
    (when-not (string? arg) (fail "Pass arguments as strings."))
    (when (#{"--help" "-h"} arg) (fail "Read (spel/help {:name \"spel.command\"}); --help is not a browser action"))
    (when (str/includes? arg "\u0000") (fail "An argument contains a NUL character. Remove it before calling Spel."))
    (let [flag (first (str/split arg #"=" 2))]
      (when (protected flag)
        (fail (str "Argument '" flag "' cannot override reservation or browser-global flags. Remove it and use the tool or reservation options instead."))))))

(defn command [session arguments {:keys [timeout] :or {timeout 60}}]
  (when-not (and (sequential? arguments) (seq arguments) (every? string? arguments))
    (fail "Pass a non-empty list of strings, such as [\"get\" \"url\"]."))
  (let [action (first arguments)]
    (when-let [tool (dedicated action)]
      (fail (str "Unsupported action '" action "'; use spel/" tool ".")))
    (when-not (actions action)
      (fail (str "Unsupported action '" action "'. Read syntax with (spel/help {:name \"spel.command\"}), including set viewport."))))
  (validate-argv arguments)
  (native/run-command! session arguments {:timeout timeout}))

(defn snapshot [session {:keys [scope selector depth interactive frames] :or {interactive true frames false}}]
  (when (and scope selector (not= scope selector)) (fail "scope and selector name one subtree; give one value"))
  (let [scope (or scope selector)]
    (when (and scope frames) (fail "scope and frames cannot be combined. Omit scope to include all iframes."))
    (when (and (some? depth) (not (and (integer? depth) (<= 1 depth 100)))) (fail "depth must be 1–100"))
    (when-not (boolean? frames) (fail "frames must be a bool"))
    (let [args (cond-> ["snapshot" "-c"] interactive (conj "-i") scope (into ["-s" scope]) depth (into ["-d" (str depth)]))]
      (validate-argv (rest args))
      (native/run-command! session (cond-> args frames (conj "--all")) {}))))

(defn- json-value? [x]
  (cond (map? x) (and (every? #(or (string? %) (keyword? %)) (keys x)) (every? json-value? (vals x)))
    (sequential? x) (every? json-value? x)
    (double? x) (not (or (Double/isNaN x) (Double/isInfinite x)))
    (number? x) true
    :else (or (nil? x) (string? x) (boolean? x))))

(defn- call-with
  "Returns code that calls the function `javascript` with JSON `args`."
  [javascript args]
  (when-not (and (sequential? args) (every? json-value? args))
    (fail "args must be a list of JSON values"))
  ;; The newline ends a trailing // comment; line numbers stay the same.
  (str "(" javascript "\n)(..." (json/generate-string (vec args)) ")"))

(defn evaluate [session javascript {:keys [args] :as opts}]
  (native/run-command! session ["eval-js" "--stdin"]
    (-> opts (dissoc :args) (assoc :stdin (cond-> javascript (some? args) (call-with args))))))

(defn sci [session code opts]
  (native/run-command! session ["eval-sci" "--stdin"] (assoc opts :stdin code)))

(defn screenshot [session path {:keys [annotated full-page] :or {annotated true}}]
  (let [target (fs/expand-home path)]
    (when-not (fs/absolute? target) (fail (str "Screenshot path '" path "' is not absolute. Use a new absolute path.")))
    (when (or (fs/exists? target) (fs/sym-link? target)) (fail (str "Screenshot path '" target "' already exists. Use a new path.")))
    (when-not (fs/directory? (fs/parent target)) (fail (str "Screenshot path '" target "' has no parent directory. Create the directory or use an existing one.")))
    (let [viewport? (and annotated (false? full-page))]
      (when viewport?
        (let [[code out] (native/execute (:executable (state/reservation session)) ["version"] {})
              version (second (re-matches #"spel (\d+\.\d+\.\d+)" (str/trim out)))]
          (when-not (and (zero? code) (native/version-at-least? version [0 9 38]))
            (fail "Annotated viewport screenshots require Spel 0.9.38 or newer. Install the current native release and reserve a new session."))))
      (native/run-command! session (cond-> ["screenshot" (str target)] annotated (conj "-a") viewport? (conj "--viewport") (true? full-page) (conj "-f")) {}))))

(defn health [{:keys [session]}]
  (if session
    (native/run-command! session ["health"] {:diagnostic true})
    (let [{:keys [version browsers-installed] :as installation} (installed)
          rows (state/query "SELECT name,executable,label,browser,headed,cdp,profile,channel,undetected,started FROM reservations ORDER BY label;")]
      (native/result "" "health"
        {:status (if installation "ok" "not_installed") :version version :browsers-installed browsers-installed
         :reservations (mapv (fn [row]
                               (-> row (merge (reservation-state row)) (dissoc :name :executable) (update :headed state/flag?) (update :undetected state/flag?)
                                 (update :started state/flag?) (update :cdp some?) (update :profile basename))) rows)} ""))))

(defn cancel [session command-id]
  (when-not (and (string? command-id) (re-matches #"[A-Za-z0-9_-]+" command-id) (not= "all" command-id))
    (fail "Supply one command ID from health, not all"))
  (native/run-command! session ["cancel" command-id] {:diagnostic true}))

(defn logs [session {:keys [lines] :or {lines 50}}]
  (when-not (and (integer? lines) (<= 1 lines 500)) (fail "lines must be 1–500"))
  (native/run-command! session ["logs" "-n" (str lines)] {:diagnostic true}))

(defn release [session]
  (let [result (native/run-command! session ["close"] {:diagnostic true})]
    (state/query (sql "DELETE FROM reservations WHERE id=%s; DELETE FROM shares WHERE reservation=%s;" session session))
    result))

(def ^:private secret-ref #"\$\{([A-Z][A-Z0-9_]*)\}")

(def ^:private local-steps #{"log" "pause"})

(defn- check-step [args]
  (let [[action text flag seconds] args]
    (if (local-steps action)
      (when-not (and (string? text) (not (str/blank? text)) (<= (count text) 2000)
                  (or (= (count args) 2)
                    (and (= action "pause") (= (count args) 4) (= flag "--timeout")
                      (string? seconds) (re-matches #"[1-9][0-9]{0,4}" seconds)
                      (<= (parse-long seconds) 86400))))
        (fail "Use [\"log\" text] or [\"pause\" text], optionally with --timeout and 1–86400 seconds. Text has at most 2000 characters."))
      (do
        (when-not (or (actions action) (#{"open" "snapshot" "eval-js" "auth"} action))
          (fail "A step is a list that starts with a spel.command action, open, snapshot, eval-js, auth, log or pause"))
        (validate-argv args)
        (when (some #{"--stdin"} args) (fail "A step cannot read stdin; pass JavaScript as one argument"))
        (when (= action "open")
          (check-url (when (= 2 (count args)) text)))
        (when (and (= action "auth") (not (#{"login" "list"} text)))
          (fail "A step can use auth login <name> or auth list; save a login with native spel auth save --password-stdin"))))))

(defn- normalize-steps [steps]
  (when-not (and (sequential? steps) (seq steps))
    (fail "Pass a non-empty list of steps, such as [[\"snapshot\"]]."))
  (let [rows
        (mapv (fn [item]
                (let [step (when (map? item) (update-keys item #(if (keyword? %) (name %) %)))
                      id (get step "id") args (if step (get step "command") item)]
                  (when (and step (or (not (contains? step "command")) (some #(not (#{"command" "id"} %)) (keys step))))
                    (fail "A step object has \"command\" and an optional \"id\""))
                  (when-not (or (nil? id) (and (string? id) (seq id))) (fail "A step id is a non-empty string"))
                  (when-not (sequential? args) (fail "A step is a list of browser arguments."))
                  (check-step args)
                  {:id id :cmd (vec args)})) steps)]
    (doseq [[id n] (frequencies (keep :id rows)) :when (> n 1)]
      (fail (str "Step id '" id "' is not unique. Give each step a different id.")))
    rows))

(defn- step-index [steps id fallback]
  (if (nil? id) fallback
    (or (first (keep-indexed (fn [i step] (when (= id (:id step)) i)) steps))
      (fail (str "No step has the id '" id "'. Use an id from the batch.")))))

(defn- step-kind [row] (first (:cmd row)))

(defn- batch-secrets [ask steps labels]
  (let [names (->> steps (remove #(local-steps (step-kind %))) (mapcat :cmd)
                (mapcat #(map second (re-seq secret-ref %))) distinct sort)
        missing (remove #(contains? labels %) names)]
    (when (seq missing)
      (fail (str "Give secrets a label for " (str/join ", " missing) "; the person types the value")))
    (into {} (for [name names
                   :let [{:keys [status value]} (ask {:title "Browser step secrets" :prompt (get labels name) :is-masked true})]]
               (do (when-not (= :answered status) (fail "No secrets were given; no step ran. Provide them to start the batch."))
                 (when (or (not (string? value)) (empty? value))
                   (fail (str "Secret " name " is empty; no step ran. Enter a value for it to start the batch.")))
                 [name value])))))

(defn- redact [value secrets]
  (cond
    (string? value) (reduce (fn [s [name secret]] (str/replace s secret (str "${" name "}")))
                      value (sort-by (comp - count val) secrets))
    (map? value) (update-vals value #(redact % secrets))
    (sequential? value) (mapv #(redact % secrets) value)
    :else value))

(defn- native-steps [session steps values bail timeout]
  (let [args (mapv (fn [{:keys [cmd]}] (mapv #(str/replace % secret-ref (fn [[_ name]] (get values name))) cmd)) steps)
        result (try
                 (doseq [argv args] (check-step argv))
                 (native/run-command! session (cond-> ["batch"] bail (conj "--bail"))
                   {:stdin (json/generate-string args) :timeout timeout})
                 (catch Exception e
                   (fail (redact (or (ex-message e) "Spel batch failed.") values))))
        rows (get (:data result) "results")]
    (when-not (vector? rows)
      (fail "Spel batch returned no step results. Check (spel/logs session {}) and the page before retrying."))
    [(redact rows values) (redact (:warnings result) values)]))

(defn- pause-step [ask {:keys [id cmd] :as row}]
  (let [[_ text _ seconds] cmd
        title (str "Browser step" (when id (str " " id)))
        answer (ask {:title (subs title 0 (min 120 (count title))) :prompt text :is-confirmation true
                     :timeout-ms (* 1000 (parse-long (or seconds "900")))})]
    (when-not (and (= :answered (:status answer)) (true? (:value answer)))
      (fail (str "batch step '" (or id "pause") "' got no Continue. Earlier steps ran and later steps did not. Check the page before resuming.")))
    (assoc row :success true :data {:continued true} :error nil)))

(defn- batch-part [session part values bail timeout]
  (let [native (remove #(= "log" (step-kind %)) part)
        [results warning] (if (seq native) (native-steps session native values bail timeout) [[] ""])]
    (loop [steps part, results results, rows []]
      (if-let [row (first steps)]
        (if (= "log" (step-kind row))
          (recur (next steps) results (conj rows (assoc row :success true :data {:log (second (:cmd row))} :error nil)))
          (if-let [result (first results)]
            (let [rows (conj rows (merge (dissoc result "id" "cmd") row))]
              (if (and bail (not (get result "success"))) [rows warning]
                (recur (next steps) (next results) rows)))
            [rows warning]))
        [rows warning]))))

(defn batch [session steps {:keys [start until bail secrets timeout] :or {bail true timeout 300}}]
  (let [steps (normalize-steps steps)
        start-index (step-index steps start 0) end-index (step-index steps until (dec (count steps)))
        _ (when (< end-index start-index) (fail (str "Step '" until "' comes before step '" start "'. Choose an end at or after the start.")))
        selected (subvec steps start-index (inc end-index))
        {:keys [name]} (state/reservation session)
        ask #(state/service 'vis.extension/ask! [%])
        _ (when (and (some #(= "pause" (step-kind %)) selected) (not (resolve 'vis.extension/ask!)))
            (fail "Update Vis to use the Babashka Spel service ask!. No step ran."))
        values (batch-secrets ask selected (update-keys (or secrets {}) #(if (keyword? %) (clojure.core/name %) %)))
        [rows warnings] (loop [steps selected, done [], warnings []]
                          (if (seq steps)
                            (if (= "pause" (step-kind (first steps)))
                              (recur (next steps) (conj done (pause-step ask (first steps))) warnings)
                              (let [[part rest] (split-with #(not= "pause" (step-kind %)) steps)
                                    [rows warning] (batch-part session part values bail timeout)
                                    warnings (cond-> warnings (seq warning) (conj warning))]
                                (if (< (count rows) (count part)) [(into done rows) warnings]
                                  (recur rest (into done rows) warnings))))
                            [done warnings]))
        failed (keep-indexed (fn [i row] (when-not (or (:success row) (get row "success")) [i row])) rows)]
    (when-let [[i row] (first failed)]
      (fail (str "batch step '" (or (:id row) (str/join " " (take 2 (:cmd row)))) "' (" (inc i) " of " (count selected) ") failed: "
              (str/replace (str (or (get row "error") "no error text")) #"\.+$" "") ". " (count failed)
              " step(s) failed; Earlier steps ran and nothing was retried. Check the page before resuming.")))
    (native/result name "batch" {:count (count rows) :success true :results rows
                                 :output (into [] (keep (fn [{:keys [id] :as row}]
                                                          (case (step-kind row)
                                                            "log" {:id id :log (get-in row [:data :log])}
                                                            "eval-js" {:id id :value (get-in row ["data" "result"])}
                                                            nil))) rows)}
      (str/join "\n" warnings))))
