(ns vis.extension
  "Host services for trusted Babashka extension tools."
  (:require [clojure.string :as str])
  (:refer-clojure :exclude [getenv])
  (:import [java.util Base64]))

(def ^:dynamic ^:no-doc *host-call* nil)

(defn- call!
  [op payload]
  (if *host-call*
    (*host-call* op payload)
    (throw (ex-info "Use Vis extension services inside a tool call." {}))))

(defn setting "Read a setting declared by this extension." [id] (call! :setting (name id)))

(defn getenv "Read an environment variable declared by this extension." [name] (call! :env name))

(defn state-dir
  "Return the absolute path to this extension's state directory."
  []
  (call! :state-dir nil))

(defn attach-file!
  "Attach a file to this tool call. Give an absolute path."
  ([path] (attach-file! path {}))
  ([path opts] (call! :attach (assoc opts :path (str path)))))

(defn attach-bytes!
  "Attach bytes to this tool call. Give :filename or :media-type in opts."
  [^bytes data opts]
  (call! :attach (assoc opts :base64 (.encodeToString (Base64/getEncoder) data))))

(defn caller
  "Return the session ID, turn number, and whether the caller is a child session."
  []
  (let [row (call! :caller nil)]
    {:session-id (get row "session_id") :turn (get row "turn") :is-child (get row "is_child")}))

(defn workspace-root
  "Return the absolute workspace path for the calling session."
  []
  (call! :workspace-root nil))

(defn temp-dir "Return a writable scratch directory for this tool call." [] (call! :temp-dir nil))

(defn ask!
  "Ask for text or confirmation. Set :is-masked for a secret or :is-confirmation for Continue/Stop."
  [opts]
  (let [row (call! :ask opts)]
    {:status (keyword (get row "status")) :value (get row "value")}))

(defn run-process!
  "Run an argument vector in the session jail with merged output."
  ([argv] (run-process! argv {}))
  ([argv opts] (call! :process [argv opts])))

(defn- shell-handle [row]
  (when row
    {:id (get row "id") :exit (get row "exit") :out (get row "out")
     :status (keyword (get row "status"))}))

(defn shell!
  "Start a jailed shell. :timeout-secs is the initial wait, not a process deadline."
  ([command] (shell! command {}))
  ([command opts] (shell-handle (call! :shell [command opts]))))

(defn shell-wait
  "Wait up to timeout-secs for an owned shell. Use 0 to poll without waiting."
  [id timeout-secs]
  (shell-handle (call! :shell-wait [id timeout-secs])))

(defn shell-attach
  "Attach to a live shell that this extension owns, or return nil."
  [shell-id]
  (shell-handle (call! :shell-attach shell-id)))

(defn shell-cancel!
  "Request that Vis stop an owned shell and its descendants."
  [id]
  (call! :shell-cancel id))

(defn- speech-value [value]
  (cond (map? value) (into {} (map (fn [[k v]]
                                    [(keyword (str/replace k "_" "-")) (speech-value v)])) value)
        (vector? value) (mapv speech-value value)
        :else value))

(defn speech!
  "Call :voices, :speak, :transcribe, :add-voice, :update-voice, or :remove-voice.
   Audio enters and leaves as :base64 strings."
  [op payload]
  (speech-value (call! :speech [(name op) payload])))

(defn notify!
  "Send a session notice. Options include :level, :title, and :duration-ms."
  ([text] (notify! text {}))
  ([text opts] (call! :notify (assoc opts :text text))))
