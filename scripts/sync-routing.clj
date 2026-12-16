(require '[clojure.string :as str])

;; Keep both guides readable without a build, including in a source checkout.
(let [decision (first (str/split (slurp "extensions/vis-spel/src/prompt.txt") #"\n\n"))
      block #"(?s)## Decide\n\n.+?\n\n"]
  (doseq [path ["resources/com/blockether/spel/templates/skills/spel/SKILL.md"
                "extensions/vis-spel/src/workflow.md"]]
    (let [guide (str/replace (slurp path) "\r\n" "\n")]
      (assert (re-find block guide) (str "Missing decision in " path))
      (spit path (str/replace-first guide block (fn [_] (str "## Decide\n\n" decision "\n\n")))))))
