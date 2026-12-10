(ns vis-spel.core-test
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests use-fixtures]]
            [vis.extension :as vis]
            [vis-spel.core :as spel]
            [vis-spel.install :as install]
            [vis-spel.native :as native]
            [vis-spel.state :as state :refer [sql]]))

(def ^:private a "11111111-1111-4111-8111-111111111111")

(def ^:private b "22222222-2222-4222-8222-222222222222")

(def ^:dynamic *owner* nil)

(def ^:dynamic *calls* nil)

(def ^:dynamic *answers* nil)

(def ^:dynamic *native-error* nil)

(defn- fake-cli [binary args opts]
  (swap! *calls* conj [binary args opts])
  (let [action (some #{"version" "health" "batch"} args)]
    (cond
      (some #{"--dry-run"} args) [0 (str "  Install location: " (fs/path state/*home* "chromium_headless_shell-1248")) ""]
      (= action "version") [0 "spel 0.9.59\n" ""]
      (= action "health") [1 "{\"status\":\"stopped\"}" "warning"]
      @*native-error* [1 "{\"error\":\"Fixture failure\",\"error_code\":\"FIXTURE\"}" ""]
      (= action "batch") [0 (json/generate-string
                              {"results" (mapv (fn [cmd] {"success" true "cmd" cmd "data" {"result" (last cmd)} "error" nil})
                                           (json/parse-string-strict (:stdin opts)))}) ""]
      :else [0 "{\"result\":{\"has-hyphen\":true}}" "warning\n"])))

(use-fixtures :each
  (fn [f]
    (fs/with-temp-dir [home {}]
      (binding [state/*home* home *owner* (atom a) *calls* (atom []) *answers* (atom []) *native-error* (atom false)
                vis/*host-call* (fn [op opts]
                                  (case op
                                    :caller {"session_id" @*owner*}
                                    :ask (let [[expected result] (first @*answers*)]
                                           (is (= expected opts))
                                           (swap! *answers* subvec 1)
                                           result)))]
        (with-redefs [native/execute fake-cli]
          (f))))))

(defn- seed! []
  (let [binary (str (fs/path state/*home* "fixture-spel"))]
    (spit binary "test executable")
    (let [dir (fs/create-dirs (fs/path state/*home* "chromium_headless_shell-1248" "fixture"))
          shell (fs/file dir "headless_shell")]
      (spit shell "")
      (.setExecutable shell true))
    (state/query (sql "INSERT INTO installation VALUES(1,'0.9.59',%s,1);" binary))
    binary))

(deftest missing-browser-keeps-the-reservation-releasable
  (seed!)
  (fs/move (fs/path state/*home* "chromium_headless_shell-1248")
    (fs/path state/*home* "chromium_headless_shell-1255"))
  (is (false? (:browsers-installed (spel/installed))))
  (let [{:keys [id]} (spel/reserve {})]
    (is (thrown-with-msg? Exception #"Chromium.*missing" (spel/open id "about:blank" {})))
    (is (false? (:started (first (spel/reservations {})))))
    (spel/release id)
    (is (empty? (spel/reservations {})))))

(deftest discovery
  (is (= 23 (count (:members (first (spel/spec {}))))))
  (is (= "spel.command" (:name (spel/spec {:name "spel.command"}))))
  (is (str/includes? (spel/help {}) "spel.snapshot —"))
  (is (str/includes? (spel/help {:name "workflow"}) "Let the person sign in"))
  (is (str/includes? (spel/help {:name "spel.command"}) "set viewport"))
  (is (thrown-with-msg? Exception #"Unknown catalog name" (spel/spec {:name "spel.nope"})))
  (is (thrown-with-msg? Exception #"Unknown catalog name" (spel/help {:name "spel.nope"}))))

(deftest profiles-installation-and-reservations
  (is (nil? (spel/installed)))
  (is (= "not_installed" (get-in (spel/health {}) [:data :status])))
  (is (thrown-with-msg? Exception #"not installed" (spel/reserve {})))
  (let [binary (seed!)]
    (is (= {:executable binary :version "0.9.59" :browsers-installed true} (spel/installed)))
    (fs/delete binary)
    (is (nil? (spel/installed)))
    (spit binary "test executable"))
  (is (thrown-with-msg? Exception #"not default" (spel/reserve {:label "default"})))
  (is (thrown-with-msg? Exception #"prepare-profile" (spel/reserve {:profile "work"})))
  (is (thrown-with-msg? Exception #"profile name" (spel/prepare-profile "../private")))
  (is (thrown-with-msg? Exception #"profile name" (spel/reservations {:profile "../private"})))
  (let [p (spel/prepare-profile "work")
        {:keys [id] :as lease} (spel/reserve {:label "work" :profile "work"})]
    (is (fs/directory? (:path p)))
    (is (= p (spel/prepare-profile "work")))
    (is (= [id] (mapv :id (spel/reservations {:profile "work"}))))
    (reset! *owner* b)
    (is (= [nil] (mapv :id (spel/reservations {}))))
    (is (thrown-with-msg? Exception (re-pattern a) (spel/reserve {:label "another" :profile "work"})))
    (is (= lease (spel/share id b)))
    (is (= [id] (mapv :id (spel/reservations {}))))
    (is (= lease (spel/unshare id b)))
    (is (= [nil] (mapv :id (spel/reservations {}))))
    (is (= lease (spel/hand-over id (str "vis_session_id#" b))))
    (is (= [id] (mapv :id (spel/reservations {}))))
    (doseq [f [spel/share spel/unshare spel/hand-over]]
      (is (thrown-with-msg? Exception #"Vis session id" (f id "wrong"))))
    (is (= "close" (:action (spel/release id))))
    (is (= [] (spel/reservations {})))
    (is (thrown-with-msg? Exception #"released" (spel/release id)))))

(deftest installer-checks-github-and-verifies-bytes
  (let [asset "spel-fixture"
        data (.getBytes "abc" "UTF-8")
        digest "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        url (str "https://github.com/Blockether/spel/releases/download/v0.9.59/" asset)
        asset-data (atom {:name asset :digest digest :browser_download_url url :size 3})]
    (with-redefs [install/asset-name (constantly asset)
                  install/metadata (fn [path]
                                     (if (str/starts-with? path "?")
                                       [[{:tag_name "vis-spel/v0.2.1"} {:tag_name "v0.9.59" :published_at "date"}
                                         {:tag_name "v0.9.10"} {:tag_name "v0.9.60" :prerelease true}] "rel=\"next\""]
                                       [{:tag_name "v0.9.59" :assets [@asset-data]} ""]))
                  install/request (fn [actual _]
                                    (is (= url actual))
                                    {:body (java.io.ByteArrayInputStream. data)})]
      (is (= {:page 1 :next-page 2 :releases [{:version "0.9.59" :published-at "date"
                                               :url "https://github.com/Blockether/spel/releases/tag/v0.9.59"}]}
            (spel/releases {})))
      (is (thrown-with-msg? Exception #"positive integer" (spel/releases {:page 0})))
      (is (thrown-with-msg? Exception #"stable version" (spel/install {:version "nightly"})))
      (swap! asset-data assoc :browser_download_url "https://example.invalid/fixture")
      (is (thrown-with-msg? Exception #"official release" (spel/install {})))
      (swap! asset-data assoc :browser_download_url url :size 4)
      (is (thrown-with-msg? Exception #"size verification" (spel/install {})))
      (is (nil? (spel/installed)))
      (swap! asset-data assoc :size 3)
      (let [installed (spel/install {:browsers false})]
        (is (= "abc" (slurp (:executable installed))))
        (is (= installed (spel/installed)))
        (is (= false (:browsers-installed installed)))
        (spit (:executable installed) "bad")
        (is (thrown-with-msg? Exception #"different SHA-256" (spel/install {})))))))

(deftest browser-commands-stay-scoped
  (seed!)
  (let [{:keys [id name]} (spel/reserve {})]
    (is (thrown-with-msg? Exception #"without credentials" (spel/connect id "http://user:pw@localhost:9222")))
    (is (= "open" (:action (spel/connect id "http://localhost:9222"))))
    (is (thrown-with-msg? Exception #"already used" (spel/connect id "http://localhost:9222")))
    (is (= name (:session (spel/open id "about:blank" {:timeout 42}))))
    (is (some #{"42000"} (second (last @*calls*))))
    (is (= 57 (:timeout (last (last @*calls*)))))
    (is (thrown-with-msg? Exception #"explicit" (spel/open id "javascript:alert(1)" {})))
    (is (= "snapshot" (:action (spel/snapshot id {:selector "#content" :depth 2}))))
    (is (some #{"#content"} (second (last @*calls*))))
    (is (thrown-with-msg? Exception #"one subtree" (spel/snapshot id {:scope "a" :selector "b"})))
    (is (= true (get-in (spel/command id ["get" "title"] {}) [:data "result" "has-hyphen"])))
    (is (thrown-with-msg? Exception #"cannot override" (spel/command id ["get" "--session=default"] {})))
    (is (= "eval-js" (:action (spel/evaluate id "a\nb" {}))))
    (is (= "a\nb" (get-in @*calls* [(dec (count @*calls*)) 2 :stdin])))
    (is (thrown-with-msg? Exception #"timeout" (spel/evaluate id "x" {:timeout 0})))
    ;; Same code text as the Python runtime: data reaches the function as JSON.
    (spel/evaluate id "(p, n) => n // count" {:args ["draw\\(|ż" {"n" 1}]})
    (is (= "((p, n) => n // count\n)(...[\"draw\\\\(|ż\",{\"n\":1}])"
           (get-in @*calls* [(dec (count @*calls*)) 2 :stdin])))
    (is (not (contains? (get-in @*calls* [(dec (count @*calls*)) 2]) :args)))
    (let [n (count @*calls*)]
      (is (thrown-with-msg? Exception #"args must be" (spel/evaluate id "(p) => p" {:args "draw"})))
      (is (thrown-with-msg? Exception #"args must be" (spel/evaluate id "(p) => p" {:args [##NaN]})))
      (is (= n (count @*calls*))))
    (is (= "eval-sci" (:action (spel/sci id "(+ 1 2)" {}))))
    (is (thrown-with-msg? Exception #"timeout" (spel/sci id "x" {:timeout 901})))
    (let [path (str (fs/path state/*home* "screen.png"))]
      (is (= "screenshot" (:action (spel/screenshot id path {:full-page false}))))
      (is (= ["-a" "--viewport"] (take-last 2 (second (last @*calls*)))))
      (spit path "present")
      (is (thrown-with-msg? Exception #"already exists" (spel/screenshot id path {}))))
    (is (= "stopped" (get-in (spel/health {:session id}) [:data "status"])))
    (is (thrown-with-msg? Exception #"released" (spel/health {:session (apply str (repeat 32 "9"))})))
    (is (= "cancel" (:action (spel/cancel id "id-1"))))
    (is (thrown-with-msg? Exception #"not all" (spel/cancel id "all")))
    (is (= "logs" (:action (spel/logs id {:lines 3}))))
    (is (thrown-with-msg? Exception #"1–500" (spel/logs id {:lines 0})))
    (reset! *native-error* true)
    (is (thrown-with-msg? Exception #"Fixture failure" (spel/release id)))
    (is (= [id] (mapv :id (spel/reservations {}))))))

(deftest batch-uses-private-confirmation-and-redacts-results
  (seed!)
  (let [{:keys [id]} (spel/reserve {})
        opts {:secrets {"S" "Example"}}
        pause {:title "Browser step" :prompt "Continue?" :is-confirmation true :timeout-ms 12000}]
    (is (thrown-with-msg? Exception #"Give secrets a label" (spel/batch id [["eval-js" "${S}"]] {})))
    (is (thrown-with-msg? Exception #"not unique" (spel/batch id [{:id "same" :command ["snapshot"]} {:id "same" :command ["snapshot"]}] {})))
    (is (empty? @*calls*))
    (reset! *answers* [[{:title "Browser step secrets" :prompt "Example" :is-masked true} {"status" "answered" "value" "private fixture"}]
                       [pause {"status" "answered" "value" true}]])
    (let [result (spel/batch id [["eval-js" "${S}"] ["pause" "Continue?" "--timeout" "12"] ["log" "done"]] opts)]
      (is (= [{:id nil :value "${S}"} {:id nil :log "done"}] (get-in result [:data :output])))
      (is (true? (get-in result [:data :results 1 :data :continued])))
      (is (not (str/includes? (pr-str result) "private fixture"))))
    (reset! *answers* [[pause {"status" "cancelled"}]])
    (let [before (count @*calls*)]
      (is (thrown-with-msg? Exception #"no Continue" (spel/batch id [["pause" "Continue?" "--timeout" "12"] ["eval-js" "not run"]] {})))
      (is (= before (count @*calls*))))))

(deftest migrates-old-python-reservations-without-hiding-unowned-id
  (let [db (str (fs/path state/*home* "sessions.sqlite3"))
        id "0123456789abcdef0123456789abcdef"]
    (is (zero? (:exit @(proc/process [(str (fs/which "sqlite3")) db]
                         {:in (str "CREATE TABLE reservations (id TEXT PRIMARY KEY, name TEXT UNIQUE NOT NULL, label TEXT UNIQUE NOT NULL, "
                                "executable TEXT NOT NULL, browser TEXT NOT NULL, headed INTEGER NOT NULL, cdp TEXT, started INTEGER NOT NULL DEFAULT 0);\n"
                                (sql "INSERT INTO reservations VALUES (%s,'agent-old','legacy','/test/spel','chromium',0,NULL,1);" id))
                          :out :string :err :string}))))
    (is (= [{:label "legacy" :browser "chromium" :profile nil :started true :status "stopped" :stop-reason nil :created nil
             :owner nil :is-owned false :shared [] :id id}]
          (spel/reservations {})))
    (is (= {:id id :name "agent-old" :label "legacy"} (spel/hand-over id b)))
    (is (nil? (:id (first (spel/reservations {})))))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'vis-spel.core-test)]
    (when (pos? (+ fail error)) (System/exit 1))))
