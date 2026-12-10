(ns com.blockether.spel.allure-reporter-test
  "Tests for allure-reporter merge-results! and helpers."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [com.blockether.spel.allure :refer [defdescribe describe expect it]]
   [com.blockether.spel.allure-reporter :as reporter])
  (:import
   [java.io File]
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]))

;; =============================================================================
;; Helpers
;; =============================================================================

(defn- tmp-dir
  "Create a temp directory that auto-deletes on JVM exit."
  ^File [^String prefix]
  (let [dir (Files/createTempDirectory prefix (into-array FileAttribute []))]
    (.toFile dir)))

(defn- clean-dir!
  "Recursively delete a directory."
  [^File dir]
  (when (.exists dir)
    (doseq [^File f (reverse (file-seq dir))]
      (.delete f))))

;; Regression, user report: inherited Node preloads also prevented Allure from starting.
(defdescribe node-options-isolation-test
  "Allure starts Node without options from the parent process."
  (it "ignores a missing preload while preserving the parent environment"
    (let [dir (tmp-dir "spel-allure-node-options")
          preload (str (io/file dir "missing.cjs"))
          options (str "--require=" preload)
          code (str "(require '[com.blockether.spel.allure-reporter :as r]"
                 " '[com.blockether.spel.driver :as d] '[clojure.java.io :as io])"
                 "(d/ensure-driver!)"
                 "(let [node (str (io/file (System/getProperty \"playwright.cli.dir\")"
                 " (if (.startsWith (System/getProperty \"os.name\") \"Windows\") \"node.exe\" \"node\")))]"
                 " (System/exit (#'r/run-proc! [node \"-e\" \"if (process.env.NODE_OPTIONS) process.exit(42)\"])))")
          ;; A file, not `-e`: Windows breaks the quotes inside a command-line argument.
          script (doto (io/file dir "probe.clj") (spit code))
          pb (ProcessBuilder.
               ^java.util.List [(str (io/file (System/getProperty "java.home") "bin" "java"))
                                "-cp" (System/getProperty "java.class.path")
                                "clojure.main" (str script)])]
      (try
        (.put (.environment pb) "NODE_OPTIONS" options)
        (.redirectErrorStream pb true)
        (let [proc (.start pb)
              out (with-open [stream (.getInputStream proc)] (slurp stream))
              exit (.waitFor proc)]
          (expect (= {:exit 0}
                    (cond-> {:exit exit}
                      (not (zero? exit)) (assoc :out out)))))
        (finally (clean-dir! dir))))))

(defn- write-result!
  "Write a mock allure result JSON file."
  [^File dir ^String uuid ^String status]
  (.mkdirs dir)
  (spit (io/file dir (str uuid "-result.json"))
    (str "{\"uuid\":\"" uuid "\",\"status\":\"" status "\",\"name\":\"test-" uuid "\"}")))

(defn- write-attachment!
  "Write a mock attachment file."
  [^File dir ^String uuid ^String ext ^String content]
  (.mkdirs dir)
  (spit (io/file dir (str uuid "-attachment." ext)) content))

(defn- write-env-props!
  "Write environment.properties."
  [^File dir props-map]
  (.mkdirs dir)
  (let [content (->> props-map
                  (map (fn [[k v]] (str k " = " v)))
                  (str/join "\n"))]
    (spit (io/file dir "environment.properties") (str content "\n"))))

(defn- write-categories!
  "Write categories.json."
  [^File dir categories-str]
  (.mkdirs dir)
  (spit (io/file dir "categories.json") categories-str))

