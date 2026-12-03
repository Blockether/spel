(ns vis-spel.state
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [vis.extension]))

(def ^:dynamic *home* (fs/path (System/getProperty "user.home") ".vis" "spel"))

(defn fail [message] (throw (ex-info message {})))

(defn service [sym args]
  (if-let [f (resolve sym)]
    (apply f args)
    (fail (str "Update Vis to use the Babashka Spel service " (name sym) "."))))

(defn caller []
  (or (:session-id (service 'vis.extension/caller []))
    (fail "Vis did not return the calling session ID.")))

(defn private-dir! [path]
  (if (fs/windows?)
    (fs/create-dirs path)
    (fs/create-dirs path {:posix-file-permissions "rwx------"})))

(defn- sql-value [v]
  (cond
    (nil? v) "NULL"
    (boolean? v) (if v "1" "0")
    (integer? v) (str v)
    ;; Encode data separately from the SQL syntax, including quotes and line breaks.
    (string? v) (str "CAST(X'" (apply str (map #(format "%02x" (bit-and % 255)) (.getBytes v "UTF-8"))) "' AS TEXT)")
    :else (fail "Invalid SQLite value.")))

(defn sql [s & values]
  (apply format s (map sql-value values)))

(defn- sqlite [text]
  (let [binary (or (fs/which "sqlite3") (fail "Install the sqlite3 command and put it on PATH to use Spel with Babashka."))
        path (str (fs/path *home* "sessions.sqlite3"))
        {:keys [exit out err]} @(proc/process [(str binary) "-batch" "-bail" "-init" (if (fs/windows?) "NUL" "/dev/null") "-json" path]
                                  {:in (str ".timeout 10000\n" text "\n") :out :string :err :string})]
    (when-not (zero? exit)
      (throw (ex-info "Spel could not access its SQLite reservation database." {:sqlite-error err})))
    (if (str/blank? out) [] (json/parse-string-strict out true))))

(def ^:private tables
  (str "CREATE TABLE IF NOT EXISTS installation (singleton INTEGER PRIMARY KEY CHECK(singleton=1), version TEXT NOT NULL, executable TEXT NOT NULL, browsers INTEGER NOT NULL);\n"
    "CREATE TABLE IF NOT EXISTS reservations (id TEXT PRIMARY KEY, name TEXT UNIQUE NOT NULL, label TEXT UNIQUE NOT NULL, executable TEXT NOT NULL, browser TEXT NOT NULL, headed INTEGER NOT NULL, cdp TEXT, started INTEGER NOT NULL DEFAULT 0, profile TEXT, undetected INTEGER NOT NULL DEFAULT 0, channel TEXT, owner TEXT, created INTEGER, version TEXT);\n"
    "CREATE TABLE IF NOT EXISTS shares (reservation TEXT NOT NULL, session TEXT NOT NULL, PRIMARY KEY (reservation, session));\n"))

(def ^:private columns
  {"profile" "TEXT" "undetected" "INTEGER NOT NULL DEFAULT 0" "channel" "TEXT"
   "owner" "TEXT" "created" "INTEGER" "version" "TEXT"})

(defn query [text]
  (private-dir! *home*)
  (loop [attempt 0]
    (let [existing (set (map :name (sqlite "PRAGMA table_info(reservations);")))
          result (try
                   (sqlite (str "BEGIN IMMEDIATE;\n" tables
                             (when (seq existing)
                               (apply str (for [[name type] columns :when (not (existing name))]
                                            (str "ALTER TABLE reservations ADD COLUMN " name " " type ";\n"))))
                             "CREATE UNIQUE INDEX IF NOT EXISTS reservations_profile ON reservations(profile) WHERE profile IS NOT NULL;\n"
                             "DELETE FROM shares WHERE reservation NOT IN (SELECT id FROM reservations);\n"
                             text "\nCOMMIT;"))
                   (catch clojure.lang.ExceptionInfo e e))]
      ;; Python can migrate the same legacy file between our read and write lock.
      (if (instance? clojure.lang.ExceptionInfo result)
        (if (and (< attempt 6) (str/includes? (or (:sqlite-error (ex-data result)) "") "duplicate column name"))
          (recur (inc attempt))
          (throw result))
        result))))

(defn profile-path [name]
  (when-not (and (string? name) (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]{0,79}" name))
    (fail "profile name must be 1–80 letters, digits, underscores or hyphens"))
  (let [root (fs/path (fs/canonicalize *home*) "profiles")
        path (fs/path root name)]
    (doseq [p [root path]]
      (when (or (fs/sym-link? p) (and (fs/exists? p) (not (fs/directory? p))))
        (fail (str "Managed profile path '" p "' is not an ordinary directory. Use a private directory; profiles accept directories, not links.")))
      (when (and (not (fs/windows?)) (fs/exists? p) (not (re-matches #"...------" (java.nio.file.attribute.PosixFilePermissions/toString (fs/posix-file-permissions p)))))
        (fail (str "Managed profile directory '" p "' is not private. Set its mode to 0700."))))
    path))

(defn reservation [id]
  (when-not (and (string? id) (re-matches #"[0-9a-f]{32}" id))
    (fail "Use the id returned by spel.reserve, not a native session name"))
  (or (first (query (sql "SELECT * FROM reservations WHERE id=%s;" id)))
    (fail "Unknown or released reservation; no browser was touched. Check (spel/reservations {}) or (spel/reserve {}).")))

(defn session-id [to]
  (or (when (string? to) (second (re-matches #"(?:vis_session_id#)?([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})" to)))
    (fail "to must be a Vis session id or a vis_session_id#<uuid> marker")))

(defn flag? [n] (= 1 n))
