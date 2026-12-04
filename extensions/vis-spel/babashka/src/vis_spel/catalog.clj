(ns vis-spel.catalog
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [vis-spel.state :refer [fail]]))

(defn- read-resource [path]
  (slurp (io/resource (str "vis_spel/" path)) :encoding "UTF-8"))

(def ^:private tools
  (delay
    (let [package (-> (io/resource "vis_spel/catalog.json") io/file .getParentFile .getParentFile .getParentFile .getParentFile)
          {:keys [tools types]} (json/parse-string (read-resource "catalog.json") true)
          declaration (json/parse-string (slurp (io/file package "vis-extension.json") :encoding "UTF-8") true)
          declarations (some #(when (= "spel" (:namespace %)) (:methods %)) (:groups declaration))]
      (letfn [(type-spec [id]
                (-> (nth types id)
                  (update :arguments #(mapv type-spec %))
                  (update :fields #(mapv field-spec %))))
              (field-spec [data] (update data :type type-spec))]
        (into (sorted-map)
          (for [{:keys [id doc tag]} declarations
                :let [{:keys [help_suffix] :as entry} (get tools (keyword id))
                      name (str "spel." id)]]
            [name {:spec (-> entry (dissoc :help_suffix) (assoc :name name :description doc :tag tag)
                           (update :returns type-spec) (update :parameters #(mapv field-spec %)))
                   :help (str name (:signature entry) "\n\n" doc help_suffix)}]))))))

(defn- lookup [name]
  (or (get @tools name) (fail (str "Unknown catalog name: '" name "'"))))

(defn spec [{:keys [name]}]
  (when-not (or (nil? name) (string? name)) (fail "Catalog name must be a string or None"))
  (let [namespace #(hash-map :name "spel" :members (mapv :spec (vals @tools)))]
    (case name nil [(namespace)] "spel" (namespace) (:spec (lookup name)))))

(defn help [{:keys [name]}]
  (case name
    nil (str/join "\n" (into ["Spel browser tools. Read one with (spel/help {:name \"spel.<tool>\"})."
                              "Read (spel/help {:name \"spel.command\"}) for action syntax, including set viewport."
                              "Read (spel/help {:name \"workflow\"}) for the browser guide." ""]
                         (for [[name {:keys [spec]}] @tools]
                           (str name " — " (first (str/split-lines (:description spec)))))))
    "workflow" (read-resource "workflow.md")
    "spel" (str "spel\n\n" (str/join "\n\n" (map :help (vals @tools))))
    (do (when-not (string? name) (fail "Catalog name must be a string"))
      (or (get-in @tools [name :help])
        (fail (str "Unknown catalog name: '" name "'. Use (spel/help {}) to list tools or "
                "(spel/help {:name \"spel.command\"}) for browser action syntax, including set viewport."))))))