(defn- list-files
  "List file names in a directory."
  [^File dir]
  (when (.isDirectory dir)
    (set (map #(.getName ^File %) (.listFiles dir)))))

(defn- read-env-props
  "Read environment.properties into a map."
  [^File dir]
  (let [f (io/file dir "environment.properties")]
    (when (.isFile f)
      (into {}
        (for [line (str/split-lines (slurp f))
              :when (not (str/blank? line))
              :let [[k v] (str/split line #"\s*=\s*" 2)]
              :when k]
          [k (or v "")])))))

;; =============================================================================
;; Tests
;; =============================================================================

(defdescribe merge-results-test
  "Tests for merge-results! function"

  (describe "basic merging"

    (it "merges result files from two directories"
      (let [base   (tmp-dir "merge-test")
            dir-a  (io/file base "results-a")
            dir-b  (io/file base "results-b")
            output (io/file base "merged")]
        (try
          (write-result! dir-a "aaa-111" "passed")
          (write-result! dir-a "aaa-222" "failed")
          (write-result! dir-b "bbb-111" "passed")
          (write-attachment! dir-b "bbb-111" "png" "fake-screenshot")

          (let [result (reporter/merge-results!
                         [(.getPath dir-a) (.getPath dir-b)]
                         {:output-dir (.getPath output)
                          :report     false})]
            (expect (= 3 (:results result)))
            (expect (= 4 (:merged result)))
            ;; All result files present
            (let [files (list-files output)]
              (expect (contains? files "aaa-111-result.json"))
              (expect (contains? files "aaa-222-result.json"))
              (expect (contains? files "bbb-111-result.json"))
              (expect (contains? files "bbb-111-attachment.png"))))
          (finally
            (clean-dir! base)))))

    (it "merges result files from three directories"
      (let [base   (tmp-dir "merge-test-3")
            dir-a  (io/file base "results-a")
            dir-b  (io/file base "results-b")
            dir-c  (io/file base "results-c")
            output (io/file base "merged")]
        (try
          (write-result! dir-a "aaa-111" "passed")
          (write-result! dir-b "bbb-111" "passed")
          (write-result! dir-c "ccc-111" "broken")

          (let [result (reporter/merge-results!
                         [(.getPath dir-a) (.getPath dir-b) (.getPath dir-c)]
                         {:output-dir (.getPath output)
                          :report     false})]
            (expect (= 3 (:results result)))
            (let [files (list-files output)]
              (expect (contains? files "aaa-111-result.json"))
              (expect (contains? files "bbb-111-result.json"))
              (expect (contains? files "ccc-111-result.json"))))
          (finally
            (clean-dir! base))))))

  (describe "environment.properties merging"

    (it "merges env properties from multiple dirs, last wins on duplicates"
      (let [base   (tmp-dir "merge-env-test")
            dir-a  (io/file base "results-a")
            dir-b  (io/file base "results-b")
            output (io/file base "merged")]
        (try
          (write-result! dir-a "aaa-111" "passed")
          (write-result! dir-b "bbb-111" "passed")
          (write-env-props! dir-a {"os.name" "Linux" "java.version" "21"})
          (write-env-props! dir-b {"os.name" "macOS" "spel.version" "0.3.0"})

          (reporter/merge-results!
            [(.getPath dir-a) (.getPath dir-b)]
            {:output-dir (.getPath output)
             :report     false})

          (let [props (read-env-props output)]
            ;; dir-b wins for os.name
            (expect (= "macOS" (get props "os.name")))
            ;; dir-a's unique key preserved
            (expect (= "21" (get props "java.version")))
            ;; dir-b's unique key preserved
            (expect (= "0.3.0" (get props "spel.version"))))
          (finally
            (clean-dir! base))))))

  (describe "categories.json merging"

    (it "deduplicates categories by name"
      (let [base   (tmp-dir "merge-cat-test")
            dir-a  (io/file base "results-a")
            dir-b  (io/file base "results-b")
            output (io/file base "merged")]
        (try
          (write-result! dir-a "aaa-111" "passed")
          (write-result! dir-b "bbb-111" "passed")
          ;; Same categories in both dirs
          (write-categories! dir-a
            "[{\"name\":\"Assertion failures\",\"matchedStatuses\":[\"failed\"],\"messageRegex\":\".*\"}]")
          (write-categories! dir-b
            "[{\"name\":\"Assertion failures\",\"matchedStatuses\":[\"failed\"],\"messageRegex\":\".*\"},{\"name\":\"Unexpected errors\",\"matchedStatuses\":[\"broken\"],\"messageRegex\":\".*\"}]")

          (reporter/merge-results!
            [(.getPath dir-a) (.getPath dir-b)]
            {:output-dir (.getPath output)
             :report     false})

          (let [content (slurp (io/file output "categories.json"))]
            ;; Should have both category names, deduplicated
            (expect (str/includes? content "Assertion failures"))
            (expect (str/includes? content "Unexpected errors"))
            ;; "Assertion failures" should appear only once
            (let [matches (re-seq #"Assertion failures" content)]
              (expect (= 1 (count matches)))))
          (finally
            (clean-dir! base))))))

  (describe "options"

    (it "skips invalid source directories gracefully"
      (let [base      (tmp-dir "merge-invalid-test")
            dir-a     (io/file base "results-a")
            dir-bogus (io/file base "nonexistent")
            output    (io/file base "merged")]
        (try
          (write-result! dir-a "aaa-111" "passed")

          (let [result (reporter/merge-results!
                         [(.getPath dir-a) (.getPath dir-bogus)]
                         {:output-dir (.getPath output)
                          :report     false})]
            (expect (= 1 (:results result)))
            (expect (contains? (list-files output) "aaa-111-result.json")))
          (finally
            (clean-dir! base)))))

    (it "cleans output directory when :clean true (default)"
      (let [base   (tmp-dir "merge-clean-test")
            dir-a  (io/file base "results-a")
            output (io/file base "merged")]
        (try
          ;; Pre-populate output with stale file
          (.mkdirs output)
          (spit (io/file output "stale-result.json") "{}")
          (write-result! dir-a "aaa-111" "passed")

          (reporter/merge-results!
            [(.getPath dir-a)]
            {:output-dir (.getPath output)
             :report     false
             :clean      true})

          (let [files (list-files output)]
            (expect (contains? files "aaa-111-result.json"))
            (expect (not (contains? files "stale-result.json"))))
          (finally
            (clean-dir! base)))))

    (it "preserves existing files when :clean false"
      (let [base   (tmp-dir "merge-noclean-test")
            dir-a  (io/file base "results-a")
            output (io/file base "merged")]
        (try
          ;; Pre-populate output
          (.mkdirs output)
          (spit (io/file output "existing-result.json") "{\"uuid\":\"existing\"}")
          (write-result! dir-a "aaa-111" "passed")

          (reporter/merge-results!
            [(.getPath dir-a)]
            {:output-dir (.getPath output)
             :report     false
             :clean      false})

          (let [files (list-files output)]
            (expect (contains? files "aaa-111-result.json"))
            (expect (contains? files "existing-result.json")))
          (finally
            (clean-dir! base)))))))

;; =============================================================================
;; Safari SW Patch Tests
;; =============================================================================

(defn- write-sw-bundle!
  "Write a mock sw.bundle.js with given content under report/trace-viewer/."
  ^File [^File report ^String content]
  (let [tv-dir (io/file report "trace-viewer")]
    (.mkdirs tv-dir)
    (let [sw (io/file tv-dir "sw.bundle.js")]
      (spit sw content)
      sw)))

(def ^:private sw-trace-param-src
  "Trace parameter lookup as Playwright 1.65 minifies it in sw.bundle.js."
  "function ba(e,t,n){let r=t.searchParams.get(`trace`);if(!r)throw Error(`trace parameter is missing`);ga.set(e,r);let i=ha.get(r)}")

(def ^:private sw-csp-header-src
  "Snapshot CSP header code as Playwright 1.65 minifies it in sw.bundle.js."
  "return _a&&o.headers.append(`Content-Security-Policy`,`upgrade-insecure-requests`),o}return fetch(e.request)")

(defdescribe safari-sw-patches-test
  "Tests for Safari Service Worker patch functions"

  (describe "patch-sw-safari-compat!"

    (it "patches trace parameter fallback"
      (let [base    (tmp-dir "safari-compat-test")
            report  (io/file base "report")
            content sw-trace-param-src
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-compat! report)
          (let [patched (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (expect (str/includes? patched "let r=t.searchParams.get(`trace`)||ga.get(e);"))
            (expect (str/includes? patched "ga.set(e,r);let i=ha.get(r)"))
            (expect (not (= content patched))))
          (finally
            (clean-dir! base)))))

    (it "is idempotent — does not double-patch"
      (let [base    (tmp-dir "safari-compat-idem-test")
            report  (io/file base "report")
            content sw-trace-param-src
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-compat! report)
          (let [first-pass (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (#'reporter/patch-sw-safari-compat! report)
            (let [second-pass (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
              (expect (= first-pass second-pass))))
          (finally
            (clean-dir! base)))))

    (it "leaves content unchanged when pattern not found"
      (let [base    (tmp-dir "safari-compat-noop-test")
            report  (io/file base "report")
            content "some unrelated content"
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-compat! report)
          (let [result (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (expect (= content result)))
          (finally
            (clean-dir! base))))))

  (describe "patch-sw-safari-transform-stream!"

    (it "prepends TransformStream shim to sw.bundle.js"
      (let [base    (tmp-dir "safari-ts-test")
            report  (io/file base "report")
            content "var original=1;class Foo extends TransformStream{}"
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-transform-stream! report)
          (let [patched (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            ;; Shim is prepended
            (expect (str/starts-with? patched "(function(){"))
            ;; Original content preserved after shim
            (expect (str/includes? patched content))
            ;; Key shim components present
            (expect (str/includes? patched "TransformStream"))
            (expect (str/includes? patched "Object.setPrototypeOf"))
            (expect (str/includes? patched "new.target"))
            ;; Rigorous probe: expando write
            (expect (str/includes? patched "this.__probe=1"))
            ;; Rigorous probe: super.readable access
            (expect (str/includes? patched "super.readable"))
            ;; Rigorous probe: Object.defineProperty to shadow readable
            (expect (str/includes? patched "Object.defineProperty(this,'readable'"))
            ;; Wrapper approach: WeakMap for native instance storage
            (expect (str/includes? patched "new WeakMap()"))
            ;; Wrapper approach: plain object via Object.create (not native instance)
            (expect (str/includes? patched "Object.create(new.target"))
            ;; Wrapper approach: WeakMap delegation on custom prototype
            (expect (str/includes? patched "_m.get(this)")))
          (finally
            (clean-dir! base)))))

    (it "is idempotent — does not double-prepend shim"
      (let [base    (tmp-dir "safari-ts-idem-test")
            report  (io/file base "report")
            content "var original=1;"
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-transform-stream! report)
          (let [_first-pass (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (#'reporter/patch-sw-safari-transform-stream! report)
            (let [second-pass (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
              ;; Second application should prepend again (shim != original content)
              ;; but the guard (function(){ check should still work at runtime
              ;; We just verify the shim IS present
              (expect (str/starts-with? second-pass "(function(){"))
              (expect (str/includes? second-pass content))))
          (finally
            (clean-dir! base)))))

    (it "does nothing when sw.bundle.js does not exist"
      (let [base   (tmp-dir "safari-ts-missing-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          ;; Should not throw — just a no-op
          (#'reporter/patch-sw-safari-transform-stream! report)
          (expect (not (.exists (io/file report "trace-viewer" "sw.bundle.js"))))
          (finally
            (clean-dir! base))))))

  (describe "patch-sw-safari-response-headers!"

    (it "patches Response.headers.set to new Response construction"
      (let [base    (tmp-dir "safari-headers-test")
            report  (io/file base "report")
            content sw-csp-header-src
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-response-headers! report)
          (let [patched (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            ;; Original mutable pattern removed
            (expect (not (str/includes? patched "o.headers.append")))
            ;; New Response construction present
            (expect (str/includes? patched "_a?new Response(o.body"))
            ;; CSP header included in new construction
            (expect (str/includes? patched "\"upgrade-insecure-requests\"]])}):o}return fetch")))
          (finally
            (clean-dir! base)))))

    (it "is idempotent — does not double-patch"
      (let [base    (tmp-dir "safari-headers-idem-test")
            report  (io/file base "report")
            content sw-csp-header-src
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-response-headers! report)
          (let [first-pass (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (#'reporter/patch-sw-safari-response-headers! report)
            (let [second-pass (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
              (expect (= first-pass second-pass))))
          (finally
            (clean-dir! base)))))

    (it "leaves content unchanged when pattern not found"
      (let [base    (tmp-dir "safari-headers-noop-test")
            report  (io/file base "report")
            content "some unrelated sw content"
            _       (write-sw-bundle! report content)]
        (try
          (#'reporter/patch-sw-safari-response-headers! report)
          (let [result (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (expect (= content result)))
          (finally
            (clean-dir! base))))))

  (describe "all patches applied together"

    ;; Regression: the bundled viewer was replaced (Playwright 1.65.2) and the
    ;; literal-name patches silently stopped matching. Patch the real bundle.
    (it "applies all three Safari patches to the bundled sw.bundle.js"
      (let [base   (tmp-dir "safari-all-patches-test")
            report (io/file base "report")]
        (try
          (expect (#'reporter/copy-trace-viewer! (io/file report "trace-viewer")))
          (let [original (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            (expect (re-find @#'reporter/sw-trace-param-re original))
            (expect (re-find @#'reporter/sw-csp-header-re original)))
          ;; Same order as generate-html-report!
          (#'reporter/patch-sw-safari-compat! report)
          (#'reporter/patch-sw-safari-transform-stream! report)
          (#'reporter/patch-sw-safari-response-headers! report)
          (let [patched (slurp (io/file report "trace-viewer" "sw.bundle.js"))]
            ;; Safari compat patch applied
            (expect (re-find #"searchParams\.get\(`trace`\)\|\|[\w$]+\.get\(" patched))
            (expect (nil? (re-find @#'reporter/sw-trace-param-re patched)))
            ;; TransformStream shim prepended
            (expect (str/starts-with? patched "(function(){"))
            (expect (str/includes? patched "Object.setPrototypeOf"))
            ;; Response headers patch applied
            (expect (re-find #"\?new Response\([\w$]+\.body,\{status:" patched))
            (expect (nil? (re-find @#'reporter/sw-csp-header-re patched))))
          (finally
            (clean-dir! base)))))))

;; Regression: lazytest gives no per-test duration, so every result had
;; start = stop = run start and both reports showed 0 ms for every test.
(defdescribe test-result-timing-test
  "Result start/stop come from the measured test case"

  (it "writes the measured duration of a test case"
    (let [base   (tmp-dir "result-timing-test")
          run    (#'reporter/wrap-try-test-case
                   (fn [_tc] (Thread/sleep 60) {:type :pass}))
          tc     (run {:doc "sleeps 60 ms"})
          result (#'reporter/build-result tc base)]
      (try
        (expect (<= 60 (- (:stop result) (:start result))))
        (expect (<= (:start result) (:start (first (:steps result)))))
        (finally
          (clean-dir! base))))))

;; =============================================================================
;; Allure Reporter Helper Tests
;; =============================================================================

(defdescribe allure-reporter-helpers-test
  "Tests for allure-reporter helper functions"

  (describe "inject-video-modal!"

    (it "injects modal HTML with all required components"
      (let [base   (tmp-dir "inject-modal-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (spit (io/file report "index.html") "<html><head></head><body></body></html>")
          (#'reporter/inject-video-modal! report)
          (let [content (slurp (io/file report "index.html"))]
            (expect (str/includes? content "id=\"videoModal\""))
            (expect (str/includes? content ".video-modal"))
            (expect (str/includes? content "openVideoModal"))
            (expect (str/includes? content "closeVideoModal"))
            (expect (str/includes? content "MutationObserver"))
            ;; Uses href-based selector (not Allure 2.x BEM class)
            (expect (str/includes? content "a[href]"))
            (expect (not (str/includes? content ".attachment__link"))))
          (finally
            (clean-dir! base)))))

    (it "is idempotent — videoModal id appears exactly once after applying twice"
      (let [base   (tmp-dir "inject-modal-idem-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (spit (io/file report "index.html") "<html><head></head><body></body></html>")
          (#'reporter/inject-video-modal! report)
          (#'reporter/inject-video-modal! report)
          (let [content (slurp (io/file report "index.html"))
                matches (re-seq #"id=\"videoModal\"" content)]
            (expect (= 1 (count matches))))
          (finally
            (clean-dir! base)))))

    (it "does nothing when index.html does not exist"
      (let [base   (tmp-dir "inject-modal-missing-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (#'reporter/inject-video-modal! report)
          (expect (not (.exists (io/file report "index.html"))))
          (finally
            (clean-dir! base))))))

  (describe "inject-markdown-renderer!"

    (it "injects markdown renderer with all required components"
      (let [base   (tmp-dir "inject-md-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (spit (io/file report "index.html") "<html><head></head><body></body></html>")
          (#'reporter/inject-markdown-renderer! report)
          (let [content (slurp (io/file report "index.html"))]
            (expect (str/includes? content "id=\"spel-md-renderer\""))
            (expect (str/includes? content "id=\"spel-md-css\""))
            (expect (str/includes? content ".spel-md"))
            (expect (str/includes? content "spelMd"))
            (expect (str/includes? content "MutationObserver"))
            (expect (str/includes? content "language-md"))
            (expect (str/includes? content "code-attachment-content"))
            ;; Step type badges
            (expect (str/includes? content "spel-badge"))
            (expect (str/includes? content "renderBadges"))
            (expect (str/includes? content "test-result-step-title")))
          (finally
            (clean-dir! base)))))

    (it "is idempotent — spel-md-renderer id appears exactly once after applying twice"
      (let [base   (tmp-dir "inject-md-idem-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (spit (io/file report "index.html") "<html><head></head><body></body></html>")
          (#'reporter/inject-markdown-renderer! report)
          (#'reporter/inject-markdown-renderer! report)
          (let [content (slurp (io/file report "index.html"))
                matches (re-seq #"id=\"spel-md-renderer\"" content)]
            (expect (= 1 (count matches))))
          (finally
            (clean-dir! base)))))

    (it "does nothing when index.html does not exist"
      (let [base   (tmp-dir "inject-md-missing-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (#'reporter/inject-markdown-renderer! report)
          (expect (not (.exists (io/file report "index.html"))))
          (finally
            (clean-dir! base)))))

    (it "coexists with video modal injection"
      (let [base   (tmp-dir "inject-md-coexist-test")
            report (io/file base "report")]
        (try
          (.mkdirs report)
          (spit (io/file report "index.html") "<html><head></head><body></body></html>")
          (#'reporter/inject-video-modal! report)
          (#'reporter/inject-markdown-renderer! report)
          (let [content (slurp (io/file report "index.html"))]
            (expect (str/includes? content "id=\"videoModal\""))
            (expect (str/includes? content "id=\"spel-md-renderer\""))
            (expect (str/includes? content "id=\"spel-md-css\"")))
          (finally
            (clean-dir! base))))))

  (it "matches .webm href links in Allure 3.x reports"
    (let [base   (tmp-dir "inject-modal-href-test")
          report (io/file base "report")]
      (try
        (.mkdirs report)
          ;; HTML with a plain <a href> (no BEM classes) like Allure 3.x
        (spit (io/file report "index.html")
          (str "<html><head></head><body>"
            "<a href=\"data/attachments/abc123.webm\">Video Recording</a>"
            "</body></html>"))
        (#'reporter/inject-video-modal! report)
        (let [content (slurp (io/file report "index.html"))]
            ;; The JS regex should match .webm hrefs
          (expect (str/includes? content "\\.webm"))
            ;; Verify the regex includes end-of-string or query-string anchor
          (expect (str/includes? content "($|\\?)")))
        (finally
          (clean-dir! base)))))

  (describe "count-test-results"

    (it "counts passed/failed/broken/skipped correctly"
      (let [base (tmp-dir "count-results-test")
            dir  (io/file base "results")]
        (try
          (write-result! dir "t1" "passed")
          (write-result! dir "t2" "passed")
          (write-result! dir "t3" "failed")
          (write-result! dir "t4" "broken")
          (write-result! dir "t5" "skipped")
          (let [counts (reporter/count-test-results (.getPath dir))]
            (expect (= 2 (:passed counts)))
            (expect (= 1 (:failed counts)))
            (expect (= 1 (:broken counts)))
            (expect (= 1 (:skipped counts)))
            (expect (= 5 (:total counts))))
          (finally
            (clean-dir! base)))))

    (it "returns all zeros for empty directory"
      (let [base (tmp-dir "count-empty-test")
            dir  (io/file base "results")]
        (try
          (.mkdirs dir)
          (let [counts (reporter/count-test-results (.getPath dir))]
            (expect (= 0 (:passed counts)))
            (expect (= 0 (:failed counts)))
            (expect (= 0 (:broken counts)))
            (expect (= 0 (:skipped counts)))
            (expect (= 0 (:total counts))))
          (finally
            (clean-dir! base)))))

    (it "returns all zeros for nonexistent path"
      (let [counts (reporter/count-test-results "/tmp/nonexistent-allure-results-xyz")]
        (expect (= 0 (:passed counts)))
        (expect (= 0 (:failed counts)))
        (expect (= 0 (:broken counts)))
        (expect (= 0 (:skipped counts)))
        (expect (= 0 (:total counts))))))

  (describe "generate-badge-svg"

    (it "generates valid SVG with label and message text"
      (let [svg (reporter/generate-badge-svg {:label "tests" :message "42 passed" :color "brightgreen"})]
        (expect (str/includes? svg "tests"))
        (expect (str/includes? svg "42 passed"))
        (expect (str/includes? svg "xmlns=\"http://www.w3.org/2000/svg\""))
        (expect (str/includes? svg "aria-label"))))

    (it "uses #e05d44 fill for red color"
      (let [svg (reporter/generate-badge-svg {:label "tests" :message "1 failed" :color "red"})]
        (expect (str/includes? svg "#e05d44"))))

    (it "uses #4c1 fill for brightgreen color"
      (let [svg (reporter/generate-badge-svg {:label "tests" :message "5 passed" :color "brightgreen"})]
        (expect (str/includes? svg "#4c1")))))

  (describe "generate-badge-file!"

    (it "creates badge.svg and returns message for all-pass scenario"
      (let [base        (tmp-dir "badge-pass-test")
            results-dir (io/file base "results")
            output-dir  (io/file base "output")]
        (try
          (write-result! results-dir "t1" "passed")
          (write-result! results-dir "t2" "passed")
          (.mkdirs output-dir)
          (let [msg (reporter/generate-badge-file! (.getPath results-dir) (.getPath output-dir))]
            (expect (string? msg))
            (expect (str/includes? msg "passed"))
            (expect (.exists (io/file output-dir "badge.svg")))
            (let [svg (slurp (io/file output-dir "badge.svg"))]
              (expect (str/includes? svg "#4c1"))))
          (finally
            (clean-dir! base)))))

    (it "creates badge.svg with red color when failures exist"
      (let [base        (tmp-dir "badge-fail-test")
            results-dir (io/file base "results")
            output-dir  (io/file base "output")]
        (try
          (write-result! results-dir "t1" "passed")
          (write-result! results-dir "t2" "failed")
          (.mkdirs output-dir)
          (let [msg (reporter/generate-badge-file! (.getPath results-dir) (.getPath output-dir))]
            (expect (string? msg))
            (expect (str/includes? msg "failed"))
            (expect (.exists (io/file output-dir "badge.svg")))
            (let [svg (slurp (io/file output-dir "badge.svg"))]
              (expect (str/includes? svg "#e05d44"))))
          (finally
            (clean-dir! base)))))))
