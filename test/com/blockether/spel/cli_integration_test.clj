(ns com.blockether.spel.cli-integration-test
  "Integration tests for ALL daemon command handlers against a real browser.

   Each test group:
   1. Starts a real headless Chromium browser
   2. Injects browser state into daemon's private atoms
   3. Navigates to local test server HTML pages
   4. Calls handle-cmd for each handler and verifies real browser results
   5. Cleans up properly between test groups"
  (:require
   [clojure.string :as str]
   [charred.api :as json]
   [com.blockether.anomaly.core :as anomaly]
   [clojure.java.io :as io]
   [com.blockether.spel.backend :as backend]
   [com.blockether.spel.cli :as cli]
   [com.blockether.spel.codegen :as codegen]
   [com.blockether.spel.core :as core]
   [com.blockether.spel.daemon :as daemon]
   [com.blockether.spel.ios :as ios]
   [com.blockether.spel.logging :as log]
   [com.blockether.spel.sci-env :as sci-env]
   [com.blockether.spel.page :as page]
   [com.blockether.spel.snapshot :as snapshot]
   [com.blockether.spel.test-server
    :refer [*test-server-url* with-test-server]]
   [com.blockether.spel.allure :refer [around defdescribe describe expect it]])
  (:import
   [com.microsoft.playwright Browser BrowserContext Page]
   [java.nio.file Files Path]))

;; =============================================================================
;; Helpers
;; =============================================================================

(defn- cmd
  "Calls a daemon handler directly. Returns the result map."
  [action params]
  (#'daemon/handle-cmd action params))

(defn- sci-eval-script
  "Evaluates generated :script code in SCI by stripping top-level require forms
   (SCI sandbox does not allow require)."
  [script]
  (let [code (->> (str/split-lines script)
               (remove #(str/starts-with? % "(require"))
               (str/join "\n"))]
    (cmd "sci_eval" {"code" code})))

(defn- nav!
  "Navigate to a test-server path. Returns the handler result."
  [path]
  (cmd "navigate" {"url" (str *test-server-url* path)}))

(defn- dispatch!
  "Runs a command the way the daemon's socket does — through the recovery seam.
   `cmd` calls the handler alone, which skips everything a command does BEFORE it
   answers: the drain that delivers what the browser has since told Playwright."
  [action params]
  (#'daemon/dispatch-with-recovery action params))

(defn- close-tab-in-the-browser!
  "Closes `page`'s tab through the browser itself — the way a person does, behind
   Playwright's back. `core/close-page!` tells the client, so it can never reproduce
   a session that still believes the tab it drives is open."
  [browser ^Page page]
  (let [target (#'daemon/cdp-target-id page)]
    ;; The CDP session is left attached on purpose: detaching is a round trip, and a
    ;; round trip is what delivers the close event this must arrive WITHOUT. The
    ;; browser takes it when the suite ends.
    (core/cdp-send (.newBrowserCDPSession ^Browser browser) "Target.closeTarget" {:targetId target}))
  ;; The browser closes the target after answering; Playwright hears about it on
  ;; its own pipe, which is exactly what nothing is reading.
  (Thread/sleep 200)
  nil)

(defn- reopen!
  "Puts the session on a live tab at `path`, absorbing the tab-loss reports earlier
   cases in the same `defdescribe` earn by leaving behind tabs they killed. Each
   report names ONE tab and clears itself by being made — and `navigate` records
   the loss it recovers from without reporting it — so this navigates and then
   reads the url back until both answer: the loop a person does by hand."
  [path]
  (let [url  (str *test-server-url* path)
        try! (fn [action params]
               (try {:ok (dispatch! action params)}
                 (catch clojure.lang.ExceptionInfo e {:threw e})))]
    (loop [attempt 0]
      (try! "navigate" {"url" url})
      (let [{:keys [ok threw]} (try! "url" {})]
        (cond
          (nil? threw)  ok
          (< attempt 4) (recur (inc attempt))
          :else         (throw threw))))))

;; =============================================================================
;; Fixture — inject real browser into daemon state
;; =============================================================================

(def with-daemon-state
  "Around hook: creates a fresh context/page, injects into daemon's !state."
  (around [f]
    (let [ctx       (core/new-context core/*testing-browser*)
          pg        (core/new-page-from-context ctx)
          state-a   (deref #'daemon/!state)
          console-a (deref #'daemon/!console-messages)
          errors-a  (deref #'daemon/!page-errors)
          routes-a  (deref #'daemon/!routes)
          reqs-a    (deref #'daemon/!tracked-requests)
          old-state @state-a]
      (reset! console-a @#'daemon/empty-window)
      (reset! errors-a @#'daemon/empty-window)
      (reset! routes-a {})
      (reset! reqs-a @#'daemon/empty-window)
      ;; Reset TASK-013 sliding windows
      (reset! (deref #'daemon/!network-window) @#'daemon/empty-window)
      (reset! (deref #'daemon/!network-counter) 0)
      (reset! (deref #'daemon/!network-full) {})
      (reset! (deref #'daemon/!console-window) @#'daemon/empty-window)
      (reset! (deref #'daemon/!console-counter) 0)
      (reset! (deref #'daemon/!console-full) {})
      (reset! (deref #'daemon/!session-entry-count) 0)
      (reset! (deref #'daemon/!tabs) {:next 1 :pages {}})
      ;; Reset page tracking atoms
      (reset! (deref #'daemon/!pages) [])
      (reset! (deref #'daemon/!page-counter) 0)
      ;; Reset action log atoms
      (reset! (deref #'com.blockether.spel.sci-env/!action-log) [])
      (reset! (deref #'com.blockether.spel.sci-env/!action-counter) 0)
      (reset! (deref #'com.blockether.spel.sci-env/!action-log-start) 0)
      (reset! state-a {:pw core/*testing-pw* :browser core/*testing-browser* :context ctx :page pg
                       :refs {} :counter 0 :headless true :session "integ-test"
                       :launch-flags {}})
      ;; The production listeners on the production path: they tag every entry
      ;; with the tab it came from, which is what scopes console, errors and
      ;; network to the tab a command acts on.
      (#'daemon/instrument-page! pg)
      (try
        (f)
        (finally
          (try (core/close-page! pg) (catch Exception _))
          (try (.close ^BrowserContext ctx) (catch Exception _))
          (reset! state-a old-state))))))

;; =============================================================================
;; 1. Navigation
;; =============================================================================

(defdescribe navigation-integration-test
  "Integration tests for navigate, back, forward, reload"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "navigate, back, forward, reload"

    (it "navigate returns url and title"
      (let [r (nav! "/test-page")]
        (expect (str/includes? (:url r) "/test-page"))
        (expect (= "Test Page" (:title r)))
        (expect (not (contains? r :snapshot)))))

    (it "back returns to previous page"
      (nav! "/test-page")
      (nav! "/second-page")
      (let [r (cmd "back" {})]
        (expect (str/includes? (:url r) "/test-page"))))

    (it "forward goes to next page"
      (nav! "/test-page")
      (nav! "/second-page")
      (cmd "back" {})
      (let [r (cmd "forward" {})]
        (expect (str/includes? (:url r) "/second-page"))))

    (it "reload keeps the same page"
      (nav! "/test-page")
      (let [r (cmd "reload" {})]
        (expect (str/includes? (:url r) "/test-page"))))

    (it "rejects invalid single-word domain"
      (let [err (try
                  (cmd "navigate" {"url" "https://not-a-url" "raw-input" "not-a-url"})
                  nil
                  (catch Exception e (.getMessage e)))]
        (expect (some? err))
        (expect (str/includes? err "Invalid URL"))))))

;; =============================================================================
;; 2. Snapshot
;; =============================================================================

(defdescribe snapshot-integration-test
  "Integration tests for snapshot"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "snapshot variations"

    (it "basic snapshot returns tree and refs"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (string? (:snapshot r)))
        (expect (not (str/blank? (:snapshot r))))
        (expect (pos? (:refs_count r)))))

    (it "interactive filter returns snapshot"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {"interactive" "true"})]
        (expect (string? (:snapshot r)))))

    (it "compact filter returns snapshot"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {"compact" "true"})]
        (expect (string? (:snapshot r)))))

    (it "snapshot --all returns tree and refs"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {"all" true})]
        (expect (string? (:snapshot r)))
        (expect (not (str/blank? (:snapshot r))))
        (expect (pos? (:refs_count r)))))

    (it "snapshot --all on iframe page includes iframe content"
      (nav! "/iframe-page")
      (Thread/sleep 500) ;; wait for iframe to load
      (let [r (cmd "snapshot" {"all" true})]
        (expect (string? (:snapshot r)))
        (expect (pos? (:refs_count r)))))

    ;; Regression, issue #88: ARIA-disabled elements did not show as disabled.
    (it "snapshot shows [disabled] for aria-disabled elements (issue #88)"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (str/includes? (:snapshot r) "[disabled]"))
        (expect (str/includes? (:snapshot r) "Disabled Option"))))))

;; =============================================================================
;; 3. Click & Double-click
;; =============================================================================

(defdescribe click-integration-test
  "Integration tests for click and dblclick"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "click and dblclick"

    (it "click returns selector without snapshot"
      (nav! "/test-page")
      (let [r (cmd "click" {"selector" "#submit-btn"})]
        (expect (= "#submit-btn" (:clicked r)))
        (expect (not (contains? r :snapshot)))))

    (it "dblclick returns selector"
      (nav! "/test-page")
      (let [r (cmd "dblclick" {"selector" "#submit-btn"})]
        (expect (= "#submit-btn" (:dblclicked r)))))))

;; =============================================================================
;; 4. Fill, Type, Clear
;; =============================================================================

(defdescribe fill-type-clear-integration-test
  "Integration tests for fill, type, clear, get_value"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "fill → get_value → type → clear → get_value"

    (it "fill sets input value"
      (nav! "/test-page")
      (cmd "fill" {"selector" "#text-input" "value" "hello world"})
      (let [r (cmd "get_value" {"selector" "#text-input"})]
        (expect (= "hello world" (:value r)))))

    (it "type appends text"
      (nav! "/test-page")
      (cmd "fill" {"selector" "#text-input" "value" "base"})
      (cmd "type" {"selector" "#text-input" "text" " extra"})
      (let [r (cmd "get_value" {"selector" "#text-input"})]
        (expect (= "base extra" (:value r)))))

    (it "clear empties input"
      (nav! "/test-page")
      (cmd "fill" {"selector" "#text-input" "value" "some text"})
      (cmd "clear" {"selector" "#text-input"})
      (let [r (cmd "get_value" {"selector" "#text-input"})]
        (expect (= "" (:value r)))))))

;; =============================================================================
;; 5. Press / Key
;; =============================================================================

;; Regression, issue #89: The CLI did not expose both forms of press.
(defdescribe press-integration-test
  "Integration tests for press (issue #89)"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "press key"

    (it "press Tab without selector captures keydown on page"
      (nav! "/keyboard-page")
      (let [r (cmd "press" {"key" "Tab"})]
        (expect (= "Tab" (:pressed r))))
      ;; Verify the page's keydown listener actually captured the key
      (let [r (cmd "evaluate" {"script" "document.getElementById('last-key').textContent"})]
        (expect (= "Tab" (:result r)))))

    (it "press Escape without selector captures keydown on page"
      (nav! "/keyboard-page")
      (let [r (cmd "press" {"key" "Escape"})]
        (expect (= "Escape" (:pressed r))))
      (let [r (cmd "evaluate" {"script" "document.getElementById('last-key').textContent"})]
        (expect (= "Escape" (:result r)))))

    (it "press with selector types into element"
      (nav! "/keyboard-page")
      (cmd "click" {"selector" "#key-input"})
      (let [r (cmd "press" {"key" "a" "selector" "#key-input"})]
        (expect (= "a" (:pressed r))))
      ;; Verify the input actually received the character
      (let [r (cmd "get_value" {"selector" "#key-input"})]
        (expect (= "a" (:value r)))))

    (it "multiple presses accumulate in key-log"
      (nav! "/keyboard-page")
      (cmd "press" {"key" "Tab"})
      (cmd "press" {"key" "Enter"})
      (cmd "press" {"key" "Escape"})
      (let [r (cmd "evaluate" {"script" "document.getElementById('key-log').textContent"})]
        (expect (= "Tab,Enter,Escape" (:result r)))))))

;; =============================================================================
;; 6. Hover, Focus
;; =============================================================================

(defdescribe hover-focus-integration-test
  "Integration tests for hover and focus"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "hover and focus"

    (it "hover returns selector"
      (nav! "/test-page")
      (let [r (cmd "hover" {"selector" "#submit-btn"})]
        (expect (= "#submit-btn" (:hovered r)))))

    (it "focus returns selector"
      (nav! "/test-page")
      (let [r (cmd "focus" {"selector" "#text-input"})]
        (expect (= "#text-input" (:focused r)))))))

;; =============================================================================
;; 7. Select
;; =============================================================================

(defdescribe select-integration-test
  "Integration tests for select dropdown"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "select option"

    (it "select sets dropdown value"
      (nav! "/test-page")
      (let [r (cmd "select" {"selector" "#dropdown" "values" "b"})]
        (expect (= "#dropdown" (:selected r)))))))

;; =============================================================================
;; 8. Check / Uncheck
;; =============================================================================

(defdescribe check-uncheck-integration-test
  "Integration tests for check and uncheck"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "check and uncheck checkbox"

    (it "check makes checkbox checked"
      (nav! "/test-page")
      (cmd "check" {"selector" "#checkbox"})
      (let [r (cmd "is_checked" {"selector" "#checkbox"})]
        (expect (true? (:checked r)))))

    (it "uncheck makes checkbox unchecked"
      (nav! "/test-page")
      (cmd "check" {"selector" "#checkbox"})
      (cmd "uncheck" {"selector" "#checkbox"})
      (let [r (cmd "is_checked" {"selector" "#checkbox"})]
        (expect (false? (:checked r)))))

    (it "initially checked box reports checked"
      (nav! "/test-page")
      (let [r (cmd "is_checked" {"selector" "#checked-box"})]
        (expect (true? (:checked r)))))))

;; =============================================================================
;; 9. Get Text / HTML / URL / Title / Count / Box / Value / Attribute
;; =============================================================================

(defdescribe get-info-integration-test
  "Integration tests for content extraction handlers"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "get_text, content, url, title, count, box, get_value, get_attribute"

    (it "get_text returns element text"
      (nav! "/test-page")
      (let [r (cmd "get_text" {"selector" "#heading"})]
        (expect (= "Test Heading" (:text r)))))

    (it "content returns innerHTML"
      (nav! "/test-page")
      (let [r (cmd "content" {"selector" "#heading"})]
        (expect (str/includes? (:html r) "Test Heading"))))

    (it "content without selector returns full page HTML"
      (nav! "/test-page")
      (let [r (cmd "content" {})]
        (expect (str/includes? (:html r) "Test Heading"))
        (expect (str/includes? (:html r) "<html"))))

    (it "url returns current page url"
      (nav! "/test-page")
      (let [r (cmd "url" {})]
        (expect (str/includes? (:url r) "/test-page"))))

    (it "title returns page title"
      (nav! "/test-page")
      (let [r (cmd "title" {})]
        (expect (= "Test Page" (:title r)))))

    (it "count returns element count"
      (nav! "/test-page")
      (let [r (cmd "count" {"selector" "input"})]
        (expect (pos? (:count r)))))

    (it "get_count returns element count"
      (nav! "/test-page")
      (let [r (cmd "get_count" {"selector" "button"})]
        (expect (pos? (:count r)))))

    (it "bounding_box returns dimensions"
      (nav! "/test-page")
      (let [r (cmd "bounding_box" {"selector" "#heading"})]
        (expect (map? (:box r)))
        (expect (pos? (:width (:box r))))))

    (it "get_box returns dimensions"
      (nav! "/test-page")
      (let [r (cmd "get_box" {"selector" "#heading"})]
        (expect (map? (:box r)))
        (expect (pos? (:width (:box r))))))

    (it "get_value returns input value"
      (nav! "/test-page")
      (let [r (cmd "get_value" {"selector" "#prefilled"})]
        (expect (= "initial value" (:value r)))))

    (it "get_attribute returns attribute value"
      (nav! "/test-page")
      (let [r (cmd "get_attribute" {"selector" "#link" "attribute" "href"})]
        (expect (str/includes? (:value r) "/second-page"))))))

;; =============================================================================
;; 10. Is Visible / Enabled / Checked
;; =============================================================================

(defdescribe element-state-integration-test
  "Integration tests for is_visible, is_enabled, is_checked"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "element state checks"

    (it "visible element returns true"
      (nav! "/test-page")
      (expect (true? (:visible (cmd "is_visible" {"selector" "#heading"})))))

    (it "hidden element returns false"
      (nav! "/test-page")
      (expect (false? (:visible (cmd "is_visible" {"selector" "#hidden-btn"})))))

    (it "enabled element returns true"
      (nav! "/test-page")
      (expect (true? (:enabled (cmd "is_enabled" {"selector" "#submit-btn"})))))

    (it "disabled element returns false"
      (nav! "/test-page")
      (expect (false? (:enabled (cmd "is_enabled" {"selector" "#disabled-btn"})))))

    (it "checked checkbox returns true"
      (nav! "/test-page")
      (expect (true? (:checked (cmd "is_checked" {"selector" "#checked-box"})))))

    (it "unchecked checkbox returns false"
      (nav! "/test-page")
      (expect (false? (:checked (cmd "is_checked" {"selector" "#checkbox"})))))))

;; =============================================================================
;; 11. Evaluate (JavaScript)
;; =============================================================================

(defdescribe evaluate-integration-test
  "Integration tests for JavaScript evaluation"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "evaluate JS"

    (it "reads document.title"
      (nav! "/test-page")
      (let [r (cmd "evaluate" {"script" "document.title"})]
        (expect (= "Test Page" (:result r)))))

    (it "evaluates arithmetic"
      (nav! "/test-page")
      (let [r (cmd "evaluate" {"script" "1 + 2"})]
        (expect (= 3 (long (:result r))))))

    (it "base64 flag returns encoded string"
      (nav! "/test-page")
      (let [r (cmd "evaluate" {"script" "document.title" "base64" true})]
        (expect (string? (:result r)))
        (expect (not (str/blank? (:result r))))))))

;; =============================================================================
;; 12. Screenshot
;; =============================================================================

(defdescribe screenshot-integration-test
  "Integration tests for screenshot"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "screenshot capture"

    (it "screenshot without path saves to temp"
      (nav! "/test-page")
      (let [r (cmd "screenshot" {})]
        (expect (some? (:path r)))
        (expect (pos? (:size r)))
        ;; Clean up
        (try (Files/deleteIfExists (Path/of (:path r) (into-array String [])))
          (catch Exception _))))

    (it "screenshot with explicit path"
      (nav! "/test-page")
      (let [tmp (str (System/getProperty "java.io.tmpdir") "/pw-integ-ss.png")]
        (try
          (let [r (cmd "screenshot" {"path" tmp})]
            (expect (= tmp (:path r)))
            (expect (pos? (:size r)))
            (expect (Files/exists (Path/of tmp (into-array String []))
                      (into-array java.nio.file.LinkOption []))))
          (finally
            (Files/deleteIfExists (Path/of tmp (into-array String [])))))))

    (it "full-page screenshot"
      (nav! "/test-page")
      (let [r (cmd "screenshot" {"fullPage" true})]
        (expect (pos? (:size r)))
        (try (Files/deleteIfExists (Path/of (:path r) (into-array String [])))
          (catch Exception _))))))

;; =============================================================================
;; 13. Scroll
;; =============================================================================

(defdescribe scroll-integration-test
  "Integration tests for scroll"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "scroll directions"

    (it "scroll down"
      (nav! "/test-page")
      (let [r (cmd "scroll" {"direction" "down" "amount" 100})]
        (expect (= "down" (:scrolled r)))
        (expect (= 100 (:amount r)))))

    (it "scroll up"
      (nav! "/test-page")
      (let [r (cmd "scroll" {"direction" "up" "amount" 50})]
        (expect (= "up" (:scrolled r)))))))

;; =============================================================================
;; 14. ScrollIntoView
;; =============================================================================

(defdescribe scrollintoview-integration-test
  "Integration tests for scrollintoview"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "scroll into view"

    (it "scrolls element into view"
      (nav! "/test-page")
      (let [r (cmd "scrollintoview" {"selector" "#scroll-anchor"})]
        (expect (= "#scroll-anchor" (:scrolled_into_view r)))))))

;; =============================================================================
;; Scrollable Discovery + Scroll Position (issue #90)
;; =============================================================================

;; Regression, issue #90: The CLI could not find scrollable elements.
(defdescribe scrollable-integration-test
  "Integration tests for scrollable element discovery (issue #90)"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "find_scrollable command"

    (it "finds scrollable elements with refs and metadata"
      (nav! "/scrollable-page")
      (let [r    (cmd "find_scrollable" {})
            els  (:elements r)
            ids  (set (map :id els))
            auto (first (filter #(= "auto-scroll" (:id %)) els))]
        ;; Finds the right elements
        (expect (contains? ids "auto-scroll"))
        (expect (contains? ids "y-scroll"))
        ;; Each has metadata
        (expect (some? auto))
        (expect (> (:scroll-height auto) (:client-height auto)))
        ;; Each has a ref
        (expect (string? (:ref auto)))
        (expect (clojure.string/starts-with? (:ref auto) "e"))))

    (it "finds nested containers (both outer and inner)"
      (nav! "/scrollable-page")
      (let [ids (set (map :id (:elements (cmd "find_scrollable" {}))))]
        (expect (contains? ids "nested-outer"))
        (expect (contains? ids "nested-inner"))))

    (it "excludes overflow:hidden elements"
      (nav! "/scrollable-page")
      (let [ids (set (map :id (:elements (cmd "find_scrollable" {}))))]
        (expect (not (contains? ids "hidden-overflow")))))

    (it "scrolls a discovered element via its ref"
      (nav! "/scrollable-page")
      (let [els  (:elements (cmd "find_scrollable" {}))
            auto (first (filter #(= "auto-scroll" (:id %)) els))
            ref  (:ref auto)
            sel  (str "[data-pw-ref='" ref "']")]
        ;; Scroll the discovered element down 200px via evaluate
        (cmd "evaluate" {"script" (str "document.querySelector(\"" sel "\").scrollTop = 200")})
        ;; Verify scroll took effect
        (let [r (cmd "evaluate" {"script" (str "document.querySelector(\"" sel "\").scrollTop")})]
          (expect (= 200 (long (:result r)))))))))

;; Regression, issue #90: The CLI did not expose scroll position.
(defdescribe scroll-position-integration-test
  "Integration tests for scroll position (issue #90)"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "scroll_position command"

    (it "returns zero on fresh page"
      (nav! "/scrollable-page")
      (let [r (cmd "scroll_position" {})]
        (expect (= 0 (:x r)))
        (expect (= 0 (:y r)))))

    (it "reflects position after scrolling"
      (nav! "/scrollable-page")
      (cmd "scroll" {"direction" "down" "amount" 500})
      (let [r (cmd "scroll_position" {})]
        (expect (= 0 (:x r)))
        (expect (= 500 (:y r)))))))

(defdescribe drag-integration-test
  "Integration tests for drag and drag-by"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "drag element to element"
    (it "drags source to target"
      (nav! "/test-page")
      (let [r (cmd "drag" {"source" "#submit-btn" "target" "#text-input"})]
        (expect (map? (:dragged r)))
        (expect (not (contains? r :snapshot)))))
    (it "drag with steps option"
      (nav! "/test-page")
      (let [r (cmd "drag" {"source" "#submit-btn" "target" "#text-input" "steps" 5})]
        (expect (map? (:dragged r)))))
    (it "drag-by with pixel offset"
      (nav! "/test-page")
      (let [r (cmd "drag-by" {"selector" "#submit-btn" "dx" 100 "dy" 0})]
        (expect (map? (:dragged_by r)))
        (expect (not (contains? r :snapshot)))))
    (it "drag-by with steps"
      (nav! "/test-page")
      (let [r (cmd "drag-by" {"selector" "#submit-btn" "dx" 50 "dy" 50 "steps" 10})]
        (expect (map? (:dragged_by r)))))))

;; =============================================================================
;; 15. KeyDown / KeyUp
;; =============================================================================

(defdescribe keydown-keyup-integration-test
  "Integration tests for keydown and keyup"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "key hold and release"

    (it "keydown Shift"
      (nav! "/test-page")
      (let [r (cmd "keydown" {"key" "Shift"})]
        (expect (= "Shift" (:keydown r)))))

    (it "keyup Shift"
      (nav! "/test-page")
      (cmd "keydown" {"key" "Shift"})
      (let [r (cmd "keyup" {"key" "Shift"})]
        (expect (= "Shift" (:keyup r)))))))

;; =============================================================================
;; 16. Wait
;; =============================================================================

(defdescribe wait-integration-test
  "Integration tests for wait variants"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "wait conditions"

    (it "wait for selector"
      (nav! "/test-page")
      (let [r (cmd "wait" {"selector" "#heading"})]
        (expect (= "#heading" (:found r)))))

    (it "wait for timeout"
      (nav! "/test-page")
      (let [r (cmd "wait" {"timeout" 100})]
        (expect (= 100 (:waited r)))))

    (it "wait for text"
      (nav! "/test-page")
      (let [r (cmd "wait" {"text" "Test Heading"})]
        (expect (= "Test Heading" (:found_text r)))))

    (it "wait for JS function"
      (nav! "/test-page")
      (let [r (cmd "wait" {"function" "window.testReady === true"})]
        (expect (true? (:function_completed r)))))

    (it "wait for load state"
      (nav! "/test-page")
      (let [r (cmd "wait" {"state" "load"})]
        (expect (= "load" (:state r)))))))

;; =============================================================================
;; 17. Mouse Control
;; =============================================================================

(defdescribe mouse-integration-test
  "Integration tests for mouse_move, mouse_down, mouse_up, mouse_wheel"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "mouse operations"

    (it "mouse_move"
      (nav! "/test-page")
      (let [r (cmd "mouse_move" {"x" 100 "y" 200})]
        (expect (= {:x 100 :y 200} (:moved r)))))

    (it "mouse_down left (default)"
      (nav! "/test-page")
      (let [r (cmd "mouse_down" {})]
        (expect (= "left" (:mouse_down r)))))

    (it "mouse_up left (default)"
      (nav! "/test-page")
      (let [r (cmd "mouse_up" {})]
        (expect (= "left" (:mouse_up r)))))

    (it "mouse_down right"
      (nav! "/test-page")
      (let [r (cmd "mouse_down" {"button" "right"})]
        (expect (= "right" (:mouse_down r)))))

    (it "mouse_up right"
      (nav! "/test-page")
      (cmd "mouse_down" {"button" "right"})
      (let [r (cmd "mouse_up" {"button" "right"})]
        (expect (= "right" (:mouse_up r)))))

    (it "mouse_wheel"
      (nav! "/test-page")
      (let [r (cmd "mouse_wheel" {"deltaY" 100})]
        (expect (= {:dx 0 :dy 100} (:wheel r)))))))

;; =============================================================================
;; 18. Set Viewport
;; =============================================================================

(defdescribe set-viewport-integration-test
  "Integration tests for set_viewport"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "viewport resize"

    (it "set_viewport changes size"
      (nav! "/test-page")
      (let [r (cmd "set_viewport" {"width" 800 "height" 600})]
        (expect (= {:width 800 :height 600} (:viewport r)))))

    (it "viewport change is reflected in JS"
      (nav! "/test-page")
      (cmd "set_viewport" {"width" 800 "height" 600})
      (let [w (:result (cmd "evaluate" {"script" "window.innerWidth"}))]
        (expect (= 800 (long w)))))))

;; =============================================================================
;; 19. Set Media
;; =============================================================================

(defdescribe set-media-integration-test
  "Integration tests for set_media"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "color scheme emulation"

    (it "set dark mode"
      (nav! "/test-page")
      (let [r (cmd "set_media" {"colorScheme" "dark"})]
        (expect (= "dark" (get-in r [:media :colorScheme])))))

    (it "set light mode"
      (nav! "/test-page")
      (let [r (cmd "set_media" {"colorScheme" "light"})]
        (expect (= "light" (get-in r [:media :colorScheme])))))))

;; =============================================================================
;; 20. Set Offline
;; =============================================================================

(defdescribe set-offline-integration-test
  "Integration tests for set_offline"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "offline toggle"

    (it "enable offline"
      (nav! "/test-page")
      (let [r (cmd "set_offline" {"enabled" true})]
        (expect (true? (:offline r)))))

    ;; Regression, issue #131: offline navigation reported that the page loaded.
    (it "disable offline"
      ;; The previous case leaves the shared browser offline.
      (cmd "set_offline" {"enabled" false})
      (nav! "/test-page")
      (cmd "set_offline" {"enabled" true})
      (let [r (cmd "set_offline" {"enabled" false})]
        (expect (false? (:offline r)))))))

;; =============================================================================
;; 21. Set Headers
;; =============================================================================

(defdescribe set-headers-integration-test
  "Integration tests for set_headers"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "extra HTTP headers"

    (it "sets headers"
      (nav! "/test-page")
      (let [r (cmd "set_headers" {"headers" {"X-Custom" "test123"}})]
        (expect (true? (:headers_set r)))))))

;; =============================================================================
;; 22. Cookies
;; =============================================================================

(defdescribe cookies-integration-test
  "Integration tests for cookies_set, cookies_get, cookies_clear"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "cookie lifecycle"

    (it "set and get cookies"
      (nav! "/test-page")
      (let [page-url (:url (cmd "url" {}))]
        (cmd "cookies_set" {"name" "test_cookie" "value" "abc123" "url" page-url})
        (let [r (cmd "cookies_get" {})]
          (expect (some #(= "test_cookie" (:name %)) (:cookies r))))))

    (it "clear cookies"
      (nav! "/test-page")
      (let [page-url (:url (cmd "url" {}))]
        (cmd "cookies_set" {"name" "c1" "value" "v1" "url" page-url})
        (cmd "cookies_clear" {})
        (let [r (cmd "cookies_get" {})]
          (expect (empty? (:cookies r))))))))

;; =============================================================================
;; 23. Storage (localStorage, sessionStorage)
;; =============================================================================

(defdescribe storage-integration-test
  "Integration tests for storage_set, storage_get, storage_clear"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "localStorage"

    (it "set and get localStorage"
      (nav! "/test-page")
      (cmd "storage_set" {"type" "local" "key" "testKey" "value" "testVal"})
      (let [r (cmd "storage_get" {"type" "local" "key" "testKey"})]
        (expect (= "testVal" (:storage r)))))

    (it "clear localStorage"
      (nav! "/test-page")
      (cmd "storage_set" {"type" "local" "key" "k1" "value" "v1"})
      (cmd "storage_clear" {"type" "local"})
      (let [r (cmd "storage_get" {"type" "local" "key" "k1"})]
        (expect (nil? (:storage r))))))

  (describe "sessionStorage"

    (it "set and get sessionStorage"
      (nav! "/test-page")
      (cmd "storage_set" {"type" "session" "key" "sk" "value" "sv"})
      (let [r (cmd "storage_get" {"type" "session" "key" "sk"})]
        (expect (= "sv" (:storage r)))))

    (it "clear sessionStorage"
      (nav! "/test-page")
      (cmd "storage_set" {"type" "session" "key" "sk" "value" "sv"})
      (cmd "storage_clear" {"type" "session"})
      (let [r (cmd "storage_get" {"type" "session" "key" "sk"})]
        (expect (nil? (:storage r)))))))

;; =============================================================================
;; 24. Tabs
;; =============================================================================

(defdescribe tabs-integration-test
  "Integration tests for tab_list, tab_new, tab_switch, tab_close"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "tab lifecycle"

    (it "tab_list shows one tab initially"
      (nav! "/test-page")
      (let [r (cmd "tab_list" {})]
        (expect (= 1 (count (:tabs r))))
        (expect (true? (:active (first (:tabs r)))))))

    (it "tab_new creates a new tab"
      (nav! "/test-page")
      (cmd "tab_new" {})
      (let [r (cmd "tab_list" {})]
        (expect (= 2 (count (:tabs r))))))

    (it "tab_switch switches to tab"
      (nav! "/test-page")
      (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
      (let [r (cmd "tab_switch" {"index" 0})]
        (expect (= 0 (:index r)))
        (expect (string? (:tab r)))))

    (it "tab_close closes current tab"
      (nav! "/test-page")
      (let [before (count (:tabs (cmd "tab_list" {})))]
        (cmd "tab_new" {})
        (let [r (cmd "tab_close" {})]
          (expect (true? (:closed r)))
          (expect (false? (:replacement r)))
          (expect (= before (:remaining r))))))

    (it "replaces the final tab immediately"
      (loop []
        (let [tabs (:tabs (cmd "tab_list" {}))]
          (when (> (count tabs) 1)
            (cmd "tab_switch" {"index" (dec (count tabs))})
            (cmd "tab_close" {})
            (recur))))
      (nav! "/test-page")
      (let [r (cmd "tab_close" {})]
        (expect (true? (:closed r)))
        (expect (true? (:replacement r)))
        (expect (= 1 (:remaining r)))
        (expect (= "about:blank" (:url r)))
        (expect (= "about:blank" (:url (cmd "url" {}))))
        (expect (= 1 (count (:tabs (cmd "tab_list" {}))))))))

  ;; Regression, user report: "what if someone deletes a tab — do you bind by id
  ;; or by order?". Capture binds by page identity, but ONE tab closed outside
  ;; spel used to take the whole session down with it: reading a closed tab's
  ;; url threw "Target page, context or browser has been closed", which the
  ;; recovery path reads as a DEAD BROWSER — it reconnected, restored the last
  ;; URL into a brand-new tab and handed the session a new tab id, orphaning
  ;; every console, error and network entry the old tab had captured.
  (describe "tabs closed outside spel"

    (it "leaves the listing, the current tab and its id alone"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)
            keeper  (:page @state-a)
            keep-id (:tab (cmd "console_list" {}))]
        (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
        (let [victim (:page @state-a)]
          (cmd "tab_switch" {"tab" keep-id})
          ;; Somebody closes that tab in the browser — not through `spel tab close`.
          (core/close-page! victim)
          (let [listed (cmd "tab_list" {})]
            (expect (= 1 (count (:tabs listed))))
            (expect (= keep-id (:tab (first (:tabs listed)))))
            (expect (identical? keeper (:page @state-a)))
            (expect (= keep-id (:tab (cmd "console_list" {}))))))))

    (it "one closed tab is not a dead browser: the command retries in place"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)
            before  (select-keys @state-a [:browser :context :page])
            calls   (atom 0)
            multi   (deref #'daemon/handle-cmd)]
        (try
          (.addMethod ^clojure.lang.MultiFn multi "closed_tab_probe"
            (fn [_ _]
              (if (= 1 (swap! calls inc))
                (throw (ex-info "Target page, context or browser has been closed" {}))
                {:probe :retried})))
          (let [r (#'daemon/dispatch-with-recovery "closed_tab_probe" {})]
            (expect (= {:probe :retried} r))
            (expect (= 2 @calls))
            (expect (= before (select-keys @state-a [:browser :context :page]))))
          (finally
            (.removeMethod ^clojure.lang.MultiFn multi "closed_tab_probe")))))

    (it "a tab id still names its tab after the tab before it closes"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)]
        (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
        (let [doomed  (:page @state-a)
              last-id (:tab (cmd "tab_new" {"url" (str *test-server-url* "/test-page")}))
              keeper  (:page @state-a)
              index-of (fn [tabs id] (:index (first (filter #(= id (:tab %)) tabs))))
              before  (index-of (:tabs (cmd "tab_list" {})) last-id)]
          (core/close-page! doomed)
          (let [after (:tabs (cmd "tab_list" {}))]
            (expect (= 2 (count after)))
            ;; The position moved …
            (expect (not= before (index-of after last-id)))
            ;; … the id did not.
            (expect (identical? keeper (#'daemon/tab-by-key last-id)))
            (let [r (cmd "tab_switch" {"tab" last-id})]
              (expect (= last-id (:tab r)))
              (expect (identical? keeper (:page @state-a))))))))

    ;; Regression, user report: "what if I kill the tab and then want to drive that
    ;; session — do I get an error and a new tab?". Killing the tab spel was driving
    ;; opened a BLANK tab even when the session still drove others — `spel tab close`
    ;; falls back to a live tab, the same tab closed with the mouse did not — and the
    ;; command that met the death was answered from that blank page instead of saying
    ;; the tab it was sent to is gone.
    (it "falls back to a tab the session still drives, and says so once"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)
            keep-id (:tab (cmd "console_list" {}))
            before  (count (:tabs (cmd "tab_list" {})))]
        (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
        (let [victim  (:page @state-a)
              dead-id (:tab (cmd "console_list" {}))]
          (expect (not= keep-id dead-id))
          (core/close-page! victim)
          (let [e (try (cmd "url" {}) nil (catch clojure.lang.ExceptionInfo ex ex))]
            (expect (some? e))
            (expect (= :tab_closed (:error_code (ex-data e))))
            ;; It names the tab that died and the tab the session is on now.
            (expect (str/includes? (ex-message e) dead-id))
            (expect (str/includes? (ex-message e) keep-id)))
          ;; No blank tab was opened for it, and the session kept the tab it had.
          (expect (= before (count (:tabs (cmd "tab_list" {})))))
          (expect (= keep-id (:tab (cmd "console_list" {}))))
          ;; One visible failure, not a broken session: the re-run works.
          (expect (str/includes? (:url (cmd "url" {})) "/test-page")))))

    ;; Regression, user report: same kill, but the session has nothing left to fall
    ;; back to. It used to answer the next command from the blank replacement tab —
    ;; `url` reported about:blank as if the session had gone there itself.
    (it "opens a fresh tab only when the session has no live tab left"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)
            victim  (:page @state-a)
            dead-id (:tab (cmd "console_list" {}))]
        ;; Leave this session one tab, so the kill has nothing to fall back to.
        (doseq [p (#'daemon/live-context-pages (:context @state-a))]
          (when-not (identical? p victim) (core/close-page! p)))
        (core/close-page! victim)
        (let [e (try (cmd "url" {}) nil (catch clojure.lang.ExceptionInfo ex ex))]
          (expect (some? e))
          (expect (= :tab_closed (:error_code (ex-data e))))
          (expect (str/includes? (ex-message e) dead-id))
          ;; The recovery path is in the message: navigate again.
          (expect (str/includes? (ex-message e) "spel open")))
        ;; A fresh tab, a new id — the id that died is never handed out again.
        (let [now-id (:tab (cmd "console_list" {}))]
          (expect (some? now-id))
          (expect (not= dead-id now-id)))
        (expect (= "about:blank" (:url (cmd "url" {}))))))

    ;; Regression, user report: the same kill while `network route` is active. The
    ;; recovery hand-rolled instrument + `:page` instead of `focus-page!`, so the tab
    ;; it landed on ran the session's routes while the CDP lock that warns another
    ;; session off an intercepted tab stayed on the tab that had died.
    (it "locks the tab the recovery lands on while routes are active"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)
            cdp-url "http://127.0.0.1:9222"
            old     @state-a]
        (swap! state-a assoc :cdp-connected true :launch-flags {"cdp" cdp-url})
        (let [victim    (:page @state-a)
              victim-id (#'daemon/current-tab-id)
              landed    (atom nil)]
          (try
            (cmd "network_route" {"url" "**/health" "action_type" "abort"})
            (core/close-page! victim)
            (try (cmd "url" {}) (catch clojure.lang.ExceptionInfo _ nil))
            (reset! landed (#'daemon/current-tab-id))
            (expect (not= victim-id @landed))
            (expect (some? (#'daemon/read-cdp-route-lock cdp-url @landed)))
            (finally
              (cmd "network_unroute" {})
              (Files/deleteIfExists (#'daemon/cdp-route-lock-path cdp-url victim-id))
              (when @landed
                (Files/deleteIfExists (#'daemon/cdp-route-lock-path cdp-url @landed)))
              (reset! state-a old))))))

    ;; Regression, user report: "so `get url` and the like need fixing?". A tab closed
    ;; in the BROWSER is not a tab closed through Playwright: the Java client only
    ;; dispatches driver events while a call of its own is in flight, so `isClosed`
    ;; stayed false and `url` kept handing out the dead tab's address — measured on a
    ;; live session: still "open" 1.5 s after the tab was gone, and forever after that
    ;; while the session sat idle.
    (it "answers url from the browser, not from what Playwright last noticed"
      (reopen! "/test-page")
      (let [state-a (deref #'daemon/!state)
            keep-id (:tab (cmd "console_list" {}))]
        (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
        (let [victim   (:page @state-a)
              dead-id  (:tab (cmd "console_list" {}))
              dead-url (:url (cmd "url" {}))]
          (expect (not= keep-id dead-id))
          (close-tab-in-the-browser! (:browser @state-a) victim)
          (let [e (try (dispatch! "url" {}) nil (catch clojure.lang.ExceptionInfo ex ex))]
            (expect (some? e))
            (expect (= :tab_closed (:error_code (ex-data e))))
            (expect (str/includes? (ex-message e) dead-id)))
          ;; One visible failure, then the session answers for the tab it drives now.
          (expect (not= dead-url (:url (dispatch! "url" {})))))))

    ;; Regression, user report: the same cache under `tab list` — a tab closed in the
    ;; browser was still listed, with the url Playwright remembered and an empty title
    ;; from the read that failed.
    (it "stops listing a tab closed in the browser"
      (reopen! "/test-page")
      (let [state-a (deref #'daemon/!state)
            keep-id (:tab (cmd "console_list" {}))]
        (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
        (let [victim  (:page @state-a)
              dead-id (:tab (cmd "console_list" {}))]
          (cmd "tab_switch" {"tab" keep-id})
          (close-tab-in-the-browser! (:browser @state-a) victim)
          (let [ids (mapv :tab (:tabs (dispatch! "tab_list" {})))]
            (expect (some #{keep-id} ids))
            (expect (not-any? #{dead-id} ids))))))

    (it "refuses a position or an id that is not there, and says what is"
      (nav! "/test-page")
      (let [by-index (try (cmd "tab_switch" {"index" 9}) nil
                       (catch clojure.lang.ExceptionInfo e e))
            by-id    (try (cmd "tab_switch" {"tab" "t99"}) nil
                       (catch clojure.lang.ExceptionInfo e e))]
        (expect (some? by-index))
        (expect (= "tab_not_found" (:error_code (ex-data by-index))))
        (expect (str/includes? (ex-message by-index) "spel tab list"))
        (expect (some? by-id))
        (expect (= "tab_not_found" (:error_code (ex-data by-id))))
        ;; It names the ids it DOES drive, so the next command can pick one.
        (expect (str/includes? (ex-message by-id) (:tab (cmd "console_list" {}))))))))

;; =============================================================================
;; 25. Console & Errors
;; =============================================================================

(defdescribe console-errors-integration-test
  "Integration tests for console_get, console_clear, errors_get, errors_clear"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "console messages"

    (it "console_get captures console.log from page"
      (nav! "/test-page")
      ;; Page has console.log('test-page-loaded')
      (Thread/sleep 200) ;; give listener time to fire
      (let [r (cmd "console_get" {})]
        (expect (some #(= "test-page-loaded" (:text %)) (:messages r)))))

    ;; Regression, user report: "so `get url` and the like need fixing?" — the cache
    ;; that answered `url` held the capture too. Playwright delivers console, error
    ;; and network events only while a call of its own is in flight, and `spel console`
    ;; reads an atom: a message the page logged AFTER the last command reached nobody
    ;; for as long as the session sat idle.
    (it "delivers a message the page logged while the session sat idle"
      (nav! "/test-page")
      (cmd "evaluate" {"script" "setTimeout(() => console.log('logged-while-idle'), 100)"})
      (Thread/sleep 600)
      (let [entries (:entries (dispatch! "console_list" {}))]
        (expect (some #(= "logged-while-idle" (:text %)) entries))))

    (it "console_clear empties messages"
      (nav! "/test-page")
      (Thread/sleep 200)
      (cmd "console_clear" {})
      (let [r (cmd "console_get" {})]
        (expect (empty? (:messages r)))))

    ;; Regression, user report: console capture was installed per PAGE, but `tab
    ;; new` and `tab <n>` moved the current page without installing it — a session
    ;; that switched tabs captured nothing at all from the tab it was driving and
    ;; kept answering with the console of the tab it had left.
    (it "captures the console of the tab the session switched to"
      (nav! "/test-page")
      (cmd "tab_new" {})
      (cmd "evaluate" {"script" "console.log('logged-in-the-new-tab')"})
      (Thread/sleep 300)
      (let [entries (:entries (cmd "console_list" {}))]
        (expect (some #(= "logged-in-the-new-tab" (:text %)) entries))))

    (it "answers with this tab's console, not the one it left"
      (nav! "/test-page")
      (cmd "evaluate" {"script" "console.log('logged-in-the-first-tab')"})
      (Thread/sleep 300)
      (cmd "tab_new" {})
      (cmd "evaluate" {"script" "console.log('logged-in-the-new-tab')"})
      (Thread/sleep 300)
      (let [here (:entries (cmd "console_list" {}))
            every-tab (:entries (cmd "console_list" {"all" true}))]
        (expect (some #(= "logged-in-the-new-tab" (:text %)) here))
        (expect (not-any? #(= "logged-in-the-first-tab" (:text %)) here))
        (expect (some #(= "logged-in-the-first-tab" (:text %)) every-tab))
        (expect (some #(= "logged-in-the-new-tab" (:text %)) every-tab))))

    (it "clears this tab's console and leaves the other tab's alone"
      (nav! "/test-page")
      (cmd "evaluate" {"script" "console.log('logged-in-the-first-tab')"})
      (Thread/sleep 300)
      (cmd "tab_new" {})
      (cmd "evaluate" {"script" "console.log('logged-in-the-new-tab')"})
      (Thread/sleep 300)
      (cmd "console_clear" {})
      (expect (empty? (:entries (cmd "console_list" {}))))
      (expect (some #(= "logged-in-the-first-tab" (:text %))
                (:entries (cmd "console_list" {"all" true})))))

    ;; Regression, user report: a tab the PAGE opened — `target=_blank`,
    ;; `window.open` — was instrumented by nobody until the session switched to
    ;; it, so everything it logged while it loaded was lost, and `tab list` showed
    ;; it with no id to switch to.
    (it "captures a tab the page opened, without switching to it"
      (nav! "/test-page")
      (let [driving (:tab (cmd "console_list" {}))
            opened  (fn []
                      (->> (:entries (cmd "console_list" {"all" true}))
                        (filter #(and (= "test-page-loaded" (:text %))
                                   (not= driving (:tab %))))
                        first))]
        (cmd "evaluate" {"script" (str "(() => { const a = document.getElementById('link');"
                                    " a.target = '_blank'; a.href = '/test-page'; return 'ready'; })()")})
        (cmd "click" {"selector" "#link"})
        (let [deadline (+ (System/currentTimeMillis) 10000)]
          (while (and (nil? (opened)) (< (System/currentTimeMillis) (long deadline)))
            (Thread/sleep 100)))
        (let [entry (opened)]
          ;; The console of a tab nobody switched to is captured …
          (expect (some? entry))
          ;; … the session still drives the tab that opened it …
          (expect (= driving (:tab (cmd "console_list" {}))))
          ;; … and the listing names the new tab by its own stable id.
          (expect (some #(= (:tab entry) (:tab %)) (:tabs (cmd "tab_list" {})))))))

    (it "tracks the requests of the tab the session switched to"
      (nav! "/test-page")
      (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
      (Thread/sleep 300)
      (let [urls (mapv :url (:requests (cmd "network_requests" {})))]
        (expect (some #(str/includes? % "/second-page") urls))
        (expect (not-any? #(str/includes? % "/test-page") urls))))
    (it "errors_get returns errors list"
      (nav! "/test-page")
      (let [r (cmd "errors_get" {})]
        (expect (vector? (:errors r)))))

    (it "errors_clear empties errors"
      (nav! "/test-page")
      (cmd "errors_clear" {})
      (let [r (cmd "errors_get" {})]
        (expect (empty? (:errors r)))))))

;; =============================================================================
;; 26. Highlight
;; =============================================================================

(defdescribe highlight-integration-test
  "Integration tests for highlight"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "highlight element"

    (it "highlight returns selector"
      (nav! "/test-page")
      (let [r (cmd "highlight" {"selector" "#heading"})]
        (expect (= "#heading" (:highlighted r)))))))

;; =============================================================================
;; 27. State Save / Load / List / Clear
;; =============================================================================

(defdescribe state-management-integration-test
  "Integration tests for state_save, state_load, state_list, state_clear"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "state save and clear"

    (it "state_save writes file"
      (nav! "/test-page")
      (let [tmp (str (System/getProperty "java.io.tmpdir") "/pw-test-state.json")]
        (try
          (let [r (cmd "state_save" {"path" tmp})]
            (expect (= "saved" (:state r)))
            (expect (Files/exists (Path/of tmp (into-array String []))
                      (into-array java.nio.file.LinkOption []))))
          (finally
            (Files/deleteIfExists (Path/of tmp (into-array String [])))))))

    (it "state_list returns list"
      (nav! "/test-page")
      (let [r (cmd "state_list" {})]
        (expect (vector? (:states r)))))

    (it "state_clear removes named file"
      (nav! "/test-page")
      (let [tmp (str (System/getProperty "java.io.tmpdir") "/state-integ-test.json")]
        (try
          (cmd "state_save" {"path" tmp})
          (let [r (cmd "state_clear" {"name" tmp})]
            (expect (= tmp (:cleared r))))
          (finally
            (Files/deleteIfExists (Path/of tmp (into-array String [])))))))

    (it "state_load round-trip preserves cookies"
      (nav! "/test-page")
      ;; Set a cookie via JS
      (cmd "evaluate" {"script" "document.cookie = 'test_cookie=hello_state; path=/'"})
      (let [tmp (str (System/getProperty "java.io.tmpdir") "/state-roundtrip.json")]
        (try
          ;; Save state (captures cookies)
          (let [save-r (cmd "state_save" {"path" tmp})]
            (expect (= "saved" (:state save-r))))
          ;; Load state into a new context (restores cookies)
          (let [load-r (cmd "state_load" {"path" tmp})]
            (expect (= "loaded" (:state load-r))))
          ;; Navigate and verify cookie survived the round-trip
          (nav! "/test-page")
          (let [cookie-val (:result (cmd "evaluate" {"script" "document.cookie"}))]
            (expect (str/includes? (str cookie-val) "test_cookie=hello_state")))
          (finally
            (Files/deleteIfExists (Path/of tmp (into-array String [])))))))))

;; =============================================================================
;; 28. Session Info / List
;; =============================================================================

(defdescribe session-integration-test
  "Integration tests for session_info"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "session info"

    (it "session_info returns session metadata"
      (nav! "/test-page")
      (let [r (cmd "session_info" {})]
        (expect (= "integ-test" (:session r)))
        (expect (true? (:headless r)))
        (expect (false? (:undetected r)))
        (expect (str/includes? (:url r) "/test-page"))
        (expect (= "Test Page" (:title r)))))

    (it "warns that console and page-error capture are off in undetected mode"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)]
        (try
          (swap! state-a assoc :undetected true)
          (expect (str/includes? (str (:warning (cmd "console_get" {}))) "--undetected"))
          (expect (str/includes? (str (:warning (cmd "errors_get" {}))) "--undetected"))
          (expect (str/includes? (str (:warning (cmd "console_list" {}))) "--undetected"))
          (expect (true? (:undetected (cmd "session_info" {}))))
          (finally (swap! state-a assoc :undetected false)))))

    (it "gives no capture warning with the Playwright driver"
      (nav! "/test-page")
      (expect (nil? (:warning (cmd "console_get" {}))))
      (expect (nil? (:warning (cmd "errors_get" {}))))
      (expect (nil? (:warning (cmd "console_list" {})))))))

;; Regression, Blockether/vis#227: session metadata echoed OAuth credentials.
(defdescribe cdp-url-redaction-test
  "Tab and session metadata never echo URL credentials."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (it "redacts tab and session URLs without changing the page"
    (let [state-a (deref #'daemon/!state)
          url (str *test-server-url* "/test-page?access_token=example-access&view=home"
                "#refresh_token=example-refresh")]
      (cmd "navigate" {"url" url})
      (let [info (cmd "session_info" {})
            tabs (cmd "tab_list" {})
            actual (page/url (:page @state-a))]
        (doseq [metadata [info tabs]]
          (expect (not (str/includes? (pr-str metadata) "example-access")))
          (expect (not (str/includes? (pr-str metadata) "example-refresh")))
          (expect (str/includes? (pr-str metadata) "view=home")))
        (expect (= url actual))))))

(defdescribe browser-command-failure-test
  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  ;; Regression, issue #196: eval on a new session dereferenced a nil page.
  (it "evaluates against a blank page in a new session"
    (let [state @#'daemon/!state
          p (:page @state)]
      (swap! state dissoc :page)
      (with-redefs [daemon/ensure-browser! (fn [] (swap! state assoc :page p))]
        (expect (= {:result 3} (cmd "evaluate" {"script" "1+2"}))))))

  ;; Regression, issue #207: open waited only the session --timeout for a page,
  ;; and a larger session timeout also made every later command wait longer.
  (it "limits one navigation with its own timeout and keeps the session timeout"
    (nav! "/test-page")
    (let [p    (:page @@#'daemon/!state)
          slow (str *test-server-url* "/slow")
          fail (fn [params]
                 (try (cmd "navigate" params) nil
                      (catch Exception e (ex-message e))))]
      (page/set-default-timeout! p 500.0)
      (try
        (expect (= slow (:url (cmd "navigate" {"url" slow "timeout" 5000}))))
        (expect (str/includes? (str (fail {"url" slow})) "500ms"))
        (expect (str/includes? (str (fail {"url" slow "timeout" 300})) "300ms"))
        (finally (page/set-default-timeout! p 10000.0)))))

  ;; Regression, issue #196: screenshot replaced the capture error with a byte-array cast error.
  (it "reports a screenshot failure from the browser"
    (nav! "/test-page")
    (let [state @#'daemon/!state]
      (swap! state assoc :launch-flags {"screenshot-format" "jpeg" "screenshot-quality" 200})
      (let [r (json/read-json (#'daemon/process-command* "screenshot" {}))]
        (expect (false? (get r "success")))
        (expect (str/includes? (get r "error") "quality"))
        (expect (not (str/includes? (get r "error") "byte[]"))))))

  ;; Regression, issue #198: snapshot failed during a document transition.
  (it "waits for DOM content and tries an interrupted snapshot once more"
    (nav! "/test-page")
    (let [calls (atom 0)
          waits (atom [])
          original snapshot/capture-snapshot
          lost (anomaly/anomaly ::anomaly/fault "Execution context was destroyed.")]
      (with-redefs [snapshot/capture-snapshot (fn [p opts]
                                               (if (= 1 (swap! calls inc)) lost (original p opts)))
                    page/wait-for-load-state (fn [_ state opts] (swap! waits conj [state opts]))]
        (let [r (cmd "snapshot" {})]
          (expect (string? (:snapshot r)))
          (expect (= 2 @calls))
          (expect (= [:domcontentloaded] (mapv first @waits)))
          (expect (pos? (:timeout (second (first @waits)))))))))

  (it "reports a second snapshot failure instead of trying again"
    (nav! "/test-page")
    (let [calls (atom 0)
          lost (anomaly/anomaly ::anomaly/fault "Execution context was destroyed.")]
      (with-redefs [snapshot/capture-snapshot (fn [_ _] (swap! calls inc) lost)]
        (let [r (json/read-json (#'daemon/process-command* "snapshot" {}))]
          (expect (= 2 @calls))
          (expect (= "Execution context was destroyed." (get r "error")))))))

  ;; Regression, issue #198: eval did not say how to recover from a document transition.
  (it "keeps the eval error and does not run the script again"
    (nav! "/test-page")
    (let [calls (atom 0)]
      (with-redefs [page/evaluate (fn [_ _]
                                  (swap! calls inc)
                                  (anomaly/anomaly ::anomaly/fault "Execution context was destroyed."))]
        (let [r (json/read-json (#'daemon/process-command* "evaluate" {"script" "1+2"}))]
          (expect (= 1 @calls))
          (expect (= "Execution context was destroyed." (first (str/split-lines (get r "error")))))
          (expect (str/includes? (get r "hint" "") "Wait for the new page")))))))

;; Regression, issue #199: the daemon interrupted a command before its requested budget.
(defdescribe per-command-budget-test
  (it "allows a command to run longer than the session budget"
    (with-redefs-fn {#'daemon/command-budget-ms (fn ^long [_] 150)
                     #'daemon/process-command* (fn [_ _]
                                                (Thread/sleep 400)
                                                "{\"success\":true}")}
      (fn []
        (expect (true? (get (json/read-json
                             (#'daemon/run-guarded-command! "test-budget" "snapshot" {"budget_ms" 2000}))
                         "success")))))))

;; Regression, Blockether/vis#227: explicit CDP session initialization was ignored.
(defdescribe cdp-session-bootstrap-test
  "A deliberate session attach is separate from a passive metadata query."

  (it "requests a tab-free attachment only for explicit session initialization"
    (let [state-a (deref #'daemon/!state)
          old @state-a
          calls (atom [])]
      (try
        (reset! state-a {:session "agent-227-bootstrap"
                         :launch-flags {"cdp" "http://127.0.0.1:9222"}})
        (with-redefs [daemon/ensure-browser!
                      (fn [& args]
                        (swap! calls conj args)
                        (swap! state-a assoc :browser :connected :cdp-connected true))]
          (expect (false? (:cdp_connected (cmd "session_info" {}))))
          (expect (empty? @calls))
          (expect (true? (:cdp_connected (cmd "session_info" {"connect" true}))))
          (expect (= [[false]] @calls))
          (cmd "session_info" {"connect" true})
          (expect (= [[false]] @calls)))
        (finally (reset! state-a old))))))

;; =============================================================================
;; 29. Find (semantic locators)
;; =============================================================================

(defdescribe find-integration-test
  "Integration tests for find by role, text, label, placeholder, alt, title, testid, first"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "semantic locators"

    (it "find by text"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "text" "value" "Test Heading" "find_action" "count"})]
        (expect (= 1 (:count r)))))

    (it "find by role button"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "role" "value" "button" "find_action" "count"})]
        (expect (pos? (:count r)))))

    (it "find by label"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "label" "value" "Name" "find_action" "visible"})]
        (expect (true? (:visible r)))))

    (it "find by placeholder"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "placeholder" "value" "Enter text" "find_action" "visible"})]
        (expect (true? (:visible r)))))

    (it "find by alt text"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "alt" "value" "Test Logo" "find_action" "visible"})]
        (expect (true? (:visible r)))))

    (it "find by title"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "title" "value" "Hover tooltip" "find_action" "visible"})]
        (expect (true? (:visible r)))))

    (it "find by testid"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "testid" "value" "submit" "find_action" "visible"})]
        (expect (true? (:visible r)))))

    (it "find first button"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "first" "value" "button" "find_action" "text"})]
        (expect (string? (:text r)))))

    ;; --- find with @e1 ref syntax ---

    (it "find first with @ref resolves snapshot ref"
      (nav! "/test-page")
      ;; Take snapshot to populate refs
      (cmd "snapshot" {})
      ;; Find first match within a ref selector — refs are [data-pw-ref="eN"] selectors
      (let [state @(deref #'daemon/!state)
            refs (:refs state)]
        ;; Pick any ref that maps to a visible element
        (when-let [ref-id (first (keys refs))]
          (let [r (cmd "find" {"by" "first" "value" (str "@" ref-id) "find_action" "visible"})]
            (expect (contains? r :visible))))))

    (it "find last with @ref resolves snapshot ref"
      (nav! "/test-page")
      (cmd "snapshot" {})
      (let [state @(deref #'daemon/!state)
            refs (:refs state)]
        (when-let [ref-id (first (keys refs))]
          (let [r (cmd "find" {"by" "last" "value" (str "@" ref-id) "find_action" "visible"})]
            (expect (contains? r :visible))))))

    (it "find first with CSS selector still works"
      (nav! "/test-page")
      (let [r (cmd "find" {"by" "first" "value" "h1" "find_action" "text"})]
        (expect (str/includes? (:text r) "Test Heading"))))))

;; =============================================================================
;; 30. Frame
;; =============================================================================

(defdescribe frame-integration-test
  "Integration tests for frame_list, frame_switch"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "frame operations"

    (it "frame_list shows frames"
      (nav! "/iframe-page")
      (Thread/sleep 500) ;; wait for iframe to load
      (let [r (cmd "frame_list" {})]
        (expect (> (count (:frames r)) 1))))

    (it "frame_switch to main"
      (nav! "/test-page")
      (let [r (cmd "frame_switch" {"selector" "main"})]
        (expect (= "main" (:frame r))))))

  ;; Regression, vis#382 follow-up: frame_switch only checked that the frame
  ;; existed, so later commands still ran on the main page.
  (describe "frame_switch scope"

    (it "a CSS selector switch scopes later element commands and eval to the frame"
      (nav! "/iframe-page")
      (expect (str/includes? (str (:url (cmd "frame_switch" {"selector" "#test-iframe"})))
                "/test-page"))
      (expect (= 1 (:count (cmd "count" {"selector" "#link"}))))
      (expect (= "Go to Second Page" (:text (cmd "get_text" {"selector" "#link"}))))
      (expect (= "/test-page" (:result (cmd "evaluate" {"script" "location.pathname"}))))
      (expect (= "main" (:frame (cmd "frame_switch" {"selector" "main"}))))
      (expect (= 0 (:count (cmd "count" {"selector" "#link"})))))

    (it "the switch survives a navigation inside the frame"
      (nav! "/iframe-page")
      (cmd "frame_switch" {"selector" "test-frame"})
      (cmd "click" {"selector" "#link"})
      (cmd "wait" {"selector" "#back-link"})
      (expect (some? (:text (cmd "get_text" {"selector" "#back-link"})))))

    (it "a page navigation returns to the main frame"
      (nav! "/iframe-page")
      (cmd "frame_switch" {"selector" "#test-iframe"})
      (nav! "/test-page")
      (expect (= "/test-page" (:result (cmd "evaluate" {"script" "location.pathname"}))))
      (expect (= 1 (:count (cmd "count" {"selector" "#link"})))))

    (it "an unknown frame is an error"
      (nav! "/iframe-page")
      (expect (str/includes? (str (:error (cmd "frame_switch" {"selector" "#missing"})))
                "Frame not found")))

    (it "snapshot inside a switched frame gives refs that click"
      (nav! "/iframe-page")
      (cmd "frame_switch" {"selector" "#test-iframe"})
      (let [tree (:snapshot (cmd "snapshot" {}))
            ref  (second (re-find #"link \"Go to Second Page\"[^\[]*\[@(f\d+_[^\]]+)\]" (str tree)))]
        (expect (some? ref))
        (cmd "click" {"selector" (str "@" ref)})
        (cmd "wait" {"selector" "#back-link"})
        (expect (= "/second-page" (:result (cmd "evaluate" {"script" "location.pathname"})))))))

  ;; Regression, vis#382 follow-up: agents could not reach a button inside a
  ;; sandboxed blob: frame without raw mouse input or a separate Playwright script.
  (describe "snapshot --all into a sandboxed blob: frame"

    (it "lists the frame content and its refs click"
      (nav! "/test-page")
      (cmd "evaluate"
        {"script" (str "new Promise(done => {"
                    "  const f = document.createElement('iframe');"
                    "  f.id = 'blob-frame'; f.sandbox = 'allow-scripts';"
                    "  f.onload = () => done(true);"
                    "  f.src = URL.createObjectURL(new Blob(["
                    "    '<button onclick=\"this.textContent=`Hit`\">Press</button>'],"
                    "    {type: 'text/html'}));"
                    "  document.body.appendChild(f);"
                    "})")})
      (let [tree (:snapshot (cmd "snapshot" {"all" true}))
            ref  (second (re-find #"button \"Press\"[^\[]*\[@(f\d+_[^\]]+)\]" (str tree)))]
        (expect (some? ref))
        (cmd "click" {"selector" (str "@" ref)})
        (cmd "frame_switch" {"selector" "#blob-frame"})
        (expect (= "Hit" (:text (cmd "get_text" {"selector" "button"})))))))

  ;; Regression, vis#382 follow-up: spel/locator, spel/evaluate and
  ;; spel/bounding-box refused a Frame, so agents fell back to Java interop
  ;; that fails on FrameImpl and to a separate Node Playwright script.
  (describe "SCI frame-first forms"

    (it "spel/locator, spel/evaluate and spel/bounding-box take a Frame first"
      (nav! "/iframe-page")
      (let [r (cmd "sci_eval"
                {"code" (str "(let [f (spel/frame-by-name \"test-frame\")]"
                          "  (frame/wait-for-selector f \"#link\")"
                          "  [(spel/text-content (spel/locator f \"#link\"))"
                          "   (spel/evaluate f \"document.title\")"
                          "   (spel/evaluate f \"x => ({doubled: x * 2})\" (int 21))"
                          "   (>= (:y (spel/bounding-box f \"#link\"))"
                          "       (:y (spel/bounding-box \"#test-iframe\")))])")})]
        (expect (= "[\"Go to Second Page\" \"Test Page\" {\"doubled\" 42} true]"
                  (:result r)))))

    (it "a mouse click at the frame box center follows the framed link"
      (nav! "/iframe-page")
      (let [r (cmd "sci_eval"
                {"code" (str "(let [f (spel/frame-by-name \"test-frame\")"
                          "      _ (frame/wait-for-selector f \"#link\")"
                          "      {:keys [x y width height]} (spel/bounding-box f \"#link\")]"
                          "  (input/mouse-click (spel/mouse) (+ x (/ width 2)) (+ y (/ height 2)))"
                          "  (frame/wait-for-selector f \"#back-link\")"
                          "  (frame/url f))")})]
        (expect (str/includes? (:result r) "/second-page"))))

    (it "spel/locator rejects a first argument that is not a Frame"
      (nav! "/test-page")
      (let [r (cmd "sci_eval" {"code" "(spel/locator \"#content\" \"#link\")"})]
        (expect (false? (:success r)))
        (expect (str/includes? (str (:error r)) "spel/frame-by-url")))))

  ;; Regression, vis#382 follow-up: SCI vars had no :doc or :arglists, so
  ;; (meta #'spel/mouse) was empty and the input/ and frame/ helpers stayed hidden.
  (describe "SCI var metadata"

    (it "SCI vars carry the help registry doc and arglists"
      (let [r (cmd "sci_eval"
                {"code" (str "[(:doc (meta #'spel/mouse))"
                          " (:doc (meta #'spel/frame-by-url))"
                          " (:arglists (meta #'input/mouse-click))"
                          " (:arglists (meta #'spel/locator))]")})]
        (expect (str/includes? (:result r) "input/mouse-click"))
        (expect (str/includes? (:result r) "spel/bounding-box"))
        (expect (str/includes? (:result r) "([mouse x y] [mouse x y click-opts])"))
        (expect (str/includes? (:result r) "[frame selector]"))))))

;; =============================================================================
;; 31. Network Route
;; =============================================================================

(defdescribe network-route-integration-test
  "Integration tests for network_route, network_unroute"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "network route lifecycle"

    (it "network_route adds a route"
      (nav! "/test-page")
      (let [r (cmd "network_route" {"url" "**/health"
                                    "action_type" "fulfill"
                                    "body" "{\"mocked\":true}"
                                    "status" 200
                                    "content_type" "application/json"})]
        (expect (= "**/health" (:route_added r)))))

    (it "network_unroute removes all routes"
      (nav! "/test-page")
      (cmd "network_route" {"url" "**/test" "action_type" "abort"})
      (let [r (cmd "network_unroute" {})]
        (expect (true? (:all_routes_removed r)))))

    ;; Regression, user report: a route was registered on ONE tab. `tab new`, a
    ;; popup, the tab replacing a crashed renderer and a browser relaunch each
    ;; handed the session a tab the route had never reached, while the session
    ;; and its CDP route lock still claimed the route was in force — the request
    ;; went to the real server and the mock was silently not there.
    (it "routes a tab opened after it was added"
      (nav! "/test-page")
      (cmd "network_route" {"url" "**/health"
                            "action_type" "fulfill"
                            "body" "{\"mocked\":true}"
                            "status" 200
                            "content_type" "application/json"})
      (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
      (let [body (:result (cmd "evaluate" {"script" "fetch('/health').then(r => r.text())"}))]
        (expect (= "{\"mocked\":true}" body))))

    ;; Regression, user report: `network route` reached the tab in front and every
    ;; tab opened after it — never a tab this session already had open. Switching
    ;; back to that tab sent the request to the real server while the session, and
    ;; the CDP lock it holds, still reported the mock as in force.
    (it "routes a tab that was already open when it was added"
      (nav! "/test-page")
      (let [_      (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
            _      (cmd "tab_switch" {"index" 0})
            _      (cmd "tab_switch" {"index" 1})
            _      (cmd "network_route" {"url" "**/health*"
                                         "action_type" "fulfill"
                                         "body" "{\"mocked\":true}"
                                         "status" 200
                                         "content_type" "application/json"})
            on-t2  (:result (cmd "evaluate" {"script" "fetch('/health?a=' + Math.random()).then(r => r.text())"}))
            _      (cmd "tab_switch" {"index" 0})
            on-t1  (:result (cmd "evaluate" {"script" "fetch('/health?b=' + Math.random()).then(r => r.text())"}))]
        (expect (= "{\"mocked\":true}" on-t2))
        (expect (= "{\"mocked\":true}" on-t1))))

    ;; Regression, user report: the CDP route lock named ONE tab — whichever was in
    ;; front when `network route` ran — while the session's routes intercept in
    ;; every tab it drives. A second session could take one of those other tabs,
    ;; find no lock at all, and race an interception it had no way to see.
    (it "locks every tab the session drives, not only the one in front"
      (nav! "/test-page")
      (let [state-a (deref #'daemon/!state)
            cdp-url "http://127.0.0.1:9222"
            old     @state-a]
        (swap! state-a assoc :cdp-connected true :launch-flags {"cdp" cdp-url})
        (let [first-tab-id (#'daemon/current-tab-id)]
          (cmd "tab_new" {"url" (str *test-server-url* "/second-page")})
          (let [second-tab-id (#'daemon/current-tab-id)]
            (try
              (expect (not= first-tab-id second-tab-id))
              (cmd "network_route" {"url" "**/health" "action_type" "abort"})
              (expect (some? (#'daemon/read-cdp-route-lock cdp-url first-tab-id)))
              (expect (some? (#'daemon/read-cdp-route-lock cdp-url second-tab-id)))
              ;; And releasing the routes gives every one of those tabs back.
              (cmd "network_unroute" {})
              (expect (nil? (#'daemon/read-cdp-route-lock cdp-url first-tab-id)))
              (expect (nil? (#'daemon/read-cdp-route-lock cdp-url second-tab-id)))
              (finally
                (Files/deleteIfExists (#'daemon/cdp-route-lock-path cdp-url first-tab-id))
                (Files/deleteIfExists (#'daemon/cdp-route-lock-path cdp-url second-tab-id))
                (reset! state-a old)))))))
    (it "process-command queues then times out when another CDP session owns route lock"
      (nav! "/test-page")
      (let [state-a       (deref #'daemon/!state)
            cdp-url       "http://127.0.0.1:9222"
            owner-session (str "owner-" (System/currentTimeMillis))
            owner-pid     (daemon/pid-file-path owner-session)
            tab-id         (#'daemon/current-tab-id)
            lock-path      (#'daemon/cdp-route-lock-path cdp-url tab-id)
            ;; Set short wait/poll so test doesn't take 120s
            orig-wait @(deref #'daemon/!cdp-lock-wait-s)
            orig-poll @(deref #'daemon/!cdp-lock-poll-interval-s)]
        (reset! (deref #'daemon/!cdp-lock-wait-s) 2)
        (reset! (deref #'daemon/!cdp-lock-poll-interval-s) 1)
        (swap! state-a assoc
          :session "integ-test"
          :cdp-connected true
          :launch-flags {"cdp" cdp-url})
        (Files/writeString owner-pid
          (str (.pid (java.lang.ProcessHandle/current)))
          (into-array java.nio.file.OpenOption []))
        (Files/writeString lock-path
          (json/write-json-str {"session" owner-session
                                "cdp" cdp-url
                                "tab" tab-id
                                "updated_at" (System/currentTimeMillis)})
          (into-array java.nio.file.OpenOption []))
        (try
          (let [resp (json/read-json
                       (#'daemon/process-command
                        (json/write-json-str {"action" "navigate"
                                              "url" (str *test-server-url* "/test-page")})))]
            (expect (= false (get resp "success")))
            (expect (= "cdp_route_lock" (get resp "error_code")))
            (expect (= owner-session (get resp "owner_session")))
            (expect (str/includes? (get resp "error") "Timed out"))
            ;; lock guard must still allow close/session cleanup commands
            (let [close-resp (json/read-json (#'daemon/process-command (json/write-json-str {"action" "close"})))]
              (expect (= true (get close-resp "success")))))
          (finally
            (reset! (deref #'daemon/!cdp-lock-wait-s) orig-wait)
            (reset! (deref #'daemon/!cdp-lock-poll-interval-s) orig-poll)
            (Files/deleteIfExists owner-pid)
            (Files/deleteIfExists lock-path)))))

    ;; Regression, user report: connecting a second session to a CDP endpoint another
    ;; session already drives left every page command dying at "exceeded the daemon
    ;; budget of 25000ms" — the shipped 120s lock wait outlives the 25s command
    ;; budget, so the worker was always interrupted before the waiter could name the
    ;; session holding the endpoint, and the endpoint looked broken instead of busy.
    (it "answers with the lock conflict itself when the wait outlives the command budget"
      (nav! "/test-page")
      (let [state-a       (deref #'daemon/!state)
            cdp-url       "http://127.0.0.1:9222"
            owner-session (str "owner-" (System/currentTimeMillis))
            owner-pid     (daemon/pid-file-path owner-session)
            tab-id         (#'daemon/current-tab-id)
            lock-path      (#'daemon/cdp-route-lock-path cdp-url tab-id)
            orig-wait     @(deref #'daemon/!cdp-lock-wait-s)
            orig-poll     @(deref #'daemon/!cdp-lock-poll-interval-s)
            orig-budget   @#'daemon/default-command-budget-ms]
        ;; The SHIPPED wait, against a budget short enough to test: the bug is the
        ;; relation between the two, so neither may be tuned to hide it.
        (reset! (deref #'daemon/!cdp-lock-wait-s) 120)
        (reset! (deref #'daemon/!cdp-lock-poll-interval-s) 1)
        (alter-var-root #'daemon/default-command-budget-ms (constantly 4000))
        (swap! state-a assoc
          :session "integ-test"
          :cdp-connected true
          :launch-flags {"cdp" cdp-url "timeout" 1000})
        (Files/writeString owner-pid
          (str (.pid (java.lang.ProcessHandle/current)))
          (into-array java.nio.file.OpenOption []))
        (Files/writeString lock-path
          (json/write-json-str {"session" owner-session
                                "cdp" cdp-url
                                "tab" tab-id
                                "updated_at" (System/currentTimeMillis)})
          (into-array java.nio.file.OpenOption []))
        (try
          (let [t0      (System/currentTimeMillis)
                resp    (json/read-json
                          (#'daemon/process-command
                           (json/write-json-str {"action" "navigate"
                                                 "url" (str *test-server-url* "/test-page")})))
                elapsed (- (System/currentTimeMillis) t0)]
            (expect (= false (get resp "success")))
            (expect (= "cdp_route_lock" (get resp "error_code")))
            (expect (= owner-session (get resp "owner_session")))
            ;; The waiter must answer BEFORE the budget interrupts the worker.
            (expect (< elapsed 4000)))
          (finally
            (reset! (deref #'daemon/!cdp-lock-wait-s) orig-wait)
            (reset! (deref #'daemon/!cdp-lock-poll-interval-s) orig-poll)
            (alter-var-root #'daemon/default-command-budget-ms (constantly orig-budget))
            (Files/deleteIfExists owner-pid)
            (Files/deleteIfExists lock-path)))))
    (it "process-command acquires lock when released during wait"
      (nav! "/test-page")
      (let [state-a       (deref #'daemon/!state)
            cdp-url       "http://127.0.0.1:9222"
            owner-session (str "owner-" (System/currentTimeMillis))
            owner-pid     (daemon/pid-file-path owner-session)
            tab-id         (#'daemon/current-tab-id)
            lock-path      (#'daemon/cdp-route-lock-path cdp-url tab-id)
            orig-wait @(deref #'daemon/!cdp-lock-wait-s)
            orig-poll @(deref #'daemon/!cdp-lock-poll-interval-s)]
        (reset! (deref #'daemon/!cdp-lock-wait-s) 10)
        (reset! (deref #'daemon/!cdp-lock-poll-interval-s) 1)
        (swap! state-a assoc
          :session "integ-test"
          :cdp-connected true
          :launch-flags {"cdp" cdp-url})
        (Files/writeString owner-pid
          (str (.pid (java.lang.ProcessHandle/current)))
          (into-array java.nio.file.OpenOption []))
        (Files/writeString lock-path
          (json/write-json-str {"session" owner-session
                                "cdp" cdp-url
                                "tab" tab-id
                                "updated_at" (System/currentTimeMillis)})
          (into-array java.nio.file.OpenOption []))
        ;; Delete the lock file after 2s in a background thread
        (future
          (Thread/sleep 2000)
          (Files/deleteIfExists lock-path)
          (Files/deleteIfExists owner-pid))
        (try
          ;; navigate should succeed because lock clears within the wait window
          (let [resp (json/read-json
                       (#'daemon/process-command
                        (json/write-json-str {"action" "navigate"
                                              "url" (str *test-server-url* "/test-page")})))]
            (expect (= true (get resp "success"))))
          (finally
            (reset! (deref #'daemon/!cdp-lock-wait-s) orig-wait)
            (reset! (deref #'daemon/!cdp-lock-poll-interval-s) orig-poll)
            (Files/deleteIfExists owner-pid)
            (Files/deleteIfExists lock-path)))))

    (it "exempt actions skip lock queue entirely"
      (nav! "/test-page")
      (let [state-a       (deref #'daemon/!state)
            cdp-url       "http://127.0.0.1:9222"
            owner-session (str "owner-" (System/currentTimeMillis))
            owner-pid     (daemon/pid-file-path owner-session)
            tab-id         (#'daemon/current-tab-id)
            lock-path      (#'daemon/cdp-route-lock-path cdp-url tab-id)
            orig-wait @(deref #'daemon/!cdp-lock-wait-s)
            orig-poll @(deref #'daemon/!cdp-lock-poll-interval-s)]
        (reset! (deref #'daemon/!cdp-lock-wait-s) 2)
        (reset! (deref #'daemon/!cdp-lock-poll-interval-s) 1)
        (swap! state-a assoc
          :session "integ-test"
          :cdp-connected true
          :launch-flags {"cdp" cdp-url})
        (Files/writeString owner-pid
          (str (.pid (java.lang.ProcessHandle/current)))
          (into-array java.nio.file.OpenOption []))
        (Files/writeString lock-path
          (json/write-json-str {"session" owner-session
                                "cdp" cdp-url
                                "tab" tab-id
                                "updated_at" (System/currentTimeMillis)})
          (into-array java.nio.file.OpenOption []))
        (try
          ;; url and title should pass through immediately (exempt)
          (let [url-resp (json/read-json (#'daemon/process-command (json/write-json-str {"action" "url"})))
                title-resp (json/read-json (#'daemon/process-command (json/write-json-str {"action" "title"})))]
            (expect (= true (get url-resp "success")))
            (expect (= true (get title-resp "success"))))
          (finally
            (reset! (deref #'daemon/!cdp-lock-wait-s) orig-wait)
            (reset! (deref #'daemon/!cdp-lock-poll-interval-s) orig-poll)
            (Files/deleteIfExists owner-pid)
            (Files/deleteIfExists lock-path)))))

    ;; Regression, user report: a second session on a shared CDP endpoint was made to
    ;; queue behind routes installed in a tab it never drives. Interception is a
    ;; property of one tab — spel gives every session its own — so the endpoint looked
    ;; exclusive when nothing about it was.
    (it "another session's routes in its own tab never block this session"
      (nav! "/test-page")
      (let [state-a       (deref #'daemon/!state)
            cdp-url       "http://127.0.0.1:9222"
            owner-session (str "owner-" (System/currentTimeMillis))
            owner-pid     (daemon/pid-file-path owner-session)
            ;; The owner intercepts in ITS OWN tab, never the one this session drives.
            other-tab     (str "OTHER-TAB-" (System/currentTimeMillis))
            lock-path     (#'daemon/cdp-route-lock-path cdp-url other-tab)
            orig-wait     @(deref #'daemon/!cdp-lock-wait-s)
            orig-poll     @(deref #'daemon/!cdp-lock-poll-interval-s)]
        (reset! (deref #'daemon/!cdp-lock-wait-s) 10)
        (reset! (deref #'daemon/!cdp-lock-poll-interval-s) 1)
        (swap! state-a assoc
          :session "integ-test"
          :cdp-connected true
          :launch-flags {"cdp" cdp-url})
        (Files/writeString owner-pid
          (str (.pid (java.lang.ProcessHandle/current)))
          (into-array java.nio.file.OpenOption []))
        (Files/writeString lock-path
          (json/write-json-str {"session" owner-session
                                "cdp" cdp-url
                                "tab" other-tab
                                "updated_at" (System/currentTimeMillis)})
          (into-array java.nio.file.OpenOption []))
        (try
          (let [t0      (System/currentTimeMillis)
                resp    (json/read-json
                          (#'daemon/process-command
                           (json/write-json-str {"action" "navigate"
                                                 "url" (str *test-server-url* "/test-page")})))
                elapsed (- (System/currentTimeMillis) t0)]
            (expect (= true (get resp "success")))
            (expect (nil? (get resp "error_code")))
            ;; Nothing to wait for: the command must not spend the lock wait window.
            (expect (< elapsed 5000)))
          (finally
            (reset! (deref #'daemon/!cdp-lock-wait-s) orig-wait)
            (reset! (deref #'daemon/!cdp-lock-poll-interval-s) orig-poll)
            (Files/deleteIfExists owner-pid)
            (Files/deleteIfExists lock-path)))))))

;; =============================================================================
;; 32. Network Requests
;; =============================================================================

(defdescribe network-requests-integration-test
  "Integration tests for network_requests"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "tracked requests"

    (it "network_requests returns a vector"
      (nav! "/test-page")
      (let [r (cmd "network_requests" {})]
        (expect (vector? (:requests r)))))))

;; =============================================================================
;; 33. Dialog Accept / Dismiss
;; =============================================================================

(defdescribe dialog-integration-test
  "Integration tests for dialog_accept, dialog_dismiss"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "dialog handlers"

    (it "dialog_accept registers handler"
      (nav! "/test-page")
      (let [r (cmd "dialog_accept" {})]
        (expect (= "accept" (:dialog_handler r)))))

    (it "dialog_accept with text"
      (nav! "/test-page")
      (let [r (cmd "dialog_accept" {"text" "yes"})]
        (expect (= "accept" (:dialog_handler r)))
        (expect (= "yes" (:text r)))))

    (it "dialog_dismiss registers handler"
      (nav! "/test-page")
      (let [r (cmd "dialog_dismiss" {})]
        (expect (= "dismiss" (:dialog_handler r)))))))

;; =============================================================================
;; 34. Dialog SCI functions (issue #85)
;; =============================================================================

;; Regression, issue #85: SCI eval could not handle dialogs.
(defdescribe dialog-sci-integration-test
  "Integration tests for dialog manipulation via SCI eval (issue #85)"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "dialog SCI functions"

    (it "auto-accept-dialogs! accepts alert and returns nil"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/auto-accept-dialogs!)"})
      ;; Trigger alert — should auto-accept without hanging
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"window.alert('hello'); 'done'\")"})]
        (expect (= "\"done\"" (:result r)))))

    (it "auto-accept-dialogs! accepts confirm as true"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/auto-accept-dialogs!)"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"confirm('ok?') ? 'yes' : 'no'\")"})]
        (expect (= "\"yes\"" (:result r)))))

    (it "auto-dismiss-dialogs! dismisses confirm as false"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/auto-dismiss-dialogs!)"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"confirm('ok?') ? 'yes' : 'no'\")"})]
        (expect (= "\"no\"" (:result r)))))

    (it "auto-accept-dialogs! with prompt-text fills prompt"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/auto-accept-dialogs! \"my-answer\")"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"prompt('name?', 'default')\")"})]
        (expect (= "\"my-answer\"" (:result r)))))

    (it "clear-dialog-handler! removes the handler"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/auto-accept-dialogs!)"})
      (cmd "sci_eval" {"code" "(spel/clear-dialog-handler!)"})
      ;; After clearing, we re-register via once-dialog with dialog-accept!
      (cmd "sci_eval" {"code" "(spel/once-dialog (fn [d] (spel/dialog-accept! d)))"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"window.alert('test'); 'ok'\")"})]
        (expect (= "\"ok\"" (:result r)))))

    (it "dialog-accept! works inside once-dialog handler"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/once-dialog (fn [d] (spel/dialog-accept! d)))"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"window.alert('hi'); 'accepted'\")"})]
        (expect (= "\"accepted\"" (:result r)))))

    (it "dialog-dismiss! works inside once-dialog handler"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/once-dialog (fn [d] (spel/dialog-dismiss! d)))"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"confirm('really?') ? 'yes' : 'no'\")"})]
        (expect (= "\"no\"" (:result r)))))

    (it "dialog-type returns dialog type string"
      (nav! "/dialog-page")
      (let [result-atom-code "(def !dialog-info (atom nil))
                              (spel/once-dialog (fn [d]
                                (reset! !dialog-info (spel/dialog-type d))
                                (spel/dialog-accept! d)))"]
        (cmd "sci_eval" {"code" result-atom-code})
        (cmd "sci_eval" {"code" "(spel/eval-js \"window.alert('test')\")"})
        (let [r (cmd "sci_eval" {"code" "@!dialog-info"})]
          (expect (= "\"alert\"" (:result r))))))

    (it "dialog-message returns dialog message text"
      (nav! "/dialog-page")
      (let [code "(def !dialog-msg (atom nil))
                  (spel/once-dialog (fn [d]
                    (reset! !dialog-msg (spel/dialog-message d))
                    (spel/dialog-accept! d)))"]
        (cmd "sci_eval" {"code" code})
        (cmd "sci_eval" {"code" "(spel/eval-js \"window.alert('hello-msg')\")"})
        (let [r (cmd "sci_eval" {"code" "@!dialog-msg"})]
          (expect (= "\"hello-msg\"" (:result r))))))

    (it "dialog-default-value returns prompt default"
      (nav! "/dialog-page")
      (let [code "(def !dialog-default (atom nil))
                  (spel/once-dialog (fn [d]
                    (reset! !dialog-default (spel/dialog-default-value d))
                    (spel/dialog-accept! d)))"]
        (cmd "sci_eval" {"code" code})
        (cmd "sci_eval" {"code" "(spel/eval-js \"prompt('q', 'my-default')\")"})
        (let [r (cmd "sci_eval" {"code" "@!dialog-default"})]
          (expect (= "\"my-default\"" (:result r))))))

    (it "replaces previous auto-accept handler without leaking"
      (nav! "/dialog-page")
      (cmd "sci_eval" {"code" "(spel/auto-accept-dialogs! \"first\")"})
      (cmd "sci_eval" {"code" "(spel/auto-accept-dialogs! \"second\")"})
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"prompt('q', 'x')\")"})]
        (expect (= "\"second\"" (:result r)))))))

;; =============================================================================
;; 35. Trace Start / Stop
;; =============================================================================

(defdescribe trace-integration-test
  "Integration tests for trace_start, trace_stop"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "trace lifecycle"

    (it "trace start and stop"
      (nav! "/test-page")
      (let [tmp (str (System/getProperty "java.io.tmpdir") "/pw-test-trace.zip")]
        (try
          (let [r1 (cmd "trace_start" {"name" "test-trace"})]
            (expect (= "started" (:trace r1))))
          (let [r2 (cmd "trace_stop" {"path" tmp})]
            (expect (= "stopped" (:trace r2)))
            (expect (Files/exists (Path/of tmp (into-array String []))
                      (into-array java.nio.file.LinkOption []))))
          (finally
            (Files/deleteIfExists (Path/of tmp (into-array String [])))))))))

;; =============================================================================
;; 36. Close (verify response shape, don't actually close)
;; =============================================================================

(defdescribe close-integration-test
  "Integration tests for close handler response shape"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "close response"

    (it "close returns shutdown flag"
      (nav! "/test-page")
      (let [r (cmd "close" {})]
        (expect (true? (:closed r)))
        (expect (true? (:shutdown r)))))))

(defdescribe cdp-lifecycle-integration-test
  "Integration tests for cdp disconnect/reconnect command behavior"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "cdp disconnect/reconnect"

    (it "cdp_disconnect is safe when session is not CDP-connected"
      (nav! "/test-page")
      (let [r (cmd "cdp_disconnect" {})]
        (expect (= false (:disconnected r)))))

    (it "process-command reports clear error when cdp_reconnect has no previous connection"
      (let [resp (json/read-json
                   (#'daemon/process-command
                    (json/write-json-str {"action" "cdp_reconnect"})))]
        (expect (= false (get resp "success")))
        (expect (str/includes? (get resp "error") "No previous CDP connection found"))))))

;; =============================================================================
;; 37. Default (unknown action)
;; =============================================================================

(defdescribe default-handler-integration-test
  "Integration tests for unknown action handler"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "unknown actions"

    (it "returns error for unknown action"
      (let [r (cmd "nonexistent_action_xyz" {})]
        (expect (str/includes? (:error r) "Unknown action"))))))

;; =============================================================================
;; 38. Set Geo
;; =============================================================================

(defdescribe set-geo-integration-test
  "Integration tests for set_geo"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "geolocation"

    (it "set_geo sets geolocation"
      (nav! "/test-page")
      (let [r (cmd "set_geo" {"latitude" 37.7749 "longitude" -122.4194})]
        (expect (= {:latitude 37.7749 :longitude -122.4194}
                  (:geolocation r)))))))

;; =============================================================================
;; 39. PDF (basic shape test — Chromium headless supports PDF)
;; =============================================================================

(defdescribe pdf-integration-test
  "Integration tests for pdf"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "pdf export"

    (it "pdf returns path"
      (nav! "/test-page")
      (let [tmp (str (System/getProperty "java.io.tmpdir") "/pw-test.pdf")]
        (try
          (let [r (cmd "pdf" {"path" tmp})]
            (expect (= tmp (:path r))))
          (finally
            (Files/deleteIfExists (Path/of tmp (into-array String [])))))))))

;; =============================================================================
;; 40. Annotate / Unannotate
;; =============================================================================

(defdescribe annotate-integration-test
  "Integration tests for annotate and unannotate"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "annotate injects overlays"

    (it "annotate returns {:annotated {:count :entries}} with ref entries"
      (nav! "/test-page")
      (let [r (cmd "annotate" {})]
        (expect (map? (:annotated r)))
        (expect (number? (get-in r [:annotated :count])))
        (expect (vector? (get-in r [:annotated :entries])))
        (expect (some? (:refs_total r)))
        (when (pos? (get-in r [:annotated :count]))
          (let [e (first (get-in r [:annotated :entries]))]
            (expect (string? (:ref e)))
            (expect (string? (:role e)))))))

    (it "annotate only annotates visible elements"
      (nav! "/test-page")
      (let [r (cmd "annotate" {})]
        ;; annotated count should be <= total refs
        (expect (<= (get-in r [:annotated :count]) (:refs_total r)))))

    (it "annotate with options disabled still returns count"
      (nav! "/test-page")
      (let [r (cmd "annotate" {"show-badges" false
                               "show-dimensions" false
                               "show-boxes" false})]
        (expect (number? (get-in r [:annotated :count])))))

    (it "annotate --full annotates at least as many as viewport-only"
      (nav! "/test-page")
      (let [viewport-r (cmd "annotate" {})
            _          (cmd "unannotate" {})
            full-r     (cmd "annotate" {"full-page" true})]
        (expect (number? (get-in full-r [:annotated :count])))
        (expect (>= (get-in full-r [:annotated :count])
                  (get-in viewport-r [:annotated :count])))))

    (it "screenshot --annotate returns path + annotated entries (issue: vercel-labs/agent-browser parity)"
      (nav! "/test-page")
      (let [r (cmd "screenshot" {"annotate" true})]
        (expect (string? (:path r)))
        (expect (pos? (:size r)))
        (expect (map? (:annotated r)))
        (expect (number? (get-in r [:annotated :count])))
        (expect (vector? (get-in r [:annotated :entries])))
        ;; Entries are sorted top→down by bbox.y so downstream LLMs see
        ;; natural reading order
        (let [entries (get-in r [:annotated :entries])]
          (doseq [[a b] (partition 2 1 entries)]
            (let [ya (double (or (get-in a [:bbox :y]) 0))
                  yb (double (or (get-in b [:bbox :y]) 0))]
              (expect (<= ya yb))))))))

  (describe "unannotate removes overlays"

    (it "unannotate returns removed true"
      (nav! "/test-page")
      ;; Annotate first, then remove
      (cmd "annotate" {})
      (let [r (cmd "unannotate" {})]
        (expect (true? (:removed r)))))

    (it "unannotate is safe when no overlays exist"
      (nav! "/test-page")
      (let [r (cmd "unannotate" {})]
        (expect (true? (:removed r)))))))

;; Regression, issue #138: annotated screenshots always captured the full page,
;; so viewport reviews showed offscreen elements and a full-height PNG.
(defdescribe interactive-snapshot-regression-test
  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  ;; Regression, issue #203: interactive output included plain text and all its refs.
  (it "keeps actionable refs stable but drops unrelated text"
    (cmd "navigate" {"url" (str "data:text/html,<main><p>Unrelated prose</p>"
                             "<section aria-label='Actions'><button>Same</button><button>Same</button>"
                             "<div tabindex='0'>Focus</div><div contenteditable>Editor</div>"
                             "<div style='cursor:pointer'>Pointer</div></section></main>")})
    (let [small (cmd "snapshot" {"interactive" true})
          full (cmd "snapshot" {})]
      (expect (= 5 (:refs_count small)))
      (expect (every? (fn [[k v]] (= v (get (:refs full) k))) (:refs small)))
      (expect (str/includes? (:snapshot small) "Actions"))
      (expect (not (str/includes? (:snapshot small) "Unrelated prose")))
      (expect (str/includes? (:snapshot full) "Unrelated prose")))))

(defdescribe native-viewport-crop-test
  (around [f] (core/with-testing-browser ((:around with-daemon-state) f)))

  (it "crops the PNG without changing the responsive layout"
    (core/with-context [ctx (core/new-context core/*testing-browser* {:viewport nil})]
      (core/with-page [pg (core/new-page-from-context ctx)]
        (swap! (deref #'daemon/!state) assoc :context ctx :page pg)
        (page/navigate pg "data:text/html,<!doctype html><body style='margin:0'><div style='height:125px'></div>")
        (let [vp (page/viewport-size pg)
              shot (cmd "screenshot" {"cropToContent" true})
              path (Path/of ^String (:path shot) (into-array String []))]
          (try
            (let [png (java.nio.ByteBuffer/wrap (Files/readAllBytes path))]
              (expect (= (:width vp) (.getInt png 16)))
              (expect (= 125 (.getInt png 20))))
            (expect (nil? (page/configured-viewport-size pg)))
            (expect (= vp (page/viewport-size pg)))
            (finally (Files/deleteIfExists path))))))))

(defdescribe annotated-viewport-regression-test
  "Annotated viewport screenshots retain only visible refs and clean overlays."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (it "captures the phone viewport while preserving the full-page default"
    (let [pg (:page @(deref #'daemon/!state))]
      (page/set-viewport-size! pg 361 800)
      (cmd "navigate" {"url" (str "data:text/html,<title>Viewport capture</title>"
                               "<button>Visible</button>"
                               "<button style='position:absolute;top:1400px'>Below</button>"
                               "<div style='height:1800px'></div>")})
      (let [full     (cmd "screenshot" {"annotate" true})
            viewport (cmd "screenshot" {"annotate" true "viewport" true})
            dimensions (fn [r]
                         (let [png (Files/readAllBytes (Path/of ^String (:path r) (into-array String [])))
                               buffer (java.nio.ByteBuffer/wrap ^bytes png)]
                           [(.getInt buffer 16) (.getInt buffer 20)]))]
        (try
          (expect (= [361 800] (dimensions viewport)))
          (expect (> (second (dimensions full)) 1800))
          (expect (= #{"Visible" "Below"} (set (map :name (get-in full [:annotated :entries])))))
          (expect (= ["Visible"] (mapv :name (get-in viewport [:annotated :entries]))))
          (expect (= 1 (get-in viewport [:annotated :count])))
          (expect (zero? (page/evaluate pg "document.querySelectorAll('[data-spel-annotate]').length")))
          (finally
            (doseq [r [full viewport]]
              (Files/deleteIfExists (Path/of ^String (:path r) (into-array String [])))))))))

  ;; Regression, issue #202: unrelated nodes could exhaust the walk before the scope.
  (it "captures only the selected subtree, even after a very large sibling"
    (cmd "navigate" {"url" "data:text/html,<div id='big'></div><button id='small'>Mark</button>"})
    (cmd "evaluate" {"script" "document.querySelector('#big').innerHTML = '<i hidden></i>'.repeat(26000); true"})
    (let [r (cmd "screenshot" {"annotate" true "scope" "#small" "viewport" true})]
      (try
        (expect (= ["Mark"] (mapv :name (get-in r [:annotated :entries]))))
        (finally (Files/deleteIfExists (Path/of ^String (:path r) (into-array String [])))))))

  ;; Regression, issue #202: an annotated capture removed refs from the last snapshot.
  (it "preserves a full snapshot's navigation ref after an annotated screenshot"
    (cmd "navigate" {"url" "data:text/html,<nav aria-label='Main'><button>Target</button></nav><p>Outside</p>"})
    (let [full (cmd "snapshot" {})
          ref (some (fn [[id info]] (when (= "navigation" (:role info)) id)) (:refs full))
          shot (cmd "screenshot" {"annotate" true})]
      (try
        (expect (some? ref))
        (let [scoped (cmd "snapshot" {"selector" (str "@" ref)})]
          (expect (str/includes? (:snapshot scoped) "Target"))
          (expect (not (str/includes? (:snapshot scoped) "Outside"))))
        (finally (Files/deleteIfExists (Path/of ^String (:path shot) (into-array String [])))))))

  ;; Regression, issue #202: a scope selector was applied inside the owned frame.
  (it "marks frames owned by the scope and skips frames outside it"
    (cmd "navigate" {"url" (str "data:text/html,<section id='scope'>"
                             "<iframe srcdoc='<button>Inside</button>'></iframe></section>"
                             "<iframe srcdoc='<button>Outside</button>'></iframe>")})
    (let [r (cmd "screenshot" {"annotate" true "all" true "scope" "#scope"})]
      (try
        (expect (= ["Inside"] (mapv :name (get-in r [:annotated :entries]))))
        (finally (Files/deleteIfExists (Path/of ^String (:path r) (into-array String [])))))))

  (it "marks a shadow control and an iframe control in screenshot coordinates"
    (cmd "navigate" {"url" "data:text/html,<title>Frame marks</title><div id='host'></div><iframe style='display:block;margin-left:75px' srcdoc='<button>Frame control</button>'></iframe>"})
    (cmd "evaluate" {"script" "document.querySelector('#host').attachShadow({mode:'open'}).innerHTML = '<button>Shadow control</button>'; true"})
    (let [r (cmd "screenshot" {"annotate" true "all" true "viewport" true})]
      (try
        (let [entries (get-in r [:annotated :entries])
              by-name (into {} (map (juxt :name identity)) entries)]
          (expect (= #{"Shadow control" "Frame control"} (set (keys by-name))))
          (expect (= #{1 2} (set (map :mark entries))))
          (expect (str/starts-with? (:ref (get by-name "Frame control")) "f1_"))
          (expect (> (get-in by-name ["Frame control" :bbox :x]) 75)))
        (finally (Files/deleteIfExists (Path/of ^String (:path r) (into-array String [])))))))

  (it "removes overlays even when a viewport screenshot fails"
    (let [pg (:page @(deref #'daemon/!state))]
      (cmd "navigate" {"url" "data:text/html,<button>Visible</button>"})
      (try
        (with-redefs [page/screenshot (fn [_ _] (throw (ex-info "capture failed" {})))]
          (cmd "screenshot" {"annotate" true "viewport" true}))
        (catch clojure.lang.ExceptionInfo e
          (expect (= "capture failed" (.getMessage e)))))
      (expect (zero? (page/evaluate pg "document.querySelectorAll('[data-spel-annotate]').length"))))))

;; =============================================================================
;; 41. Helpers (survey, audit, routes, inspect, overview)
;; =============================================================================

(defdescribe helpers-integration-test
  "Integration tests for survey, audit, routes, inspect, overview helpers"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "survey"

    (it "returns frames with paths"
      (cmd "navigate" {"url" "https://example.com"})
      (let [result (cmd "survey" {})]
        (expect (vector? (:frames result)))
        (expect (pos? (count (:frames result))))
        (expect (string? (:path (first (:frames result)))))
        (expect (= 0 (:y (first (:frames result)))))))

    (it "respects max-frames"
      (cmd "navigate" {"url" "https://example.com"})
      (let [result (cmd "survey" {"max-frames" 2})]
        (expect (<= (count (:frames result)) 2)))))

  (describe "markdownify"

    (it "returns markdown for current page"
      (cmd "navigate" {"url" (str *test-server-url* "/test-page")})
      (let [result (cmd "markdownify" {})]
        (expect (string? (:markdown result)))
        (expect (str/includes? (:markdown result) "# Test Page"))
        (expect (str/includes? (:markdown result) "Submit"))))

    ;; Regression, issue #86: Markdown failed after a redirect.
    (it "returns markdown after 301 redirect (issue #86)"
      (cmd "navigate" {"url" (str *test-server-url* "/redirect-page")})
      (let [result (cmd "markdownify" {})]
        (expect (string? (:markdown result)))
        (expect (str/includes? (:markdown result) "Test Page"))))

    (it "separates links for layout-table pages via a11y default"
      (cmd "navigate" {"url" (str *test-server-url* "/markdown-layout-page")})
      (let [result (cmd "markdownify" {})
            md     (:markdown result)]
        (expect (string? md))
        (expect (some? (re-find #"\[First Story\]\(https://example.com/1\)\n+\[Second Story\]\(https://example.com/2\)" md)))
        (expect (not (str/includes? md "[First Story](https://example.com/1) [Second Story](https://example.com/2)"))))))

  (describe "routes"

    (it "extracts links from page"
      (cmd "navigate" {"url" "https://example.com"})
      (let [result (cmd "routes" {})]
        (expect (string? (:url result)))
        (expect (number? (:count result)))
        (expect (pos? (:count result)))
        (expect (vector? (:links result)))
        (let [link (first (:links result))]
          (expect (string? (:href link)))
          (expect (contains? link :internal?)))))

    (it "filters internal links"
      (cmd "navigate" {"url" "https://example.com"})
      (let [result (cmd "routes" {"internal-only" true})]
        (expect (every? :internal? (:links result))))))

  (describe "inspect"

    (it "returns snapshot with styles"
      (cmd "navigate" {"url" "https://example.com"})
      (let [result (cmd "inspect" {})]
        (expect (string? (:tree result)))
        (expect (map? (:refs result)))
        (expect (pos? (:counter result))))))

  (describe "overview"

    (it "returns screenshot path and :annotated {:count :entries}"
      (cmd "navigate" {"url" "https://example.com"})
      (let [result (cmd "overview" {})]
        (expect (string? (:path result)))
        (expect (pos? (:size result)))
        (expect (map? (:annotated result)))
        (expect (number? (get-in result [:annotated :count])))
        (expect (vector? (get-in result [:annotated :entries])))))))

;; =============================================================================
;; 41a. Pre-action Markers (mark/unmark)
;; =============================================================================

(defdescribe action-markers-integration-test
  "Integration tests for pre-action markers (mark/unmark) via sci_eval"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "action markers via sci_eval"

    (it "mark returns count of marked elements"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(spel/inject-action-markers! \"@" ref "\")")})]
        (expect (= "1" (:result r)))))

    (it "mark handles multiple refs"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [refs-r (cmd "sci_eval" {"code" "(pr-str (vec (take 2 (keys (:refs (spel/capture-snapshot))))))"})
            refs   (read-string (read-string (:result refs-r)))
            ref1   (first refs)
            ref2   (second refs)
            r      (cmd "sci_eval" {"code" (str "(spel/inject-action-markers! \"@" ref1 "\" \"" ref2 "\")")})]
        (expect (pos? (parse-long (:result r))))))

    (it "unmark removes all markers"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))]
        (cmd "sci_eval" {"code" (str "(spel/inject-action-markers! \"@" ref "\")")})
        (let [r (cmd "sci_eval" {"code" "(spel/remove-action-markers!)"})]
          (expect (= "nil" (:result r))))))

    (it "mark returns 0 for non-existent refs"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(spel/inject-action-markers! \"e999\")"})]
        (expect (= "0" (:result r)))))

    (it "markers coexist with annotation overlays"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            _      (cmd "sci_eval" {"code" "(spel/inject-overlays! (:refs (read-string (str (spel/capture-snapshot)))))"})
            _mark  (cmd "sci_eval" {"code" (str "(spel/inject-action-markers! \"@" ref "\")")})
            ;; Verify markers are present (data-spel-action-marker)
            marker-check (cmd "sci_eval" {"code" "(spel/evaluate \"document.querySelectorAll('[data-spel-action-marker]').length\")"})
            ;; Verify annotations are also present (data-spel-annotate)
            annot-check  (cmd "sci_eval" {"code" "(spel/evaluate \"document.querySelectorAll('[data-spel-annotate]').length\")"})]
        (expect (pos? (parse-long (:result marker-check))))
        (expect (pos? (parse-long (:result annot-check))))
        ;; Cleanup
        (cmd "sci_eval" {"code" "(spel/remove-action-markers!)"})
        (cmd "sci_eval" {"code" "(spel/remove-overlays!)"})))))

;; =============================================================================
;; 41b. Audit Screenshots
;; =============================================================================

(defdescribe audit-screenshot-integration-test
  "Integration tests for audit-screenshot with caption"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "audit screenshot via sci_eval"

    (it "audit-screenshot returns bytes"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(type (spel/audit-screenshot \"Test caption\"))"})]
        (expect (str/includes? (:result r) "byte"))))

    (it "audit-screenshot with markers option"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (cmd "sci_eval" {"code" "(spel/capture-snapshot)"})
      (let [r (cmd "sci_eval" {"code" "(type (spel/audit-screenshot \"With markers\" {:markers [\"e1\"]}))"})]
        (expect (str/includes? (:result r) "byte"))
        ;; Verify markers were cleaned up
        (let [check (cmd "sci_eval" {"code" "(spel/evaluate \"document.querySelectorAll('[data-spel-action-marker]').length\")"})]
          (expect (= "0" (:result check))))))

    (it "caption is cleaned up after screenshot"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (cmd "sci_eval" {"code" "(spel/audit-screenshot \"Temporary caption\")"})
      (let [r (cmd "sci_eval" {"code" "(spel/evaluate \"document.querySelectorAll('[data-spel-caption]').length\")"})]
        (expect (= "0" (:result r)))))))

;; =============================================================================
;; 41c. Report Builder (report->html / report->pdf)
;; =============================================================================

(defdescribe report-builder-integration-test
  "Integration tests for report->html and report->pdf with polymorphic entries"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "report->html entry types"

    (it ":screenshot entry renders image + caption"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(let [img (spel/screenshot)
                                              html (spel/report->html [{:type :screenshot :image img :caption \"Test shot\"}])]
                                          (and (clojure.string/includes? html \"data:image/png;base64,\")
                                               (clojure.string/includes? html \"Test shot\")))"})]
        (expect (= "true" (:result r)))))

    (it ":section entry renders heading"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :section :text \"My Section\" :level 2}])]
                                          (clojure.string/includes? html \"<h2>My Section</h2>\"))"})]
        (expect (= "true" (:result r)))))

    (it ":section with page-break"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :section :text \"Break\" :level 2 :page-break true}])]
                                          (clojure.string/includes? html \"page-break\"))"})]
        (expect (= "true" (:result r)))))

    (it ":observation entry renders blue callout"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :observation :text \"Noted\" :items [\"Item A\" \"Item B\"]}])]
                                          (and (clojure.string/includes? html \"observation\")
                                               (clojure.string/includes? html \"Noted\")
                                               (clojure.string/includes? html \"Item A\")
                                               (clojure.string/includes? html \"Item B\")))"})]
        (expect (= "true" (:result r)))))

    (it ":issue entry renders orange callout"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :issue :text \"Problem found\"}])]
                                          (and (clojure.string/includes? html \"issue\")
                                               (clojure.string/includes? html \"Problem found\")))"})]
        (expect (= "true" (:result r)))))

    (it ":good entry renders green callout"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :good :text \"All good\" :items [\"Passed\"]}])]
                                          (and (clojure.string/includes? html \"good\")
                                               (clojure.string/includes? html \"All good\")
                                               (clojure.string/includes? html \"Passed\")))"})]
        (expect (= "true" (:result r)))))

    (it ":table entry renders headers and rows"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :table :headers [\"Name\" \"Value\"] :rows [[\"A\" \"1\"] [\"B\" \"2\"]]}])]
                                          (and (clojure.string/includes? html \"<th>Name</th>\")
                                               (clojure.string/includes? html \"<td>A</td>\")
                                               (clojure.string/includes? html \"<td>2</td>\")))"})]
        (expect (= "true" (:result r)))))

    (it ":meta entry renders field pairs"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :meta :fields [[\"Date\" \"2026-02-20\"] [\"Build\" \"#62\"]]}])]
                                          (and (clojure.string/includes? html \"Date\")
                                               (clojure.string/includes? html \"2026-02-20\")
                                               (clojure.string/includes? html \"#62\")))"})]
        (expect (= "true" (:result r)))))

    (it ":text entry renders paragraph"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :text :text \"Hello world\"}])]
                                          (clojure.string/includes? html \"<p>Hello world</p>\"))"})]
        (expect (= "true" (:result r)))))

    (it ":html entry passes raw content"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :html :content \"<div class='custom'>Raw</div>\"}])]
                                          (clojure.string/includes? html \"<div class='custom'>Raw</div>\"))"})]
        (expect (= "true" (:result r)))))

    (it "title option renders h1"
      (let [r (cmd "sci_eval" {"code" "(let [html (spel/report->html [{:type :text :text \"Body\"}] {:title \"My Report\"})]
                                          (clojure.string/includes? html \"<h1>My Report</h1>\"))"})]
        (expect (= "true" (:result r)))))

    (it "mixed entries render in order"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(let [img (spel/screenshot)
                                              html (spel/report->html
                                                     [{:type :section :text \"Section 1\" :level 2}
                                                      {:type :good :text \"All passed\"}
                                                      {:type :screenshot :image img :caption \"Overview\"}
                                                      {:type :table :headers [\"A\"] :rows [[\"1\"]]}]
                                                     {:title \"Mixed Report\"})]
                                          (and (string? html)
                                               (clojure.string/includes? html \"Mixed Report\")
                                               (clojure.string/includes? html \"Section 1\")
                                               (clojure.string/includes? html \"All passed\")
                                               (clojure.string/includes? html \"data:image/png;base64,\")))"})]
        (expect (= "true" (:result r)))))

    (it "unknown entry type throws error"
      (let [r (cmd "sci_eval" {"code" "(try (spel/report->html [{:type :bogus}]) (catch Exception e (str \"error:\" (.getMessage e))))"})]
        (expect (str/includes? (:result r) "Unknown report entry type")))))

  (describe "report->pdf rendering"

    (it "report->pdf returns bytes from typed entries"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(let [img (spel/screenshot)]
                                          (type (spel/report->pdf
                                                  [{:type :section :text \"Report\" :level 2}
                                                   {:type :screenshot :image img :caption \"Shot\"}])))"})]
        (expect (str/includes? (:result r) "byte"))))

    (it "report->pdf with title option"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(let [img (spel/screenshot)]
                                          (type (spel/report->pdf
                                                  [{:type :good :text \"Pass\"}
                                                   {:type :screenshot :image img :caption \"Done\"}]
                                                  {:title \"Final Report\"})))"})]
        (expect (str/includes? (:result r) "byte"))))))

;; =============================================================================
;; 41d. Console Start / Errors Start
;; =============================================================================

(defdescribe console-start-errors-start-integration-test
  "Integration tests for console_start, errors_start"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "listener registration"

    (it "console_start returns listening"
      (nav! "/test-page")
      (let [r (cmd "console_start" {})]
        (expect (= "listening" (:console r)))))

    (it "errors_start returns listening"
      (nav! "/test-page")
      (let [r (cmd "errors_start" {})]
        (expect (= "listening" (:errors r)))))))

;; =============================================================================
;; iOS application daemon actions
;; =============================================================================

(defdescribe ios-application-daemon-test
  "Provider-specific orchestration actions are not daemon APIs"

  (around [f]
    (core/with-testing-browser
      ((:around with-daemon-state) f)))

  (it "rejects removed context and application actions"
    (doseq [action ["ios_contexts" "ios_context_use" "ios_app_activate"
                    "ios_app_launch" "ios_app_permission"]]
      (let [result (#'daemon/handle-ios-cmd action {})]
        (expect (false? (:success result)))
        (expect (= "unsupported_capability" (:error_code result)))))))

;; =============================================================================
;; 42. SCI Eval (daemon handler)
;; =============================================================================

(defdescribe sci-eval-integration-test
  "Integration tests for the sci_eval daemon handler"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "sci_eval handler"

    (it "evaluates simple expressions"
      (let [r (cmd "sci_eval" {"code" "(+ 1 2)"})]
        (expect (= "3" (:result r)))))

    (it "evaluates string expressions"
      (let [r (cmd "sci_eval" {"code" "\"hello\""})]
        (expect (= "\"hello\"" (:result r)))))

    (it "can navigate and read title via spel functions"
      (let [_ (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
            r (cmd "sci_eval" {"code" "(spel/title)"})]
        (expect (= "\"Test Page\"" (:result r)))))

    (it "frames the inner JS when a Clojure form evaluates JavaScript"
      ;; `(spel/evaluate "…")` reports a position inside the JS string it was
      ;; handed. The excerpt must show that JS, not the Clojure form.
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r   (cmd "sci_eval" {"code" "(spel/evaluate \"const b = null;\\nb.deep.value;\")"})
            err (:error r)]
        (expect (false? (:success r)))
        (expect (str/includes? err "2 | b.deep.value;"))
        (expect (str/includes? err "^"))
        (expect (not (str/includes? err "spel/evaluate")))))

    (it "keeps caretting the Clojure form when no JavaScript is involved"
      (let [r   (cmd "sci_eval" {"code" "(let [n 1]\n  (+ n \"two\")\n  n)"})
            err (:error r)]
        (expect (false? (:success r)))
        (expect (str/includes? err "2 |   (+ n \"two\")"))
        (expect (str/includes? err "^"))))

    (it "defers scoped WebView macro bodies and restores the prior context"
      (let [old-session @sci-env/!ios-session
            context*    (atom "NATIVE_APP")
            calls*      (atom [])]
        (try
          (reset! sci-env/!ios-session :fake-ios-session)
          (with-redefs [ios/contexts (fn [_] ["NATIVE_APP" "WEBVIEW_1"])
                        ios/current-context (fn [_] @context*)
                        ios/with-context
                        (fn [_ requested opts callback]
                          (let [previous @context*
                                entered  (if (= :webview requested)
                                           "WEBVIEW_1"
                                           requested)]
                            (swap! calls* conj [:enter requested opts])
                            (reset! context* entered)
                            (try
                              (callback)
                              (finally
                                (reset! context* previous)
                                (swap! calls* conj [:restore previous])))))
                        ios/list-devices (fn [] [{:name "iPhone Test" :udid "U1"}])
                        ios/doctor (fn [] [{:check "macOS" :ok true}])]
            (expect (= "true"
                      (:result
                       (cmd "sci_eval"
                         {"code" (str "(-> (resolve 'spel/with-webview-context) "
                                   "meta :sci/macro)")}))))

            (expect (= "{:observed-context \"WEBVIEW_1\"}"
                      (:result
                       (cmd "sci_eval"
                         {"code" (str "(spel/with-webview-context "
                                   "  {:observed-context "
                                   "   (spel/ios-current-context)})")}))))
            (expect (= "\"NATIVE_APP\""
                      (:result
                       (cmd "sci_eval" {"code" "(spel/ios-current-context)"}))))

            (reset! calls* [])
            (expect (= "{:title \"Checkout\", :button-count 2}"
                      (:result
                       (cmd "sci_eval"
                         {"code" (str "(spel/with-webview-context "
                                   "  {:timeout-ms 321 :context \"WEBVIEW_1\"} "
                                   "  {:title \"Checkout\" :button-count 2})")}))))
            (expect (= [[:enter "WEBVIEW_1" {:timeout-ms 321}]
                        [:restore "NATIVE_APP"]]
                      @calls*))

            (expect (= "[:first :second]"
                      (:result
                       (cmd "sci_eval"
                         {"code" (str "(let [events (atom [])] "
                                   "  (spel/with-webview-context {} "
                                   "    (swap! events conj :first) "
                                   "    (swap! events conj :second) "
                                   "    @events))")}))))

            (expect (= "{:caught-context \"NATIVE_APP\"}"
                      (:result
                       (cmd "sci_eval"
                         {"code" (str "(try "
                                   "  (spel/with-webview-context "
                                   "    (throw (ex-info \"failure\" {}))) "
                                   "  (catch Exception _ "
                                   "    {:caught-context "
                                   "     (spel/ios-current-context)}))")}))))
            (expect (= [:restore "NATIVE_APP"] (last @calls*)))

            (expect (= "[\"NATIVE_APP\" \"WEBVIEW_1\"]"
                      (:result (cmd "sci_eval" {"code" "(spel/ios-contexts)"}))))
            (expect (str/includes?
                      (:result (cmd "sci_eval" {"code" "(spel/ios-devices)"}))
                      "iPhone Test"))
            (expect (= "[{:check \"macOS\", :ok true}]"
                      (:result (cmd "sci_eval" {"code" "(spel/ios-doctor)"}))))
            (let [removed (cmd "sci_eval" {"code" "(spel/ios-use-context! :webview)"})]
              (expect (false? (:success removed)))
              (expect (str/includes? (:error removed) "Unable to resolve symbol"))))
          (finally
            (reset! sci-env/!ios-session old-session)))))

    (it "supports wait-for-url options in SCI"
      (let [r (cmd "sci_eval" {"code" (str "(do (spel/navigate \"" *test-server-url* "/test-page\") "
                                        "(spel/wait-for-url \"**/test-page\" {:timeout 5000}) :ok)")})]
        (expect (= ":ok" (:result r)))))

    (it "supports wait-for-function options in SCI"
      (let [r (cmd "sci_eval" {"code" "(do (spel/wait-for-function \"() => true\" {:timeout 5000 :polling 100}) :ok)"})]
        (expect (= ":ok" (:result r)))))

    (it "exposes clojure.string as string namespace in SCI"
      (let [r (cmd "sci_eval" {"code" "(string/includes? \"hello\" \"ell\")"})]
        (expect (= "true" (:result r)))))

    (it "exposes java.net.URLDecoder in SCI"
      (let [r (cmd "sci_eval" {"code" "(java.net.URLDecoder/decode \"a%2Bb%3D1\" \"UTF-8\")"})]
        (expect (= "\"a+b=1\"" (:result r)))))

    (it "exposes short URLDecoder class alias in SCI"
      (let [r (cmd "sci_eval" {"code" "(URLDecoder/decode \"a%2Bb%3D1\" \"UTF-8\")"})]
        (expect (= "\"a+b=1\"" (:result r)))))

    (it "exposes java.net.URLEncoder in SCI"
      (let [r (cmd "sci_eval" {"code" "(java.net.URLEncoder/encode \"a+b=1\" \"UTF-8\")"})]
        (expect (= "\"a%2Bb%3D1\"" (:result r)))))

    (it "exposes short URLEncoder class alias in SCI"
      (let [r (cmd "sci_eval" {"code" "(URLEncoder/encode \"a+b=1\" \"UTF-8\")"})]
        (expect (= "\"a%2Bb%3D1\"" (:result r)))))

    (it "exposes spel/url-encode convenience helper in SCI"
      (let [r (cmd "sci_eval" {"code" "(spel/url-encode \"a+b=1 &x y\")"})]
        (expect (= "\"a%2Bb%3D1+%26x+y\"" (:result r)))))

    (it "exposes spel/url-decode convenience helper in SCI"
      (let [r (cmd "sci_eval" {"code" "(spel/url-decode \"a%2Bb%3D1+%26x+y\")"})]
        (expect (= "\"a+b=1 &x y\"" (:result r)))))

    (it "exposes global url-encode convenience binding in SCI"
      (let [r (cmd "sci_eval" {"code" "(url-encode \"a+b=1 &x y\")"})]
        (expect (= "\"a%2Bb%3D1+%26x+y\"" (:result r)))))

    (it "exposes global url-decode convenience binding in SCI"
      (let [r (cmd "sci_eval" {"code" "(url-decode \"a%2Bb%3D1+%26x+y\")"})]
        (expect (= "\"a+b=1 &x y\"" (:result r)))))

    ;; Regression, issue #84: SCI could not read cookie fields by keyword.
    (it "context-cookies returns maps with keyword access in SCI (issue #84)"
      (nav! "/test-page")
      (let [page-url (:url (cmd "url" {}))
            _  (cmd "cookies_set" {"name" "issue84" "value" "fixed" "url" page-url})
            r  (cmd "sci_eval" {"code" "(let [cs (spel/context-cookies)] {:name (:name (first cs)) :value (:value (first cs))})"})]
        (expect (= "{:name \"issue84\", :value \"fixed\"}" (:result r)))))

    (it "cdp-disconnect is safe on non-CDP session in SCI"
      (let [r (cmd "sci_eval" {"code" "(spel/cdp-disconnect)"})]
        ;; Non-CDP session: disconnect-cdp! returns {:disconnected false} — not an error
        (expect (= "{:disconnected false, :cdp nil}" (:result r)))))

    (it "cdp-reconnect on non-CDP session tells you to connect first"
      (let [r (cmd "sci_eval" {"code" "(try (spel/cdp-reconnect) (catch Exception e (.getMessage e)))"})]
        ;; No previous CDP connection — clear error guiding the user
        (expect (clojure.string/includes? (:result r) "No previous CDP connection found"))))

    (it "cdp-idle-timeout returns current timeout value in SCI"
      (let [r (cmd "sci_eval" {"code" "(number? (spel/cdp-idle-timeout))"})]
        (expect (= "true" (:result r)))))

    (it "set-cdp-idle-timeout! changes the timeout from SCI"
      (let [_  (cmd "sci_eval" {"code" "(spel/set-cdp-idle-timeout! 120000)"})
            r  (cmd "sci_eval" {"code" "(spel/cdp-idle-timeout)"})]
        (expect (= "120000" (:result r)))
        ;; Restore default
        (cmd "sci_eval" {"code" "(spel/set-cdp-idle-timeout! 1800000)"})))

    (it "cdp-lock-wait returns current lock wait timeout in SCI"
      (let [r (cmd "sci_eval" {"code" "(number? (spel/cdp-lock-wait))"})]
        (expect (= "true" (:result r)))))

    (it "set-cdp-lock-wait! changes the lock wait timeout from SCI"
      (let [_  (cmd "sci_eval" {"code" "(spel/set-cdp-lock-wait! 60)"})
            r  (cmd "sci_eval" {"code" "(spel/cdp-lock-wait)"})]
        (expect (= "60" (:result r)))
        ;; Restore default
        (cmd "sci_eval" {"code" "(spel/set-cdp-lock-wait! 120)"})))

    (it "session-idle-timeout returns the thirty-minute default in SCI"
      ;; 5 minutes killed sessions mid-workflow: 11 of 13 logged shutdowns in a
      ;; real agent session were idle timeouts, each costing a cold relaunch and
      ;; every page/ref/console handle with it.
      (let [r (cmd "sci_eval" {"code" "(spel/session-idle-timeout)"})]
        (expect (= "1800000" (:result r)))))

    (it "set-session-idle-timeout! changes the timeout from SCI"
      (let [_  (cmd "sci_eval" {"code" "(spel/set-session-idle-timeout! 900000)"})
            r  (cmd "sci_eval" {"code" "(spel/session-idle-timeout)"})]
        (expect (= "900000" (:result r)))
        ;; Restore default
        (cmd "sci_eval" {"code" "(spel/set-session-idle-timeout! 1800000)"})))

    (it "exposes new spel helper functions"
      (let [_         (cmd "sci_eval" {"code" "(spel/navigate \"https://example.com\")"})
            survey-r  (cmd "sci_eval" {"code" "(vector? (spel/survey {:max-frames 1}))"})
            debug-r   (cmd "sci_eval" {"code" "(map? (spel/debug))"})
            md-r      (cmd "sci_eval" {"code" "(string? (spel/markdownify))"})
            routes-r  (cmd "sci_eval" {"code" "(map? (spel/routes))"})
            inspect-r (cmd "sci_eval" {"code" "(map? (spel/inspect))"})
            over-r    (cmd "sci_eval" {"code" "(map? (spel/overview))"})]
        (expect (= "true" (:result survey-r)))
        (expect (= "true" (:result debug-r)))
        (expect (= "true" (:result md-r)))
        (expect (= "true" (:result routes-r)))
        (expect (= "true" (:result inspect-r)))
        (expect (= "true" (:result over-r)))))

    ;; Regression, issue #89: SCI did not expose a page-level key press.
    (it "press with single arg does page-level keyboard press (issue #89)"
      (nav! "/keyboard-page")
      (cmd "sci_eval" {"code" "(spel/press \"Escape\")"})
      (let [r (cmd "sci_eval" {"code" "(spel/evaluate \"document.getElementById('last-key').textContent\")"})]
        (expect (= "\"Escape\"" (:result r)))))

    ;; Regression, issue #89: SCI did not expose keyboard press.
    (it "keyboard-press sends key to page (issue #89)"
      (nav! "/keyboard-page")
      (cmd "sci_eval" {"code" "(spel/keyboard-press \"Tab\")"})
      (let [r (cmd "sci_eval" {"code" "(spel/evaluate \"document.getElementById('last-key').textContent\")"})]
        (expect (= "\"Tab\"" (:result r)))))

    ;; Regression, issue #89: SCI did not expose a targeted key press.
    (it "press two-arg form presses on specific element (issue #89)"
      (nav! "/keyboard-page")
      (cmd "sci_eval" {"code" "(spel/click \"#key-input\")"})
      (cmd "sci_eval" {"code" "(spel/press \"#key-input\" \"a\")"})
      (let [r (cmd "sci_eval" {"code" "(spel/input-value \"#key-input\")"})]
        (expect (= "\"a\"" (:result r)))))

    ;; Regression, issue #90: SCI could not find scrollable elements and their refs.
    (it "scrollable finds scrollable elements with refs via SCI (issue #90)"
      (nav! "/scrollable-page")
      (let [r (cmd "sci_eval" {"code" "(let [els (spel/scrollable)] (mapv :id els))"})]
        (expect (clojure.string/includes? (:result r) "auto-scroll"))
        (expect (clojure.string/includes? (:result r) "y-scroll"))
        (expect (clojure.string/includes? (:result r) "nested-outer"))
        (expect (clojure.string/includes? (:result r) "nested-inner"))
        (expect (not (clojure.string/includes? (:result r) "hidden-overflow")))))

    ;; Regression, issue #90: SCI could not use refs for scrollable elements.
    (it "scrollable returns refs usable for scrolling via SCI (issue #90)"
      (nav! "/scrollable-page")
      (cmd "sci_eval" {"code" "
        (let [els (spel/scrollable)
              auto (first (filter #(= \"auto-scroll\" (:id %)) els))
              sel (str \"[data-pw-ref='\" (:ref auto) \"']\")]
          (spel/evaluate (str \"document.querySelector(\\\"\" sel \"\\\").scrollTop = 200\")))
        "})
      (let [r (cmd "sci_eval" {"code" "(spel/evaluate \"document.getElementById('auto-scroll').scrollTop\")"})]
        (expect (= "200" (:result r)))))

    ;; Regression, issue #90: SCI did not expose scroll position.
    (it "scroll-position returns current position via SCI (issue #90)"
      (nav! "/scrollable-page")
      (let [r (cmd "sci_eval" {"code" "(spel/scroll-position)"})]
        (expect (clojure.string/includes? (:result r) ":x 0"))
        (expect (clojure.string/includes? (:result r) ":y 0"))))

    ;; Regression, issue #90: SCI did not expose smooth scroll to a position.
    (it "smooth-scroll-to scrolls and updates position via SCI (issue #90)"
      (nav! "/scrollable-page")
      (cmd "sci_eval" {"code" "(spel/smooth-scroll-to 600)"})
      (let [r (cmd "sci_eval" {"code" "(:y (spel/scroll-position))"})]
        (expect (= "600" (:result r)))))

    ;; Regression, issue #90: SCI did not expose smooth scroll by a distance.
    (it "smooth-scroll-by scrolls relative via SCI (issue #90)"
      (nav! "/scrollable-page")
      (cmd "sci_eval" {"code" "(spel/smooth-scroll-by 300)"})
      (let [r (cmd "sci_eval" {"code" "(:y (spel/scroll-position))"})]
        (expect (= "300" (:result r)))))

    ;; Regression, issue #96: SCI snapshots did not show scroll metrics.
    (it "snapshot with styles includes scroll metrics for overflow containers via SCI (issue #96)"
      (nav! "/scrollable-page")
      (let [r (cmd "sci_eval" {"code" "
              (let [snap (spel/capture-snapshot {:styles true})
                    refs (vals (:refs snap))
                    with-scroll (filter #(get-in % [:styles \"scroll-height\"]) refs)]
                (count with-scroll))"})]
        (expect (pos? (parse-long (:result r))))))

    (it "start! is a no-op when daemon has page"
      (let [r (cmd "sci_eval" {"code" "(spel/start!)"})]
        (expect (= ":started" (:result r)))))

    (it "persists defs between eval calls"
      (cmd "sci_eval" {"code" "(def my-val 42)"})
      (let [r (cmd "sci_eval" {"code" "my-val"})]
        (expect (= "42" (:result r)))))

    (it "binds *command-line-args* to nil when no args"
      (let [r (cmd "sci_eval" {"code" "*command-line-args*"})]
        (expect (= "nil" (:result r)))))

    (it "binds *command-line-args* to args vector"
      (let [r (cmd "sci_eval" {"code" "*command-line-args*"
                               "args" ["foo" "bar"]})]
        (expect (= "[\"foo\" \"bar\"]" (:result r)))))

    (it "command-line args reset between calls"
      (cmd "sci_eval" {"code" "*command-line-args*" "args" ["first"]})
      (let [r (cmd "sci_eval" {"code" "*command-line-args*"})]
        (expect (= "nil" (:result r)))))

    ;; Regression, issue #110: SCI did not suggest the mutator name with `!`.
    (it "suggests the ! mutator when a mutator is called without the trailing bang (issue #110)"
      (let [r (cmd "sci_eval" {"code" "(spel/set-viewport-size 1280 720)"})]
        (expect (false? (:success r)))
        (expect (str/includes? (:error r) "Did you mean `spel/set-viewport-size!`?"))))

    ;; --- page/ namespace (raw Page-arg functions) ---

    (it "page/navigate and page/title with explicit page arg"
      (let [_ (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
            r (cmd "sci_eval" {"code" "(page/title (spel/page))"})]
        (expect (= "\"Test Page\"" (:result r)))))

    (it "page/url returns current URL"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(page/url (spel/page))"})]
        (expect (str/includes? (:result r) "/test-page"))))

    (it "page/locator creates a locator"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(str (type (page/locator (spel/page) \"h1\")))"})]
        (expect (str/includes? (:result r) "Locator"))))

    (it "page/get-by-role finds elements"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(locator/count-elements (page/get-by-role (spel/page) AriaRole/BUTTON))"})]
        (expect (pos? (parse-long (:result r))))))

    ;; --- locator/ namespace (raw Locator-arg functions) ---

    (it "locator/text-content reads element text"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(locator/text-content (page/locator (spel/page) \"h1\"))"})]
        (expect (str/includes? (:result r) "Test Heading"))))

    (it "locator/is-visible? checks visibility"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(locator/is-visible? (page/locator (spel/page) \"h1\"))"})]
        (expect (= "true" (:result r)))))

    (it "locator/count-elements counts matches"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(locator/count-elements (page/locator (spel/page) \"button\"))"})]
        (expect (pos? (parse-long (:result r))))))

    (it "locator/fill and locator/input-value round-trip"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (cmd "sci_eval" {"code" "(locator/fill (page/get-by-label (spel/page) \"Name\") \"test-value\")"})
      (let [r (cmd "sci_eval" {"code" "(locator/input-value (page/get-by-label (spel/page) \"Name\"))"})]
        (expect (= "\"test-value\"" (:result r)))))

    ;; --- core/ macros (with-playwright, with-browser, with-page) ---

    (it "core/with-playwright expands and binds nil"
      (let [r (cmd "sci_eval" {"code" "(core/with-playwright [pw] (nil? pw))"})]
        (expect (= "true" (:result r)))))

    (it "core/with-browser binds the daemon browser"
      (let [r (cmd "sci_eval" {"code" "(core/with-browser [b (core/launch-chromium nil)] (some? b))"})]
        (expect (= "true" (:result r)))))

    (it "core/with-context binds the daemon context"
      (let [r (cmd "sci_eval" {"code" "(core/with-context [ctx (core/new-context nil)] (some? ctx))"})]
        (expect (= "true" (:result r)))))

    (it "core/with-page binds the daemon page"
      (let [r (cmd "sci_eval" {"code" "(core/with-page [p (core/new-page-from-context nil)] (some? p))"})]
        (expect (= "true" (:result r)))))

    (it "nested core/with-* chain works like codegen output"
      (cmd "sci_eval" {"code" (str "(page/navigate (spel/page) \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code"
                               (str "(core/with-playwright [pw]"
                                 "  (core/with-browser [browser (core/launch-chromium pw)]"
                                 "    (core/with-context [ctx (core/new-context browser)]"
                                 "      (core/with-page [pg (core/new-page-from-context ctx)]"
                                 "        (page/title pg)))))")})]
        (expect (= "\"Test Page\"" (:result r)))))

    ;; --- core/ launch functions ---

    (it "core/launch-chromium returns daemon browser"
      (let [r (cmd "sci_eval" {"code" "(some? (core/launch-chromium nil))"})]
        (expect (= "true" (:result r)))))

    (it "core/new-context returns daemon context"
      (let [r (cmd "sci_eval" {"code" "(some? (core/new-context nil))"})]
        (expect (= "true" (:result r)))))

    (it "core/new-page-from-context returns daemon page"
      (let [r (cmd "sci_eval" {"code" "(some? (core/new-page-from-context nil))"})]
        (expect (= "true" (:result r)))))

    ;; --- Full qualified require ---

    (it "require com.blockether.spel.page works"
      (let [r (cmd "sci_eval" {"code" "(do (require '[com.blockether.spel.page :as p]) (fn? p/navigate))"})]
        (expect (= "true" (:result r)))))

    (it "require com.blockether.spel.locator works"
      (let [r (cmd "sci_eval" {"code" "(do (require '[com.blockether.spel.locator :as l]) (fn? l/click))"})]
        (expect (= "true" (:result r)))))

    (it "require com.blockether.spel.core works"
      (let [r (cmd "sci_eval" {"code" "(do (require '[com.blockether.spel.core :as c]) (fn? c/close!))"})]
        (expect (= "true" (:result r)))))

    ;; --- Enum access in SCI eval ---
    ;; NOTE: daemon sci_eval returns (pr-str result), so (str Enum/VALUE) produces
    ;; "\"VALUE\"" (double-quoted). Use (some? ...) which yields "true" via pr-str.

    (it "AriaRole enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? AriaRole/BUTTON)"})]
        (expect (= "true" (:result r)))))

    (it "LoadState enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? LoadState/LOAD)"})]
        (expect (= "true" (:result r)))))

    (it "WaitUntilState enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? WaitUntilState/DOMCONTENTLOADED)"})]
        (expect (= "true" (:result r)))))

    (it "MouseButton enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? MouseButton/LEFT)"})]
        (expect (= "true" (:result r)))))

    (it "ColorScheme enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? ColorScheme/DARK)"})]
        (expect (= "true" (:result r)))))

    (it "ScreenshotType enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? ScreenshotType/PNG)"})]
        (expect (= "true" (:result r)))))

    (it "WaitForSelectorState enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? WaitForSelectorState/VISIBLE)"})]
        (expect (= "true" (:result r)))))

    (it "HarMode enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? HarMode/FULL)"})]
        (expect (= "true" (:result r)))))

    (it "ServiceWorkerPolicy enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? ServiceWorkerPolicy/ALLOW)"})]
        (expect (= "true" (:result r)))))

    (it "Media enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? Media/SCREEN)"})]
        (expect (= "true" (:result r)))))

    (it "ForcedColors enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? ForcedColors/ACTIVE)"})]
        (expect (= "true" (:result r)))))

    (it "ReducedMotion enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? ReducedMotion/REDUCE)"})]
        (expect (= "true" (:result r)))))

    (it "HarContentPolicy enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? HarContentPolicy/EMBED)"})]
        (expect (= "true" (:result r)))))

    (it "HarNotFound enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? HarNotFound/ABORT)"})]
        (expect (= "true" (:result r)))))

    (it "RouteFromHarUpdateContentPolicy enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? RouteFromHarUpdateContentPolicy/EMBED)"})]
        (expect (= "true" (:result r)))))

    (it "SameSiteAttribute enum is accessible"
      (let [r (cmd "sci_eval" {"code" "(some? SameSiteAttribute/STRICT)"})]
        (expect (= "true" (:result r)))))

    ;; --- @eN ref auto-resolution in SCI ---

    (it "spel/click with @eN ref resolves via snapshot"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(do (spel/click \"@" ref "\") :clicked)")})]
        (expect (= ":clicked" (:result r)))))

    (it "spel/locator auto-resolves @eN to a Locator"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(str (type (spel/locator \"@" ref "\")))")})]
        (expect (str/includes? (:result r) "Locator"))))

    (it "spel/locator auto-resolves eN (without @) to a Locator"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(str (type (spel/locator \"" ref "\")))")})]
        (expect (str/includes? (:result r) "Locator"))))

    (it "spel/text-content reads text content via @eN ref"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(string? (spel/text-content \"@" ref "\"))")})]
        (expect (= "true" (:result r)))))

    (it "spel/visible? works with @eN ref"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(boolean? (spel/visible? \"@" ref "\"))")})]
        (expect (= "true" (:result r)))))

    (it "spel/highlight works with @eN ref"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(do (spel/highlight \"@" ref "\") :highlighted)")})]
        (expect (= ":highlighted" (:result r)))))

    (it "spel/locator still works with regular CSS selectors"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(str (type (spel/locator \"h1\")))"})]
        (expect (str/includes? (:result r) "Locator"))))

    (it "spel/assert-visible works with @eN ref"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(do (spel/assert-visible \"@" ref "\") :passed)")})]
        (expect (= ":passed" (:result r)))))

    (it "spel/get-by-ref returns Locator for valid ref"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(str (type (spel/get-by-ref \"" ref "\")))")})]
        (expect (str/includes? (:result r) "Locator"))))

    (it "spel/get-by-ref strips @ prefix"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(str (type (spel/get-by-ref \"@" ref "\")))")})]
        (expect (str/includes? (:result r) "Locator"))))

    (it "page/get-by-ref works via SCI qualified require"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [snap (cmd "sci_eval" {"code" "(first (keys (:refs (spel/capture-snapshot))))"})
            ref  (read-string (:result snap))
            r    (cmd "sci_eval" {"code" (str "(str (type (page/get-by-ref (spel/page) \"" ref "\")))")})]
        (expect (str/includes? (:result r) "Locator"))))

    ;; --- stdout/stderr capture ---

    (it "captures stdout from println"
      (let [r (cmd "sci_eval" {"code" "(println \"hello stdout\") 42"})]
        (expect (= "42" (:result r)))
        (expect (= "hello stdout\n" (str/replace (str (:stdout r)) "\r\n" "\n")))))

    (it "captures stderr from binding *out* *err*"
      (let [r (cmd "sci_eval" {"code" "(binding [*out* *err*] (println \"hello stderr\")) 99"})]
        (expect (= "99" (:result r)))
        (expect (= "hello stderr\n" (str/replace (str (:stderr r)) "\r\n" "\n")))))

    (it "captures both stdout and stderr simultaneously"
      (let [r (cmd "sci_eval" {"code" "(println \"out\") (binding [*out* *err*] (println \"err\")) :done"})]
        (expect (= ":done" (:result r)))
        (expect (= "out\n" (str/replace (str (:stdout r)) "\r\n" "\n")))
        (expect (= "err\n" (str/replace (str (:stderr r)) "\r\n" "\n")))))

    (it "omits stdout/stderr keys when no output"
      (let [r (cmd "sci_eval" {"code" "(+ 1 2)"})]
        (expect (= "3" (:result r)))
        (expect (nil? (:stdout r)))
        (expect (nil? (:stderr r)))))

    (it "preserves stdout on error — included in error response map"
      (let [result (cmd "sci_eval" {"code" "(println \"before boom\") (throw (ex-info \"boom\" {}))"})]
        (expect (false? (:success result)))
        (expect (= "before boom\n" (str/replace (str (:stdout result)) "\r\n" "\n")))))

    ;; --- Console/error auto-inclusion in sci_eval response ---

    (it "sci_eval includes console messages from page in response"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      ;; Page has console.log('test-page-loaded') on load — clear and trigger fresh
      (cmd "console_clear" {})
      (let [r (cmd "sci_eval" {"code" "(spel/evaluate \"console.log('eval-console-test')\" )"})]
        (expect (= "nil" (:result r)))
        (expect (some? (:console r)))
        (expect (some #(= "eval-console-test" (:text %)) (:console r)))))

    (it "sci_eval includes page errors in response"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (cmd "errors_clear" {})
      ;; Trigger an async error and wait inside the eval for it to fire+propagate
      (let [r (cmd "sci_eval" {"code" (str "(spel/evaluate \"setTimeout(function(){ throw new Error('test-page-err'); }, 0)\")"
                                        "(spel/wait-for-timeout 300)"
                                        ":done")})]
        (expect (= ":done" (:result r)))
        ;; Page errors captured during this eval should be in the response
        (expect (some? (:page-errors r)))
        (expect (some #(str/includes? (:message %) "test-page-err") (:page-errors r)))))

    (it "sci_eval omits console/page-errors keys when none during eval"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      ;; Clear existing messages
      (cmd "console_clear" {})
      (cmd "errors_clear" {})
      ;; Eval pure computation — no console output
      (let [r (cmd "sci_eval" {"code" "(+ 100 200)"})]
        (expect (= "300" (:result r)))
        (expect (nil? (:console r)))
        (expect (nil? (:page-errors r)))))

    (it "sci_eval includes console messages even on eval error"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (cmd "console_clear" {})
      (let [result (cmd "sci_eval" {"code" "(do (spel/evaluate \"console.warn('before-error')\") (throw (ex-info \"boom\" {})))"})]
        (expect (false? (:success result)))
        (expect (some? (:console result)))
        (expect (some #(= "before-error" (:text %)) (:console result)))))

    ;; --- Help function ---
    ;; spel/help prints to stdout (captured as :stdout in daemon response)
    ;; and returns nil (captured as :result "nil")

    (it "spel/help with no args lists namespaces"
      (let [r (cmd "sci_eval" {"code" "(spel/help)"})]
        (expect (= "nil" (:result r)))
        (expect (str/includes? (:stdout r) "spel/"))
        (expect (str/includes? (:stdout r) "snapshot/"))
        (expect (str/includes? (:stdout r) "annotate/"))
        (expect (str/includes? (:stdout r) "Usage:"))))

    (it "spel/help with namespace shows function table"
      (let [r (cmd "sci_eval" {"code" "(spel/help \"spel\")"})]
        (expect (str/includes? (:stdout r) "spel/click"))
        (expect (str/includes? (:stdout r) "spel/navigate"))
        (expect (str/includes? (:stdout r) "Arglists"))))

    (it "spel/help with search term finds matches"
      (let [r (cmd "sci_eval" {"code" "(spel/help \"click\")"})]
        (expect (str/includes? (:stdout r) "click"))
        (expect (str/includes? (:stdout r) "match"))))

    (it "spel/help with ns/fn shows specific function"
      (let [r (cmd "sci_eval" {"code" "(spel/help \"spel/navigate\")"})]
        (expect (str/includes? (:stdout r) "spel/navigate"))
        (expect (str/includes? (:stdout r) "Arglists:"))))

    (it "spel/help returns nil"
      (let [r (cmd "sci_eval" {"code" "(spel/help \"spel/navigate\")"})]
        (expect (= "nil" (:result r)))))

    ;; --- spel/navigate ---

    (it "spel/navigate works"
      (let [_ (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
            r (cmd "sci_eval" {"code" "(spel/title)"})]
        (expect (= "\"Test Page\"" (:result r)))))

    (it "spel/navigate works alongside page/navigate"
      (let [_ (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
            r (cmd "sci_eval" {"code" "(page/url (spel/page))"})]
        (expect (str/includes? (:result r) "/test-page"))))

    (it "spel/drag-to drags element"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(spel/drag-to \"#submit-btn\" \"#text-input\")"})]
        (expect (= "nil" (:result r)))))

    (it "spel/drag-by drags by offset"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [r (cmd "sci_eval" {"code" "(spel/drag-by \"#submit-btn\" 100 0)"})]
        (expect (= "nil" (:result r)))))

    ;; --- File I/O in SCI ---

    (it "slurp reads files"
      (let [tmp-path (str (Files/createTempFile "spel-test" ".txt" (into-array java.nio.file.attribute.FileAttribute [])))
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-path (clojure.string/replace tmp-path "\\" "\\\\")
            _ (spit tmp-path "hello-sci")
            r (cmd "sci_eval" {"code" (str "(slurp \"" escaped-path "\")")})]
        (expect (= "\"hello-sci\"" (:result r)))
        (io/delete-file tmp-path true)))

    (it "spit writes files"
      (let [tmp-path (str (Files/createTempFile "spel-test" ".txt" (into-array java.nio.file.attribute.FileAttribute [])))
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-path (clojure.string/replace tmp-path "\\" "\\\\")
            _ (cmd "sci_eval" {"code" (str "(spit \"" escaped-path "\" \"written-from-sci\")")})
            content (slurp tmp-path)]
        (expect (= "written-from-sci" content))
        (io/delete-file tmp-path true)))

    (it "io/file creates File objects"
      ;; Use java.io.tmpdir for cross-platform compatibility
      (let [tmpdir (System/getProperty "java.io.tmpdir")
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-tmpdir (clojure.string/replace tmpdir "\\" "\\\\")
            r (cmd "sci_eval" {"code" (str "(str (io/file \"" escaped-tmpdir "\"))")})]
        (expect (some? (:result r)))))

    (it "io/file is available via clojure.java.io alias"
      ;; Use java.io.tmpdir for cross-platform compatibility
      (let [tmpdir (System/getProperty "java.io.tmpdir")
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-tmpdir (clojure.string/replace tmpdir "\\" "\\\\")
            r (cmd "sci_eval" {"code" (str "(do (require '[clojure.java.io :as cjio]) (str (cjio/file \"" escaped-tmpdir "\")))")})]
        (expect (some? (:result r)))))

    (it "Base64 encoder/decoder works"
      (let [r (cmd "sci_eval" {"code" "(.encodeToString (java.util.Base64/getEncoder) (.getBytes \"hello\"))"})]
        (expect (= "\"aGVsbG8=\"" (:result r)))))

    (it "java.io.File class is accessible"
      ;; Use java.io.tmpdir for cross-platform compatibility
      (let [tmpdir (System/getProperty "java.io.tmpdir")
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-tmpdir (clojure.string/replace tmpdir "\\" "\\\\")
            r (cmd "sci_eval" {"code" (str "(.exists (java.io.File. \"" escaped-tmpdir "\"))")})]
        (expect (= "true" (:result r)))))

    (it "java.nio.file.Paths creates Path"
      ;; Use java.io.tmpdir for cross-platform compatibility
      (let [tmpdir (System/getProperty "java.io.tmpdir")
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-tmpdir (clojure.string/replace tmpdir "\\" "\\\\")
            r (cmd "sci_eval" {"code" (str "(str (java.nio.file.Paths/get \"" escaped-tmpdir "\" (into-array String [])))")})]
        (expect (some? (:result r)))))

    (it "java.nio.file.Files/exists works"
      ;; Use java.io.tmpdir for cross-platform compatibility
      (let [tmpdir (System/getProperty "java.io.tmpdir")
            ;; Escape backslashes for Windows paths in SCI code strings
            escaped-tmpdir (clojure.string/replace tmpdir "\\" "\\\\")
            r (cmd "sci_eval" {"code" (str "(java.nio.file.Files/exists (java.nio.file.Paths/get \"" escaped-tmpdir "\" (into-array String [])) (into-array java.nio.file.LinkOption []))")})]
        (expect (= "true" (:result r)))))

    ;; --- Destructive tests last (stop! nils daemon page state) ---

    (it "stop! does not kill daemon browser"
      (let [_ (cmd "sci_eval" {"code" "(spel/stop!)"})
            ;; After stop!, daemon re-syncs state on next call, so page still works
            r (cmd "sci_eval" {"code" "(+ 10 20)"})]
        (expect (= "30" (:result r)))))

    (it "returns error for missing code param"
      (let [threw? (try (cmd "sci_eval" {}) false
                     (catch Exception _ true))]
        (expect threw?)))))

    ;; --- Computed styles via SCI ---

(it "spel/get-styles returns map of CSS properties"
  (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
  (let [r (cmd "sci_eval" {"code" "(map? (spel/get-styles \"h1\"))"})]
    (expect (= "true" (:result r)))))

(it "spel/get-styles with :full returns many properties"
  (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
  (let [r (cmd "sci_eval" {"code" "(> (count (spel/get-styles \"h1\" {:full true})) 20)"})]
    (expect (= "true" (:result r)))))

    ;; --- Clipboard via SCI ---

(it "spel/clipboard-copy and spel/clipboard-read round-trip"
  (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
  (let [_ (cmd "sci_eval" {"code" "(spel/clipboard-copy \"sci-clipboard-test\")"})
        r (cmd "sci_eval" {"code" "(spel/clipboard-read)"})]
    (expect (= "\"sci-clipboard-test\"" (:result r)))))

(defdescribe sci-visual-diff-integration-test
  "Integration tests for SCI screenshot comparison helpers"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "spel/compare-screenshots and spel/compare-screenshot-files"

    (it "compares screenshot bytes and files in SCI"
      (cmd "sci_eval" {"code" (str "(spel/navigate \"" *test-server-url* "/test-page\")")})
      (let [tmpdir         (System/getProperty "java.io.tmpdir")
            baseline-path  (str tmpdir java.io.File/separator "spel-sci-baseline-" (System/currentTimeMillis) ".png")
            current-path   (str tmpdir java.io.File/separator "spel-sci-current-" (System/currentTimeMillis) ".png")
            escaped-base   (str/replace baseline-path "\\" "\\\\")
            escaped-current (str/replace current-path "\\" "\\\\")
            _              (cmd "sci_eval" {"code" (str "(spel/screenshot \"" escaped-base "\")")})
            _              (cmd "sci_eval" {"code" (str "(spel/screenshot \"" escaped-current "\")")})
            bytes-r        (cmd "sci_eval" {"code" "(:matched (spel/compare-screenshots (spel/screenshot) (spel/screenshot)))"})
            files-r        (cmd "sci_eval" {"code" (str "(:matched (spel/compare-screenshot-files \""
                                                     escaped-base "\" \"" escaped-current "\"))")})]
        (expect (= "true" (:result bytes-r)))
        (expect (= "true" (:result files-r)))))))

;; =============================================================================
;; 43. Codegen → SCI Eval Round-Trip (Clojure ↔ SCI compatibility)
;; =============================================================================

(defdescribe codegen-sci-eval-round-trip-test
  "Ultimate compatibility test: codegen generates Clojure, SCI evaluates it.
   Verifies that ALL codegen output formats produce valid code and that
   the :script format runs correctly in SCI eval-sci mode."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "codegen format generation"

    (it "generates valid :body format from JSONL"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"openPage\",\"url\":\"about:blank\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertText\",\"selector\":\"h1\",\"signals\":[],\"text\":\"Test Heading\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            body (binding [codegen/*exit-on-error* false]
                   (codegen/jsonl-str->clojure jsonl {:format :body}))]
        (expect (str/includes? body "page/navigate"))
        (expect (str/includes? body "assert/contains-text"))
        (expect (str/includes? body *test-server-url*))))

    (it "generates valid :test format from JSONL"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertText\",\"selector\":\"h1\",\"signals\":[],\"text\":\"Test Heading\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            test-code (binding [codegen/*exit-on-error* false]
                        (codegen/jsonl-str->clojure jsonl {:format :test}))]
        (expect (str/includes? test-code "defdescribe"))
        (expect (str/includes? test-code "core/with-testing-page"))
        (expect (not (str/includes? test-code "core/with-playwright")))
        (expect (str/includes? test-code "page/navigate"))
        (expect (str/includes? test-code "assert/contains-text"))))

    (it "generates valid :script format from JSONL"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertText\",\"selector\":\"h1\",\"signals\":[],\"text\":\"Test Heading\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))]
        (expect (str/includes? script "(require"))
        (expect (str/includes? script "core/with-testing-page"))
        (expect (not (str/includes? script "core/with-playwright")))
        (expect (str/includes? script "page/navigate"))
        (expect (str/includes? script "assert/contains-text")))))

  (describe "codegen :script format evaluates in SCI"

    (it "navigate + assertText script runs end-to-end in SCI eval"
      ;; Build JSONL recording: navigate to test page, assert heading text
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertText\",\"selector\":\"h1\",\"signals\":[],\"text\":\"Test Heading\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            ;; Generate script format (what `spel codegen --format=script` produces)
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            ;; Evaluate in SCI — this is the ultimate Clojure↔SCI compatibility test
            r (sci-eval-script script)]
        ;; assert/contains-text returns nil on success (throws on failure)
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "navigate + click + fill script runs in SCI eval"
      ;; More complex recording: navigate, fill a form field, click button
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"fill\",\"selector\":\"input[id=text-input]\",\"text\":\"codegen-test\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"click\",\"selector\":\"#submit-btn\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            r (sci-eval-script script)]
        ;; click returns nil on success
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "script with get-by-role locator runs in SCI eval"
      ;; Recording using structured locator map (Playwright 1.58+ format)
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertText\",\"selector\":\"internal:role=heading\",\"signals\":[],\"text\":\"Test Heading\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[],\"locator\":{\"kind\":\"role\",\"body\":\"heading\",\"options\":{\"attrs\":[]}}}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            ;; Verify the generated code uses role/heading
            _ (expect (str/includes? script "role/heading"))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "script with get-by-label locator runs in SCI eval"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"fill\",\"text\":\"label-test\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[],\"locator\":{\"kind\":\"label\",\"body\":\"Name\",\"options\":{}}}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            _ (expect (str/includes? script "page/get-by-label"))
            r (sci-eval-script script)]
        ;; fill returns nil on success
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "script with assertVisible runs in SCI eval"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertVisible\",\"selector\":\"h1\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            _ (expect (str/includes? script "assert/is-visible"))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "script with assertChecked runs in SCI eval"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertChecked\",\"selector\":\"#checked-box\",\"checked\":true,\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            _ (expect (str/includes? script "assert/is-checked"))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "script with assertValue runs in SCI eval"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertValue\",\"selector\":\"#prefilled\",\"value\":\"initial value\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            _ (expect (str/includes? script "assert/has-value"))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "script with multiple actions and assertions runs in SCI eval"
      ;; Full scenario: navigate → fill → assertValue → click → assertVisible
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"fill\",\"text\":\"round-trip-test\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[],\"locator\":{\"kind\":\"label\",\"body\":\"Name\",\"options\":{}}}\n"
                    "{\"name\":\"assertValue\",\"selector\":\"#text-input\",\"value\":\"round-trip-test\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"click\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[],\"locator\":{\"kind\":\"role\",\"body\":\"button\",\"options\":{\"attrs\":[{\"name\":\"name\",\"value\":\"Submit\"}]}}}\n"
                    "{\"name\":\"assertText\",\"selector\":\"h1\",\"signals\":[],\"text\":\"Test Heading\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "project recording.jsonl generates valid script"
      ;; Verify the actual project recording.jsonl can be codegen'd
      (let [jsonl (slurp "test/com/blockether/spel/recording.jsonl")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))]
        (expect (str/includes? script "core/with-testing-page"))
        (expect (str/includes? script "page/navigate"))
        (expect (str/includes? script "role/link"))
        (expect (str/includes? script "assert/contains-text"))))

    ;; --- Negative tests: prove failures are actually detected, not swallowed ---

    (it "NEGATIVE: wrong assertText throws in SCI eval (not silently swallowed)"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertText\",\"selector\":\"h1\",\"signals\":[],\"text\":\"WRONG TEXT THAT DOES NOT EXIST ON PAGE\",\"substring\":true,\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            result (sci-eval-script script)]
        (expect (false? (:success result)))))

    (it "NEGATIVE: assertChecked on unchecked box throws in SCI eval"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertChecked\",\"selector\":\"#checkbox\",\"checked\":true,\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            result (sci-eval-script script)]
        (expect (false? (:success result)))))

    (it "NEGATIVE: assertValue with wrong value throws in SCI eval"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"assertValue\",\"selector\":\"#prefilled\",\"value\":\"COMPLETELY WRONG VALUE\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            result (sci-eval-script script)]
        (expect (false? (:success result)))))

    ;; --- Eval verification: script executes successfully in SCI ---

    (it "fill script evaluates successfully"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/test-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}\n"
                    "{\"name\":\"fill\",\"selector\":\"input[id=text-input]\",\"text\":\"proof-it-ran\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect (or (= "nil" (:result r)) (nil? (:result r))))))

    (it "navigate script evaluates successfully"
      (let [jsonl (str "{\"browserName\":\"chromium\",\"launchOptions\":{\"headless\":true},\"contextOptions\":{}}\n"
                    "{\"name\":\"navigate\",\"url\":\"" *test-server-url* "/second-page\",\"signals\":[],\"pageGuid\":\"page@test\",\"pageAlias\":\"page\",\"framePath\":[]}")
            script (binding [codegen/*exit-on-error* false]
                     (codegen/jsonl-str->clojure jsonl {:format :script}))
            r (sci-eval-script script)]
        (expect (nil? (:success r)))
        (expect true)))))

;; =============================================================================
;; TASK-013: Unified Snapshot Enrichment
;; =============================================================================

(defdescribe snapshot-enrichment-integration-test
  "Integration tests for TASK-013: URL annotations, structured refs, network/console windows"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (it "omits JSON fields from the text reply but retains its clickable refs"
    (cmd "navigate" {"url" "data:text/html,<title>Before</title><meta name='description' content='Fixture'><button onclick=\"document.title='After'\">Click me</button>"})
    (let [full (cmd "snapshot" {})
          text (cmd "snapshot" {"_text_only" true})
          ref  (ffirst (filter (fn [[_ info]] (= "button" (:role info))) (:refs full)))]
      (expect (= (select-keys full [:snapshot :url :title :description]) text))
      (expect (= "Fixture" (:description text)))
      (expect (str/includes? (:snapshot text) (str "[@" ref "]")))
      (cmd "click" {"selector" (str "@" ref)})
      (expect (= "After" (:title (cmd "title" {}))))))

  (describe "snapshot includes structured refs map"

    (it "snapshot result contains :refs map with role for each ref"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (map? (:refs r)))
        (expect (pos? (count (:refs r))))
        (doseq [[_ info] (:refs r)]
          (expect (some? (:role info))))))

    (it "link refs include url in refs map"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})
            link-ref (some (fn [[_ info]] (when (= "link" (:role info)) info))
                       (:refs r))]
        (when link-ref
          (expect (some? (:url link-ref))))))

    (it "snapshot tree contains [url=...] for links"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        ;; test-page should have links
        (when (str/includes? (:snapshot r) "link")
          (expect (str/includes? (:snapshot r) "[url="))))))

  (describe "snapshot includes network and console windows"

    (it "snapshot includes :network array"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (vector? (:network r)))))

    (it "snapshot includes :console array"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (vector? (:console r)))))

    (it "--no-network excludes network"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {"no_network" true})]
        (expect (nil? (:network r)))))

    (it "--no-console excludes console"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {"no_console" true})]
        (expect (nil? (:console r))))))

  (describe "network/console drill-down"

    (it "network_get_ref returns entry for valid ref"
      (nav! "/test-page")
      ;; Wait a bit for network entries to be captured
      (Thread/sleep 500)
      (let [window (#'daemon/window-entries @(deref #'daemon/!network-window))]
        (when (seq window)
          (let [ref-str (:ref (first window))
                r (cmd "network_get_ref" {"ref" ref-str})]
            (expect (some? (:url r)))
            (expect (some? (:method r)))))))

    (it "network_get_ref returns error for invalid ref"
      (let [r (cmd "network_get_ref" {"ref" "@n99999"})]
        (expect (some? (:error r)))))

    (it "console_get_ref returns error for invalid ref"
      (let [r (cmd "console_get_ref" {"ref" "@c99999"})]
        (expect (some? (:error r)))))))

;; =============================================================================
;; TASK-013: Pages command
;; =============================================================================

(defdescribe pages-integration-test
  "Integration tests for pages list and get"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "page tracking"

    (it "pages_list returns visited pages"
      (nav! "/test-page")
      (nav! "/second-page")
      (let [r (cmd "pages_list" {})]
        (expect (vector? (:pages r)))
        (expect (= 2 (count (:pages r))))
        (expect (str/includes? (:url (first (:pages r))) "/test-page"))
        (expect (str/includes? (:url (second (:pages r))) "/second-page"))))

    (it "pages_get_ref returns page details"
      (nav! "/test-page")
      (let [pages (:pages (cmd "pages_list" {}))
            ref (:ref (first pages))
            r (cmd "pages_get_ref" {"ref" ref})]
        (expect (str/includes? (:url r) "/test-page"))
        (expect (some? (:navigated_at r)))))

    (it "network entries include page_ref"
      (nav! "/test-page")
      ;; Trigger a fetch AFTER page is tracked, so page_ref resolves
      (cmd "evaluate" {"script" "fetch(window.location.href).catch(() => {})"})
      (Thread/sleep 500)
      (let [entries (:entries (cmd "network_list" {}))]
        (when (seq entries)
          (expect (some :page_ref entries)))))))

;; =============================================================================
;; TASK-013: Network get / Console get syntax
;; =============================================================================

(defdescribe network-get-integration-test
  "Integration tests for network get @ref and network list"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "network list and get"

    (it "network_list returns entries vector"
      (nav! "/test-page")
      (Thread/sleep 300)
      (let [r (cmd "network_list" {})]
        (expect (vector? (:entries r)))))

    (it "network entries have preview structure"
      (nav! "/test-page")
      (Thread/sleep 300)
      (let [entries (:entries (cmd "network_list" {}))]
        (when (seq entries)
          (let [e (first entries)]
            (expect (contains? e :preview))
            (expect (map? (:preview e)))
            (expect (contains? (:preview e) :request))
            (expect (contains? (:preview e) :response))))))

    (it "network_get_ref returns full entry"
      (nav! "/test-page")
      (Thread/sleep 300)
      (let [entries (:entries (cmd "network_list" {}))]
        (when (seq entries)
          (let [ref (:ref (first entries))
                r (cmd "network_get_ref" {"ref" ref})]
            (expect (some? (:url r)))
            (expect (contains? r :request))
            (expect (contains? r :response))))))))

;; =============================================================================
;; Requests that never got a response
;; =============================================================================

;; Regression, user report: a request that never got a response — connection
;; refused, DNS failure, a route that aborts it — was captured by nobody. Only
;; `page.onResponse` was listened to, so `spel network` stayed empty for exactly
;; the request being debugged while the browser's own devtools showed the error.
(defdescribe network-failed-request-test
  "A request that failed without a response is captured like any other."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "a fetch to a port nothing listens on"

    ;; Regression, issue #150: `network requests` did not show the ref of a failed request.
    (it "lists it with the browser's own error text and a ref that resolves"
      (nav! "/test-page")
      (let [dead-port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
            dead-url  (str "http://127.0.0.1:" dead-port "/never-answers")]
        (cmd "evaluate" {"script" (str "fetch('" dead-url "').catch(() => 'failed')")})
        (Thread/sleep 1000)
        (let [entries (:entries (cmd "network_list" {}))
              failed  (first (filter #(str/includes? (str (:url %)) "never-answers") entries))]
          (expect (some? failed))
          (expect (= 0 (:status failed)))
          (expect (not (str/blank? (str (:error failed)))))
          ;; The listing hands out a ref, so the detail behind it must answer.
          (let [detail (cmd "network_get_ref" {"ref" (:ref failed)})]
            (expect (str/includes? (str (:url detail)) "never-answers"))
            (expect (not (str/blank? (str (:error detail))))))
          ;; Issue #150: `network requests` lists the same ref for it.
          (expect (= [(:ref failed)]
                    (mapv :ref (:requests (cmd "network_requests" {"filter" "never-answers"}))))))))))

;; Regression, issue #150: `network requests` entries carried no `@nN` ref, so
;; `network get` could not read one request. Two POSTs to one URL differ only in
;; their body, and nothing in the listing could tell them apart.
(defdescribe network-requests-ref-test
  "Every `network requests` entry has a ref that `network get` resolves."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "two POSTs to the same URL"

    (it "lists a ref for each, and network get returns that POST body"
      (nav! "/test-page")
      (cmd "evaluate" {"script" (str "Promise.all(['{\"q\":\"a\"}', '{\"q\":\"ab\"}'].map(b =>"
                                  " fetch('/test-page?issue150', {method: 'POST', body: b})"
                                  ".then(r => r.status, () => 0)))")})
      (Thread/sleep 500)
      (let [reqs (:requests (cmd "network_requests" {"filter" "issue150"}))]
        (expect (= 2 (count reqs)))
        (expect (every? #(re-matches #"@n\d+" (str (:ref %))) reqs))
        (expect (= #{"{\"q\":\"a\"}" "{\"q\":\"ab\"}"}
                  (set (map #(get-in (cmd "network_get_ref" {"ref" (:ref %)}) [:request :body])
                         reqs))))))))

;; =============================================================================
;; TASK-013: Console list
;; =============================================================================

(defdescribe console-list-integration-test
  "Integration tests for console list and get"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "console list and get"

    (it "console_list returns entries vector"
      (nav! "/test-page")
      (Thread/sleep 300)
      (let [r (cmd "console_list" {})]
        (expect (vector? (:entries r)))))

    (it "console_get_ref returns entry"
      (nav! "/test-page")
      (Thread/sleep 300)
      (let [entries (:entries (cmd "console_list" {}))]
        (when (seq entries)
          (let [ref (:ref (first entries))
                r (cmd "console_get_ref" {"ref" ref})]
            (expect (some? (:text r)))))))))

;; =============================================================================
;; TASK-013: Snapshot includes pages
;; =============================================================================

(defdescribe snapshot-pages-integration-test
  "Integration tests for pages in snapshot output"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "snapshot includes pages"

    (it "snapshot output includes pages array"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (vector? (:pages r)))
        (expect (pos? (count (:pages r))))))))

;; =============================================================================
;; Computed Styles
;; =============================================================================

(defdescribe styles-integration-test
  "Integration tests for get_styles daemon handler"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "get_styles handler"

    (it "returns curated styles for element"
      (nav! "/test-page")
      (let [r (cmd "get_styles" {"selector" "h1"})]
        (expect (map? (:styles r)))
        (expect (contains? (:styles r) "fontSize"))))

    (it "returns display and position properties"
      (nav! "/test-page")
      (let [r (cmd "get_styles" {"selector" "h1"})]
        (expect (contains? (:styles r) "display"))))

    (it "returns full styles with full flag"
      (nav! "/test-page")
      (let [r (cmd "get_styles" {"selector" "h1" "full" true})]
        ;; Full mode returns all 300+ computed properties
        (expect (> (count (:styles r)) 20))))

    (it "includes selector in response"
      (nav! "/test-page")
      (let [r (cmd "get_styles" {"selector" "h1"})]
        (expect (= "h1" (:selector r)))))))

;; =============================================================================
;; Clipboard
;; =============================================================================

(defdescribe clipboard-integration-test
  "Integration tests for clipboard daemon handlers"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "clipboard operations"

    (it "clipboard_copy returns copied confirmation"
      (nav! "/test-page")
      (let [r (cmd "clipboard_copy" {"text" "hello clipboard"})]
        (expect (:copied r))
        (expect (= "hello clipboard" (:text r)))))

    (it "clipboard_read returns copied text"
      (nav! "/test-page")
      (cmd "clipboard_copy" {"text" "read-me-back"})
      (let [r (cmd "clipboard_read" {})]
        (expect (= "read-me-back" (:content r)))))

    (it "clipboard_paste types clipboard into focused input"
      (nav! "/test-page")
      (cmd "clipboard_copy" {"text" "pasted-text"})
      ;; Focus an input that exists on test-page
      (cmd "click" {"selector" "#text-input"})
      (let [r (cmd "clipboard_paste" {})]
        (expect (:pasted r))))))

;; =============================================================================
;; Diff Snapshot
;; =============================================================================

(defdescribe diff-snapshot-integration-test
  "Integration tests for diff_snapshot daemon handler"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "diff_snapshot handler"

    ;; Regression, issue #203: diff compared an interactive baseline to a full snapshot.
    (it "detects no changes against an interactive baseline on the same page"
      (nav! "/test-page")
      (let [snap (:snapshot (cmd "snapshot" {"interactive" true}))
            r    (cmd "diff_snapshot" {"baseline" snap})]
        (expect (= 0 (:added r)))
        (expect (= 0 (:removed r)))
        (expect (= 0 (:changed r)))
        (expect (pos? (:unchanged r)))))

    (it "detects changes after page modification"
      (nav! "/test-page")
      (let [snap-before (:snapshot (cmd "snapshot" {"interactive" true}))
            _          (cmd "evaluate" {"script" "document.querySelector('button').textContent = 'Changed'"})
            r          (cmd "diff_snapshot" {"baseline" snap-before})]
        (expect (or (pos? (:changed r)) (pos? (:added r)) (pos? (:removed r))))))

    (it "returns current snapshot in diff result"
      (nav! "/test-page")
      (let [snap-before (:snapshot (cmd "snapshot" {}))
            r          (cmd "diff_snapshot" {"baseline" snap-before})]
        (expect (string? (:current r)))
        (expect (pos? (:total_lines r)))))))

(defdescribe diff-screenshot-integration-test
  "Integration tests for diff_screenshot daemon handler"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "diff_screenshot handler"

    (it "detects no visual diff when baseline matches current screenshot"
      (nav! "/test-page")
      (let [tmpdir        (System/getProperty "java.io.tmpdir")
            baseline-path (str tmpdir java.io.File/separator "spel-diff-baseline-" (System/currentTimeMillis) ".png")
            out-path      (str tmpdir java.io.File/separator "spel-diff-out-" (System/currentTimeMillis) ".png")
            _             (cmd "screenshot" {"path" baseline-path})
            r             (cmd "diff_screenshot" {"baseline" baseline-path
                                                  "path" out-path})]
        (expect (true? (:matched r)))
        (expect (= 0 (:diff_count r)))
        (expect (= out-path (:diff_path r)))
        (expect (.exists (io/file (:diff_path r))))))

    (it "detects visual diff after page mutation"
      (nav! "/test-page")
      (let [tmpdir        (System/getProperty "java.io.tmpdir")
            baseline-path (str tmpdir java.io.File/separator "spel-diff-baseline-" (System/currentTimeMillis) ".png")
            _             (cmd "screenshot" {"path" baseline-path})
            _             (cmd "evaluate" {"script" "document.querySelector('h1').textContent = 'Changed visual diff'"})
            r             (cmd "diff_screenshot" {"baseline" baseline-path})]
        (expect (false? (:matched r)))
        (expect (pos? (:diff_count r)))
        (expect (.exists (io/file (:diff_path r))))))))

;; =============================================================================
;; Snapshot viewport/device/styles-detail
;; =============================================================================

(defdescribe snapshot-viewport-integration-test
  "Integration tests for snapshot viewport metadata"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "snapshot viewport response"

    (it "snapshot includes viewport map and header"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})
            vp (:viewport r)]
        (expect (map? vp))
        (expect (number? (:width vp)))
        (expect (number? (:height vp)))
        (expect (pos? (:width vp)))
        (expect (pos? (:height vp)))
        (expect (str/includes? (:snapshot r)
                  (str "viewport: " (:width vp) "x" (:height vp))))))))

(defdescribe snapshot-styles-detail-integration-test
  "Integration tests for snapshot styles_detail tiers"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "styles_detail tier behavior"

    (it "minimal returns 16 style keys per styled ref"
      (nav! "/test-page")
      (let [r      (cmd "snapshot" {"styles" true "styles_detail" "minimal"})
            styled (filter :styles (vals (:refs r)))]
        (expect (pos? (count styled)))
        (doseq [ref styled]
          (expect (= 16 (count (:styles ref)))))))

    (it "base returns 31 style keys and max returns 44"
      (nav! "/test-page")
      (let [base-r      (cmd "snapshot" {"styles" true "styles_detail" "base"})
            max-r       (cmd "snapshot" {"styles" true "styles_detail" "max"})
            base-styled (filter :styles (vals (:refs base-r)))
            max-styled  (filter :styles (vals (:refs max-r)))]
        (expect (pos? (count base-styled)))
        (expect (pos? (count max-styled)))
        (doseq [ref base-styled]
          (expect (= 31 (count (:styles ref)))))
        (doseq [ref max-styled]
          (expect (= 44 (count (:styles ref)))))))

    (it "style keys are kebab-case and tree includes inline style braces"
      (nav! "/test-page")
      (let [r      (cmd "snapshot" {"styles" true "styles_detail" "base"})
            styled (first (filter :styles (vals (:refs r))))]
        (expect (some? styled))
        (doseq [k (keys (:styles styled))]
          (expect (re-matches #"[a-z][a-z0-9-]*" k)))
        (expect (str/includes? (:snapshot r) "{"))
        (expect (str/includes? (:snapshot r) "}"))))

    (it "snapshot without styles request has no styles in refs"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (every? (comp nil? :styles) (vals (:refs r))))))))

;; Regression, issue #96: Styled snapshots did not show scroll metrics.
(defdescribe snapshot-scroll-metrics-integration-test
  "Integration tests for scroll metrics in snapshot -S output (issue #96)"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "scroll metrics in styled snapshot"

    (it "includes scroll metrics in refs for overflow:auto elements"
      (nav! "/scrollable-page")
      (let [r     (cmd "snapshot" {"styles" true})
            refs  (vals (:refs r))
            styled-with-scroll (filter #(get-in % [:styles "scroll-height"]) refs)]
        (expect (pos? (count styled-with-scroll)))
        (doseq [ref styled-with-scroll]
          (let [sh (parse-long (str/replace (get-in ref [:styles "scroll-height"]) "px" ""))
                ch (parse-long (str/replace (get-in ref [:styles "client-height"]) "px" ""))]
            (expect (pos? sh))
            (expect (pos? ch))
            (expect (> sh ch))))))

    (it "does not include scroll metrics for non-overflowing elements"
      (nav! "/scrollable-page")
      (let [r    (cmd "snapshot" {"styles" true})
            refs (vals (:refs r))
            all-scroll (filter #(get-in % [:styles "scroll-height"]) refs)
            all-styled (filter :styles refs)]
        (expect (< (count all-scroll) (count all-styled)))))

    (it "includes scroll metrics in snapshot tree text"
      (nav! "/scrollable-page")
      (let [r (cmd "snapshot" {"styles" true})]
        (expect (str/includes? (:snapshot r) "scroll-height:"))
        (expect (str/includes? (:snapshot r) "client-height:"))))

    (it "does not include scroll metrics without -S flag"
      (nav! "/scrollable-page")
      (let [r (cmd "snapshot" {})]
        (expect (not (str/includes? (:snapshot r) "scroll-height:")))
        (expect (every? (comp nil? :styles) (vals (:refs r))))))

    (it "scroll metrics work with minimal style tier"
      (nav! "/scrollable-page")
      (let [r     (cmd "snapshot" {"styles" true "styles_detail" "minimal"})
            refs  (vals (:refs r))
            with-scroll (filter #(get-in % [:styles "scroll-height"]) refs)]
        (expect (pos? (count with-scroll)))))))

(defdescribe device-tracking-integration-test
  "Integration tests for device tracking in snapshot responses"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "device metadata"

    (it "snapshot without set_device has nil or absent device"
      (nav! "/test-page")
      (let [r (cmd "snapshot" {})]
        (expect (nil? (:device r)))))

    (it "snapshot includes device after set_device"
      (nav! "/test-page")
      (let [browser-name (.name (.browserType core/*testing-browser*))
            state-a (deref #'daemon/!state)]
        (swap! state-a assoc-in [:launch-flags "browser"] browser-name)
        (cmd "set_device" {"device" "iPhone 14"})
        (let [r (cmd "snapshot" {})]
          (expect (= "iPhone 14" (:device r)))
          (expect (str/includes? (:snapshot r) "device: iPhone 14")))))))

(defn- pcmd
  "Calls process-command (which tracks actions). Returns parsed response data."
  [action params]
  (let [cmd-json (json/write-json-str (assoc params "action" action))
        resp-str (#'daemon/process-command cmd-json)
        resp     (json/read-json resp-str)]
    (if (get resp "success")
      (get resp "data")
      (throw (ex-info (str "Command failed: " (get resp "error")) resp)))))

;; =============================================================================
;; Action Log Integration Tests
;; =============================================================================

(defdescribe action-log-integration-test
  "Integration tests for action log tracking and SRT export"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "action tracking"

    (it "tracks navigate actions with URL and title"
      ;; Use pcmd to go through process-command (which triggers tracking)
      (pcmd "navigate" {"url" (str *test-server-url* "/test-page")})
      (let [r (cmd "action_log" {})]
        (expect (= 1 (:count r)))
        (expect (= 1 (count (:entries r))))
        (let [entry (first (:entries r))]
          (expect (= "navigate" (:action entry)))
          (expect (some? (:timestamp entry)))
          (expect (some? (:time entry)))
          (expect (some? (:url entry)))
          (expect (string? (:url entry))))))

    (it "tracks click actions without snapshot"
      (pcmd "navigate" {"url" (str *test-server-url* "/test-page")})
      ;; Clear the navigate entry
      (cmd "action_log_clear" {})
      (pcmd "click" {"selector" "a"})
      (let [r (cmd "action_log" {})]
        (expect (= 1 (:count r)))
        (let [entry (first (:entries r))]
          (expect (= "click" (:action entry)))
          (expect (some? (:url entry)))
          ;; Click result no longer includes snapshot
          (expect (nil? (:snapshot entry))))))

    (it "does not track read-only commands"
      (pcmd "navigate" {"url" (str *test-server-url* "/test-page")})
      (cmd "action_log_clear" {})
      ;; snapshot and url are read-only — should NOT be tracked
      (pcmd "snapshot" {})
      (pcmd "url" {})
      (let [r (cmd "action_log" {})]
        (expect (= 0 (:count r))))))

  (describe "action_log_srt export"

    (it "returns valid SRT format"
      (pcmd "navigate" {"url" (str *test-server-url* "/test-page")})
      ;; Do a couple actions
      (pcmd "click" {"selector" "a"})
      (let [r (cmd "action_log_srt" {})]
        (expect (string? (:srt r)))
        ;; Should have cue numbers
        (expect (str/includes? (:srt r) "1\n"))
        ;; Should have time markers with correct format
        (expect (re-find #"\d{2}:\d{2}:\d{2},\d{3} --> " (:srt r)))
        ;; Should include navigate and click descriptions
        (expect (str/includes? (:srt r) "navigate")))))

  (describe "action_log_clear"

    (it "clears all entries"
      (pcmd "navigate" {"url" (str *test-server-url* "/test-page")})
      (let [before (cmd "action_log" {})]
        (expect (pos? (:count before))))
      (cmd "action_log_clear" {})
      (let [after (cmd "action_log" {})]
        (expect (= 0 (:count after)))
        (expect (empty? (:entries after)))))))

;; =============================================================================
;; sci_eval stdout + result pipeline (issue #106)
;; =============================================================================
;;
;; These tests pin the daemon's "sci_eval" handler contract for eval-sci:
;;   1. `(println ...)` and friends write to :stdout in the response.
;;   2. Expression return values land in :result as a pr-str string.
;;   3. Return values NEVER become opaque fn pr-strs like
;;      "#object[clojure.core$_ ...]" — if the daemon starts leaking the
;;      SCI context fn / namespace object instead of the user's value,
;;      these tests catch it.
;; =============================================================================

(defn- lf
  "Normalize Windows CRLF → LF so line-ending-sensitive assertions
   work the same on every platform."
  [^String s]
  (when s (str/replace s "\r\n" "\n")))

;; Regression, issue #106: SCI could show an opaque function instead of the result.
(defdescribe sci-eval-stdout-and-result-test
  "Pins the sci_eval response contract — stdout capture + result pr-str."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "println is captured to :stdout"

    (it "single println call lands in :stdout"
      (let [r (cmd "sci_eval" {"code" "(println \"hello world\")"})]
        (expect (= "hello world\n" (lf (:stdout r))))
        (expect (= "nil" (:result r)))))

    (it "multiple println calls concatenate in order"
      (let [r (cmd "sci_eval" {"code" "(println \"line 1\") (println \"line 2\")"})]
        (expect (= "line 1\nline 2\n" (lf (:stdout r))))
        (expect (= "nil" (:result r)))))

    (it "prn preserves Clojure reader syntax in :stdout"
      (let [r (cmd "sci_eval" {"code" "(prn {:a 1 :b [2 3]})"})]
        (expect (str/includes? (:stdout r) ":a 1"))
        (expect (str/includes? (:stdout r) ":b [2 3]")))))

  (describe ":result carries the expression value as pr-str"

    (it "integer result"
      (let [r (cmd "sci_eval" {"code" "(+ 1 2)"})]
        (expect (= "3" (:result r)))
        (expect (nil? (:stdout r)))))

    (it "string result"
      (let [r (cmd "sci_eval" {"code" "\"hello\""})]
        (expect (= "\"hello\"" (:result r)))))

    (it "map result"
      (let [r (cmd "sci_eval" {"code" "{:a 1 :b 2}"})]
        (expect (or (= "{:a 1, :b 2}" (:result r))
                  (= "{:a 1 :b 2}" (:result r))))))

    (it "nil result"
      (let [r (cmd "sci_eval" {"code" "nil"})]
        (expect (= "nil" (:result r)))))

    (it "result is NEVER an opaque fn pr-str (issue #106 regression guard)"
      (let [r (cmd "sci_eval" {"code" "(+ 1 2)"})]
        (expect (not (str/includes? (str (:result r)) "#object")))
        (expect (not (str/includes? (str (:result r)) "clojure.core$_"))))))

  (describe "println and return value coexist"

    (it "println writes to :stdout AND return value lands in :result"
      (let [r (cmd "sci_eval" {"code" "(do (println \"side-effect\") (+ 10 20))"})]
        (expect (= "side-effect\n" (lf (:stdout r))))
        (expect (= "30" (:result r)))))

    (it "the pr-str of the last form is :result, not the println nil"
      (let [r (cmd "sci_eval" {"code" "(println \"log\") \"final-value\""})]
        (expect (= "log\n" (lf (:stdout r))))
        (expect (= "\"final-value\"" (:result r))))))

  (describe "page-accessing scripts (issue #106 reproduction path)"

    (it "returning (.url page) gives the URL string, not an opaque fn"
      (nav! "/test-page")
      (let [r (cmd "sci_eval" {"code" "(.url (spel/page))"})]
        (expect (str/includes? (:result r) "/test-page"))
        (expect (not (str/includes? (:result r) "#object")))))

    (it "printing then returning the URL still shows both"
      (nav! "/test-page")
      (let [r (cmd "sci_eval"
                {"code" "(let [u (.url (spel/page))]
                           (println \"URL:\" u)
                           u)"})]
        (expect (str/includes? (:stdout r) "URL: "))
        (expect (str/includes? (:stdout r) "/test-page"))
        (expect (str/includes? (:result r) "/test-page"))
        (expect (not (str/includes? (:result r) "#object")))))))

;; =============================================================================
;; Daemon shutdown — the re-entrancy guard that ended the zombie daemon
;; =============================================================================

(defdescribe daemon-shutdown-guard-test
  "`stop-daemon!` ends in System/exit, which runs the JVM shutdown hook, which
   called `stop-daemon!` again — and System/exit inside a hook blocks forever
   while the exiting thread joins that hook. The resulting three-way deadlock
   (main ↔ hook ↔ idle timer) left a zombie daemon still holding its browser,
   with its socket and PID files already deleted, so every later command hit a
   dead socket and looked like 'the daemon is dying'."

  (describe "human-duration — the span a user reads in the reason line"
    (it "renders minutes, seconds and milliseconds"
      (let [human #'daemon/human-duration]
        (expect (= "5 min" (human 300000)))
        (expect (= "1 min" (human 60000)))
        (expect (= "30s" (human 30000)))
        (expect (= "1s" (human 1000)))
        (expect (= "500ms" (human 500))))))

  (describe "re-entrant stop"
    (it "is a no-op while a stop is already in flight"
      (let [!stopping @#'daemon/!stopping]
        (expect (false? @!stopping))
        (reset! !stopping true)
        (try
          (expect (nil? (daemon/stop-daemon! "re-entrant call from the shutdown hook")))
          ;; Nothing was torn down — the daemon still answers commands.
          (let [info (cmd "session_info" {})]
            (expect (map? info))
            (expect (contains? info :provider)))
          (finally (reset! !stopping false)))))))

;; =============================================================================
;; Daemon lifecycle — the process must actually EXIT, not merely say it stopped
;; =============================================================================

(defn- pid-alive?
  "True while the OS process `pid` is still running."
  [^String pid]
  (if-let [^java.lang.ProcessHandle ph (.orElse (java.lang.ProcessHandle/of (Long/parseLong pid)) nil)]
    (.isAlive ph)
    false))

(defn- wait-for-exit
  "Waits up to `timeout-ms` for `pid` to leave the process table."
  [^String pid ^long timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (not (pid-alive? pid))                 true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 200) (recur))))))

(defn- kill-forcibly!
  "Last-resort reaper so a regression cannot leave a wedged daemon behind."
  [^String pid]
  (when-let [^java.lang.ProcessHandle ph (.orElse (java.lang.ProcessHandle/of (Long/parseLong pid)) nil)]
    (.destroyForcibly ph)))

(defdescribe daemon-exits-on-close-test
  "A real daemon subprocess must be GONE after `close`.

   Regression test for the zombie daemon. `stop-daemon!` ended in System/exit,
   System/exit ran the JVM shutdown hook, and the hook called `stop-daemon!`
   again — System/exit from inside a hook blocks forever while the exiting
   thread joins that hook. The daemon logged `daemon stopping`, deleted its
   socket and PID file, answered the client, and then lived on forever holding
   its browser; even two SIGTERMs could not kill it. Every later command found
   a dead socket, so the CLI silently started ANOTHER daemon and the page,
   cookies and refs the script was using vanished.

   Asserting the close RESPONSE is what let this ship: the response was always
   correct. Only the process table proves the daemon is gone."

  (it "close makes the process exit and leaves no socket or PID behind"
    (let [session (str "lifecycle-" (System/nanoTime))
          _       (cli/ensure-daemon! session {:headless true})
          pid     (#'cli/read-pid session)]
      (try
        (expect (some? pid))
        (expect (pid-alive? pid))
        (let [resp (cli/send-command! session {:action "close"} 10000)]
          (expect (true? (:success resp))))
        ;; The whole bug in one assertion.
        (expect (wait-for-exit pid 30000))
        (expect (not (.exists (io/file (str (daemon/socket-path session))))))
        (expect (not (.exists (io/file (str (daemon/pid-file-path session))))))
        ;; And it said why, exactly once.
        (let [stops (filter #(str/includes? % "daemon stopping")
                      (log/read-lines session {:lines 200}))]
          (expect (= 1 (count stops)))
          (expect (str/includes? (first stops) "reason=client requested close")))
        (finally
          (when (and pid (pid-alive? pid)) (kill-forcibly! pid))
          (io/delete-file (io/file (str (log/log-file-path session))) true))))))

;; =============================================================================
;; Health, the command ledger, and cancel — through the real command path
;; =============================================================================

(defn- wire
  "Sends a command the way a client does — through `process-command`, so the
   ledger, timing and JSON envelope are all exercised. Returns the parsed map."
  [m]
  (json/read-json (#'daemon/process-command (json/write-json-str m)) :key-fn keyword))

(defdescribe daemon-health-ledger-test
  "A daemon busy inside a long browser call used to look exactly like a dead
   one: nothing to ask, nothing to cancel. `health` reads a ledger of
   in-flight commands and touches no Playwright object, so it answers while the
   browser is stuck; `cancel` interrupts the work it names."

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "health"
    (it "answers ok for an idle daemon and never lists itself as work"
      (let [{:keys [success data]} (wire {:action "health"})]
        (expect (true? success))
        (expect (= "ok" (:status data)))
        (expect (empty? (:in_flight data)))
        (expect (pos? (:pid data)))
        (expect (string? (:uptime data)))))

    (it "reports the browser it is holding, without calling into it"
      (let [b (:browser (:data (wire {:action "health"})))]
        (expect (true? (:launched b)))
        (expect (true? (:connected b)))
        (expect (true? (:page_open b)))))

    (it "counts commands as they complete"
      (let [before (:commands_total (:data (wire {:action "health"})))]
        (wire {:action "url"})
        (expect (> (:commands_total (:data (wire {:action "health"}))) before)))))

  (describe "cancel"
    (it "has nothing to cancel on an idle daemon"
      (let [d (:data (wire {:action "cancel" :id "all"}))]
        (expect (= 0 (:count d)))
        (expect (empty? (:cancelled d)))))

    (it "names a long-running command in health and then interrupts it"
      (nav! "/test-page")
      (let [slow (future (wire {:action "evaluate"
                                :script "() => new Promise(r => setTimeout(r, 30000))"}))]
        ;; Wait for the ledger to see it — the whole point is that this is
        ;; visible WHILE the browser call is still running.
        (loop [n 0]
          (when (and (< n 100) (empty? (:in_flight (:data (wire {:action "health"})))))
            (Thread/sleep 100)
            (recur (inc n))))
        ;; A hair later, so the age it reports is a real one rather than the
        ;; sub-millisecond gap between ledger entry and this read.
        (Thread/sleep 200)
        (let [busy (:data (wire {:action "health"}))]
          (expect (= "busy" (:status busy)))
          (expect (= "evaluate" (:action (first (:in_flight busy)))))
          (expect (pos? (:busiest_ms busy)))
          (expect (string? (:running (first (:in_flight busy))))))
        (let [c (:data (wire {:action "cancel" :id "all"}))]
          (expect (= 1 (:count c)))
          (expect (= "evaluate" (:action (first (:cancelled c))))))
        ;; It really ends instead of running out its action timeout, and the client
        ;; is told WHY: the browser's own tear-down wording ("Failed to read
        ;; message") pointed a caret at the user's snippet, as if it were a bug
        ;; in that snippet rather than a cancellation they asked for.
        (let [answer (deref slow 15000 ::timeout)]
          (expect (not= ::timeout answer))
          (expect (false? (:success answer)))
          (expect (= "cancelled" (:error_code answer)))
          (expect (str/includes? (:error answer) "was cancelled")))
        (expect (empty? (:in_flight (:data (wire {:action "health"})))))
        (expect (true? (:success (wire {:action "url"}))))))))

(defdescribe browser-loss-recovery-test
  "Playwright flips `isConnected` only after its driver notices the disconnect,
   so the failed call is the first reliable signal that the user closed the
   browser. Recognising those wordings is what turns a permanently broken
   session into one relaunch."

  (it "recognises every wording that means the browser went away"
    (let [gone? #'daemon/browser-gone-message?]
      (expect (gone? "Target page, context or browser has been closed"))
      (expect (gone? "com.microsoft.playwright.PlaywrightException: Target closed"))
      (expect (gone? "Browser has been closed"))
      (expect (gone? "Connection closed while reading from the driver"))
      (expect (gone? "Failed to read message from driver, pipe closed."))))

  (it "leaves ordinary failures alone — they must not relaunch a browser"
    (let [gone? #'daemon/browser-gone-message?]
      (expect (not (gone? nil)))
      (expect (not (gone? "Timeout 30000ms exceeded waiting for selector '#missing'")))
      (expect (not (gone? "strict mode violation: locator resolved to 2 elements")))))

  (it "never re-runs lifecycle or diagnostic actions after a browser loss"
    (let [no-retry @#'daemon/no-recovery-actions]
      (expect (contains? no-retry "close"))
      (expect (contains? no-retry "health"))
      (expect (contains? no-retry "cancel"))
      (expect (not (contains? no-retry "navigate")))
      (expect (not (contains? no-retry "click"))))))

(defdescribe session-discovery-test
  "`discover-session-files` is the single source of truth behind `session list`,
   every `--all-sessions` sweep, and stale-daemon reaping. It scans the tmpdir
   for `spel-*.sock` — and a Unix domain socket is NOT a regular file, so a
   `.isFile` guard hid every live session: `session list` answered \"No active
   sessions\" while a daemon was serving commands."
  (it "sees a real Unix domain socket, not only regular files"
    (let [nm   (str "disc-" (System/currentTimeMillis))
          path (java.nio.file.Path/of (System/getProperty "java.io.tmpdir")
                 (into-array String [(str "spel-" nm ".sock")]))
          chan (java.nio.channels.ServerSocketChannel/open
                 java.net.StandardProtocolFamily/UNIX)]
      (try
        (.bind chan (java.net.UnixDomainSocketAddress/of path))
        (let [found (->> (daemon/discover-session-files)
                      (filter #(= nm (:name %)))
                      first)]
          (expect (some? found))
          (expect (= (str path) (:socket found)))
          ;; No PID file behind it, so it is a ghost — discovered, not "alive".
          (expect (false? (:alive? found))))
        (finally
          (.close chan)
          (java.nio.file.Files/deleteIfExists path)))))

  ;; Regression, issue #146: a long session name has a hashed socket file that
  ;; does not contain the name, so a scan of socket names alone lost it.
  (it "names a session whose socket path is hashed"
    (let [nm   (str "disc-" (System/currentTimeMillis) "-" (apply str (repeat 100 "x")))
          path (daemon/socket-path nm)
          pid  (daemon/pid-file-path nm)
          chan (java.nio.channels.ServerSocketChannel/open
                 java.net.StandardProtocolFamily/UNIX)]
      (try
        (.bind chan (java.net.UnixDomainSocketAddress/of path))
        ;; A PID that names no live process.
        (spit (str pid) "2147483646")
        (let [found (filter #(= nm (:name %)) (daemon/discover-session-files))]
          (expect (= [(str path)] (map :socket found)))
          (expect (false? (:alive? (first found))))
          (expect (not-any? #(str/starts-with? (:name %) "ipc-") (daemon/discover-session-files))))
        (finally
          (.close chan)
          (java.nio.file.Files/deleteIfExists path)
          (java.nio.file.Files/deleteIfExists pid))))))

(it "serializes browser work while health and cancel stay responsive"
  (nav! "/test-page")
  (let [jobs (mapv (fn [i]
                     (future
                       (wire {:action "evaluate"
                              :script (str "() => new Promise(r => setTimeout(() => r(" i "), 5000))")})))
               (range 8))]
    (loop [n 0]
      (when (and (< n 100)
              (< (count (:in_flight (:data (wire {:action "health"})))) 8))
        (Thread/sleep 25)
        (recur (inc n))))
    (let [in-flight (:in_flight (:data (wire {:action "health"})))
          phases    (frequencies (map :phase in-flight))]
      (expect (= 8 (count in-flight)))
      (expect (= 1 (get phases "running")))
      (expect (= 7 (get phases "queued"))))
    (let [started (System/nanoTime)
          cancel  (:data (wire {:action "cancel" :id "all"}))
          answers (mapv #(deref % 3000 ::timeout) jobs)
          elapsed (quot (- (System/nanoTime) started) 1000000)]
      (expect (= 8 (:count cancel)))
      (expect (< elapsed 3000))
      (expect (every? #(= "cancelled" (:error_code %)) answers)))
    (expect (= "ok" (:status (:data (wire {:action "health"})))))
    (expect (true? (:success (wire {:action "url"}))))))

;; =============================================================================
;; sci_eval — JSON projection for --json clients
;; =============================================================================

;; Regression, user report: `spel --json eval-sci` answered EDN, because
;; sci_eval had nothing but the `pr-str` of the value to answer with.
(defdescribe sci-eval-json-projection-test
  "sci_eval answers JSON-encodable data when the client asks for result_format json"

  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (describe "result_format json"
    (it "answers the evaluated value as data beside the EDN result"
      (let [r (cmd "sci_eval" {"code" "{:a 1 :b [1 2] :c \"x\"}" "result_format" "json"})]
        (expect (= {"a" 1 "b" [1 2] "c" "x"} (:result-data r)))
        (expect (= "{:a 1, :b [1 2], :c \"x\"}" (:result r)))))

    (it "projects what the page hands back through Playwright"
      (let [r (cmd "sci_eval" {"code" "(spel/eval-js \"({a: 1, b: [1, 2]})\")"
                               "result_format" "json"})]
        (expect (= {"a" 1 "b" [1 2]} (:result-data r)))))

    (it "answers a value with no JSON shape as its printed form"
      (let [r (cmd "sci_eval" {"code" "#\"ab\"" "result_format" "json"})]
        (expect (= "#\"ab\"" (:result-data r)))))

    (it "leaves the projection out when the client did not ask for it"
      (let [r (cmd "sci_eval" {"code" "{:a 1}"})]
        (expect (not (contains? r :result-data)))
        (expect (= "{:a 1}" (:result r)))))

    ;; `wire` keywordizes every key on the way back, which would hide the one
    ;; thing this proves: the projection reaches the client as JSON object keys.
    (it "survives the JSON envelope the client actually reads"
      (let [raw    (#'daemon/process-command
                    (json/write-json-str {"action"        "sci_eval"
                                          "code"          "{:a 1 :b [1 2]}"
                                          "result_format" "json"}))
            parsed (json/read-json raw)
            rd     (get-in parsed ["data" "result-data"])]
        (expect (true? (get parsed "success")))
        (expect (= 1 (get rd "a")))
        (expect (= [1 2] (vec (get rd "b"))))
        (expect (= "{:a 1, :b [1 2]}" (get-in parsed ["data" "result"])))))))

;; Regression, issue #209: a handoff opened duplicate tabs.
(defdescribe sign-in-handoff-test
  "Resume the same document after a person signs in."
  (around [f] (core/with-testing-browser ((:around with-test-server) (fn [] ((:around with-daemon-state) f)))))

  (it "selects the remembered stable ID after an earlier tab closes, not the other same-host tab"
    (nav! "/test-page")
    (let [state (deref #'daemon/!state)
          earlier (:page @state)
          pricing {"url" (str *test-server-url* "/second-page")}
          other (:tab (cmd "tab_new" pricing))
          target (:tab (cmd "tab_new" pricing))
          ^Page signed-in (:page @state)
          run (fn [argv] (:data (wire (:command (cli/parse-args argv)))))]
      ;; This button exists only in the signed-in document. Any navigation loses it.
      (.evaluate signed-in "document.body.innerHTML = '<button>Manage subscription</button>'")
      (core/close-page! earlier)
      (cmd "tab_switch" {"tab" other})
      (let [tabs (:tabs (run ["tab" "list"]))]
        (expect (= [other target] (mapv :tab tabs)))
        (expect (:active (first tabs))))
      (expect (= target (:tab (run ["tab" target]))))
      (expect (str/includes? (:snapshot (run ["snapshot" "-i" "-c"])) "Manage subscription"))
      (expect (identical? signed-in (:page @state)))
      (expect (= 2 (count (.pages ^BrowserContext (:context @state))))))))
