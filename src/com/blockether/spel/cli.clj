(ns com.blockether.spel.cli
  "CLI client for the spel daemon.

   Parses command-line arguments into JSON commands, sends them to the
   daemon over a Unix domain socket, and pretty-prints the results.

   If the daemon isn't running, it auto-starts one in the background.

   Usage:
     spel open https://example.org
     spel snapshot
     spel click @ref
     spel fill @ref \"search text\"
     spel screenshot shot.png
     spel close"
  (:require
   [charred.api :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [com.blockether.spel.config :as spel-config]
   [com.blockether.spel.daemon :as daemon]
   [com.blockether.spel.driver :as driver]
   [com.blockether.spel.logging :as log]
   [com.blockether.spel.platform :as platform]
   [com.blockether.spel.security :as security])
  (:import
   [java.io BufferedReader InputStreamReader OutputStreamWriter]
   [java.lang ProcessBuilder$Redirect]
   [java.net StandardProtocolFamily UnixDomainSocketAddress]
   [java.nio.channels Channels SocketChannel]
   [java.nio.file Files Path]))

(defn- resolve-path
  "Resolves a file path to absolute if relative.
   When the CLI sends paths to the daemon, relative paths must be resolved
   against the caller's CWD — the daemon's CWD may differ."
  ^String [^String path]
  (when path
    (let [p (Path/of path (into-array String []))]
      (if (.isAbsolute p)
        path
        (str (.toAbsolutePath p))))))

(defn- looks-like-url?
  "Returns true if the string looks like a URL (has a scheme, contains a dot,
   or contains a slash). Used to disambiguate URLs from stray flag values."
  [s]
  (or (str/starts-with? s "http://")
    (str/starts-with? s "https://")
    (str/starts-with? s "file://")
    (str/starts-with? s "data:")
    (str/starts-with? s "about:")
    (str/starts-with? s "chrome:")
    (str/starts-with? s "javascript:")
    (str/starts-with? s "blob:")
    (str/includes? s ".")
    (str/includes? s "/")
    (str/starts-with? s "localhost")))

(defn- navigation-url
  "Preserves supported URLs, resolves existing files, and defaults to HTTPS.

   The scheme check comes before any path check. On Windows `Path/of` throws
   for `:` outside a drive prefix and for `?`, so `https://example.com` and
   `example.com/?a=1` failed before navigation (issue #143). A string that is
   not a valid path is not a file, so it is a URL."
  [raw-url]
  (when raw-url
    (if (or (str/starts-with? raw-url "http://")
          (str/starts-with? raw-url "https://")
          (str/starts-with? raw-url "file://")
          (str/starts-with? raw-url "data:")
          (str/starts-with? raw-url "about:")
          (str/starts-with? raw-url "chrome:")
          (str/starts-with? raw-url "javascript:")
          (str/starts-with? raw-url "blob:"))
      raw-url
      (let [local-path (try
                         (Path/of raw-url (into-array String []))
                         (catch java.nio.file.InvalidPathException _ nil))]
        (if (and local-path (.isFile (.toFile ^Path local-path)))
          (str (.toUri (.normalize (.toAbsolutePath ^Path local-path))))
          (str "https://" raw-url))))))

;; =============================================================================
;; Per-Command Help
;; =============================================================================

(def command-help
  "Help text for each CLI command. Keys are primary command names."
  {"open"
   (str/join \newline
     ["open - Navigate to a URL"
      ""
      "Aliases: open, goto, navigate"
      ""
      "Usage:"
      "  spel open <url>"
      "  spel open <url> [flags]"
      "  spel open [flags] <url>"
      ""
      "The URL can appear at any position — before or after flags."
      ""
      "Examples:"
      "  spel open https://example.org"
      "  spel open example.org"
      "  spel open file:///tmp/page.html"
      "  spel open https://example.org --interactive"
      "  spel open --viewport 1200x800 https://example.org"
      "  spel open https://example.org --screenshot page.png"
      "  spel open https://example.org --screenshot"
      "  spel open https://example.org --viewport 1200x800"
      "  spel open http://localhost:6006 --load-timeout 60000"
      ""
      "Flags:"
      "  --interactive          Show browser window (headed mode, alias for --headed)"
      "  --screenshot [path]    Take screenshot after navigation; saves to <path> or"
      "                         a timestamped file in the system temp dir if omitted"
      "  --viewport <WxH>       Set viewport size before navigation (e.g. 1200x800)"
      "  --load-timeout <ms>    Wait at most <ms> for this page to load (1-900000)."
      "                         The session --timeout stays for later commands."])

   "device"
   (str/join \newline
     ["device - List Playwright device emulation presets"
      ""
      "Usage:"
      "  spel device list"
      ""
      "iOS Simulator discovery is available through SCI:"
      "  (spel/ios-devices)"])

   "back"
   (str/join \newline
     ["back - Go back in browser history"
      ""
      "Usage:"
      "  spel back"
      ""
      "Examples:"
      "  spel back"])

   "forward"
   (str/join \newline
     ["forward - Go forward in browser history"
      ""
      "Usage:"
      "  spel forward"
      ""
      "Examples:"
      "  spel forward"])

   "reload"
   (str/join \newline
     ["reload - Reload the current page"
      ""
      "Usage:"
      "  spel reload"
      ""
      "Examples:"
      "  spel reload"])

   "snapshot"
   (str/join \newline
     ["snapshot - Capture accessibility tree with numbered refs"
      ""
      "Usage:"
      "  spel snapshot [flags]"
      ""
      "Examples:"
      "  spel snapshot"
      "  spel snapshot -i"
      "  spel snapshot -i -c"
      "  spel snapshot -i -c -d 3"
      "  spel snapshot -s \"#main\""
      "  spel snapshot -a"
      "  spel snapshot -i -C"
      "  spel snapshot -F"
      ""
      "Flags:"
      "  -i, --interactive    Interactive elements only"
      "  -c, --compact        Compact output format"
      "  -C, --cursor         Include cursor/pointer elements"
      "  -F, --flat           Flat output (no nesting, all elements at same level)"
      "  -d, --depth N        Limit tree depth to N levels"
      "  -s, --selector SEL   Scope snapshot to a CSS selector or an @ref (alias: --scope)"
      "  -a, --all            Include all iframes in snapshot"
      "  -S, --styles         Include computed CSS styles per element"
      "      --minimal        Styles: 16 core properties (with -S)"
      "      --max            Styles: 44 properties (with -S, default: 31)"
      "      --max-nodes N    Element budget for one capture (default: 25000)"
      ""
      "A capture stops at 25000 elements or 10s, whichever comes first, and says so"
      "on its last line. Scope it with -s to read a big page in full detail."
      ""
      "On iOS NATIVE_APP, returns a compact XCTest semantic tree with @refs."
      "CSS scope and style flags apply only to DOM/webview snapshots."])

   "click"
   (str/join \newline
     ["click - Click an element"
      ""
      "Usage:"
      "  spel click <selector-or-ref>"
      "  spel click <x> <y>                 # iOS screen coordinates"
      ""
      "Examples:"
      "  spel click @ref"
      "  spel click \"#submit-btn\""
      "  spel click 'accessibility-id=Log in'"
      "  spel click 100 200"
      ""
      "iOS native selectors also support id=, role=, xpath=, class-chain=,"
      "and predicate=. Native snapshot @refs work with click directly."])

   "dblclick"
   (str/join \newline
     ["dblclick - Double-click an element"
      ""
      "Usage:"
      "  spel dblclick <selector>"
      ""
      "Examples:"
      "  spel dblclick @ref"
      "  spel dblclick \".editable-cell\""])

   "fill"
   (str/join \newline
     ["fill - Clear and fill an input element"
      ""
      "Usage:"
      "  spel fill <selector> <text>"
      ""
      "Examples:"
      "  spel fill @ref \"user@example.org\""
      "  spel fill \"#search\" \"search query\""])

   "type"
   (str/join \newline
     ["type - Type text without clearing the input first"
      ""
      "Usage:"
      "  spel type <selector> <text>"
      ""
      "Examples:"
      "  spel type @ref \"additional text\""
      "  spel type \"#editor\" \"appended content\""])

   "clear"
   (str/join \newline
     ["clear - Clear an input element"
      ""
      "Usage:"
      "  spel clear <selector>"
      ""
      "Examples:"
      "  spel clear @ref"
      "  spel clear \"#search\""])

   "press"
   (str/join \newline
     ["press - Press a keyboard key"
      ""
      "Aliases: press, key"
      ""
      "Usage:"
      "  spel press <key>"
      "  spel press <selector> <key>"
      ""
      "Examples:"
      "  spel press Enter"
      "  spel press Tab"
      "  spel press Control+a"
      "  spel press @ref Enter"
      "  spel key Escape"])

   "keydown"
   (str/join \newline
     ["keydown - Hold a key down"
      ""
      "Usage:"
      "  spel keydown <key>"
      ""
      "Examples:"
      "  spel keydown Shift"
      "  spel keydown Control"])

   "keyup"
   (str/join \newline
     ["keyup - Release a held key"
      ""
      "Usage:"
      "  spel keyup <key>"
      ""
      "Examples:"
      "  spel keyup Shift"
      "  spel keyup Control"])

   "hover"
   (str/join \newline
     ["hover - Hover over an element"
      ""
      "Usage:"
      "  spel hover <selector>"
      ""
      "Examples:"
      "  spel hover @ref"
      "  spel hover \".dropdown-trigger\""])

   "mouse"
   (str/join \newline
     ["mouse - Low-level mouse control"
      ""
      "Usage:"
      "  spel mouse <subcommand> [args]"
      ""
      "Subcommands:"
      "  move <x> <y>      Move mouse to coordinates"
      "  down [button]      Press mouse button (default: left)"
      "  up [button]        Release mouse button (default: left)"
      "  wheel <deltaY>     Scroll mouse wheel"
      ""
      "Examples:"
      "  spel mouse move 100 200"
      "  spel mouse down"
      "  spel mouse up"
      "  spel mouse down right"
      "  spel mouse wheel 300"])

   "check"
   (str/join \newline
     ["check - Check a checkbox or radio button"
      ""
      "Usage:"
      "  spel check <selector>"
      ""
      "Examples:"
      "  spel check @ref"
      "  spel check \"#agree-terms\""])

   "uncheck"
   (str/join \newline
     ["uncheck - Uncheck a checkbox"
      ""
      "Usage:"
      "  spel uncheck <selector>"
      ""
      "Examples:"
      "  spel uncheck @ref"
      "  spel uncheck \"#newsletter\""])

   "select"
   (str/join \newline
     ["select - Select a dropdown option"
      ""
      "Usage:"
      "  spel select <selector> <value> [value...]"
      ""
      "Examples:"
      "  spel select @ref \"option1\""
      "  spel select \"#country\" \"US\""
      "  spel select @ref \"opt1\" \"opt2\""])

   "focus"
   (str/join \newline
     ["focus - Focus an element"
      ""
      "Usage:"
      "  spel focus <selector>"
      ""
      "Examples:"
      "  spel focus @ref"
      "  spel focus \"#email-input\""])

   "scroll"
   (str/join \newline
     ["scroll - Scroll the page or an element"
      ""
      "Usage:"
      "  spel scroll [direction] [amount] [selector]"
      "  spel scroll [direction] [amount] --in <selector>"
      ""
      "Arguments:"
      "  direction    up, down, left, or right (default: down)"
      "  amount       Pixels to scroll (default: 500)"
      "  selector     Element ref (@ref) or CSS selector to scroll within"
      ""
      "Flags:"
      "  -S, --smooth    Smooth animated scroll (default: instant jump)"
      "  --in <sel>      Element to scroll within (alternative to positional selector)"
      ""
      "Examples:"
      "  spel scroll                          Scroll page down 500px (instant)"
      "  spel scroll down 1000               Scroll page down 1000px"
      "  spel scroll up 500 --smooth          Smooth scroll page up 500px"
      "  spel scroll down 300 @ref           Scroll within element by ref"
      "  spel scroll down 500 --in #sidebar   Scroll within #sidebar element"
      "  spel scroll -S down 800              Smooth scroll shorthand"
      ""
      "On iOS, scroll performs a native touch gesture while preserving"
      "content direction: 'scroll down' swipes upward on the screen."])

   "scrollintoview"
   (str/join \newline
     ["scrollintoview - Scroll an element into view"
      ""
      "Aliases: scrollintoview, scrollinto"
      ""
      "Usage:"
      "  spel scrollintoview <selector>"
      ""
      "Examples:"
      "  spel scrollintoview @ref"
      "  spel scrollinto \"#footer\""])

   "drag"
   (str/join \newline
     ["drag - Drag an element to another element"
      ""
      "Usage:"
      "  spel drag <source> <target> [flags]"
      ""
      "Flags:"
      "  --steps N          Intermediate mousemove events (default 1)."
      "                     Higher values produce smoother drags."
      "  --force            Bypass actionability checks."
      "  --timeout N        Maximum time in ms."
      ""
      "Examples:"
      "  spel drag @ref @ref2"
      "  spel drag \"#item\" \"#dropzone\""
      "  spel drag @ref @ref2 --steps 10"
      "  spel drag @ref @ref2 --force"])

   "drag-by"
   (str/join \newline
     ["drag-by - Drag an element by pixel offset"
      ""
      "Drags from the element's center by (dx, dy) pixels using a mouse"
      "event sequence: move -> mousedown -> mousemove(+dx,+dy) -> mouseup."
      ""
      "Usage:"
      "  spel drag-by <selector> <dx> <dy> [flags]"
      ""
      "Flags:"
      "  --steps N          Intermediate mousemove events (default 1)."
      "                     Higher values produce smoother drags."
      ""
      "Examples:"
      "  spel drag-by @ref 200 0"
      "  spel drag-by \"#card\" -100 50 --steps 10"])

   "upload"
   (str/join \newline
     ["upload - Upload files to a file input"
      ""
      "Usage:"
      "  spel upload <selector> <file> [file...]"
      ""
      "Examples:"
      "  spel upload @ref photo.jpg"
      "  spel upload \"input[type=file]\" doc.pdf image.png"])

   "download"
   (str/join \newline
     ["download - Click an element and save the triggered download"
      ""
      "Usage:"
      "  spel download <selector> <save-path>"
      ""
      "Examples:"
      "  spel download \"#export-btn\" ./report.csv"
      "  spel download @e5 ./file.zip"
      ""
      "Flags:"
      "  --timeout <ms>            Download timeout in milliseconds"])

   "batch"
   (str/join \newline
     ["batch - Execute a JSON array of sub-commands against one daemon session"
      ""
      "Usage:"
      "  echo '[[\"open\",\"URL\"],[\"snapshot\",\"-i\"],[\"click\",\"@e1\"]]' | spel batch [--json] [--bail]"
      "  spel batch [--json] [--bail] < commands.json"
      ""
      "Each inner array is one sub-command with the same syntax as a normal"
      "invocation. All sub-commands share the same session (and global flags)."
      "Paying the CLI cold-start cost once for many commands."
      ""
      "Flags:"
      "  --json    JSON output with per-command success + data + error"
      "  --bail    Stop on first failing sub-command (exit 1)"
      ""
      "Examples:"
      "  echo '[[\"open\",\"example.com\"],[\"snapshot\",\"-i\"]]' | spel batch --json"
      "  spel batch --bail < ./flow.json"])

   "screenshot"
   (str/join \newline
     ["screenshot - Take a screenshot"
      ""
      "Usage:"
      "  spel screenshot [path.png|path.jpg|path.jpeg] [flags]"
      ""
      "Examples:"
      "  spel screenshot"
      "  spel screenshot page.png"
      "  spel screenshot -f full.png"
      "  spel screenshot --crop-to-content cropped.png"
      "  spel screenshot -a                     # Annotated full-page with ref labels"
      "  spel screenshot -a --viewport shot.png # Annotated current viewport with refs"
      "  spel screenshot --annotate shot.png    # Full page, saved to path"
      ""
      "Flags:"
      "  -f, --full-page, --full    Capture full page (not just viewport)"
      "  --viewport                 With --annotate, capture only the viewport"
      "                             (cannot be combined with --full-page)"
      "  --crop-to-content          Crop screenshot to actual content height"
      "  -a, --annotate             Overlay ref labels ([ref role]) on visible"
      "                             elements before capturing (LLM-friendly)"
      "  --no-badges                (with --annotate) Hide the mark numbers"
      "  --dimensions, --dims       (with --annotate) Add WxH to each mark"
      "  --no-boxes                 (with --annotate) Hide bounding boxes"
      "  --text                     (with --annotate) Also mark text containers"
       "  -s, --scope SEL            (with --annotate) Mark only this subtree"
       "  --all                      (with --annotate) Include frames"])

   "annotate"
   (str/join \newline
     ["annotate - Inject visual annotation overlays onto the page"
      ""
      "Usage:"
      "  spel annotate [flags]"
      ""
      "Examples:"
      "  spel annotate"
      "  spel annotate --no-badges"
      "  spel annotate -s \"#main\""
      "  spel annotate --no-boxes"
      ""
      "Flags:"
      "  -f, --full                Annotate all elements (not just viewport)"
      "  --no-badges               Hide the mark numbers"
      "  --dimensions, --dims      Add WxH to each mark"
      "  --no-boxes                Hide bounding boxes"
      "  --text                    Also mark text containers (off by default)"
      "  -s, --scope SEL           Scope annotations to selector (alias: --selector)"])

   "unannotate"
   (str/join \newline
     ["unannotate - Remove annotation overlays from the page"
      ""
      "Usage:"
      "  spel unannotate"
      ""
      "Examples:"
      "  spel unannotate"])

   "survey"
   (str/join \newline
     ["survey - Scroll full page and save viewport screenshots"
      ""
      "Usage:"
      "  spel survey [flags]"
      ""
      "Examples:"
      "  spel survey"
      "  spel survey --max-frames 5"
      "  spel survey -o ./shots --overlap 120"
      "  spel survey -a"
      ""
      "Flags:"
      "  -a, --annotate            Annotate each frame before screenshot"
      "  -o, --output-dir DIR      Directory for output frames"
      "  --overlap PX              Pixel overlap between frames"
      "  --max-frames N            Maximum frames to capture"])

   "markdownify"
   (str/join \newline
     ["markdownify - Convert page or HTML input into Markdown"
      ""
      "Usage:"
      "  spel markdownify"
      "  spel markdownify --url <url>"
      "  spel markdownify --file <path>"
      "  spel markdownify --input <html>"
      ""
      "Behavior:"
      "  - No args: converts the current page in the active session"
      "  - --url: opens the URL in a temporary session, converts it, then closes that session"
      "  - --file: reads HTML from a file and converts it locally"
      "  - --input: converts a raw HTML string locally"
      ""
      "Flags:"
      "  --url URL       Load URL before converting"
      "  --file PATH     Read HTML from file"
      "  --input HTML    Convert raw HTML string"
      "  --no-title      Omit document title heading"
      "  --full          Disable readability extraction (include full page)"
      "  --help, -h      Show this help"
      ""
      "Examples:"
      "  spel markdownify"
      "  spel markdownify --url https://example.com"
      "  spel markdownify --file ./page.html"
      "  spel markdownify --input '<h1>Hello</h1><p>World</p>'"
      "  spel markdownify --url https://example.com --full --no-title"])

   "routes"
   (str/join \newline
     ["routes - Extract links from the current page"
      ""
      "Usage:"
      "  spel routes [flags]"
      ""
      "Examples:"
      "  spel routes"
      "  spel routes --internal"
      "  spel routes --visible"
      ""
      "Flags:"
      "  --internal, --internal-only  Include same-origin links only"
      "  --visible, --visible-only    Include visible links only"])

   "inspect"
   (str/join \newline
     ["inspect - Interactive snapshot with computed styles (agent view)"
      ""
      "Usage:"
      "  spel inspect [flags]"
      ""
      "Examples:"
      "  spel inspect"
      "  spel inspect --minimal"
      "  spel inspect --max -s \"#main\""
      ""
      "Flags:"
      "  -s, --scope SEL            Scope inspect snapshot to selector (alias: --selector)"
      "  --minimal                  Use minimal style detail"
      "  --max                      Use max style detail"])

   "overview"
   (str/join \newline
     ["overview - Annotated full-page screenshot"
      ""
      "Usage:"
      "  spel overview [path] [flags]"
      ""
      "Examples:"
      "  spel overview"
      "  spel overview page-overview.png"
      "  spel overview --no-badges --no-boxes"
      "  spel overview --all                   # include iframe content"
      ""
      "Flags:"
      "  -a, --all                 Include iframe content (capture-full-snapshot)"
      "  --no-badges               Hide the mark numbers"
      "  --dimensions, --dims      Add WxH to each mark"
      "  --no-boxes                Hide bounding boxes"
      "  --text                    Also mark text containers (off by default)"
      "  -s, --scope SEL           Scope overview annotations to selector (alias: --selector)"])

   "debug"
   (str/join \newline
     ["debug - Page diagnostic snapshot"
      ""
      "Usage:"
      "  spel debug [flags]"
      ""
      "Examples:"
      "  spel debug"
      "  spel debug --clear"
      "  spel debug --json"
      ""
      "Collects:"
      "  - Performance timing (DNS, TTFB, DOM complete, page load)"
      "  - Console errors and warnings"
      "  - Uncaught JS exceptions"
      "  - Failed network requests (4xx/5xx)"
      "  - Failed resource loads"
      "  - DOM statistics and dimensions"
      "  --clear                   Clear console/error buffers after reading"])
   "emulate"
   (str/join \newline
     ["emulate - Device emulation with annotated overview"
      ""
      "Usage:"
      "  spel emulate <device> [path] [flags]"
      ""
      "Examples:"
      "  spel emulate 'iPhone 14'"
      "  spel emulate 'Pixel 7' mobile-view.png"
      "  spel emulate 'iPad Pro 11' --no-badges"
      ""
      "Sets device emulation (viewport, user-agent, touch) and takes an"
      "annotated full-page overview screenshot in one command."
      ""
      "Flags:"
      "  -a, --all                 Include iframe content"
      "  --no-badges               Hide the mark numbers"
      "  --dimensions, --dims      Add WxH to each mark"
      "  --no-boxes                Hide bounding boxes"
      "  --text                    Also mark text containers (off by default)"])

   "pdf"
   (str/join \newline
     ["pdf - Save page as PDF (Chromium only)"
      ""
      "Usage:"
      "  spel pdf [path]"
      ""
      "Examples:"
      "  spel pdf"
      "  spel pdf page.pdf"])

   "eval-sci"
   (str/join \newline
     ["eval-sci - Evaluate Clojure (SCI) against the browser session"
      ""
      "Usage:"
      "  spel eval-sci '<code>'"
      "  spel eval-sci <script.clj> [-- <script args>]"
      "  spel eval-sci --stdin        (alias: -)"
      ""
      "Examples:"
      "  spel eval-sci '(spel/navigate \"example.org\")'"
      "  spel eval-sci script.clj --load-state auth.json"
      "  echo '(+ 1 2)' | spel eval-sci --stdin"
      ""
      "Flags:"
      "  --stdin, -            Read the script from stdin"
      "  --interactive         Evaluate with a visible browser"
      "  --load-state <file>   Load auth/storage state first (alias: --storage-state)"
      "  --json                Print one JSON object: {\"result\": …}"
      "  --timeout <ms>        Playwright action timeout"
      "  --                    Everything after it is passed to the script"])
   "eval-js"
   (str/join \newline
     ["eval-js - Evaluate JavaScript in the page context"
      ""
      "Usage:"
      "  spel eval-js <script>"
      "  spel eval-js --stdin"
      ""
      "Examples:"
      "  spel eval-js \"document.title\""
      "  spel eval-js \"document.querySelector('h1').textContent\""
      "  spel eval-js -b \"JSON.stringify(data)\""
      "  echo 'document.title' | spel eval-js --stdin"
      ""
      "Flags:"
      "  -b, --base64    Base64-encode the result"
      "  --stdin          Read script from stdin"])

   "wait"
   (str/join \newline
     ["wait - Wait for a condition"
      ""
      "Usage:"
      "  spel wait [selector]"
      "  spel wait <timeout-ms>"
      "  spel wait --text <text>"
      "  spel wait --url <pattern>"
      "  spel wait --fn <expression>"
      "  spel wait --load <state>"
      ""
      "Examples:"
      "  spel wait @ref"
      "  spel wait 2000"
      "  spel wait --text \"Welcome\""
      "  spel wait --url \"**/dashboard\""
      "  spel wait --fn \"window.appReady\""
      "  spel wait --load networkidle"
      ""
      "Flags:"
      "  --text TEXT       Wait for text to appear on page"
      "  --url PATTERN     Wait for URL to match pattern"
      "  --fn EXPR         Wait for JavaScript expression to be truthy"
      "  --load STATE      Wait for load state (load, domcontentloaded, networkidle)"])

   "tab"
   (str/join \newline
     ["tab - Manage browser tabs"
      ""
      "Usage:"
      "  spel tab [subcommand] [args]"
      ""
      "Subcommands:"
      "  (none)        List all tabs, with each tab's stable id"
      "  list          List all tabs, with each tab's stable id"
      "  new [url]     Open a new tab, optionally navigating to URL"
      "  close         Close the current tab"
      "  <n>           Switch to tab by position (0-based)"
      "  t<n>          Switch to tab by stable id (t1, t2, ...)"
      ""
      "A position shifts whenever a tab closes. The id `spel tab list` prints"
      "belongs to that one tab for as long as it lives, and is the id every"
      "console, error and network entry is tagged with."
      ""
      "Examples:"
      "  spel tab"
      "  spel tab list"
      "  spel tab new https://example.org"
      "  spel tab 0"
      "  spel tab t3"
      "  spel tab close"])

   "get"
   (str/join \newline
     ["get - Get page information"
      ""
      "Usage:"
      "  spel get <what> [selector] [args]"
      ""
      "Subcommands:"
      "  text <sel>            Get text content of element"
      "  html <sel>            Get innerHTML of element"
      "  value <sel>           Get input value"
      "  attr <sel> <name>     Get attribute value"
      "  attribute <sel> <name>  Get attribute value"
      "  url                   Get current page URL"
      "  title                 Get current page title"
      "  count <sel>           Count matching elements"
      "  box <sel>             Get bounding box {x, y, width, height}"
      ""
      "Examples:"
      "  spel get text @ref"
      "  spel get url"
      "  spel get title"
      "  spel get html @ref"
      "  spel get value @ref"
      "  spel get attr @ref href"
      "  spel get count \".items\""
      "  spel get box @ref"])

   "is"
   (str/join \newline
     ["is - Check element state"
      ""
      "Usage:"
      "  spel is <what> <selector>"
      ""
      "Subcommands:"
      "  visible <sel>    Check if element is visible"
      "  enabled <sel>    Check if element is enabled"
      "  checked <sel>    Check if element is checked"
      ""
      "Examples:"
      "  spel is visible @ref"
      "  spel is enabled @ref"
      "  spel is checked @ref"])

   "count"
   (str/join \newline
     ["count - Count elements matching a selector"
      ""
      "Usage:"
      "  spel count <selector>"
      ""
      "Examples:"
      "  spel count \".items\""
      "  spel count \"li\""])

   "bbox"
   (str/join \newline
     ["bbox - Get the bounding box of an element"
      ""
      "Usage:"
      "  spel bbox <selector>"
      ""
      "Examples:"
      "  spel bbox @ref"
      "  spel bbox \"#header\""])

   "highlight"
   (str/join \newline
     ["highlight - Visually highlight an element on the page"
      ""
      "Usage:"
      "  spel highlight <selector>"
      ""
      "Examples:"
      "  spel highlight @ref"
      "  spel highlight \".target\""])

   "find"
   (str/join \newline
     ["find - Find elements by semantic locator and optionally interact"
      ""
      "Usage:"
      "  spel find <type> <value> [action] [action-value]"
      "  spel find <role-name> [action] [action-value]"
      ""
      "Find types:"
      "  role <name>           By ARIA role"
      "  text <text>           By text content"
      "  label <text>          By associated label"
      "  placeholder <text>    By placeholder text"
      "  alt <text>            By alt text"
      "  title <text>          By title attribute"
      "  testid <id>           By test ID"
      "  first <sel>           First matching element"
      "  last <sel>            Last matching element"
      "  nth <n> <sel>         Nth matching element"
      ""
      "ARIA role shortcuts:"
      "  Unknown find types are treated as ARIA role names."
      "  spel find link click  is equivalent to  spel find role link click"
      ""
      "Examples:"
      "  spel find role button click"
      "  spel find role button click --name Submit"
      "  spel find text \"Login\" click"
      "  spel find label \"Email\" fill \"user@example.org\""
      "  spel find link click"
      "  spel find heading text"
      "  spel find first \".item\" click"
      "  spel find nth 2 \".item\" click"
      ""
      "Flags:"
      "  --name VALUE    Filter by accessible name"
      "  --exact         Require exact text match"])

   "set"
   (str/join \newline
     ["set - Configure browser settings"
      ""
      "Usage:"
      "  spel set <setting> [args]"
      ""
      "Subcommands:"
      "  viewport <width> <height>    Set viewport size"
      "  device <name>                Emulate device"
      "  geo <lat> <lon>              Set geolocation"
      "  offline [on|off]             Toggle offline mode"
      "  headers <json>               Set extra HTTP headers"
      "  credentials <user> <pass>    Set HTTP basic auth"
      "  media <scheme>               Emulate color scheme (dark/light)"
      ""
      "Examples:"
      "  spel set viewport 1280 720"
      "  spel set device \"iPhone 14\""
      "  spel set geo 37.7749 -122.4194"
      "  spel set offline on"
      "  spel set offline off"
      "  spel set headers '{\"X-Custom\":\"value\"}'"
      "  spel set credentials admin secret"
      "  spel set media dark"])

   "cookies"
   (str/join \newline
     ["cookies - Manage browser cookies"
      ""
      "Usage:"
      "  spel cookies [subcommand] [args]"
      ""
      "Subcommands:"
      "  (none)              List all cookies"
      "  set <name> <value>  Set a cookie"
      "  clear               Clear all cookies"
      ""
      "Examples:"
      "  spel cookies"
      "  spel cookies set session_id abc123"
      "  spel cookies clear"
      ""
      "Notes:"
      "  iOS provider (--provider ios): read-only — listing works in a"
      "  WEBVIEW context; set/clear are unsupported (use eval-js"
      "  document.cookie for non-HttpOnly cookies)."])

   "storage"
   (str/join \newline
     ["storage - Manage web storage (localStorage / sessionStorage)"
      ""
      "Usage:"
      "  spel storage <type> [subcommand] [args]"
      ""
      "Arguments:"
      "  type    local or session"
      ""
      "Subcommands:"
      "  (none)              List all entries"
      "  <key>               Get value by key"
      "  set <key> <value>   Set a key-value pair"
      "  clear               Clear all entries"
      ""
      "Examples:"
      "  spel storage local"
      "  spel storage local token"
      "  spel storage local set theme dark"
      "  spel storage local clear"
      "  spel storage session"
      "  spel storage session set cart_id abc"])

   "network"
   (str/join \newline
     ["network - Network inspection and request interception"
      ""
      "Usage:"
      "  spel network                    List recent network entries"
      "  spel network get @n1            Get full details for a network ref"
      "  spel network <subcommand>       Run a network subcommand"
      ""
      "Subcommands:"
      "  get <@ref>            Get full network entry by ref (e.g. @n1)"
       "  requests [flags]      View this tab's tracked requests (auto-tracked, last 500)"
      "  route <url> [flags]   Intercept requests matching URL pattern"
      "  unroute <url>|all     Remove route for URL pattern (`all` removes every route)"
      "  clear                 Clear tracked requests"
      ""
      "Request flags:"
      "  --filter REGEX    Filter by URL regex"
      "  --type TYPE       Filter by resource type (fetch, document, script, image, etc.)"
      "  --method METHOD   Filter by HTTP method (GET, POST, etc.)"
       "  --status PREFIX   Filter by status prefix (2 = 2xx, 404 = exact)"
       "  --all             Every tab this session captured, not just the current one"
      ""
      "Route flags:"
      "  --abort           Block matching requests"
      "  --body JSON       Fulfill with mock response body"
      ""
      "Examples:"
      "  spel network"
      "  spel network get @n1"
      "  spel network requests"
      "  spel network requests --type fetch --status 4"
      "  spel network requests --filter \"/api\""
      "  spel network route \"**/api/**\""
      "  spel network route \"**/ads/**\" --abort"
      "  spel network route \"**/data\" --body '{\"mock\":true}'"
      "  spel network unroute \"**/api/**\""
      "  spel network unroute all"
      "  spel network clear"])

   "frame"
   (str/join \newline
     ["frame - Navigate between frames and iframes"
      ""
      "Usage:"
      "  spel frame [subcommand]"
      ""
      "Subcommands:"
      "  (none)        Switch to main frame"
      "  main          Switch to main frame"
      "  list          List all frames"
       "  <selector>    Switch to a frame by name, iframe CSS selector or URL part"
       ""
       "The switch lasts until 'frame main' or the next 'open'. Element commands,"
       "eval, wait and snapshot then run inside the frame. 'snapshot --all' lists"
       "every frame; its @f1_... refs work from the main frame."
       ""
       "Examples:"
       "  spel frame list"
       "  spel frame main"
       "  spel frame \"iframe#content\""
       "  spel frame checkout"
       "  spel frame \"#test-iframe\" && spel click \"#link\""])

   "dialog"
   (str/join \newline
     ["dialog - Handle browser dialogs (alert, confirm, prompt)"
      ""
      "Usage:"
      "  spel dialog <subcommand> [text]"
      ""
      "Subcommands:"
      "  accept [text]    Accept the dialog, optionally with input text"
      "  dismiss          Dismiss the dialog"
      "  status           Show the dialog that waits for an answer"
      ""
      "Options:"
      "  --next           Keep the answer for the next dialog, also just after"
      "                   another answer. Without it, an answer within 1 s of"
      "                   another answer fails with dialog_already_answered."
      ""
      "Examples:"
      "  spel dialog accept"
      "  spel dialog accept \"my input\""
      "  spel dialog dismiss"
      "  spel dialog accept --next      # before the click that opens it"])

   "trace"
   (str/join \newline
     ["trace - Record a Playwright trace for debugging"
      ""
      "Usage:"
      "  spel trace <subcommand> [args]"
      ""
      "Subcommands:"
      "  start [name]     Start recording a trace"
      "  stop [path]      Stop recording and save trace file"
      ""
      "Examples:"
      "  spel trace start"
      "  spel trace start my-trace"
      "  spel trace stop"
      "  spel trace stop trace.zip"])

   "console"
   (str/join \newline
     ["console - View captured console messages"
      ""
       "Console messages are automatically captured from the moment a page opens,"
       "and belong to the tab that logged them: `spel console` answers for the tab"
       "this session is on. `--all` shows every tab the session captured."
      ""
      "Usage:"
       "  spel console                    List this tab's recent console entries"
       "  spel console --all              List every tab this session captured"
      "  spel console get @c1            Get full details for a console ref"
      "  spel console [subcommand]"
      ""
      "Subcommands:"
      "  get <@ref>    Get console entry by ref (e.g. @c1)"
       "  clear         Clear this tab's captured messages (--all: every tab)"
      ""
      "Examples:"
      "  spel console"
       "  spel console --all"
       "  spel console get @c1"
      "  spel console clear"])

   "errors"
   (str/join \newline
     ["errors - View captured page errors"
      ""
       "Page errors are automatically captured from the moment a page opens, and"
       "belong to the tab that threw them: `spel errors` answers for the tab this"
       "session is on. `--all` shows every tab the session captured."
      ""
      "Usage:"
      "  spel errors [subcommand]"
      ""
      "Subcommands:"
       "  (none)    View this tab's captured page errors (--all: every tab)"
       "  clear     Clear this tab's captured errors (--all: every tab)"
      ""
      "Examples:"
       "  spel errors"
       "  spel errors --all"
      "  spel errors clear"])

   "pages"
   (str/join \newline
     ["pages - View tracked page navigations"
      ""
      "Usage:"
      "  spel pages                      List all tracked page navigations"
      "  spel pages get @p1              Get details for a page ref"
      ""
      "Subcommands:"
      "  get <@ref>    Get page entry by ref (e.g. @p1)"
      ""
      "Examples:"
      "  spel pages"
      "  spel pages get @p1"])

   "state"
   (str/join \newline
     ["state - Manage persistent browser state (cookies, storage, auth)"
      ""
      "Usage:"
      "  spel state <subcommand> [args]"
      ""
      "Subcommands:"
      "  save [path]                Save current state"
      "  load [path]                Load saved state"
      "  list                       List saved state files"
      "  show <file>                Show contents of a state file"
      "  rename <old> <new>         Rename a state file"
      "  clear [name] [--all]       Clear state file(s)"
      "  clean [--older-than N]     Remove states older than N days"
      ""
      "Examples:"
      "  spel state save"
      "  spel state save auth.json"
      "  spel state load auth.json"
      "  spel state list"
      "  spel state show auth.json"
      "  spel state rename old.json new.json"
      "  spel state clear auth.json"
      "  spel state clear --all"
      "  spel state clean --older-than 30"])

   "session"
   (str/join \newline
     ["session - Manage browser sessions"
      ""
      "Usage:"
      "  spel session [subcommand]"
      ""
      "Subcommands:"
      "  (none)    Show current session info"
      "  list      List all active sessions"
      ""
      "With --auto-connect or --cdp, initializes the named connection without"
      "navigating or opening a tab. Without these flags, only reports status."
      "Tab and session URL credentials are redacted in text and JSON output."
      ""
      "Examples:"
      "  spel session"
      "  spel session list"
      "  spel --session work --auto-connect session"
      "  spel --session work --cdp http://127.0.0.1:9222 session"
      "  spel --session work open https://example.org"])

   "logs"
   (str/join \newline
     ["logs - Show the spel log for a session"
      ""
      "Usage:"
      "  spel logs [options]"
      ""
      "Options:"
      "  -n, --lines <n>   Show the last <n> lines (default: 200)"
      "  -f, --follow      Follow the log, printing new lines as they arrive"
      "  --path            Print the log file path and exit"
      "  --clear           Truncate the log file"
      "  --json            JSON output"
      ""
      "Everything spel logs goes to ONE file per session — the CLI client and"
      "the background daemon both append to <tmpdir>/spel-<session>.log."
      "Set SPEL_LOG_LEVEL=debug (or SPEL_DEBUG=true) for verbose lines."
      ""
      "Examples:"
      "  spel logs"
      "  spel logs -n 50"
      "  spel logs -f"
      "  spel --session work logs --path"])

   "connect"
   (str/join \newline
     ["connect - Connect to a browser via Chrome DevTools Protocol"
      ""
      "Usage:"
      "  spel connect <url>"
      ""
      "Examples:"
      "  spel connect ws://localhost:9222"])

   "cdp"
   (str/join \newline
     ["cdp - Manage temporary CDP connection lifecycle"
      ""
      "Usage:"
      "  spel cdp disconnect"
      "  spel cdp reconnect [url]"
      ""
      "Subcommands:"
      "  disconnect        Temporarily disconnect current CDP session"
      "  reconnect [url]   Reconnect to last --cdp URL or provided URL"
      ""
      "Examples:"
      "  spel cdp disconnect"
      "  spel cdp reconnect"
      "  spel cdp reconnect ws://localhost:9222"])

   "find-free-port"
   (str/join \newline
     ["find-free-port - Return an available local TCP port"
      ""
      "Usage:"
      "  spel find-free-port"
      ""
      "Examples:"
      "  spel find-free-port"])

   "health"
   (str/join \newline
     ["health - Report whether the daemon is alive, busy, or wedged"
      ""
      "Answers without starting a daemon and without touching the browser, so"
      "it still replies while every browser call is stuck."
      ""
      "Usage:"
      "  spel health [--json]"
      ""
      "Status: ok | busy | degraded (browser gone or an event handler failing) | unresponsive | down"
      "Exit code is 0 for ok/busy, 1 otherwise."
      ""
      "Examples:"
      "  spel health"
      "  spel --session agent1 health --json"])

   "cancel"
   (str/join \newline
     ["cancel - Interrupt an in-flight daemon command"
      ""
      "Usage:"
      "  spel cancel [<id>|all]"
      ""
      "Ids come from `spel health` (in flight: c12 evaluate ...). A call already"
      "parked inside the browser ends when the browser answers; re-check with"
      "`spel health`, and use `spel kill` when it never does."
      ""
      "Examples:"
      "  spel cancel c12"
      "  spel cancel all"])

   "kill"
   (str/join \newline
     ["kill - Force-terminate daemon sessions without saving browser state"
      ""
      "Verifies the daemon PID, force-terminates its process tree, reaps orphaned"
      "daemons, and cleans session files. Use `close` to save persistent profiles"
      "and session state. Use `health` first when you need diagnostics."
      ""
      "Usage:"
      "  spel kill [--all-sessions]"
      ""
      "Examples:"
      "  spel kill"
      "  spel --session agent1 kill"
      "  spel kill --all-sessions"])

   "close"
   (str/join \newline
     ["close - Save state and close browser sessions gracefully"
      ""
      "Aliases: close, quit, exit"
      "Sends the daemon a close request, waits for browser shutdown and reports"
      "failure if the daemon cannot confirm closure. A stuck daemon may require"
      "`spel kill`, which does not save browser state."
      ""
      "Usage:"
      "  spel close                    Close current session (default)"
      "  spel close --all-sessions     Close all discoverable sessions"
      "  spel --session NAME close     Close a specific named session"
      ""
      "Flags:"
      "  --all-sessions    Close every discoverable daemon session"
      ""
      "Examples:"
      "  spel close"
      "  spel close --all-sessions"
      "  spel --session work close"
      "  spel quit"
      "  spel exit"])

   "install"
   (str/join \newline
     ["install - Install Playwright browsers"
      ""
      "Usage:"
      "  spel install [flags]"
      ""
      "Examples:"
      "  spel install"
      "  spel install --with-deps"
      ""
      "Flags:"
      "  --with-deps    Install system dependencies alongside browsers"])

   "codegen-record"
   (str/join \newline
     ["codegen record - Record browser session with Playwright Codegen"
      ""
      "Opens a headed browser with the Playwright Codegen recorder."
      "Interact with the page and actions are recorded to a file."
      "Defaults to --target=jsonl for use with `spel codegen` transform."
      "When -o is omitted, auto-generates recording-<timestamp>.jsonl."
      ""
      "Usage:"
      "  spel codegen record [options] [url]"
      ""
      "Examples:"
      "  spel codegen record https://example.org                       # auto-saves to recording-YYYYMMDD-HHmmss.jsonl"
      "  spel codegen record -o recording.jsonl https://example.org"
      "  spel codegen record --target=java https://example.org"
      "  spel codegen record -b firefox https://example.org"
      ""
      "Full workflow:"
      "  # 1. Record (opens browser with codegen panel)"
      "  spel codegen record -o recording.jsonl https://example.org"
      ""
      "  # 2. Record with pre-loaded auth state (cookies/localStorage)"
      "  spel codegen record --load-state auth-state.json -o recording.jsonl https://example.org"
      ""
      "  # 3. Record and save state on exit"
      "  spel codegen record --save-state auth-state.json -o recording.jsonl https://example.org"
      ""
      "  # 4. Transform to idiomatic Clojure"
      "  spel codegen recording.jsonl"
      "  spel codegen --format=script recording.jsonl"
      ""
      "Options:"
      "  -o, --output <file>           Save recording to file"
      "  --target <language>           Output format (default: jsonl)"
      "                                jsonl, javascript, python, java, csharp, etc."
      "  --test-id-attribute <attr>    Use attribute for test ID selectors"
      "  -b, --browser <type>          Browser: cr, ff, wk (default: chromium)"
      "  --channel <channel>           Chromium channel: chrome, msedge-dev, etc."
      "  --device <name>               Emulate device"
      "  --color-scheme <scheme>       light or dark"
      "  --viewport-size <w,h>         Viewport size"
      "  --geolocation <lat,lng>       Geolocation coordinates"
      "  --lang <locale>               Language locale"
      "  --timezone <tz>               Timezone"
      "  --proxy-server <url>          Proxy server"
      "  --ignore-https-errors         Ignore HTTPS errors"
      "  --load-state <file>           Load saved state (alias: --load-storage)"
      "  --save-state <file>           Save state on exit (alias: --save-storage)"
      "  --save-har <file>             Save HAR file on exit"])

   "inspector"
   (str/join \newline
     ["inspector - Launch Playwright Inspector"
      ""
      "Opens a headed browser with the Playwright Inspector attached."
      "Use the Inspector to explore the page, pick locators, and record actions."
      ""
      "Usage:"
      "  spel inspector [options] [url]"
      ""
      "Examples:"
      "  spel inspector"
      "  spel inspector https://example.org"
      "  spel inspector -b firefox https://example.org"
      "  spel inspector --device \"iPhone 14\" https://example.org"
      ""
      "Options:"
      "  -b, --browser <type>         Browser: cr, chromium, ff, firefox, wk, webkit (default: chromium)"
      "  --channel <channel>          Chromium channel: chrome, chrome-beta, msedge-dev, etc."
      "  --device <name>              Emulate device (e.g. \"iPhone 14\")"
      "  --color-scheme <scheme>      Color scheme: light, dark"
      "  --geolocation <lat,lng>      Geolocation coordinates"
      "  --lang <locale>              Language locale (e.g. en-GB)"
      "  --timezone <tz>              Timezone (e.g. Europe/Rome)"
      "  --viewport-size <w,h>        Viewport size (e.g. 1280,720)"
      "  --user-agent <ua>            Custom user agent"
      "  --proxy-server <url>         Proxy server"
      "  --ignore-https-errors        Ignore HTTPS errors"
      "  --load-state <file>          Load saved state (alias: --load-storage)"
      "  --save-state <file>          Save state on exit (alias: --save-storage)"
      "  --save-har <file>            Save HAR file on exit"
      "  --timeout <ms>               Action timeout in ms"
      "  --user-data-dir <dir>        Custom browser user data directory"])

   "stitch"
   (str/join \newline
     ["stitch - Stitch multiple screenshots vertically into one image"
      ""
      "Usage:"
      "  spel stitch <img1> <img2> [img3...] [-o output.png]"
      ""
      "Flags:"
      "  -o, --output   Output file path (default: /tmp/spel-stitched-<timestamp>.png)"
      "  --overlap <N>  Pixels to trim from top of each image after first (default: 0)"
      ""
      "Examples:"
      "  spel stitch s1.png s2.png s3.png"
      "  spel stitch s1.png s2.png -o full.png"
      "  spel stitch s1.png s2.png --overlap 50"])


   "search"
   (str/join \newline
     ["search - Search Google from the command line"
      ""
      "Output: Markdown table by default. Use --json for machine-readable output."
      "Retries: Automatically retries up to 3 times with backoff on empty results."
      ""
      "Usage:"
      "  spel search <query> [options]"
      ""
      "Options:"
      "  --images              Search for images"
      "  --news                Search for news"
      "  --page N              Results page number (default: 1)"
      "  --num N               Results per page (default: 10)"
      "  --max-pages N         Collect N pages of results (default: 1)"
      "  --lang LANG           Language code (e.g. en, de, fr)"
      "  --safe MODE           Safe search: off, medium, high"
      "  --time-range RANGE    Time filter: day, week, month, year"
      "  --limit N             Show only first N results"
      "  --open N              Navigate to result #N and print its info"
      "  --json                Output as JSON (includes warning field on failure)"
      "  --screenshot PATH     Save screenshot of results page"
      "  --no-stealth          Disable stealth mode (stealth is ON by default)"
      "  --debug               Show extra diagnostics on failure"
      "  --help, -h            Show this help"
      ""
      "Examples:"
      "  spel search \"clojure programming\""
      "  spel search \"cats\" --images"
      "  spel search \"world news\" --news --json"
      "  spel search \"rust lang\" --page 2 --num 20"
      "  spel search \"query\" --max-pages 3 --json"
      "  spel search \"query\" --limit 5"
      "  spel search \"query\" --open 1"
      "  spel search \"query\" --screenshot results.png"
      "  spel search \"query\" --lang en --time-range week"])

   "show-trace"
   (str/join \newline
     ["show-trace - Open Playwright Trace Viewer"
      ""
      "Opens the Playwright Trace Viewer to inspect recorded traces."
      "Traces are recorded via `spel trace start` / `spel trace stop`"
      "or automatically by test fixtures with Allure reporter active."
      ""
      "Usage:"
      "  spel show-trace [options] [trace-file]"
      ""
      "Examples:"
      "  spel show-trace"
      "  spel show-trace trace.zip"
      "  spel show-trace --port 8080 trace.zip"
      ""
      "Options:"
      "  -b, --browser <type>    Browser for viewer: cr, ff, wk (default: chromium)"
      "  -h, --host <host>       Host to serve trace on (opens in browser tab)"
      "  -p, --port <port>       Port to serve trace on (0 = any free port)"])

   "action-log"
   (str/join \newline
     ["action-log - View or export the daemon's action log"
      ""
      "The action log records all user-facing browser commands (click, navigate,"
      "fill, etc.) with timestamps. Use it to generate SRT subtitles for video"
      "recordings or to review what happened during a session."
      ""
      "Usage:"
      "  spel action-log              Show action log as JSON"
      "  spel action-log --srt        Export as SRT subtitle format"
      "  spel action-log --clear      Clear the action log"
      "  spel action-log --srt -o f   Export SRT to file"
      ""
      "Flags:"
      "  --srt           Output in SRT subtitle format"
      "  --clear         Clear the action log"
      "  -o, --output    Write output to file instead of stdout"
      "  --json          Force JSON output (default)"
      ""
      "Examples:"
      "  spel action-log"
      "  spel action-log --srt"
      "  spel action-log --srt -o session.srt"
      "  spel action-log --clear"
      ""
      "SRT subtitles can be used with video recordings:"
      "  1. Record video:  spel eval-sci '(spel/start-video-recording)'"
      "  2. Do actions:    spel click @e123, spel fill @e456 \"text\""
      "  3. Export SRT:    spel action-log --srt -o session.srt"
      "  4. Burn in:       ffmpeg -i video.webm -vf subtitles=session.srt out.mp4"])

   "styles"
   (str/join \newline
     ["styles - Get computed CSS styles for an element"
      ""
      "Usage:"
      "  spel styles <selector> [--full]"
      ""
      "Returns a curated set of computed CSS properties by default:"
      "  fontSize, fontWeight, fontFamily, color, backgroundColor,"
      "  borderRadius, border, boxShadow, padding, margin,"
      "  display, position, width, height, lineHeight, textAlign"
      ""
      "Use --full to return all 300+ computed CSS properties."
      ""
      "Examples:"
      "  spel styles h1"
      "  spel styles \"#main\" --full"
      "  spel styles @e3 --json"])

   "clipboard"
   (str/join \newline
     ["clipboard - Browser clipboard operations"
      ""
      "Usage:"
      "  spel clipboard copy <text>    Write text to clipboard"
      "  spel clipboard read           Read clipboard text"
      "  spel clipboard paste          Paste into focused element"
      ""
      "Clipboard permissions are granted automatically."
      ""
      "Examples:"
      "  spel clipboard copy \"Hello World\""
      "  spel clipboard read --json"
      "  spel clipboard paste"])

   "diff"
   (str/join \newline
     ["diff - Compare page states"
      ""
      "Usage:"
      "  spel diff snapshot --baseline <file>   Compare current snapshot vs baseline file"
      "  spel diff screenshot --baseline <file> Compare current page screenshot against a baseline PNG image"
      "                                      Outputs JSON with diff stats and saves diff image"
      "    --baseline <file>                 Path to baseline PNG file (required)"
      "    --threshold <0.0-1.0>             Matching sensitivity (default: 0.1, lower=stricter)"
      "    -o <path>                         Output path for diff image (default: temp file)"
      ""
      "The diff command compares the current page state against a saved baseline."
      "The baseline is a text file containing a previous snapshot output."
      ""
      "Returns added, removed, changed, and unchanged line counts."
      ""
      "Examples:"
      "  spel snapshot -i > baseline.txt"
      "  # ... make changes ..."
      "  spel diff snapshot --baseline baseline.txt"
      "  spel diff snapshot --baseline baseline.txt --json"])})

(def command-aliases
  "CLI spellings that resolve to another command's help and behavior."
  {"goto" "open"
   "navigate" "open"
   "key" "press"
   "scrollinto" "scrollintoview"
   "quit" "close"
   "exit" "close"})

(defn known-command?
  "True when `token` is a primary CLI command or one of its aliases."
  [token]
  (or (contains? command-help token)
      (contains? command-aliases token)))
(defn top-level-help
  "Returns the top-level help string shown by `spel --help`."
  []
  (str/join \newline
    ["spel - Browser automation CLI"
     ""
     "Usage:"
     "  spel [flags] <command> [args]"
     "  spel <command> --help"
     ""
     "Navigation:"
     "  open, goto, navigate    Navigate to URL"
     "  back                    Go back"
     "  forward                 Go forward"
     "  reload                  Reload page"
     ""
     "Accessibility:"
     "  snapshot                Capture accessibility tree with refs"
     ""
     "Interactions:"
     "  click                   Click element"
     "  dblclick                Double-click element"
     "  fill                    Clear and fill input"
     "  type                    Type text (no clear)"
     "  clear                   Clear input"
     "  press, key              Press keyboard key"
     "  keydown                 Hold key down"
     "  keyup                   Release key"
     "  hover                   Hover element"
     "  mouse                   Mouse control (move, down, up, wheel)"
     "  check                   Check checkbox"
     "  uncheck                 Uncheck checkbox"
     "  select                  Select dropdown option"
     "  focus                   Focus element"
     "  scroll                  Scroll page"
     "  scrollintoview          Scroll element into view"
     "  drag                    Drag and drop"
     "  drag-by                 Drag by pixel offset"
     "  upload                  Upload files"
     "  download                 Download file (click + save)"
     ""
     "Capture:"
     "  screenshot              Take screenshot"
     "  stitch                  Stitch multiple screenshots vertically"
     "  annotate                Inject annotation overlays"
     "  unannotate              Remove annotation overlays"
     "  survey                  Sweep viewport screenshots down page"

     "  markdownify             Convert page or HTML input into Markdown"
     "  routes                  Extract links from page"
     "  inspect                 Interactive styled snapshot"
     "  overview                Full-page annotated screenshot"
     "  pdf                     Save page as PDF"
     ""
     "JavaScript:"
     "  eval-js                 Evaluate JavaScript"
     ""
     "Flow:"
     "  batch                   Execute a JSON array of sub-commands from stdin"
     ""
     "Wait:"
     "  wait                    Wait for condition"
     ""
     "Tabs:"
     "  tab                     Manage tabs (new, list, close, switch)"
     ""
     "Getters:"
     "  get                     Get page info (text, url, title, html, value, attr, count, box)"
     ""
     "State Checks:"
     "  is                      Check element state (visible, enabled, checked)"
     ""
     "Element Info:"
     "  count                   Count matching elements"
     "  bbox                    Get bounding box"
     "  highlight               Highlight element"
     ""
     "Find:"
     "  find                    Semantic locators (role, text, label, etc.)"
     ""
     "Settings:"
     "  set                     Browser settings (viewport, device, geo, media, etc.)"
     ""
     "Storage:"
     "  cookies                 Manage cookies"
     "  storage                 Manage localStorage / sessionStorage"
     ""
     "Network:"
     "  network                 List/get network entries, intercept routes"
     ""
     "Pages:"
     "  pages                   List/get tracked page navigations"
     ""
     "Frames:"
     "  frame                   Navigate between frames"
     ""
     "Dialogs:"
     "  dialog                  Handle browser dialogs"
     ""
     "Debug:"
     "  trace                   Record Playwright traces"
     "  console                 List/get console messages"
     "  errors                  View page errors"
     ""
     "State Management:"
     "  state                   Save/load browser state"
     ""
     "Sessions:"
     "  session                 Manage browser sessions"
     "  logs                    Show the session log (CLI + daemon)"
     "  health                  Is the daemon alive, busy, or wedged?"
     "  cancel [<id>|all]       Interrupt an in-flight daemon command"
     "  kill                    End the daemon immediately (force)"
     ""
     "Connection:"
     "  connect                 Connect via CDP"
     "  cdp                     CDP disconnect/reconnect helpers"
     "  find-free-port          Print an available local TCP port"
     ""
     "iOS Simulator applications (Appium/XCUITest via --provider ios):"
     "  click <ref|selector>   Native element click (or: click <x> <y>)"
     "  scroll <dir> [amount]  Native touch scrolling"
     "  eval-sci <code>        Scoped WebView/app lifecycle/device operations"
     ""
     "Search:"
     "  search <query>          Google search (web, images, news)"
     ""
     "Playwright Tools:"
     "  inspector [url]         Launch Playwright Inspector (headed browser)"
     "  show-trace [trace]      Open Playwright Trace Viewer"
     ""
     "Lifecycle:"
     "  close, quit, exit       End daemon immediately (alias: kill)"
     "  install                 Install Playwright browsers"
     ""
     "Global Flags:"
     "  --session NAME          Named browser session (default: \"default\")"
     "  --no-persist             Disable auto-persist of cookies/storage"
     "  --json                  JSON output mode"
     "  --interactive, --headed Show browser window (headed mode)"
     "  --engine ENGINE         chrome (default) or lightpanda (headless CDP)"
     "                          Install Lightpanda on PATH. PNG/PDF export is text-only."
     "  --proxy URL             HTTP proxy"
     "  --proxy-bypass DOMAINS  Proxy bypass list"
     "  --user-agent STRING     Custom User-Agent"
     "  --executable-path PATH  Custom browser binary"
     "  --args \"ARG1,ARG2\"     Extra browser arguments"
     "  --cdp URL               Connect via Chrome DevTools Protocol"
     "  --auto-connect          Auto-discover running chromium-family browser CDP endpoint"
     "                          (Chrome/Edge/Brave/Vivaldi/Opera/Arc/Thorium/Chromium)"
     "                          Chrome/Edge 136+ requires --user-data-dir for debug port"
     "                          Or use chrome://inspect/#remote-debugging (M144+)"
     "  --auto-launch           Launch browser with debug port (per-session isolation)"
     "                          Each session gets its own browser on a unique port (9222+)"
     "                          Uses temp profile; user's existing browser stays untouched"
     "  --ignore-https-errors   Ignore HTTPS certificate errors"
     "  --load-state PATH       Load browser state (cookies/localStorage JSON, alias: --storage-state)"
     "  --profile PATH          Chrome user data directory (persistent profile)"
     "  --no-stealth            Disable stealth mode (stealth is ON by default)"
     "  --undetected            Use the Patchright driver: no Runtime.enable leak (Chromium only;"
     "                          console and page-error capture are not available)"
     "  --no-undetected         Use the standard Playwright driver (default)"
     "  --extension PATH        Load Chrome extension (repeatable, Chromium-only)"
     "  --timeout MS            Playwright action timeout in milliseconds"
     "  --command-budget MS     Extend this command budget (up to 900000 ms)"
     "  --debug                 Enable debug logging"
     ""
     "Agent Safety (opt-in, all three work together or independently):"
     "  --content-boundaries    Wrap stdout in <untrusted-content> delimiters"
     "                          (prompt-injection safety for LLM consumers;"
     "                          --json output is never wrapped)"
     "  --max-output N          Truncate output to N characters (context window"
     "                          protection for long pages/snapshots)"
     "  --allowed-domains LIST  Comma-separated hostnames; blocks navigation AND"
     "                          sub-resource fetches outside the list. Wildcards:"
     "                          \"*.example.com\" matches example.com + subdomains"
     "  --device NAME           Provider-dependent device selection:"
     "                          default/Playwright — emulation preset (\"iPhone 14\","
     "                          \"Pixel 7\", ...) setting viewport/user-agent/touch;"
     "                          --provider ios — selects a REAL iOS Simulator by name"
     ""
     "iOS application provider (iOS Simulator, macOS only):"
     "  --provider ios          Drive an application via Appium/XCUITest"
     "  --bundle-id ID          Bind an installed app (e.g. com.example.app)"
     "  --app PATH              Install/bind a simulator-built .app instead"
     "  --udid UDID             Select simulator by exact UDID"
     "  --platform-version V    Narrow simulator selection (e.g. 18.2)"
     "  --appium-url URL        Connect to an external Appium (never killed by spel)"
     "  --shutdown-simulator    Shut the simulator down on close (only if spel booted it)"
     "                          Note: --allowed-domains is NOT supported on iOS"
     ""
     "Environment Variables (CLI flags take priority):"
     "  SPEL_BROWSER             Browser engine: chromium (default), firefox, webkit"
     "  SPEL_CHANNEL             Chromium channel (e.g. \"chrome\", \"msedge\", \"chrome-beta\")"
     "  SPEL_PROFILE             Chrome/Edge user data directory path"
     "  SPEL_LOAD_STATE          Default state file path (alias: SPEL_STORAGE_STATE)"
     "  SPEL_SESSION             Default session name"
     "  SPEL_JSON                Set to \"true\" for JSON output"
     "  SPEL_TIMEOUT             Command timeout in milliseconds"
     "  SPEL_STEALTH             Set to \"false\" to disable stealth mode (ON by default)"
     "  SPEL_UNDETECTED          Set to \"true\" to use the Patchright driver (--undetected)"
     "  SPEL_PROXY               Proxy server URL"
     "  SPEL_PROXY_BYPASS        Proxy bypass patterns"
     "  SPEL_HEADERS             Default HTTP headers (JSON)"
     "  SPEL_IGNORE_HTTPS_ERRORS Set to \"true\" to ignore HTTPS errors"
     "  SPEL_USER_AGENT          Custom user agent string"
     "  SPEL_EXECUTABLE_PATH     Custom browser executable path"
     "  SPEL_CA_BUNDLE           PEM file with extra CA certs (corporate proxy)"
     "  NODE_EXTRA_CA_CERTS      PEM file, also used by Node.js subprocess"
     "  SPEL_TRUSTSTORE          JKS/PKCS12 truststore path (corporate proxy)"
     "  SPEL_TRUSTSTORE_TYPE     Truststore type (default: JKS)"
     "  SPEL_TRUSTSTORE_PASSWORD Truststore password"
     "  SPEL_AUTO_CONNECT        Set to any value to auto-discover Chrome CDP"
     "  SPEL_CDP                 Connect via Chrome DevTools Protocol URL"
     "  SPEL_ARGS                Extra Chromium launch args (comma-separated)"
     "  SPEL_DRIVER_DIR          Override Playwright browser driver directory"
     "  SPEL_DEBUG               Set to \"true\" for debug logging"
     "  SPEL_PROVIDER            Browser provider: playwright (default) or ios"
     "  SPEL_IOS_DEVICE          iOS Simulator name (with SPEL_PROVIDER=ios)"
     "  SPEL_IOS_UDID            iOS Simulator UDID"
     "  SPEL_IOS_PLATFORM_VERSION iOS platform version (e.g. 18.2)"
     "  SPEL_IOS_BUNDLE_ID       Installed application bundle identifier"
     "  SPEL_IOS_APP             Simulator-built application .app path"
     "  SPEL_APPIUM_URL          External Appium server URL"
     "  SPEL_IOS_SHUTDOWN_SIMULATOR Set to \"true\" to shut down spel-booted simulators on close"]))

;; =============================================================================
;; Arg Parsing
;; =============================================================================

(defn- normalize-smart-dashes
  "Replaces leading em-dash (\u2014) or en-dash (\u2013) with double ASCII hyphens.
   Rich-text editors and chat apps often auto-correct -- to \u2014 when copy-pasting.
   This makes flags like --session silently fail without this normalization.

   Handles three cases:
   - \u2014session  → --session  (em-dash replaced both hyphens)
   - \u2013-session → --session  (en-dash replaced first hyphen only)
   - \u2013session  → --session  (en-dash replaced both hyphens)"
  [^String arg]
  (cond
    (str/starts-with? arg "\u2014") (str "--" (subs arg 1))
    (str/starts-with? arg "\u2013-") (str "--" (subs arg 2))
    (str/starts-with? arg "\u2013") (str "--" (subs arg 1))
    :else arg))

(def ^:private scope-flags
  "Flags that name the subtree a command reads. Commands named this flag
   `--selector` or `--scope`, so each one accepts every name (issue #147)."
  ["-s" "--scope" "--selector"])

(defn- assoc-flag-value
  "Assocs `k` with the value after any flag of `names` in `cmd-args`. When the
   flags give different values, assocs :error instead: the target would be
   ambiguous. A flag without a value adds nothing."
  [m cmd-args names k]
  (let [args   (vec cmd-args)
        values (distinct (keep-indexed (fn [^long i arg] (when (some #{arg} names) (get args (inc i)))) args))]
    (cond
      (empty? values) m
      (next values)   (assoc m :error (str "Conflicting values for " (str/join ", " names) ": "
                                        (str/join ", " values)))
      :else           (assoc m k (first values)))))

(defn- process-started-ms
  "When this CLI process started, in epoch ms. A `dialog accept` that two
   agents start at the same moment can reach the daemon after the other one
   answered the dialog; this time tells the daemon that it was concurrent
   (issue #192)."
  ^long []
  (let [^java.util.Optional o (.startInstant (.info (java.lang.ProcessHandle/current)))]
    (if (.isPresent o)
      (.toEpochMilli ^java.time.Instant (.get o))
      (System/currentTimeMillis))))

(defn parse-args
  "Parses CLI argv into a command map suitable for sending to the daemon.

   Returns a map with :command and :flags.
   :command is the action map to send to the daemon.
   :flags contains global options like :session, :json."
  [args]
  (let [;; Pre-scan argv for --config <path> or SPEL_CONFIG env. This has to
        ;; happen BEFORE the normal flag loop because the config may itself
        ;; define defaults that the loop later overrides.
        cli-config-path (or (loop [a args]
                              (cond
                                (empty? a) nil
                                (= "--config" (first a)) (second a)
                                (and (string? (first a))
                                  (str/starts-with? ^String (first a) "--config="))
                                (subs ^String (first a) 9)
                                :else (recur (rest a))))
                          (System/getenv "SPEL_CONFIG"))
        ;; Load merged config layers (user + project OR explicit --config).
        ;; Missing files are silent, except an explicit --config path that
        ;; cannot be read — that is a hard error so typos get caught.
        config-defaults (try (spel-config/load-config cli-config-path)
                             (catch Exception e
                               (binding [*out* *err*]
                                 (println (str "spel: " (.getMessage e))))
                               (System/exit 1)
                               {}))
        ;; Read environment variable defaults (env wins over config file)
        env-defaults (cond-> (merge {:session "default" :headless true :json false :stealth true}
                               config-defaults)
                       (System/getenv "SPEL_SESSION")
                       (assoc :session (System/getenv "SPEL_SESSION"))
                       (= "true" (System/getenv "SPEL_JSON"))
                       (assoc :json true)
                       (or (System/getenv "SPEL_LOAD_STATE") (System/getenv "SPEL_STORAGE_STATE"))
                       (assoc :storage-state (or (System/getenv "SPEL_LOAD_STATE") (System/getenv "SPEL_STORAGE_STATE")))
                       (System/getenv "SPEL_PROFILE")
                       (assoc :profile (System/getenv "SPEL_PROFILE"))
                       (System/getenv "SPEL_HEADERS")
                       (assoc :headers (System/getenv "SPEL_HEADERS"))
                       (System/getenv "SPEL_EXECUTABLE_PATH")
                       (assoc :executable-path (System/getenv "SPEL_EXECUTABLE_PATH"))
                       (System/getenv "SPEL_USER_AGENT")
                       (assoc :user-agent (System/getenv "SPEL_USER_AGENT"))
                       (System/getenv "SPEL_PROXY")
                       (assoc :proxy (System/getenv "SPEL_PROXY"))
                       (System/getenv "SPEL_PROXY_BYPASS")
                       (assoc :proxy-bypass (System/getenv "SPEL_PROXY_BYPASS"))
                       (= "true" (System/getenv "SPEL_IGNORE_HTTPS_ERRORS"))
                       (assoc :ignore-https-errors true)
                       (= "true" (System/getenv "SPEL_DEBUG"))
                       (assoc :debug true)
                       (= "false" (System/getenv "SPEL_STEALTH"))
                       (assoc :stealth false)
                       (= "true" (System/getenv "SPEL_UNDETECTED"))
                       (assoc :undetected true)
                       (System/getenv "SPEL_CDP")
                       (assoc :cdp (System/getenv "SPEL_CDP"))
                       (System/getenv "SPEL_BROWSER")
                       (assoc :browser (System/getenv "SPEL_BROWSER"))
                       (System/getenv "SPEL_CHANNEL")
                       (assoc :channel (System/getenv "SPEL_CHANNEL"))
                       (System/getenv "SPEL_ARGS")
                       (assoc :args (System/getenv "SPEL_ARGS"))
                       (System/getenv "SPEL_TIMEOUT")
                       (assoc :timeout (parse-long (System/getenv "SPEL_TIMEOUT")))
                       (some? (System/getenv "SPEL_AUTO_LAUNCH"))
                       (assoc :auto-launch true)
                       ;; Agent safety env vars (mirror --content-boundaries,
                       ;; --max-output, --allowed-domains)
                       (= "true" (System/getenv "SPEL_CONTENT_BOUNDARIES"))
                       (assoc :content-boundaries true)
                       (System/getenv "SPEL_MAX_OUTPUT")
                       (assoc :max-output (parse-long (System/getenv "SPEL_MAX_OUTPUT")))
                       (System/getenv "SPEL_ALLOWED_DOMAINS")
                       (assoc :allowed-domains (System/getenv "SPEL_ALLOWED_DOMAINS"))
                       (System/getenv "SPEL_DEVICE")
                       (assoc :device (System/getenv "SPEL_DEVICE"))
                       ;; iOS provider env vars (CLI flags take priority)
                       (System/getenv "SPEL_PROVIDER")
                       (assoc :provider (System/getenv "SPEL_PROVIDER"))
                       (System/getenv "SPEL_IOS_DEVICE")
                       (assoc :device (System/getenv "SPEL_IOS_DEVICE"))
                       (System/getenv "SPEL_IOS_UDID")
                       (assoc :udid (System/getenv "SPEL_IOS_UDID"))
                       (System/getenv "SPEL_IOS_PLATFORM_VERSION")
                       (assoc :platform-version (System/getenv "SPEL_IOS_PLATFORM_VERSION"))
                       (System/getenv "SPEL_IOS_BUNDLE_ID")
                       (assoc :bundle-id (System/getenv "SPEL_IOS_BUNDLE_ID"))
                       (System/getenv "SPEL_IOS_APP")
                       (assoc :app (resolve-path (System/getenv "SPEL_IOS_APP")))
                       (System/getenv "SPEL_APPIUM_URL")
                       (assoc :appium-url (System/getenv "SPEL_APPIUM_URL"))
                       (= "true" (System/getenv "SPEL_IOS_SHUTDOWN_SIMULATOR"))
                       (assoc :shutdown-simulator true)
                       (System/getenv "SPEL_SCREENSHOT_FORMAT")
                       (assoc :screenshot-format (System/getenv "SPEL_SCREENSHOT_FORMAT"))
                       (System/getenv "SPEL_SCREENSHOT_QUALITY")
                       (assoc :screenshot-quality (parse-long (System/getenv "SPEL_SCREENSHOT_QUALITY")))
                       (System/getenv "SPEL_SCREENSHOT_DIR")
                       (assoc :screenshot-dir (System/getenv "SPEL_SCREENSHOT_DIR"))
                       (System/getenv "SPEL_CONFIRM_ACTIONS")
                       (assoc :confirm-actions (System/getenv "SPEL_CONFIRM_ACTIONS"))
                       (System/getenv "SPEL_DOWNLOAD_PATH")
                       (assoc :download-path (System/getenv "SPEL_DOWNLOAD_PATH")))

        ;; Extract global flags first
        {:keys [flags remaining]}
        (loop [args (mapv normalize-smart-dashes args)
               flags env-defaults
               remaining []]
          (if (empty? args)
            {:flags flags :remaining remaining}
            (let [arg (first args)]
              (cond
                (= "--headless" arg)
                (recur (rest args) (assoc flags :headless true) remaining)

                (or (= "--headed" arg) (= "--interactive" arg))
                (recur (rest args) (assoc flags :headless false) remaining)

                (= "--session" arg)
                (recur (drop 2 args) (assoc flags :session (second args)) remaining)

                (str/starts-with? arg "--session=")
                (recur (rest args) (assoc flags :session (subs arg 10)) remaining)

                (= "--json" arg)
                (recur (rest args) (assoc flags :json true) remaining)

                (or (= "--storage-state" arg) (= "--load-state" arg))
                (recur (drop 2 args) (assoc flags :storage-state (second args)) remaining)

                (str/starts-with? arg "--storage-state=")
                (recur (rest args) (assoc flags :storage-state (subs arg 16)) remaining)

                (str/starts-with? arg "--load-state=")
                (recur (rest args) (assoc flags :storage-state (subs arg 13)) remaining)

                (= "--profile" arg)
                (recur (drop 2 args) (assoc flags :profile (second args)) remaining)

                (str/starts-with? arg "--profile=")
                (recur (rest args) (assoc flags :profile (subs arg 10)) remaining)

                (= "--browser" arg)
                (recur (drop 2 args) (assoc flags :browser (second args)) remaining)

                (str/starts-with? arg "--browser=")
                (recur (rest args) (assoc flags :browser (subs arg 10)) remaining)

                (= "--channel" arg)
                (recur (drop 2 args) (assoc flags :channel (second args)) remaining)

                (str/starts-with? arg "--channel=")
                (recur (rest args) (assoc flags :channel (subs arg 10)) remaining)

                (= "--headers" arg)
                (recur (drop 2 args) (assoc flags :headers (second args)) remaining)

                (str/starts-with? arg "--headers=")
                (recur (rest args) (assoc flags :headers (subs arg 10)) remaining)

                (= "--executable-path" arg)
                (recur (drop 2 args) (assoc flags :executable-path (second args)) remaining)

                (str/starts-with? arg "--executable-path=")
                (recur (rest args) (assoc flags :executable-path (subs arg 18)) remaining)

                (= "--user-agent" arg)
                (recur (drop 2 args) (assoc flags :user-agent (second args)) remaining)

                (= "--proxy" arg)
                (recur (drop 2 args) (assoc flags :proxy (second args)) remaining)

                (= "--proxy-bypass" arg)
                (recur (drop 2 args) (assoc flags :proxy-bypass (second args)) remaining)

                (str/starts-with? arg "--proxy-bypass=")
                (recur (rest args) (assoc flags :proxy-bypass (subs arg 15)) remaining)

                (= "--ignore-https-errors" arg)
                (recur (rest args) (assoc flags :ignore-https-errors true) remaining)

                (= "--debug" arg)
                (recur (rest args) (assoc flags :debug true) remaining)

                (= "--args" arg)
                (recur (drop 2 args) (assoc flags :args (second args)) remaining)

                (str/starts-with? arg "--args=")
                (recur (rest args) (assoc flags :args (subs arg 7)) remaining)

                (= "--allow-file-access" arg)
                (recur (rest args) (assoc flags :allow-file-access true) remaining)

                (= "--no-persist" arg)
                (recur (rest args) (assoc flags :no-persist true) remaining)

                (or (= "--cdp" arg) (= "--cdp-url" arg))
                (recur (drop 2 args) (assoc flags :cdp (second args)) remaining)

                (or (str/starts-with? arg "--cdp=") (str/starts-with? arg "--cdp-url="))
                (recur (rest args) (assoc flags :cdp (subs arg (if (str/starts-with? arg "--cdp-url=") 10 6))) remaining)

                (= "--timeout" arg)
                (recur (drop 2 args) (assoc flags :timeout (parse-long (second args))) remaining)

                (str/starts-with? arg "--timeout=")
                (recur (rest args) (assoc flags :timeout (parse-long (subs arg 10))) remaining)

                (= "--command-budget" arg)
                (let [value (second args)]
                  (if-let [ms (and value (parse-long value))]
                    (recur (drop 2 args) (assoc flags :command-budget ms) remaining)
                    (recur (rest args) (assoc flags :command-budget 0) remaining)))

                (str/starts-with? arg "--command-budget=")
                (recur (rest args) (assoc flags :command-budget (or (parse-long (subs arg 17)) 0)) remaining)

                (= "--stealth" arg)
                (recur (rest args) (assoc flags :stealth true) remaining)

                (= "--no-stealth" arg)
                (recur (rest args) (assoc flags :stealth false) remaining)

                (= "--undetected" arg)
                (recur (rest args) (assoc flags :undetected true) remaining)

                (= "--no-undetected" arg)
                (recur (rest args) (assoc flags :undetected false) remaining)

                (= "--extension" arg)
                (recur (drop 2 args) (update flags :extensions (fnil conj []) (second args)) remaining)

                (str/starts-with? arg "--extension=")
                (recur (rest args) (update flags :extensions (fnil conj []) (subs arg 12)) remaining)

                (= "--auto-connect" arg)
                (recur (rest args) (assoc flags :auto-connect true) remaining)

                (= "--auto-launch" arg)
                (recur (rest args) (assoc flags :auto-launch true) remaining)

                ;; ── Agent safety (opt-in) ──────────────────────────────────
                ;; Wrap output in <untrusted-content> delimiters so LLMs can
                ;; distinguish tool output from page content (prompt-injection
                ;; safety). See security.clj.
                (= "--content-boundaries" arg)
                (recur (rest args) (assoc flags :content-boundaries true) remaining)

                (= "--no-content-boundaries" arg)
                (recur (rest args) (assoc flags :content-boundaries false) remaining)

                ;; Truncate long text output to N characters to protect the
                ;; agent's context window.
                (= "--max-output" arg)
                (recur (drop 2 args)
                  (assoc flags :max-output (parse-long (or (second args) "0")))
                  remaining)

                (str/starts-with? arg "--max-output=")
                (recur (rest args)
                  (assoc flags :max-output (parse-long (subs arg 13)))
                  remaining)

                ;; Comma-separated allowlist of domains. Wildcards like
                ;; `*.example.com` match the bare domain AND subdomains.
                ;; Applied by the daemon as a context-level Playwright route
                ;; that aborts any request to a non-matching host.
                (= "--allowed-domains" arg)
                (recur (drop 2 args)
                  (assoc flags :allowed-domains (second args))
                  remaining)

                (str/starts-with? arg "--allowed-domains=")
                (recur (rest args)
                  (assoc flags :allowed-domains (subs arg 18))
                  remaining)

                ;; Device emulation at browser launch (e.g. "iPhone 14",
                ;; "Pixel 7"). Resolves to a viewport + user-agent preset via
                ;; devices/resolve-device-by-name in the daemon.
                (= "--device" arg)
                (recur (drop 2 args) (assoc flags :device (second args)) remaining)

                (str/starts-with? arg "--device=")
                (recur (rest args) (assoc flags :device (subs arg 9)) remaining)

                ;; ── iOS application provider (real iOS Simulator) ───────
                ;; --provider ios switches the backend from Playwright to
                ;; Appium/XCUITest WebDriver. With --provider ios, --device
                ;; selects an ACTUAL simulator instead of an emulation preset.
                (= "--provider" arg)
                (recur (drop 2 args) (assoc flags :provider (second args)) remaining)

                (str/starts-with? arg "--provider=")
                (recur (rest args) (assoc flags :provider (subs arg 11)) remaining)

                (= "--bundle-id" arg)
                (recur (drop 2 args) (assoc flags :bundle-id (second args)) remaining)

                (str/starts-with? arg "--bundle-id=")
                (recur (rest args) (assoc flags :bundle-id (subs arg 12)) remaining)

                (= "--app" arg)
                (recur (drop 2 args) (assoc flags :app (resolve-path (second args))) remaining)

                (str/starts-with? arg "--app=")
                (recur (rest args) (assoc flags :app (resolve-path (subs arg 6))) remaining)

                (= "--udid" arg)
                (recur (drop 2 args) (assoc flags :udid (second args)) remaining)

                (str/starts-with? arg "--udid=")
                (recur (rest args) (assoc flags :udid (subs arg 7)) remaining)

                (= "--platform-version" arg)
                (recur (drop 2 args) (assoc flags :platform-version (second args)) remaining)

                (str/starts-with? arg "--platform-version=")
                (recur (rest args) (assoc flags :platform-version (subs arg 19)) remaining)

                (= "--appium-url" arg)
                (recur (drop 2 args) (assoc flags :appium-url (second args)) remaining)

                (str/starts-with? arg "--appium-url=")
                (recur (rest args) (assoc flags :appium-url (subs arg 13)) remaining)

                (= "--shutdown-simulator" arg)
                (recur (rest args) (assoc flags :shutdown-simulator true) remaining)

                ;; Screenshot output customization (type/quality/default dir).
                ;; Applied by the daemon's `screenshot` handler when present.
                (= "--screenshot-format" arg)
                (recur (drop 2 args) (assoc flags :screenshot-format (second args)) remaining)

                (str/starts-with? arg "--screenshot-format=")
                (recur (rest args) (assoc flags :screenshot-format (subs arg 20)) remaining)

                (= "--screenshot-quality" arg)
                (recur (drop 2 args)
                  (assoc flags :screenshot-quality (parse-long (or (second args) "80")))
                  remaining)

                (str/starts-with? arg "--screenshot-quality=")
                (recur (rest args)
                  (assoc flags :screenshot-quality (parse-long (subs arg 21)))
                  remaining)

                (= "--screenshot-dir" arg)
                (recur (drop 2 args) (assoc flags :screenshot-dir (second args)) remaining)

                (str/starts-with? arg "--screenshot-dir=")
                (recur (rest args) (assoc flags :screenshot-dir (subs arg 17)) remaining)

                ;; Default download directory (where `spel download` saves files)
                (= "--download-path" arg)
                (recur (drop 2 args) (assoc flags :download-path (second args)) remaining)

                (str/starts-with? arg "--download-path=")
                (recur (rest args) (assoc flags :download-path (subs arg 16)) remaining)

                ;; Interactive confirmation gate for dangerous action categories
                ;; (e.g. eval, download, close). Comma-separated list. When a
                ;; matching action is about to be dispatched, the CLI asks y/n
                ;; on stdin. Non-TTY stdin → auto-deny (protects LLM agents).
                (= "--confirm-actions" arg)
                (recur (drop 2 args) (assoc flags :confirm-actions (second args)) remaining)

                (str/starts-with? arg "--confirm-actions=")
                (recur (rest args) (assoc flags :confirm-actions (subs arg 18)) remaining)

                ;; Dialog handling policy. By default the daemon auto-accepts
                ;; `alert` and `beforeunload` dialogs; --no-auto-dialog queues
                ;; every dialog for explicit `dialog accept`/`dismiss`.
                (= "--no-auto-dialog" arg)
                (recur (rest args) (assoc flags :no-auto-dialog true) remaining)

                ;; `--config <path>` has already been pre-scanned and consumed
                ;; into config-defaults; just eat it here so the command
                ;; parser does not see it as a positional arg.
                (= "--config" arg)
                (recur (drop 2 args) flags remaining)

                (str/starts-with? arg "--config=")
                (recur (rest args) flags remaining)

                ;; Browser engine selection. `chrome` (default) uses the
                ;; existing Playwright Chromium launch path; `lightpanda` runs
                ;; the Zig-based Lightpanda binary as a CDP server and
                ;; connects over the wire.
                (= "--engine" arg)
                (recur (drop 2 args) (assoc flags :engine (second args)) remaining)

                (str/starts-with? arg "--engine=")
                (recur (rest args) (assoc flags :engine (subs arg 9)) remaining)

                :else
                (recur (rest args) flags (conj remaining arg))))))

        ;; Parse the command from remaining args
        cmd (first remaining)
        cmd-args (rest remaining)
        bare-help? (or (= "--help" cmd) (= "-h" cmd))
        has-help? (or bare-help? (some #{"--help" "-h"} cmd-args))
        command
        (if has-help?
          {:action "help" :for (when-not bare-help? cmd)}
          (case cmd
          ;; Navigation (+ aliases).
          ;; --interactive / --headed is a global flag (sets headless=false).
          ;; When it appears after 'open', it's also parsed here for backward
          ;; compat. The daemon is restarted if it was previously running headless.
            ("open" "goto" "navigate")
            (let [interactive?  (some #{"--interactive"} cmd-args)
                  ;; Parse --screenshot [path]: flag triggers screenshot after navigation.
                  ;; Path is optional — if omitted a timestamped temp file is used.
                  cmd-args-vec  (vec cmd-args)
                  screenshot?   (some #{"--screenshot"} cmd-args)
                  ss-idx        (when screenshot?
                                  (.indexOf ^java.util.List cmd-args-vec "--screenshot"))
                  ss-next       (when (and ss-idx (>= (long ss-idx) 0))
                                  (nth cmd-args-vec (inc (long ss-idx)) nil))
                  ;; Only treat the next token as a path if it isn't itself a flag
                  ss-path       (when (and ss-next (not (str/starts-with? ss-next "-")))
                                  ss-next)
                  ;; Parse --viewport WxH
                  viewport?     (some #{"--viewport"} cmd-args)
                  vp-idx        (when viewport?
                                  (.indexOf ^java.util.List cmd-args-vec "--viewport"))
                  vp-next       (when (and vp-idx (>= (long vp-idx) 0))
                                  (nth cmd-args-vec (inc (long vp-idx)) nil))
                  [vp-w vp-h]   (when vp-next
                                  (let [parts (str/split vp-next #"[xX,]")]
                                    (when (= 2 (count parts))
                                      [(Integer/parseInt (first parts))
                                       (Integer/parseInt (second parts))])))
                  ;; Parse --load-timeout MS: the load limit of this navigation only.
                  lt-idx        (.indexOf ^java.util.List cmd-args-vec "--load-timeout")
                  lt-next       (when (>= lt-idx 0) (nth cmd-args-vec (inc lt-idx) nil))
                  load-timeout  (some-> lt-next parse-long)
                  ;; Exclude flag tokens (and the screenshot/viewport value args) before URL detection
                  skip-tokens   (cond-> #{"--interactive" "--screenshot" "--viewport" "--load-timeout"}
                                  ss-path (conj ss-path)
                                  vp-next (conj vp-next)
                                  lt-next (conj lt-next))
                  url-args      (remove #(or (str/starts-with? % "-") (skip-tokens %)) cmd-args)
                  ;; Prefer the arg that looks like a URL; fall back to first positional.
                  ;; This handles unknown flags whose values leak into positional args
                  ;; (e.g. `open --width 390 --height 844 https://example.com`).
                  raw-url       (or (some #(when (looks-like-url? %) %) url-args)
                                  (first url-args))
                  url           (navigation-url raw-url)]
              (if (and (>= lt-idx 0) (not (and load-timeout (<= 1 load-timeout 900000))))
                {:error "--load-timeout requires a number of milliseconds from 1 to 900000."}
                (cond-> {:action "navigate" :url url :raw-input raw-url}
                  interactive? (assoc :interactive true)
                  screenshot?  (assoc :screenshot true)
                  ss-path      (assoc :screenshot-path (resolve-path ss-path))
                  vp-w         (assoc :viewport-width vp-w :viewport-height vp-h)
                  ;; The daemon budget must outlast the load wait.
                  load-timeout (assoc :timeout load-timeout
                                 :budget_ms (min 900000 (+ (long load-timeout) 5000))))))

          ;; Snapshot (with filter options)
            "snapshot" (let [snap-flags (set cmd-args)]
                         (cond-> {:action "snapshot"}
                           (or (snap-flags "-i") (snap-flags "--interactive"))
                           (assoc :interactive true)
                           (or (snap-flags "-c") (snap-flags "--compact"))
                           (assoc :compact true)
                           (or (snap-flags "-C") (snap-flags "--cursor"))
                           (assoc :cursor true)
                           (or (snap-flags "-F") (snap-flags "--flat"))
                           (assoc :flat true)
                         ;; Parse -d N
                           (some #{"-d" "--depth"} cmd-args)
                           (assoc :depth (let [v    (vec cmd-args)
                                               idx1 (long (.indexOf ^java.util.List v "-d"))
                                               idx2 (long (.indexOf ^java.util.List v "--depth"))
                                               idx  (long (cond (>= idx1 0) idx1
                                                                (>= idx2 0) idx2
                                                                :else -1))]
                                           (when (>= idx 0)
                                             (try (Integer/parseInt (nth cmd-args (inc idx)))
                                                  (catch Exception _ nil)))))
                         ;; Parse -s <sel>
                           true
                           (assoc-flag-value cmd-args scope-flags :selector)
                         ;; Parse --max-nodes <n>: the capture's own element budget.
                           (some #{"--max-nodes"} cmd-args)
                           (assoc :max_nodes (let [v   (vec cmd-args)
                                                   idx (long (.indexOf ^java.util.List v "--max-nodes"))]
                                               (when (>= idx 0)
                                                 (some-> (nth cmd-args (inc idx) nil) parse-long))))
                           (or (snap-flags "-a") (snap-flags "--all"))
                           (assoc :all true)
                           (or (snap-flags "-S") (snap-flags "--styles"))
                           (assoc :styles true)
                           (snap-flags "--minimal")
                           (assoc :styles_detail "minimal")
                           (snap-flags "--max")
                           (assoc :styles_detail "max")
                           (snap-flags "--no-network")
                           (assoc :no_network true)
                           (snap-flags "--no-console")
                           (assoc :no_console true)
                           (snap-flags "--network")
                           (assoc :network true)
                           (snap-flags "--console")
                           (assoc :console true)))

          ;; Click (iOS also accepts absolute screen coordinates)
            "click"    (let [pos  (vec (remove #(str/starts-with? % "-") cmd-args))
                             x    (some-> (first pos) parse-long)
                             y    (some-> (second pos) parse-long)]
                         (cond
                           (empty? pos)
                           {:error "click needs a selector or @ref."}

                           :else
                           (cond-> (if (and x y (= 2 (count pos)))
                                     {:action "click" :x x :y y}
                                     {:action "click" :selector (first pos)})
                             (some #{"--new-tab"} cmd-args) (assoc :new-tab true))))
            "dblclick"  {:action "dblclick" :selector (first cmd-args)}

          ;; Download
            "download" (let [[selector save-path] cmd-args
                             timeout-ms (:timeout flags)]
                         (cond-> {:action "download" :selector selector :save-path (resolve-path save-path)}
                           timeout-ms (assoc :timeout-ms timeout-ms)))

          ;; Input
            "fill"     {:action "fill"
                        :selector (first cmd-args)
                        :value (str/join " " (rest cmd-args))}
            "type"     {:action "type"
                        :selector (first cmd-args)
                        :text (str/join " " (rest cmd-args))}
            "clear"    {:action "clear" :selector (first cmd-args)}

          ;; Keyboard (+ aliases)
            ("press" "key")
            (if (>= (count cmd-args) 2)
              {:action "press" :selector (first cmd-args) :key (second cmd-args)}
              {:action "press" :key (first cmd-args)})

            "keydown"  {:action "keydown" :key (first cmd-args)}
            "keyup"    {:action "keyup" :key (first cmd-args)}

          ;; Keyboard sub-commands (type with real keystrokes / insert text
          ;; without key events — no selector, acts on current focus)
            "keyboard" (let [sub (first cmd-args)
                             txt (str/join " " (rest cmd-args))]
                         (case sub
                           "type"       {:action "keyboard_type" :text txt}
                           "inserttext" {:action "keyboard_inserttext" :text txt}
                           "hide"       {:action "keyboard_hide"}
                           {:error (str "Unknown keyboard command: " sub)}))

          ;; Window
            "window"   (let [sub (first cmd-args)]
                         (case sub
                           "new" {:action "window_new"}
                           {:error (str "Unknown window command: " sub)}))

          ;; Mouse
            "hover"    {:action "hover" :selector (first cmd-args)}

            "mouse"    (let [sub (first cmd-args)]
                         (case sub
                           "move"  {:action "mouse_move"
                                    :x (Double/parseDouble (second cmd-args))
                                    :y (Double/parseDouble (nth cmd-args 2))}
                           "down"  {:action "mouse_down"
                                    :button (or (second cmd-args) "left")}
                           "up"    {:action "mouse_up"
                                    :button (or (second cmd-args) "left")}
                           "wheel" {:action "mouse_wheel"
                                    :deltaY (Double/parseDouble (second cmd-args))
                                    :deltaX (if (nth cmd-args 2 nil)
                                              (Double/parseDouble (nth cmd-args 2))
                                              0.0)}
                           {:error (str "Unknown mouse command: " sub)}))

          ;; Checkbox
            "check"    {:action "check" :selector (first cmd-args)}
            "uncheck"  {:action "uncheck" :selector (first cmd-args)}

          ;; Select
            "select"   {:action "select"
                        :selector (first cmd-args)
                        :values (vec (rest cmd-args))}

          ;; Focus
            "focus"    {:action "focus" :selector (first cmd-args)}

          ;; Scroll (+ aliases)
            "scroll"   (let [scroll-flags (set cmd-args)
                             smooth?   (or (scroll-flags "--smooth") (scroll-flags "-S"))
                             ;; Parse --in <selector> for element scrolling
                             in-idx    (let [v    (vec cmd-args)
                                             idx1 (long (.indexOf ^java.util.List v "--in"))]
                                         (when (>= idx1 0)
                                           (nth cmd-args (inc idx1) nil)))
                             ;; Positional args: direction [amount] [@selector]
                             pos-args  (remove #(or (str/starts-with? % "-")
                                                  (= % (str in-idx))) cmd-args)
                             direction (or (first pos-args) "down")
                             rest-pos  (rest pos-args)
                             ;; Check if second positional is a number or selector
                             second-arg (first rest-pos)
                             amount    (if second-arg
                                         (try (Integer/parseInt second-arg)
                                              (catch Exception _ 500))
                                         500)
                             ;; Third positional as selector, or second if it's not a number
                             sel       (or in-idx
                                         (let [third (second rest-pos)]
                                           (when (and third (or (str/starts-with? third "@")
                                                              (str/starts-with? third "#")
                                                              (str/starts-with? third ".")))
                                             third))
                                           ;; If second-arg wasn't a number, it's a selector
                                         (when (and second-arg
                                                 (not (try (Integer/parseInt second-arg) true
                                                           (catch Exception _ false)))
                                                 (or (str/starts-with? second-arg "@")
                                                   (str/starts-with? second-arg "#")
                                                   (str/starts-with? second-arg ".")))
                                           second-arg))]
                         (cond-> {:action "scroll" :direction direction :amount amount}
                           smooth? (assoc :smooth true)
                           sel     (assoc :selector sel)))

            ("scrollintoview" "scrollinto")
            {:action "scrollintoview" :selector (first cmd-args)}

          ;; Drag & Upload
            "drag"     (let [positional (remove #(str/starts-with? % "-") cmd-args)
                             v          (vec cmd-args)]
                         (cond-> {:action "drag"
                                  :source (first positional)
                                  :target (second positional)}
                           (some #{"--force"} cmd-args)
                           (assoc :force true)
                           (some #{"--steps"} cmd-args)
                           (assoc :steps (let [idx (long (.indexOf ^java.util.List v "--steps"))]
                                           (when (>= idx 0)
                                             (try (Integer/parseInt (nth cmd-args (inc idx)))
                                                  (catch Exception _ nil)))))
                           (some #{"--timeout"} cmd-args)
                           (assoc :timeout (let [idx (long (.indexOf ^java.util.List v "--timeout"))]
                                             (when (>= idx 0)
                                               (try (Double/parseDouble (nth cmd-args (inc idx)))
                                                    (catch Exception _ nil)))))))

            "drag-by"  (let [positional (remove #(str/starts-with? % "-") cmd-args)
                             v          (vec cmd-args)]
                         (cond-> {:action    "drag-by"
                                  :selector  (first positional)
                                  :dx        (try (Double/parseDouble (second positional))
                                                  (catch Exception _ 0))
                                  :dy        (try (Double/parseDouble (nth positional 2))
                                                  (catch Exception _ 0))}
                           (some #{"--steps"} cmd-args)
                           (assoc :steps (let [idx (long (.indexOf ^java.util.List v "--steps"))]
                                           (when (>= idx 0)
                                             (try (Integer/parseInt (nth cmd-args (inc idx)))
                                                  (catch Exception _ nil)))))))

            "upload"   {:action "upload"
                        :selector (first cmd-args)
                        :files (mapv resolve-path (rest cmd-args))}

          ;; Screenshot
            "screenshot" (let [scope-at (set (keep-indexed (fn [^long i arg] (when (some #{arg} scope-flags) (inc i))) cmd-args))
                               path-args (keep-indexed (fn [i arg] (when-not (or (scope-at i) (str/starts-with? arg "-")) arg)) cmd-args)
                               path      (first path-args)
                               full?     (some #{"-f" "--full-page" "--full"} cmd-args)
                               viewport? (some #{"--viewport"} cmd-args)]
                           (cond
                             (and full? viewport?)
                             {:error "--viewport and --full-page cannot be combined"}

                             (and path (not (re-find #"(?i)\.(?:png|jpe?g)$" path)))
                             {:error "The screenshot argument is an output path. Use a path that ends in .png, .jpg or .jpeg, or omit it."}

                             :else
                             (cond-> (assoc-flag-value {:action "screenshot"} cmd-args scope-flags :scope)
                                (some #{"--all"} cmd-args) (assoc :all true)
                               path (assoc :path (resolve-path path))
                               full? (assoc :fullPage true)
                               viewport? (assoc :viewport true)
                               (some #{"--crop-to-content"} cmd-args)
                               (assoc :cropToContent true)
                               ;; --annotate returns :annotated {:count :entries}
                               ;; to map visual labels back to snapshot refs.
                               (some #{"-a" "--annotate"} cmd-args)
                               (assoc :annotate true)
                               (some #{"--no-badges"} cmd-args)
                               (assoc :show-badges false)
                               (some #{"--dimensions" "--dims"} cmd-args)
                               (assoc :show-dimensions true)
                               (some #{"--no-boxes"} cmd-args)
                               (assoc :show-boxes false)
                               (some #{"--text"} cmd-args)
                               (assoc :show-text true))))

          ;; Annotate (inject overlays onto the page for visible elements)
            "annotate" (cond-> {:action "annotate"}
                         (some #{"-f" "--full"} cmd-args)
                         (assoc :full-page true)
                         (some #{"--no-badges"} cmd-args)
                         (assoc :show-badges false)
                         (some #{"--dimensions" "--dims"} cmd-args)
                         (assoc :show-dimensions true)
                         (some #{"--no-boxes"} cmd-args)
                         (assoc :show-boxes false)
                         (some #{"--text"} cmd-args)
                         (assoc :show-text true)
                         ;; Parse -s <selector-or-ref>
                         true
                         (assoc-flag-value cmd-args scope-flags :selector))

          ;; Unannotate (remove overlays from the page)
            "unannotate" {:action "unannotate"}

          ;; Survey (full-page screenshot sweep)
            "survey" (cond-> {:action "survey"}
                       (some #{"-a" "--annotate"} cmd-args) (assoc :annotate true)
                       true
                       (assoc-flag-value cmd-args ["-o" "--output-dir"] :output-dir)
                       (some #{"--overlap"} cmd-args)
                       (assoc :overlap (let [idx (long (.indexOf ^java.util.List (vec cmd-args) "--overlap"))]
                                         (when (>= idx 0) (Long/parseLong (nth cmd-args (inc idx) "0")))))
                       (some #{"--max-frames"} cmd-args)
                       (assoc :max-frames (let [idx (long (.indexOf ^java.util.List (vec cmd-args) "--max-frames"))]
                                            (when (>= idx 0) (Long/parseLong (nth cmd-args (inc idx) "50"))))))

            "markdownify" (let [args-v    (vec cmd-args)
                                flag-val  (fn [flag]
                                            (let [i (.indexOf ^java.util.List args-v flag)]
                                              (when (>= i 0) (nth args-v (inc i) nil))))
                                url-val   (flag-val "--url")
                                file-val  (flag-val "--file")
                                input-val (flag-val "--input")
                                title?    (not (some #{"--no-title"} cmd-args))
                                readable? (not (some #{"--full"} cmd-args))]
                            (cond-> {:action "markdownify"}
                              url-val   (assoc :url url-val)
                              file-val  (assoc :file (resolve-path file-val))
                              input-val (assoc :input input-val)
                              true      (assoc :title title?)
                              true      (assoc :readable readable?)))

          ;; Routes (link extraction)
            "routes" (cond-> {:action "routes"}
                       (some #{"--internal" "--internal-only"} cmd-args) (assoc :internal-only true)
                       (some #{"--visible" "--visible-only"} cmd-args) (assoc :visible-only true))

          ;; Inspect (interactive snapshot with styles - agent view)
            "inspect" (cond-> {:action "inspect"}
                        true
                        (assoc-flag-value cmd-args scope-flags :scope)
                        (some #{"--minimal"} cmd-args) (assoc :style-detail "minimal")
                        (some #{"--max"} cmd-args) (assoc :style-detail "max"))

          ;; Overview (annotated full-page screenshot)
            "overview" (let [;; A scope value such as `#main` or `@e1` is not the path.
                             scope-at  (set (keep-indexed (fn [^long i arg] (when (some #{arg} scope-flags) (inc i))) cmd-args))
                             path      (first (keep-indexed (fn [i ^String arg]
                                                              (when-not (or (str/starts-with? arg "-") (scope-at i)) arg))
                                                cmd-args))]
                         (cond-> {:action "overview"}
                           path (assoc :path (resolve-path path))
                           (some #{"-a" "--all"} cmd-args) (assoc :all true)
                           (some #{"--no-badges"} cmd-args) (assoc :show-badges false)
                           (some #{"--dimensions" "--dims"} cmd-args) (assoc :show-dimensions true)
                           (some #{"--no-boxes"} cmd-args) (assoc :show-boxes false)
                           (some #{"--text"} cmd-args) (assoc :show-text true)
                           true
                           (assoc-flag-value cmd-args scope-flags :scope)))

          ;; Debug (page diagnostic snapshot)
            "debug" (cond-> {:action "debug"}
                      (some #{"--clear"} cmd-args) (assoc :clear true))

          ;; Emulate (device emulation + annotated overview)
            "emulate" (let [;; First non-flag arg is the device name, second is optional path
                            non-flag (remove #(str/starts-with? % "-") cmd-args)
                            device   (first non-flag)
                            path     (second non-flag)]
                        (when-not device
                          (throw (ex-info "emulate requires a device name. Usage: spel emulate 'iPhone 14'" {})))
                        (cond-> {:action "emulate" :device device}
                          path (assoc :path (resolve-path path))
                          (some #{"-a" "--all"} cmd-args) (assoc :all true)
                          (some #{"--no-badges"} cmd-args) (assoc :show-badges false)
                          (some #{"--dimensions" "--dims"} cmd-args) (assoc :show-dimensions true)
                          (some #{"--no-boxes"} cmd-args) (assoc :show-boxes false)
                          (some #{"--text"} cmd-args) (assoc :show-text true)))

;; PDF
            "pdf"      {:action "pdf" :path (resolve-path (or (first cmd-args) "page.pdf"))}

          ;; DevTools — print the Chrome DevTools URL for the active page so
          ;; the user can open it in a browser (CDP mode only).
            "devtools" {:action "devtools"}

          ;; Profiles — list available Chrome profiles on this machine so the
          ;; user can pick one for `--profile <name>`.
            "profiles" {:action "profiles"}

          ;; Auth vault — encrypted credential store with form-fill login.
          ;; `auth save NAME --url URL --username USER --password-stdin`
          ;; `auth login NAME` / `auth list` / `auth delete NAME`
            "auth"     (let [sub  (first cmd-args)
                             name (second cmd-args)
                             args-v (vec cmd-args)
                             flag-val (fn [flag]
                                        (let [i (.indexOf ^java.util.List args-v flag)]
                                          (when (>= i 0) (nth args-v (inc i) nil))))]
                         (case sub
                           "save"   (let [stdin? (some #{"--password-stdin"} cmd-args)
                                          password (when stdin? (str/trim (slurp *in*)))]
                                      (when-not stdin?
                                        (throw (ex-info "auth save requires --password-stdin (read password from stdin)" {})))
                                      {:action   "auth_save"
                                       :name     name
                                       :url      (flag-val "--url")
                                       :username (flag-val "--username")
                                       :password password})
                           "login"  {:action "auth_login" :name name}
                           "list"   {:action "auth_list"}
                           "delete" {:action "auth_delete" :name name}
                           {:error (str "Unknown auth command: " (or sub "<none>")
                                     ". Use: save | login | list | delete")}))

          ;; Batch (multi-command flow from stdin JSON). The action is handled
          ;; specially in run-cli! — this parse result is a marker carrying the
          ;; flags (--bail), not a daemon command.
            "batch"    {:action "batch"
                        :bail (boolean (some #{"--bail"} cmd-args))}

          ;; JavaScript
            "eval-js"  (let [base64?  (some #{"-b" "--base64"} cmd-args)
                             stdin?   (some #{"--stdin"} cmd-args)
                             js-args  (remove #(#{"-b" "--base64" "--stdin"} %) cmd-args)]
                         (cond-> {:action "evaluate"
                                  :script (str/join " " js-args)}
                           base64? (assoc :base64 true)
                           stdin?  (assoc :stdin true)))

          ;; Navigation
            "back"     {:action "back"}
            "forward"  {:action "forward"}
            "reload"   {:action "reload"}

          ;; Wait (enhanced with --text, --url, --fn, --load)
            "wait"     (let [wait-args (vec cmd-args)
                             ;; Issue #193: a flag without its value threw an
                             ;; uncaught IndexOutOfBoundsException, ignoring --json.
                             by-flag   (fn [flag k]
                                         (if-let [v (get wait-args (inc (long (.indexOf ^java.util.List wait-args flag))))]
                                           {:action "wait" k v}
                                           {:error (str "wait " flag " needs a value.")}))]
                         (cond
                           (some #{"--text"} wait-args) (by-flag "--text" :text)
                           (some #{"--url"} wait-args)  (by-flag "--url" :url)
                           (some #{"--fn"} wait-args)   (by-flag "--fn" :function)
                           (some #{"--load"} wait-args) (by-flag "--load" :state)

                           (nil? (first wait-args))
                           {:action "wait" :state "load"}

                           (re-matches #"\d+" (first wait-args))
                           {:action "wait" :timeout (Integer/parseInt (first wait-args))}

                           :else
                           (cond-> {:action "wait" :selector (first wait-args)}
                             (:timeout flags) (assoc :timeout-ms (:timeout flags)))))

          ;; Tabs
            "tab"      (let [sub (first cmd-args)]
                         (case sub
                           "new"   (cond-> {:action "tab_new"}
                                     (second cmd-args) (assoc :url (second cmd-args)))
                           "list"  {:action "tab_list"}
                           "close" {:action "tab_close"}
                           (nil)   {:action "tab_list"}
                           (cond
                             ;; A position in the browser's own tab list — it shifts
                             ;; the moment any tab before it closes.
                             (re-matches #"\d+" sub)
                             {:action "tab_switch" :index (Integer/parseInt sub)}

                             ;; The stable id `spel tab list` prints and every console,
                             ;; error and network entry carries.
                             (re-matches #"t\d+" sub)
                             {:action "tab_switch" :tab sub}

                             :else
                             {:error (str "Unknown tab selector '" sub "'. Use `spel tab list`, "
                                       "`spel tab <n>` for a position or `spel tab t<n>` for a stable id.")})))

          ;; Getters (extended with value, attr, count, box)
            "get"      (let [what (first cmd-args)
                             sel  (second cmd-args)]
                         (case what
                           "text"      {:action "get_text" :selector sel}
                           "url"       {:action "url"}
                           "title"     {:action "title"}
                           "html"      {:action "content" :selector sel}
                           "value"     {:action "get_value" :selector sel}
                           "attribute" {:action "get_attribute"
                                        :selector sel
                                        :attribute (nth cmd-args 2 nil)}
                           "attr"      {:action "get_attribute"
                                        :selector sel
                                        :attribute (nth cmd-args 2 nil)}
                           "count"     {:action "get_count" :selector sel}
                           "box"       {:action "get_box" :selector sel}
                           {:action "url"}))

          ;; State checks
            "is"       (let [what (first cmd-args)
                             sel  (second cmd-args)]
                         (case what
                           "visible" {:action "is_visible" :selector sel}
                           "enabled" {:action "is_enabled" :selector sel}
                           "checked" {:action "is_checked" :selector sel}
                           {:error (str "Unknown check: " what)}))

          ;; Count / Bounding box
            "count"    {:action "count" :selector (first cmd-args)}
            "bbox"     {:action "bounding_box" :selector (first cmd-args)}

          ;; Highlight
            "highlight" {:action "highlight" :selector (first cmd-args)}

          ;; Find (semantic locators)
          ;; Supports explicit types: role, text, label, placeholder, alt, title, testid, first, last, nth
          ;; Unknown types are treated as ARIA role shortcuts:
          ;;   spel find link click      → spel find role link click
          ;;   spel find button          → spel find role button
          ;;   spel find heading text    → spel find role heading text
            "find"     (let [args     (vec cmd-args)
                             known-types #{"role" "text" "label" "placeholder" "alt" "title" "testid" "first" "last" "nth"}
                           ;; --name <text> and --exact can stand at any place, so
                           ;; take them out before the positions are read.
                             name-idx (long (.indexOf ^java.util.List args "--name"))
                             name-val (when (>= name-idx 0)
                                        (nth args (inc name-idx) nil))
                             exact?   (some #{"--exact"} args)
                             pos      (vec (keep-indexed
                                             (fn [i a]
                                               (when-not (or (= a "--exact")
                                                           (and (>= name-idx 0)
                                                             (<= name-idx (long i) (inc name-idx))))
                                                 a))
                                             args))
                             by       (first pos)
                           ;; nth:        nth <n> <sel> [action] [value]
                           ;; known type: <by> <value> [action] [value]
                           ;; any other:  an ARIA role, <role> [action] [value]
                             find-map (cond
                                        (= by "nth")
                                        {:action "find" :by "nth" :value (nth pos 1 nil)
                                         :selector (nth pos 2 nil)
                                         :find_action (nth pos 3 nil)
                                         :find_value (nth pos 4 nil)}

                                        (contains? known-types by)
                                        {:action "find" :by by :value (nth pos 1 nil)
                                         :find_action (nth pos 2 nil)
                                         :find_value (nth pos 3 nil)}

                                        :else
                                        {:action "find" :by "role" :value by
                                         :find_action (nth pos 1 nil)
                                         :find_value (nth pos 2 nil)})]
                         (cond-> find-map
                           (nil? (:find_value find-map)) (dissoc :find_value)
                           name-val (assoc :name name-val)
                           exact?   (assoc :exact true)))

          ;; Browser settings
            "set"      (let [sub (first cmd-args)]
                         (case sub
                           "viewport"    {:action "set_viewport"
                                          :width (Integer/parseInt (second cmd-args))
                                          :height (Integer/parseInt (nth cmd-args 2))}
                           "device"      {:action "set_device"
                                          :device (str/join " " (rest cmd-args))}
                           "geo"         {:action "set_geo"
                                          :latitude (Double/parseDouble (second cmd-args))
                                          :longitude (Double/parseDouble (nth cmd-args 2))}
                           "offline"     {:action "set_offline"
                                          :enabled (not= "off" (second cmd-args))}
                           "headers"     {:action "set_headers"
                                          :headers (json/read-json (second cmd-args))}
                           "credentials" {:action "set_credentials"
                                          :username (second cmd-args)
                                          :password (nth cmd-args 2)}
                           "media"       {:action "set_media"
                                          :colorScheme (second cmd-args)}
                           {:error (str "Unknown set command: " sub)}))

          ;; Cookies
            "cookies"  (let [sub (first cmd-args)]
                         (case sub
                           "set"   {:action "cookies_set"
                                    :name (second cmd-args)
                                    :value (nth cmd-args 2)}
                           "clear" {:action "cookies_clear"}
                           (nil)   {:action "cookies_get"}
                           {:action "cookies_get"}))

          ;; Storage
            "storage"  (let [st   (first cmd-args)   ;; "local" or "session"
                             sub  (second cmd-args)]
                         (case sub
                           "set"   {:action "storage_set"
                                    :type st
                                    :key (nth cmd-args 2)
                                    :value (nth cmd-args 3)}
                           "clear" {:action "storage_clear" :type st}
                           (nil)   {:action "storage_get" :type st}
                         ;; sub is a key name
                           {:action "storage_get" :type st :key sub}))

          ;; Network
            "network"  (let [sub (first cmd-args)
                             arg (second cmd-args)]
                         (cond
                           ;; spel network get @n1
                           (= sub "get")
                           {:action "network_get_ref" :ref arg}

                           ;; spel network (no args) → list recent entries
                           (nil? sub)
                           {:action "network_list"}

                           :else
                           (case sub
                             "route"    (let [url       (second cmd-args)
                                              rest-args (set (drop 2 cmd-args))
                                              abort?    (rest-args "--abort")
                                              body-idx  (long (.indexOf ^java.util.List (vec cmd-args) "--body"))
                                              body      (when (>= body-idx 0)
                                                          (nth cmd-args (inc body-idx) nil))]
                                          (cond-> {:action "network_route" :url url}
                                            abort? (assoc :action_type "abort" :action "network_route")
                                            body   (assoc :action_type "fulfill" :body body)
                                            (not (or abort? body)) (assoc :action_type "continue")))
                             "unroute"  (let [url (second cmd-args)]
                                          ;; `unroute all` and a bare `unroute` both mean
                                          ;; EVERY route: the daemon reads a missing url
                                          ;; that way, and the cdp_route_lock hint tells
                                          ;; the user to run exactly `network unroute all`.
                                          (cond-> {:action "network_unroute"}
                                            (and url (not= "all" url)) (assoc :url url)))
                             "requests" (let [args-v    (vec cmd-args)
                                              flag-val  (fn [flag]
                                                          (let [i (long (.indexOf ^java.util.List args-v flag))]
                                                            (when (>= i 0) (nth args-v (inc i) nil))))]
                                           (cond-> {:action "network_requests"}
                                             (some #{"--all" "-a"} args-v) (assoc :all true)
                                            (flag-val "--filter") (assoc :filter (flag-val "--filter"))
                                            (flag-val "--type")   (assoc :type   (flag-val "--type"))
                                            (flag-val "--method") (assoc :method (flag-val "--method"))
                                            (flag-val "--status") (assoc :status (flag-val "--status"))))
                             "clear"    (cond-> {:action "network_clear"}
                                          (some #{"--all" "-a"} cmd-args) (assoc :all true))
                             ;; `network har start [path]` / `network har stop`.
                             ;; Uses context recreation to apply recordHar at
                             ;; context-create time (Playwright constraint).
                             "har"      (let [har-sub  (second cmd-args)
                                              rest-args (drop 2 cmd-args)
                                              positional (filterv #(not (str/starts-with? % "-")) rest-args)]
                                          (case har-sub
                                            "start" (cond-> {:action "har_start"}
                                                      (first positional) (assoc :path (resolve-path (first positional)))
                                                      (some #{"--omit-content"} rest-args) (assoc :omit-content true)
                                                      (let [idx (.indexOf ^java.util.List (vec rest-args) "--url-filter")]
                                                        (and (>= idx 0) (nth rest-args (inc idx) nil)))
                                                      (assoc :url-filter
                                                        (let [idx (.indexOf ^java.util.List (vec rest-args) "--url-filter")]
                                                          (nth rest-args (inc idx) nil))))
                                            "stop"  {:action "har_stop"}
                                            {:error (str "Unknown network har command: " (or har-sub "<none>"))}))
                             {:error (str "Unknown network command: " sub)})))

          ;; Frames
            "frame"    (let [sel (first cmd-args)]
                         (case sel
                           "list" {:action "frame_list"}
                           "main" {:action "frame_switch" :selector "main"}
                           (nil)  {:action "frame_switch" :selector "main"}
                           {:action "frame_switch" :selector sel}))

          ;; Dialogs
            "dialog"   (let [sub (first cmd-args)]
                         (case sub
                           "accept"  (cond-> {:action    "dialog_accept"
                                              :text      (first (remove #{"--next"} (rest cmd-args)))
                                              :issued_at (process-started-ms)}
                                       (some #{"--next"} cmd-args) (assoc :next true))
                           "dismiss" (cond-> {:action "dialog_dismiss" :issued_at (process-started-ms)}
                                       (some #{"--next"} cmd-args) (assoc :next true))
                           "status"  {:action "dialog_status"}
                           {:error (str "Unknown dialog command: " sub)}))

          ;; Debug: trace, console, errors
            "trace"    (let [sub (first cmd-args)]
                         (case sub
                           "start" {:action "trace_start"
                                    :name (second cmd-args)}
                           "stop"  {:action "trace_stop"
                                    :path (resolve-path (or (second cmd-args) "trace.zip"))}
                           {:error (str "Unknown trace command: " sub)}))

            "console"  (let [args-set (set cmd-args)
                             all?     (or (args-set "--all") (args-set "-a"))
                             rest-args (remove #{"--all" "-a"} cmd-args)
                             sub      (first rest-args)
                             arg      (second rest-args)]
                         (cond
                           ;; spel console get @c1
                           (= sub "get")
                           {:action "console_get_ref" :ref arg}

                           ;; spel console (no args) → the tab this session is on
                           (nil? sub)
                           (cond-> {:action "console_list"}
                             all? (assoc :all true))

                           :else
                           (case sub
                             ("clear" "--clear") (cond-> {:action "console_clear"}
                                                   all? (assoc :all true))
                             (cond-> {:action "console_get"}
                               all? (assoc :all true)))))

          ;; Action Log
            "action-log" (let [args-set  (set cmd-args)
                               srt?     (args-set "--srt")
                               clear?   (args-set "--clear")
                               ;; Parse -o / --output flag value
                               args-v   (vec cmd-args)
                               out-idx  (long (max (long (.indexOf ^java.util.List args-v "-o"))
                                                (long (.indexOf ^java.util.List args-v "--output"))))
                               out-path (when (>= out-idx 0) (nth args-v (inc out-idx) nil))]
                           (cond
                             clear?
                             {:action "action_log_clear"}

                             srt?
                             (cond-> {:action "action_log_srt"}
                               out-path (assoc :_output_file (resolve-path out-path)))

                             :else
                             (cond-> {:action "action_log"}
                               out-path (assoc :_output_file (resolve-path out-path)))))

            "errors"   (let [args-set (set cmd-args)
                             all?     (or (args-set "--all") (args-set "-a"))
                             sub      (first (remove #{"--all" "-a"} cmd-args))]
                         (cond-> (case sub
                                   "clear"   {:action "errors_clear"}
                                   "--clear" {:action "errors_get" :clear true}
                                   {:action "errors_get"})
                           all? (assoc :all true)))

          ;; Pages
            "pages"    (let [sub (first cmd-args)
                             arg (second cmd-args)]
                         (cond
                           (= sub "get")
                           {:action "pages_get_ref" :ref arg}
                           :else
                           {:action "pages_list"}))

          ;; State management
            "state"    (let [sub     (first cmd-args)
                             ;; The daemon's directory is the one it started in,
                             ;; not the caller's (issue #174).
                             default (str "state-" (or (:session flags) "default") ".json")
                             dir     (resolve-path ".")]
                         (case sub
                           "save"   {:action "state_save" :path (resolve-path (or (second cmd-args) default))}
                           "load"   {:action "state_load" :path (resolve-path (or (second cmd-args) default))}
                           "list"   {:action "state_list" :dir dir}
                           "show"   {:action "state_show" :file (resolve-path (second cmd-args))}
                           "rename" {:action "state_rename"
                                     :old_name (resolve-path (second cmd-args))
                                     :new_name (resolve-path (nth cmd-args 2 nil))}
                           "clear"  (if (some #{"--all"} cmd-args)
                                      {:action "state_clear" :all true :dir dir}
                                      {:action "state_clear" :name (resolve-path (or (second cmd-args) default))})
                           "clean"  (let [idx (long (.indexOf ^java.util.List (vec cmd-args) "--older-than"))]
                                      {:action "state_clean" :dir dir
                                       :older_than_days (when (>= idx 0)
                                                          (try (Integer/parseInt (nth cmd-args (inc idx)))
                                                               (catch Exception _ 30)))})
                           {:error (str "Unknown state command: " sub)}))

          ;; Sessions
            "session"  (if (= "list" (first cmd-args))
                         {:action "session_list"}
                         (cond-> {:action "session_info"}
                           (or (:auto-connect flags) (:cdp flags))
                           (assoc :connect true)))

          ;; Logs — one log file per session, shared by CLI and daemon
            "logs"     (let [v (vec cmd-args)
                             idx (long (max (long (.indexOf ^java.util.List v "-n"))
                                         (long (.indexOf ^java.util.List v "--lines"))))]
                         {:action "logs"
                          :lines  (when (>= idx 0)
                                    (some-> (nth v (inc idx) nil) str parse-long))
                          :follow (boolean (some #{"-f" "--follow"} cmd-args))
                          :path   (boolean (some #{"--path"} cmd-args))
                          :clear  (boolean (some #{"--clear"} cmd-args))})

          ;; Connect CDP
            "connect"  {:action "connect" :url (first cmd-args)}

          ;; CDP lifecycle
            "cdp"      (let [sub (first cmd-args)]
                         (case sub
                           "disconnect" {:action "cdp_disconnect"}
                           "reconnect"  {:action "cdp_reconnect" :url (second cmd-args)}
                           {:error (str "Unknown cdp command: " sub)}))

          ;; Daemon lifecycle diagnostics
            "health"   {:action "health"}
            "cancel"   {:action "cancel" :id (or (first cmd-args) "all")}
            "kill"     (cond-> {:action "kill"}
                         (some #{"--all-sessions" "--all"} cmd-args)
                         (assoc :all-sessions true))

          ;; Utility: free local TCP port
            "find-free-port" {:action "find_free_port"}

          ;; Styles
            "styles"   (let [sel  (first cmd-args)
                             full (some #{"--full"} cmd-args)]
                         (cond-> {:action "get_styles" :selector sel}
                           full (assoc :full true)))

          ;; Clipboard
            "clipboard" (let [sub (first cmd-args)]
                          (case sub
                            "copy"  {:action "clipboard_copy" :text (second cmd-args)}
                            "read"  {:action "clipboard_read"}
                            "paste" {:action "clipboard_paste"}
                            {:error (str "Unknown clipboard command: " sub)}))

          ;; Diff
            "diff"     (let [sub (first cmd-args)]
                         (case sub
                           "snapshot" (let [args-v    (vec cmd-args)
                                            bl-idx   (long (.indexOf ^java.util.List args-v "--baseline"))
                                            baseline (when (>= bl-idx 0) (nth args-v (inc bl-idx) nil))
                                            content  (when baseline (slurp baseline))]
                                        (cond-> {:action "diff_snapshot"}
                                          content (assoc :baseline content)
                                          (some #{"--compact" "-c"} cmd-args) (assoc :compact true)
                                          (some #{"--no-network"} cmd-args) (assoc :no-network true)
                                          (some #{"--no-console"} cmd-args) (assoc :no-console true)))
                           "screenshot" {:action "diff_screenshot"
                                         :baseline (let [args (rest cmd-args)
                                                         idx (.indexOf ^java.util.List (vec args) "--baseline")]
                                                     (resolve-path (when (>= idx 0) (nth args (inc idx)))))
                                         :threshold (let [args (rest cmd-args)
                                                          idx (.indexOf ^java.util.List (vec args) "--threshold")]
                                                      (when (>= idx 0) (nth args (inc idx))))
                                         :path (let [args (rest cmd-args)
                                                     idx (.indexOf ^java.util.List (vec args) "-o")]
                                                 (resolve-path (when (>= idx 0) (nth args (inc idx)))))}
                           ;; `diff url V1 V2 [--screenshot] [--wait-until STATE] [--selector SEL]`
                           ;; Orchestrates two navigations + snapshot diff in one call.
                           "url" (let [rest-args  (vec (rest cmd-args))
                                       positional (filterv #(not (str/starts-with? % "-")) rest-args)
                                       wait-idx   (.indexOf ^java.util.List rest-args "--wait-until")
                                       sel-idx    (.indexOf ^java.util.List rest-args "--selector")
                                       thr-idx    (.indexOf ^java.util.List rest-args "--threshold")]
                                   (cond
                                     (< (count positional) 2)
                                     {:error "diff url requires two URLs: spel diff url <v1> <v2>"}

                                     :else
                                     (cond-> {:action "diff_url"
                                              :url1 (nth positional 0)
                                              :url2 (nth positional 1)}
                                       (some #{"--screenshot"} rest-args) (assoc :screenshot true)
                                       (>= wait-idx 0) (assoc :wait-until (nth rest-args (inc wait-idx) nil))
                                       (>= sel-idx 0)  (assoc :selector (nth rest-args (inc sel-idx) nil))
                                       (>= thr-idx 0)  (assoc :threshold (nth rest-args (inc thr-idx) nil)))))
                           {:error (str "Unknown diff command: " sub)}))

          ;; Device emulation preset discovery. Provider-specific device
          ;; discovery is intentionally SCI-first.
            "device"
            (let [sub (first cmd-args)]
              (case sub
                "list" (if (= "ios" (:provider flags))
                         {:error (str "iOS device discovery is available through SCI: "
                                   "(spel/ios-devices)")}
                         {:action "device_list"})
                {:error (str "Unknown device command: " sub ". Usage: spel device list")}))

          ;; Close (+ aliases)
            ("close" "quit" "exit")
            (cond-> {:action "close"}
              (some #{"--all-sessions" "--all"} cmd-args)
              (assoc :all-sessions true))

          ;; Install
            "install"  {:action "install"
                        :with-deps (some #{"--with-deps"} cmd-args)}

          ;; Inspector — launch Playwright Inspector (passthrough to Playwright CLI)
            "inspector" {:action "inspector"
                         :cli-args cmd-args}

          ;; Show-trace — launch Trace Viewer (passthrough to Playwright CLI)
            "show-trace" {:action "show-trace"
                          :cli-args cmd-args}

          ;; Removed iOS orchestration commands point to their SCI replacement.
            "ios-doctor"
            {:error (str "Unknown command: " cmd ". iOS diagnostics are available in SCI: "
                      "spel eval-sci '(spel/ios-doctor)'.")}

          ;; No command given
            (nil)      {:error "No command specified. Run with --help for usage."}

          ;; Default — unknown command
            {:error (str "Unknown command: " cmd)}))]

    {:command (if (and (contains? flags :command-budget) (not (pos? (long (:command-budget flags)))))
                {:error "--command-budget requires a positive number of milliseconds."}
                command)
     :flags flags}))

;; =============================================================================
;; Daemon Communication
;; =============================================================================

(def ^:private default-client-timeout-ms
  "Transport budget for one daemon round-trip.

   Not an action timeout: the daemon enforces its own per-action budget. This
   only decides how long the CLI waits for the daemon's reply line before
   reporting `client_timeout`. It must stay comfortably above a slow cold
   browser call, otherwise loaded machines (CI runners, cold caches) report
   spurious timeouts for commands that actually succeed.

   Override with SPEL_CLIENT_TIMEOUT_MS."
  (or (when-let [v (System/getenv "SPEL_CLIENT_TIMEOUT_MS")]
        (try (let [n (Long/parseLong (str/trim v))] (when (pos? n) n))
             (catch NumberFormatException _ nil)))
    30000))

(defn- client-timeout-for
  "Transport budget for one command: never below `default-client-timeout-ms`,
   never below the daemon's own budget for that action plus slack.

   A flat 30s here against the daemon's 900s budget for `sci_eval`/`ios*` meant
   the CLI reported `Daemon response timed out` while the daemon was still
   working, then wrote its answer into a closed socket. Deriving the value from
   `daemon/client-timeout-ms` keeps the two ends of the transport in agreement."
  (^long [command-map] (client-timeout-for command-map {}))
  (^long [command-map flags]
   (max (long default-client-timeout-ms)
     (daemon/client-timeout-ms (or (get command-map "action") (get command-map :action))
       (= "ios" (:provider flags)) (:timeout flags)
       (or (get command-map "budget_ms") (get command-map :budget_ms))))))

(defn- with-command-budget
  [command flags]
  (cond-> command
    (:command-budget flags) (update :budget_ms (fnil max 0) (:command-budget flags))))

(defn send-command!
  "Sends a JSON command to the daemon and returns the parsed response.

   Connects to the daemon's Unix domain socket, writes one JSON line,
   reads one JSON response line, and closes the connection.

   `timeout-ms` controls how long to wait for a response:
   - positive long: wait up to that many milliseconds
   - nil: use `client-timeout-for`, which sizes the wait from the daemon's own
     per-action budget. It is deliberately NOT \"block forever\": a daemon that
     dies mid-command used to hang the client with no output at all."
  ([^String session command-map]
   (send-command! session command-map (client-timeout-for command-map)))
  ([^String session command-map timeout-ms]
   (let [timeout-ms  (or timeout-ms (client-timeout-for command-map))
         command-map (cond-> command-map
                       (and (contains? command-map :args)
                         (some? (:args command-map))
                         (not (contains? command-map "args")))
                       (assoc "args" (:args command-map)))
         sock-path (daemon/socket-path session)
         addr      (UnixDomainSocketAddress/of (.toString sock-path))
         channel   (SocketChannel/open StandardProtocolFamily/UNIX)]
     (try
       (.connect channel addr)
       (let [reader (BufferedReader.
                      (InputStreamReader. (Channels/newInputStream channel)))
             writer (OutputStreamWriter. (Channels/newOutputStream channel))]
         (.write writer ^String (json/write-json-str command-map))
         (.write writer "\n")
         (.flush writer)
         (let [f      (future (.readLine reader))
               result (let [r (deref f (long timeout-ms) ::timeout)]
                        (when (= ::timeout r)
                          (future-cancel f)
                          (throw (ex-info "Daemon response timed out" {:timeout-ms timeout-ms})))
                        r)]
           (when result
             (json/read-json result :key-fn keyword))))
       (finally
         (try (.close channel)
              (catch Exception e
                (binding [*out* *err*]
                  (println (str "warn: close-channel: " (.getMessage e)))))))))))

(defn- process-alive?
  "True when `pid` names a live process. Uses ProcessHandle rather than a
   `kill -0` shellout: that command does not exist on Windows, where it made
   every daemon look dead and every command spawn a second one."
  [^String pid]
  (try
    (let [handle (java.lang.ProcessHandle/of (Long/parseLong (str/trim pid)))]
      (and (.isPresent handle)
        (.isAlive ^java.lang.ProcessHandle (.get handle))))
    (catch Exception _ false)))

(declare daemon-process-at-pid daemon-process-for-session command-line-unknown? probe-names-pid?)

(defn- poll-until
  "Polls `ready?` until it returns truthy or `budget-ms` elapses.

   Backs off 5ms -> 100ms instead of sleeping a flat 100ms, so the common
   fast case (socket up, process already gone) returns in milliseconds
   rather than a fixed tick. Returns true when `ready?` succeeded."
  [ready? ^long budget-ms]
  (let [deadline (+ (System/currentTimeMillis) budget-ms)]
    (loop [wait 5]
      (cond
        (ready?)                                true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep (long wait))
                  (recur (min 100 (* 2 wait))))))))

(defonce ^:private !orphan-scan-cache (atom nil))

(def ^:private orphan-scan-ttl-ms 250)

(defn- invalidate-process-scan!
  "Drops the cached `allProcesses` scan. Called whenever spel changes process
   state itself, so a killed daemon is never reported as still running."
  []
  (reset! !orphan-scan-cache nil))

(defn- wait-for-exit
  "Blocks until `pid` is gone or `budget-ms` elapses. Returns true when gone."
  [^String pid ^long budget-ms]
  (poll-until #(not (process-alive? pid)) budget-ms))

(defn- terminate-pid!
  "Ends process `pid`: a polite terminate first, then a forcible kill if it is
   still alive after `grace-ms`. ProcessHandle behaves the same on Windows,
   Linux and macOS. Returns true when the process is gone."
  [^String pid ^long grace-ms]
  (invalidate-process-scan!)
  (try
    (let [handle (java.lang.ProcessHandle/of (Long/parseLong (str/trim pid)))]
      (if-not (.isPresent handle)
        true
        (let [^java.lang.ProcessHandle ph (.get handle)]
          (.destroy ph)
          (or (wait-for-exit pid grace-ms)
            (do (.destroyForcibly ph)
                (wait-for-exit pid 2000))))))
    (catch Exception _ false)))

(defn- force-terminate-tree!
  "Forcibly ends a verified daemon and every process it spawned."
  [^String pid]
  (try
    (let [handle (java.lang.ProcessHandle/of (Long/parseLong (str/trim pid)))]
      (if-not (.isPresent handle)
        true
        (platform/terminate-tree! (.get handle) {})))
    (catch Exception _ false)))

(defn- cleanup-session-files!
  "Deletes stale socket and PID files for a session."
  [session]
  (try (Files/deleteIfExists (daemon/socket-path session))
       (catch Exception e (binding [*out* *err*] (println (str "warn: delete-socket: " (.getMessage e))))))
  (try (Files/deleteIfExists (daemon/pid-file-path session))
       (catch Exception e (binding [*out* *err*] (println (str "warn: delete-pid: " (.getMessage e)))))))

(defn- read-pid
  "Reads the PID from a session's PID file, or nil if unavailable."
  [session]
  (let [pid-path (daemon/pid-file-path session)]
    (when (Files/exists pid-path (into-array java.nio.file.LinkOption []))
      (try (str/trim (String. (Files/readAllBytes pid-path)))
           (catch Exception _ nil)))))

(defn- discover-sessions
  "Returns a seq of spel session names (alive or ghost). Thin wrapper around
   `daemon/discover-session-files` for legacy callers that only want names."
  []
  (mapv :name (daemon/discover-session-files)))

(defn- active-sessions-on-disk
  "Returns a seq of {:name :socket} for every alive spel session. Thin wrapper
   around `daemon/discover-session-files`."
  []
  (->> (daemon/discover-session-files)
    (filter :alive?)
    (mapv #(select-keys % [:name :socket]))))

(def ^:private session-list-fanout-timeout-ms
  "Per-session socket timeout used by `build-session-list-data` when fanning
   out `session_info` requests. 1.5 s is generous for a healthy local daemon
   and short enough that a single stuck daemon won't derail the whole list."
  1500)

(defn- session-health
  "Returns a session's `health` data, or a map with `:error` and `:status`.
   `health` is served from daemon-local state, so it answers while the daemon
   is inside a long page call."
  [s]
  (try
    (let [resp (send-command! (:name s) {:action "health"}
                 session-list-fanout-timeout-ms)]
      (if (and (map? resp) (:success resp) (map? (:data resp)))
        (:data resp)
        {:status "error" :error (or (:error resp) "empty response")}))
    (catch Exception e
      (let [msg (.getMessage e)]
        {:status (if (and msg (str/includes? msg "timed out")) "timeout" "error")
         :error  (or msg (str (class e)))}))))

(defn- enrich-session-with-info
  "Asks `(:name s)` for `health` first and uses its status for the row.
   Only an idle session also gets `session_info` (URL, viewport, refs). That
   command waits for the command lock.

   Regression, issue #178: the list sent `session_info` first. Behind one long
   command it waited 1.5 s for each session, left a queued `session_info` for
   each poll, and showed `ok` for a crashed or degraded session."
  [s]
  (let [h (session-health s)]
    (cond
      (:error h)
      (assoc s :status (:status h) :status_error (:error h))

      (seq (:in_flight h))
      (assoc s
        :status    (:status h)
        :in_flight (:in_flight h)
        :url       (get-in h [:browser :page_url]))

      :else
      (let [info (try
                   (let [resp (send-command! (:name s) {:action "session_info"}
                                session-list-fanout-timeout-ms)]
                     (when (and (map? resp) (:success resp)) (:data resp)))
                   (catch Exception _ nil))]
        (cond-> (assoc (merge s info) :status (:status h))
          (nil? info) (assoc :url (get-in h [:browser :page_url])))))))

(defn- build-session-list-data
  "Builds the session_list response entirely CLI-side. Enumerates alive
   sessions on disk, attaches spel-owned CDP info, fans out `session_info`
   in parallel to enrich each row (URL, viewport, refs, etc.), and discovers
   external CDP endpoints. The returned map is the single source of truth for
   both the text formatter and `--json` output — no `:_`-prefixed internal
   keys leak through."
  [current-session]
  (let [sessions      (active-sessions-on-disk)
        owned-cdp     (daemon/list-active-cdp-endpoints)
        owned-by-name (into {} (map (juxt :session identity) owned-cdp))
        with-own-cdp  (mapv (fn [s]
                              (if-let [cdp (get owned-by-name (:name s))]
                                (assoc s :cdp_url (:cdp_url cdp))
                                s))
                        sessions)
        enriched      (into [] (pmap enrich-session-with-info with-own-cdp))
        external-cdp  (daemon/discover-external-cdp-endpoints
                        (map :port owned-cdp))]
    (cond-> {:sessions enriched
             :current  current-session}
      (seq external-cdp) (assoc :external_cdp external-cdp))))

(declare socket-connectable?)

(defn close-session!
  "Gracefully closes a verified daemon session and waits for browser teardown.
   Never removes the session files or reports success while its process is alive.

   `extra-flags` (optional map, string keys) rides along as `_flags` so
   close-time flags like --shutdown-simulator reach the daemon — the close
   fast-path bypasses the normal command pipeline that attaches them."
  ([^String session] (close-session! session nil))
  ([^String session extra-flags]
   (let [file-pid (read-pid session)
         daemon   (daemon-process-for-session session)
         pid      (:pid daemon)
         cmd      (cond-> {:action "close"}
                    (seq extra-flags) (assoc :_flags extra-flags))]
     (cond
       (and file-pid (process-alive? file-pid) (not= file-pid pid))
       {:session session :pid file-pid :closed false :refused true
        :error "PID file names an unrelated process; use spel health to diagnose"}

       ;; Regression, issue #186: after the daemon was killed, its socket file
       ;; stayed and `close` refused with "Cannot verify the daemon owning this
       ;; socket". A socket that accepts no connection has no owner.
       (nil? daemon)
       (if (and (Files/exists (daemon/socket-path session) (into-array java.nio.file.LinkOption []))
             (socket-connectable? session))
         {:session session :closed false :refused true
          :error "Cannot verify the daemon owning this socket; use spel health to diagnose"}
         (do (cleanup-session-files! session)
           {:session session :closed true :method "already gone"}))

       :else
       (try
         (let [resp   (send-command! session cmd 5000)
               saved? (and (:success resp) (true? (get-in resp [:data :closed])))
               exited? (and saved? (poll-until #(not (process-alive? pid)) 10000))]
           (if exited?
             (do (cleanup-session-files! session)
               {:session session :pid pid :closed true :method "graceful browser shutdown"})
             {:session session :pid pid :closed false
              :error (if saved?
                       "Daemon did not exit after close; inspect health or use spel kill"
                       (or (:error resp) "Daemon did not confirm close; inspect health or use spel kill"))}))
         (catch Exception e
           {:session session :pid pid :closed false
            :error (str "Could not close the daemon: " (.getMessage e)
                     "; inspect health or use spel kill")}))))))

(defn- socket-connectable?
  "Tries to connect to the daemon's Unix socket. Returns true if connectable."
  [session]
  (let [sock-path (daemon/socket-path session)]
    (when (Files/exists sock-path (into-array java.nio.file.LinkOption []))
      (try
        (let [addr    (UnixDomainSocketAddress/of (.toString sock-path))
              channel (SocketChannel/open StandardProtocolFamily/UNIX)]
          (try
            (.connect channel addr)
            true
            (finally
              (try (.close channel) (catch Exception e
                                      (binding [*out* *err*] (println (str "warn: close-channel: " (.getMessage e)))))))))
        (catch Exception _ false)))))

(defn- restart-daemon!
  "Restarts the daemon by closing the existing one first.
   Sends close command, waits for the old process to exit, then cleans up files.
   If an active trace was running, the daemon auto-saves it before shutdown."
  [session]
  (let [old-pid (read-pid session)]
    ;; Send graceful close (5s timeout — just asking daemon to exit)
    ;; The daemon auto-saves any in-flight trace during shutdown.
    (try
      (let [resp (send-command! session {:action "close"} 5000)]
        (when-let [tw (get-in resp ["data" "trace-warning"])]
          (binding [*out* *err*]
            (println (str "spel: " tw)))))
      (catch Exception e (binding [*out* *err*] (println (str "warn: close-command: " (.getMessage e))))))
    ;; Wait for old process to actually die (up to 10s)
    (when old-pid
      (poll-until #(not (process-alive? old-pid)) 10000))
    ;; Clean up stale files
    (cleanup-session-files! session)))

(defn- kill-stale-daemon!
  "Force-kills only the verified stale daemon for `session`.

   A PID file is not authority to signal a process: stale PIDs can be reused by
   unrelated programs."
  [session]
  (when-let [{:keys [pid]} (daemon-process-for-session session)]
    (terminate-pid! pid 1000))
  (cleanup-session-files! session))

;; =============================================================================
;; Daemon Death Diagnosis
;; =============================================================================

(def ^:private daemon-log-scan-lines
  "Log lines read back when explaining why a daemon is gone. The lines that
   matter (`daemon starting`, `daemon stopping … reason=…`) are always at the
   tail, and a busy session's log grows into megabytes."
  400)

(def ^:private stop-reason-re
  "The shutdown line `stop-daemon!` writes: `daemon stopping session=x reason=y`."
  #"daemon stopping .*?reason=(.+?)\s*$")

(defn- daemon-exit-reason
  "Why the daemon for `session` shut down, as recorded in its own log, or nil.
   Only a `daemon stopping` line NEWER than the last `daemon starting` line
   describes the process the client was just talking to."
  [session]
  (try
    (let [lines (vec (log/read-lines session {:lines daemon-log-scan-lines}))
          start (reduce (fn [acc [i l]] (if (str/includes? l "daemon starting") i acc))
                  -1
                  (map-indexed vector lines))
          tail  (subvec lines (inc (long start)))]
      (some-> (last (keep #(second (re-find stop-reason-re %)) tail))
        str/trim
        not-empty))
    (catch Exception _ nil)))

(defn- transport-cause
  "One-line description of the transport failure `e`. A nil `e` is the EOF
   case: the daemon accepted the connection and closed it without answering."
  [e]
  (cond
    (nil? e) "daemon closed the connection without answering"
    (instance? clojure.lang.ExceptionInfo e)
    (str (.getMessage ^Exception e)
      (when-let [t (:timeout-ms (ex-data e))] (str " after " t "ms")))
    :else (str (.getSimpleName (class e)) ": " (.getMessage ^Throwable e))))

(defn- warn-daemon-restart!
  "Tells the user on stderr that the daemon vanished mid-command and the CLI is
   starting a new one. Staying silent is what makes a restart look like the
   command misbehaving — the replacement daemon really does start blank."
  [session e attempt]
  ;; Logged at info: warnings are mirrored to stderr, and the line below already
  ;; tells the user (issue #186: the same event printed twice).
  (log/info! "daemon not responding: session=" session " attempt=" attempt
    " cause=" (transport-cause e))
  (binding [*out* *err*]
    (println (str "spel: daemon not responding (" (transport-cause e) ") — restarting"
               " (attempt " attempt "/5); browser state for session '" session "' is reset"))))

(defn- warn-lost-daemon!
  "Tells the user on stderr that the daemon which served this session between
   commands is gone, so the command about to run starts a blank browser.
   `warn-daemon-restart!` covers a daemon that vanishes DURING a command; one
   killed BETWEEN two commands was replaced in silence, which is exactly what
   makes the next `open` look like spel opened the browser a second time."
  [session]
  (when-let [pid (read-pid session)]
    (let [reason (daemon-exit-reason session)]
      (log/info! "daemon gone: session=" session " pid=" pid
        (when reason (str " reason=" reason)))
      (binding [*out* *err*]
        (println (str "spel: daemon " pid " for session '" session "' is gone"
                   (when reason (str " — " reason))
                   "; starting a fresh browser (page, cookies and refs from before are lost)"))))))
(defn daemon-failure-report
  "Multi-line explanation for a command that never got a daemon response.

   Params:
   `session`  - String session name
   `e`        - Throwable from the last transport attempt, or nil on EOF
   `attempts` - Number of reconnect attempts already spent

   Returns a String for stderr: what failed on the wire, why the daemon went
   away (read back from its own log), what it cost, and what to do next."
  [session e attempts]
  (let [reason   (daemon-exit-reason session)
        pid      (read-pid session)
        alive?   (boolean (and pid (process-alive? pid)))
        attempts (long (or attempts 0))]
    (->> [(str "Error: no response from the spel daemon (session '" session "')")
          (str "  cause:  " (transport-cause e))
          (cond
            reason (str "  daemon: exited — " reason)
            alive? (str "  daemon: process " pid " is alive but stopped answering")
            :else  "  daemon: process is gone and logged no shutdown — it crashed or was killed")
          (when (pos? attempts)
            (str "  tried:  " attempts " reconnect" (when (> attempts 1) "s")
              " — each one starts a FRESH browser, so page, cookies and refs are lost"))
          (str "  log:    " (log/log-file-path session))
          (str "  hint:   spel --session " session " logs")
          (when (and reason (str/includes? reason "idle timeout"))
            "  hint:   SPEL_SESSION_IDLE_TIMEOUT=<ms> raises the idle window, 0 disables it")]
      (remove nil?)
      (str/join "\n"))))

;; =============================================================================
;; Daemon Health & Force Kill
;; =============================================================================

(def ^:private health-probe-timeout-ms
  "How long `spel health` waits for the daemon's own answer. The daemon's health
   handler touches no browser object, so a healthy daemon replies in
   milliseconds — spending the normal action budget would only hide a
   daemon that stopped answering, which is the exact thing being asked about."
  1000)

(def ^:private health-probe-retry-ms
  "The second, longer window after a first health timeout. A short pause of the
   daemon process, such as a garbage collection on a slow CI machine, made one
   missed window report a live daemon as `unresponsive`."
  3000)

(defn health-probe
  "Returns a probe that calls `send!` with the health window, and one more time
   with a longer window when the first call times out."
  [send!]
  (fn []
    (try
      (send! health-probe-timeout-ms)
      (catch clojure.lang.ExceptionInfo e
        (if (:timeout-ms (ex-data e))
          (send! health-probe-retry-ms)
          (throw e))))))

(defn daemon-health
  "Health of the daemon for `session`, WITHOUT ever starting one.

   Cross-checks the PID file against the live process command line. A reused PID
   is `stale`; a real daemon missing its state files is `orphaned`. Neither can
   masquerade as healthy or disappear as `down`."
  [session probe]
  (let [file-pid   (read-pid session)
        file-alive (boolean (and file-pid (process-alive? file-pid)))
        cl-entry   (when file-alive (daemon-process-at-pid file-pid))
        ;; Windows can fail to give a command line (a slow CIM query). Then
        ;; the pid is not known to be a bystander: the daemon on this
        ;; session's socket can say that it is that pid (issue #172).
        early      (when (and file-alive (nil? cl-entry) (command-line-unknown? file-pid))
                     (try (probe) (catch Exception e {::probe-error e})))
        file-entry (or cl-entry
                     (when (probe-names-pid? early session file-pid)
                       {:pid (str file-pid) :session session}))
        file-valid (and file-entry (= session (:session file-entry)))
        daemon     (or (when file-valid file-entry)
                     (daemon-process-for-session session))
        pid        (:pid daemon)
        log-path   (str (log/log-file-path session))
        stale-pid? (and file-alive (not file-valid))]
    (cond
      (and stale-pid? (nil? daemon))
      {:status "stale" :session session :pid file-pid :stale_pid file-pid
       :cause "PID file points to a live process that is not this spel daemon"
       :log log-path
       :hint "stale files are safe to remove; the unrelated process will not be killed"}

      (nil? daemon)
      (cond-> {:status "down" :session session :log log-path}
        (daemon-exit-reason session) (assoc :last_exit (daemon-exit-reason session)))

      :else
      (let [resp      (or early (try (probe) (catch Exception e {::probe-error e})))
            orphaned? (or (nil? file-pid) (not file-valid))]
        (if (and (map? resp) (:success resp) (map? (:data resp)))
          (cond-> (assoc (:data resp) :session session :pid pid :log log-path)
            orphaned? (assoc :status "degraded"
                        :state_issue "daemon process is alive but its PID file is missing or stale"
                        :hint (str "restart or kill session `" session "` to repair its state files")))
          {:status    (if orphaned? "orphaned" "unresponsive")
           :session   session
           :pid       pid
           :stale_pid (when stale-pid? file-pid)
           :cause     (transport-cause (when (map? resp) (::probe-error resp)))
           :log       log-path
           :hint      (str "verified daemon is alive but unhealthy — `spel --session " session
                        " kill` ends it immediately")})))))

(defn health-report
  "Renders `daemon-health` for a terminal: one status line plus the few facts
   that decide what to do next — what the daemon is stuck on, whether its
   browser is still there, and where to look."
  [h]
  (let [{:keys [status session pid uptime commands_total in_flight browser
                socket log last_exit cause hint state_issue stale_pid
                handler_errors lost_commands dialogs]} h
        head (str (or session "default") ": " status
               (condp = status
                 "down"         " — no daemon process"
                 "stale"        (str " — pid file wrongly points to live pid " stale_pid)
                 "orphaned"     (str " — verified daemon pid " pid " has missing/stale state")
                 "unresponsive" (str " — pid " pid " is alive but silent")
                 (str " — up " (or uptime "?") ", " (or commands_total 0) " commands")))]
    (->> (concat
           [head]
           (when state_issue [(str "  state:     " state_issue)])
           (when cause       [(str "  cause:     " cause)])
           (when last_exit   [(str "  last exit: " last_exit)])
           (when browser
             [(str "  browser:   " (:type browser)
                (if (:headless browser) " headless" " headed") ", "
                (cond
                  (not (:launched browser))  "not launched yet"
                  (not (:connected browser)) "GONE — relaunches on the next command"
                  ;; A crashed renderer leaves a handle that still calls itself
                  ;; open, so the report said "page open" about a tab that
                  ;; answered every command with "Target crashed" (issue #127).
                  (:page_crashed browser)    "connected, but the page's renderer CRASHED — the next command opens a fresh tab"
                  (:page_url browser)        "connected, page open"
                  (:page_open browser)       "connected, blank page — no URL loaded yet"
                  :else                      "connected, no page"))])
           (when (= "cached" (:state_source browser))
             ["  browser state: last observed by Playwright; not a live probe"])
           (when (:state_lost browser)
             ["  state lost: browser replaced; in-page state and references were not restored"])
           (when-not (= "down" status)
             [(str "  in flight: "
                (cond
                  (seq in_flight)
                  (str/join ", " (map #(str (:id %) " " (:action %) " ("
                                         (when-let [p (:phase %)]
                                           (when-not (= "running" p) (str p ", ")))
                                         (:running %) ")")
                                   in_flight))
                  ;; Regression, issue #183: a daemon that did not answer was
                  ;; reported with "in flight: none".
                  (nil? in_flight) "unknown (the daemon did not answer)"
                  :else "none"))])
           (when (seq dialogs)
             [(str "  dialog:    "
                (str/join ", " (map (fn [d] (str (:type d) " \"" (:message d) "\""
                                              (when (:tab d) (str " in tab " (:tab d)))))
                                 dialogs))
                " — blocks its tab; answer with `dialog accept` or `dialog dismiss`")])
           ;; A handler that throws on every event breaks capture in silence,
           ;; so the count belongs where a caller already looks (issue #125).
           (when (seq handler_errors)
             [(str "  handlers:  "
                (str/join ", "
                  (map (fn [entry]
                         (str (:label entry) " ×" (:count entry)
                           " " (:error entry)))
                    handler_errors))
                " — capture is broken; close this session and start a fresh one")])
            ;; A command that never came back took the page and the refs with
            ;; it. The session answers again, but it is not the one the caller
            ;; had, and only this line says so (issue #125).
           (when (seq lost_commands)
             [(str "  lost:      "
                (str/join ", " (map (fn [entry] (str (:action entry) " (" (:id entry) ")"))
                                 lost_commands))
                " — never answered; the browser was dropped, so the next command opens a fresh one")])
           (when socket [(str "  socket:    " socket)])
           (when log    [(str "  log:       " log)])
           (when hint   [(str "  hint:      " hint)]))
      (str/join "\n"))))

(def ^:private windows-os?
  "Whether this OS is Windows, where the JDK reports no process arguments."
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "windows"))

(defonce ^:private !windows-command-lines (atom nil))

(def ^:private windows-command-lines-ttl-ms
  "How long one CIM query answers command-line lookups. A pid that is missing
   from the query, such as a daemon that started after it, starts a new query."
  5000)

(def ^:private windows-command-lines-script
  "PowerShell that prints `<pid><TAB><command line>` for every process."
  (str "[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)\n"
    "Get-CimInstance Win32_Process | ForEach-Object {\n"
    "  [string]$_.ProcessId + [char]9 + ([string]$_.CommandLine -replace '[\\r\\n]+', ' ')\n"
    "}\n"))

(defn- query-windows-command-lines
  "Reads every process's command line from CIM (`Win32_Process`).

   Returns a map of pid to command line (nil when CIM hides it), or nil when
   the query fails. The failure goes to the log."
  []
  (let [^Path out (Files/createTempFile "spel-cim-" ".txt"
                    (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (let [root    (or (System/getenv "SystemRoot") "C:\\Windows")
            ps-file (io/file root "System32" "WindowsPowerShell" "v1.0" "powershell.exe")
            ps      (if (.isFile ps-file) (.getPath ps-file) "powershell.exe")
            encoded (.encodeToString (java.util.Base64/getEncoder)
                      (.getBytes ^String windows-command-lines-script
                        java.nio.charset.StandardCharsets/UTF_16LE))
            ^java.util.List argv [ps "-NoProfile" "-NonInteractive" "-EncodedCommand" encoded]
            pb      (doto (ProcessBuilder. argv)
                      (.redirectErrorStream true)
                      (.redirectOutput (.toFile out)))
            proc    (.start pb)]
        (.close (.getOutputStream proc))
        (if-not (.waitFor proc 20 java.util.concurrent.TimeUnit/SECONDS)
          (do (.destroyForcibly proc)
            (.waitFor proc 5 java.util.concurrent.TimeUnit/SECONDS)
            (log/warn! "windows command lines: CIM query timed out after 20s")
            nil)
          (let [text (String. (Files/readAllBytes out)
                       java.nio.charset.StandardCharsets/UTF_8)]
            (if (zero? (.exitValue proc))
              (into {}
                (keep (fn [line]
                        (when-let [[_ pid cmd] (re-matches #"(\d+)\t(.*)" (str/trim-newline line))]
                          [(Long/parseLong pid) (not-empty (str/trim cmd))])))
                (str/split-lines text))
              (do (log/warn! "windows command lines: CIM query exited " (.exitValue proc)
                    ": " (subs text 0 (min 500 (count text))))
                nil)))))
      (catch Exception e
        (log/warn! "windows command lines: CIM query failed: " e)
        nil)
      (finally
        (try
          (Files/deleteIfExists out)
          (catch Exception e
            (log/warn! "windows command lines: cannot delete " out ": " e)))))))

(defn- windows-command-line
  "The command line of process `pid` on Windows, or nil.

   The JDK fills only the executable on Windows: `ProcessHandle.Info` has no
   arguments there, so `commandLine` is always empty. A live daemon then never
   showed `daemon --session <name>`, health called the session's own daemon
   an unrelated process, and close refused to stop it (issue #144). CIM keeps
   the whole command line, and one query answers many lookups."
  ^String [pid]
  (let [{:keys [at table]} @!windows-command-lines
        fresh? (and at (< (- (System/currentTimeMillis) (long at))
                         (long windows-command-lines-ttl-ms)))]
    (if (and fresh? (or (nil? table) (contains? table pid)))
      (get table pid)
      (let [table (query-windows-command-lines)]
        (reset! !windows-command-lines {:at (System/currentTimeMillis) :table table})
        (get table pid)))))

(def ^:private proc-cmdline-os?
  "Whether this OS keeps a process's whole argv in /proc/<pid>/cmdline."
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "linux"))

(defn- process-command-line
  "The full command line of `ph`, or nil when the OS will not tell us.

   `ProcessHandle`'s own answer is not enough on Linux: it is filled from a
   fixed-size read of /proc/<pid>/cmdline, while a daemon started from a JVM
   carries 7288 characters of classpath before its `--session <name>` (measured
   here), so the part that names the session never arrives and the daemon looks
   like a bystander. The kernel keeps the whole argv (issue #132). Windows
   gives the JDK no arguments at all, so CIM answers there (issue #144). macOS
   answers through the JDK.

   Params:
   `ph` - ProcessHandle to describe.

   Returns:
   String command line, or nil."
  ^String [^java.lang.ProcessHandle ph]
  (or (when proc-cmdline-os?
        (try
          (let [p (Path/of (str "/proc/" (.pid ph) "/cmdline") (into-array String []))]
            (when (Files/isReadable p)
              (-> (String. ^bytes (Files/readAllBytes p) java.nio.charset.StandardCharsets/UTF_8)
                (str/replace \u0000 \space)
                str/trim
                not-empty)))
          (catch Exception _ nil)))
    (when windows-os?
      (windows-command-line (.pid ph)))
    (let [cl (.commandLine (.info ph))]
      (when (.isPresent cl) (str (.get cl))))))

(def ^:private own-executable
  "Path of the running executable, or nil. A native daemon runs the same file
   as the CLI that started it."
  (delay (let [o (.command (.info (java.lang.ProcessHandle/current)))]
           (when (.isPresent o) (str (.get o))))))

(defn daemon-process-entry
  "`{:pid :session}` when `cmd` is the command line of a spel DAEMON, else nil.

   The match has to be tight in both directions: miss a daemon and it stays
   unkillable, match too widely and `kill --all-sessions` destroys an unrelated
   process. A spel CLIENT invocation carries `--session` too, so the `daemon`
   subcommand is what separates them. The executable's file name is NOT a
   reliable marker: release assets are published as `spel-macos-arm64`,
   `spel-windows-x64.exe` and friends, so a daemon started from a downloaded
   asset used to look like a bystander and was refused instead of killed.
   A renamed copy, such as `spel-0.9.55`, `t14-spel-fixed` or Nix's
   `.spel-wrapped`, is still the spel binary: its daemon reported `stale` and
   `close` refused to stop it (issue #190). A daemon started from this very
   executable matches whatever its name is.
   Windows quotes an executable path that holds a space, so a closing quote
   can follow the file name."
  [pid ^String cmd]
  (when (and cmd
          (str/includes? cmd "--session")
          (or (when-let [exe @own-executable]
                (re-find (re-pattern (str "^\"?" (java.util.regex.Pattern/quote exe)
                                       "\"?\\s+(?:--session(?:\\s+|=)\\S+\\s+)?daemon(?:\\s|$)"))
                  cmd))
            (re-find #"(?:^|\s)(?:\S*[/\\\\])?[\w.-]*spel[\w.-]*\"?\s+(?:--session(?:\s+|=)\S+\s+)?daemon(?:\s|$)" cmd)
            (re-find #"com\.blockether\.spel\.native\s+(?:--session(?:\s+|=)\S+\s+)?daemon(?:\s|$)" cmd)))
    {:pid     (str pid)
     :session (second (re-find #"--session[\s=]+(\S+)" cmd))}))

(defn orphan-daemon-processes
  "Every running spel daemon process the OS knows about, as `{:pid :session}`.

   Session discovery is file-based, so a daemon whose socket or PID file is gone
   — deleted by hand, wiped by a `-9`, or lost to a crash — becomes unreachable:
   `session list` cannot show it and `kill --all-sessions` cannot kill it, while
   it still holds a browser, a port and hundreds of MB. The process table is
   the only place left to look, read through `process-command-line`: the JDK's
   own view of a command line is cut short on Linux (issue #132).

   A full `allProcesses` scan costs one `.info` syscall per process, and a single
   CLI invocation asks for it several times (health, kill, session resolution),
   so the result is cached for `orphan-scan-ttl-ms` — short enough that a process
   that just exited is not reported as live."
  []
  (let [now    (System/currentTimeMillis)
        cached @!orphan-scan-cache]
    (if (and cached (< (- now (long (:at cached))) (long orphan-scan-ttl-ms)))
      (:entries cached)
      (let [self    (.pid (java.lang.ProcessHandle/current))
            entries (->> (iterator-seq (.iterator (java.lang.ProcessHandle/allProcesses)))
                      (keep (fn [^java.lang.ProcessHandle h]
                              (when-not (= self (.pid h))
                                (daemon-process-entry (.pid h) (process-command-line h)))))
                      (into []))]
        (reset! !orphan-scan-cache {:at now :entries entries})
        entries))))

(defn daemon-process-at-pid
  "Returns the command-line-verified spel daemon entry for `pid`, or nil."
  [pid]
  (try
    (let [handle (java.lang.ProcessHandle/of (Long/parseLong (str/trim (str pid))))]
      (when (.isPresent handle)
        (let [^java.lang.ProcessHandle ph (.get handle)]
          (when (.isAlive ph)
            (daemon-process-entry (.pid ph) (process-command-line ph))))))
    (catch Exception _ nil)))

(defn- command-line-unknown?
  "Whether `pid` is alive but the OS gives no command line for it."
  [pid]
  (try
    (let [handle (java.lang.ProcessHandle/of (Long/parseLong (str/trim (str pid))))]
      (boolean (and (.isPresent handle)
                 (nil? (process-command-line (.get handle))))))
    (catch Exception _ false)))

(defn- probe-names-pid?
  "Whether the health answer `resp` comes from daemon `pid` of `session`."
  [resp session pid]
  (and (map? resp) (:success resp)
    (= session (get-in resp [:data :session]))
    (= (str/trim (str pid)) (str (get-in resp [:data :pid])))))

(defn daemon-process-for-session
  "Finds the live, verified spel daemon for `session`.

   Prefers a valid PID file, then scans processes so deleted daemon state never
   makes the daemon unkillable."
  [session]
  (let [file-pid  (read-pid session)
        from-file (when file-pid (daemon-process-at-pid file-pid))]
    (or (when (= session (:session from-file)) from-file)
      (first (filter #(= session (:session %)) (orphan-daemon-processes))))))

(defn force-kill-daemon!
  "Ends the command-line-verified daemon for `session` NOW.

   If its PID file names an unrelated live process, removes stale session files
   but refuses to signal that process."
  [session]
  (let [file-pid (read-pid session)
        daemon   (daemon-process-for-session session)
        pid      (:pid daemon)]
    (if-not daemon
      (let [unsafe-live? (boolean (and file-pid (process-alive? file-pid)))]
        (cleanup-session-files! session)
        {:session session :pid file-pid :killed false
         :method  (if unsafe-live? "refused stale pid" "already gone")
         :refused unsafe-live?
         ;; Regression, issue #186: this case printed a bare "REFUSED ".
         :error   (when unsafe-live?
                    (str "removed the stale session files; pid " file-pid
                      " is not this session's daemon and was not signaled"))
         :alive   unsafe-live?})
      (let [killed? (force-terminate-tree! pid)]
        (cleanup-session-files! session)
        {:session session :pid pid :killed killed? :method "forced process-tree kill"
         :alive   (process-alive? pid)}))))

(defn- native-image?
  "True when this process is a GraalVM native image at runtime."
  []
  (some? (System/getProperty "org.graalvm.nativeimage.imagecode")))

(defn- java-launcher?
  "True when `exec-path` is the JVM launcher itself rather than a spel binary."
  [^String exec-path]
  (contains? #{"java" "java.exe" "javaw.exe"}
    (str/lower-case (.getName (java.io.File. exec-path)))))

(def ^:private daemon-detach-script
  "Uses Playwright's existing Node runtime to call setsid on POSIX without a
   platform-specific utility or an additional runtime dependency. No shell eval."
  (str "const {spawn} = require('node:child_process');"
    "const child = spawn(process.argv[1], process.argv.slice(2),"
    " {detached: true, stdio: ['ignore', 'inherit', 'inherit']});"
    "child.once('error', e => { console.error(e.message); process.exitCode = 1; });"
    "child.unref();"))

(defn daemon-launch-command
  "Command vector that spawns a daemon subprocess for `args`.

   A native image re-execs ITSELF: the running executable *is* spel whatever the
   file happens to be named, and release assets are published as
   `spel-<os>-<arch>`. Matching the file name instead meant a downloaded asset
   relaunched itself as `java -cp <empty> clojure.main` and never started.
   Only a JVM run - where the current executable is the `java` launcher -
   relaunches through the classpath.

   POSIX launches use `node-path` from the existing Playwright driver to start
   the daemon in a new process session. nohup alone leaves descendants exposed
   to launcher PTY hangup when they reset signal handlers (issue #136).
   Windows launches directly because it has no POSIX terminal hangup."
  [{:keys [native? exec-path classpath os-name node-path]} args]
  (let [command (if (and exec-path (or native? (not (java-launcher? exec-path))))
                  (into [exec-path] args)
                  (into ["java" "-cp" classpath
                         "clojure.main" "-m" "com.blockether.spel.native"]
                    args))]
    (if (str/starts-with? (str/lower-case (or os-name "")) "windows")
      command
      (do
        (when-not (seq node-path)
          (throw (ex-info "POSIX daemon launch requires the Playwright Node runtime" {})))
        (into [node-path "-e" daemon-detach-script "--"] command)))))

(defn- start-daemon-process!
  "Starts a new daemon subprocess and waits until its socket is connectable.
   Returns true if the daemon started successfully."
  [session opts]
  (let [info      (.info (java.lang.ProcessHandle/current))
        exec-path (when (.isPresent (.command info))
                    (.get (.command info)))
        os-name   (System/getProperty "os.name" "")
        node-path (when-not (str/starts-with? (str/lower-case os-name) "windows")
                    (driver/ensure-driver!)
                    (.getPath (io/file (System/getProperty "playwright.cli.dir") "node")))
        args      (cond-> ["daemon" "--session" session]
                    (not (:headless opts true))
                    (conj "--headed")
                    (:browser opts)
                    (into ["--browser" (:browser opts)])
                    (:channel opts)
                    (into ["--channel" (:channel opts)])
                    (:cdp opts)
                    (into ["--cdp" (:cdp opts)])
                    (:undetected opts)
                    (conj "--undetected"))
        pb        (driver/node-process-builder
                    (daemon-launch-command
                      {:native?   (native-image?)
                       :exec-path exec-path
                       :classpath (System/getProperty "java.class.path")
                       :os-name   os-name
                       :node-path node-path}
                      args))]
    ;; The daemon maps these back at start, so it uses this process's paths.
    (.putAll (.environment pb) (platform/path-env))
    (.redirectOutput pb
      (ProcessBuilder$Redirect/appendTo
        (java.io.File. (.toString (log/log-file-path session)))))
    (.redirectErrorStream pb true)
    (log/info! "starting daemon: session=" session " args=" (pr-str args))
    (.start pb)
    ;; Wait for socket to appear AND be connectable (up to 30s)
    (let [ready? (poll-until #(socket-connectable? session) 30000)]
      (if ready?
        (log/info! "daemon ready: session=" session)
        (log/error! "daemon did not become connectable within 30s: session=" session))
      ready?)))

(defn daemon-restart-reason
  "Returns why a running daemon must restart for a request, or nil.

   `info` is the `session_info` data of the running daemon. A headed request
   restarts a headless daemon. An explicit `:undetected` value restarts a
   daemon that runs the other driver: Playwright Java fixes the driver for the
   whole process."
  [opts info]
  (when info
    (cond
      (and (not (:headless opts true)) (:headless info))
      :headed

      (and (some? (:undetected opts))
        (not= (boolean (:undetected opts)) (boolean (:undetected info))))
      :undetected)))

(defn ensure-daemon!
  "Ensures a daemon is running and responsive for the given session.
   Starts one if needed. Handles:
   - No daemon running → start fresh
   - Daemon running headless but --interactive requested → restart headed
   - Daemon already headed and --interactive requested → no-op (skip restart)
   - Daemon on the other driver than --undetected / --no-undetected → restart
   - Stale daemon (process alive but socket broken) → kill and restart
   - Dead daemon (PID file exists but process gone) → clean up and restart"
  [session opts]
  ;; Ask a running daemon for its mode only when the request needs a mode:
  ;; a visible window or an explicit driver choice.
  (when (and (or (not (:headless opts true)) (some? (:undetected opts)))
          (daemon/daemon-running? session)
          (socket-connectable? session))
    (let [resp (try (send-command! session {:action "session_info"} 5000)
                    (catch Exception _ nil))]
      (when-let [reason (daemon-restart-reason opts (:data resp))]
        (log/info! "restarting daemon: session=" session " reason=" (name reason))
        (restart-daemon! session))))

  ;; If daemon claims to be running, verify it's actually connectable
  (when (daemon/daemon-running? session)
    (when-not (socket-connectable? session)
      ;; Process alive but socket broken — kill and clean up
      (kill-stale-daemon! session)))

  ;; Start daemon if not running. A PID file left behind by a daemon that is
  ;; no longer alive is the between-commands death: say so before the
  ;; replacement starts blank.
  (when-not (daemon/daemon-running? session)
    (warn-lost-daemon! session)
    (start-daemon-process! session opts)))

;; =============================================================================
;; Pretty Printing
;; =============================================================================

(defn- print-snapshot
  "Prints a snapshot tree to stdout, stripping surrounding whitespace."
  [snapshot]
  (when (and snapshot (not (str/blank? (str snapshot))))
    (println (str/trim (str snapshot)))))

(defn- render-table
  "Render a padded, dynamically-sized table to stdout.
   - `headers` : seq of column titles (strings).
   - `rows`    : seq of seqs of cell values (coerced with `str`; nil → \"\").
   Each column auto-sizes to the widest value across the header and rows.
   Output uses a 2-space left indent and a 3-space gap between columns, with
   a Unicode `─` rule under the header. The last column is not right-padded
   so trailing whitespace is avoided."
  [headers rows]
  (let [indent "  "
        gap    "   "
        rows*  (mapv (fn [row] (mapv #(if (nil? %) "" (str %)) row)) rows)
        ncols  (long (count headers))
        widths (mapv (fn [i]
                       ;; Clamp to 1: a column whose header and every cell are empty
                       ;; (the session table's current-session marker) would otherwise
                       ;; format as "%-0s", which java.util.Formatter rejects.
                       (let [w (long (apply max
                                       (count (str (nth headers i)))
                                       (map #(count (nth % i "")) rows*)))]
                         (if (pos? w) w 1)))
                 (range ncols))
        render (fn [cells]
                 (->> (map-indexed
                        (fn [i c]
                          (if (= i (dec ncols))
                            (str c)
                            (format (str "%-" (nth widths i) "s") (str c))))
                        cells)
                   (str/join gap)))
        ;; All primitive longs — keeps the unchecked_add / inc-unchecked
        ;; paths out of the boxed Numbers.add(Object,long) route.
        widths-sum (long (reduce + 0 widths))
        gap-len    (long (count gap))
        sep-count  (long (max 0 (dec ncols)))
        rule-w     (+ widths-sum (* gap-len sep-count))]
    (println (str indent (render headers)))
    (println (str indent (apply str (repeat rule-w "─"))))
    (doseq [row rows*]
      (println (str indent (render row))))))

(defn- print-data-warning!
  "Prints a daemon `:warning` to stderr, so stdout keeps only the data."
  [data]
  (when-let [warning (:warning data)]
    (binding [*out* *err*]
      (println (str "spel: warn: " warning)))))

(defn- print-result*
  "Inner renderer — writes the raw (pre-security) output to *out*. Do not
   call directly; use `print-result` which layers security transforms on top."
  [response json-mode?]
  (if json-mode?
    ;; --json: output just the data payload (success) or error object (failure)
    (let [{:keys [success data error]} response]
      (if success
        (println (json/write-json-str data :escape-slash false))
        (let [error-msg (or error "unexpected browser error (no details from runtime)")
              ;; Regression, issue #182: a list of chosen fields dropped the
              ;; `dialog` and `command_id` of `dialog_open`, so an agent did not
              ;; see the message it had to answer.
              err-map (merge {:error error-msg} (dissoc response :success :data :error))]
          (println (json/write-json-str err-map :escape-slash false)))))
    (let [{:keys [success data error]} response]
      (if success
        (cond
          ;; cancel — name what was interrupted. Printing the raw map here read
          ;; as a bare "0", which says nothing about whether anything was stopped.
          (contains? data :cancelled)
          (let [items (:cancelled data)]
            (if (empty? items)
              (println "Nothing in flight — no command to cancel.")
              (do (doseq [{:keys [id action running_ms]} items]
                    (println (str "Cancelled " id " " action
                               " (running " running_ms "ms)")))
                  (when-let [n (:note data)]
                    (println (str "  note: " n))))))

          ;; dialog accept / dismiss.
          ;; Regression, issue #183: these and `dialog status` printed a bare value
          ;; (`1`), not which dialog got the answer or blocks the page.
          (contains? data :dialog_handler)
          (if-let [{:keys [type message tab]} (:answered data)]
            (println (str (str/capitalize (:dialog_handler data)) "ed the " type " dialog "
                       (pr-str message) (when tab (str " in tab " tab)) "."))
            (println (str "No dialog was open. The " (:dialog_handler data)
                       " answer is kept for the next dialog of this session.")))

          ;; dialog status
          (and (contains? data :pending) (or (= data {:pending false}) (contains? data :count)))
          (if (:pending data)
            (do (println (str "Dialog: " (:type data) " " (pr-str (:message data))
                           (when (:tab data) (str " in tab " (:tab data)))
                           (when (> (long (or (:count data) 1)) 1)
                             (str " (" (:count data) " tabs have a dialog)"))))
                (println "  Answer it with `spel dialog accept [text]` or `spel dialog dismiss`."))
            (println "No dialog is open."))

          ;; Snapshot responses
          (:snapshot data)
          (do (print-snapshot (:snapshot data))
              (when (:url data)
                (println (str "\n  URL: " (:url data))))
              (when (:title data)
                (println (str "  Title: " (:title data))))
              (when (:description data)
                (println (str "  Description: " (:description data)))))

          ;; Auth vault — list of credentials (never shows passwords)
          (:credentials data)
          (let [creds (:credentials data)]
            (if (empty? creds)
              (println "No stored credentials. Use `spel auth save NAME --url ... --username ... --password-stdin`.")
              (render-table
                ["NAME" "URL" "USERNAME"]
                (for [{:keys [name url username]} creds]
                  [name url username]))))

          ;; Profiles list — for `spel profiles`
          (contains? data :profiles)
          (let [profiles (:profiles data)]
            (if (empty? profiles)
              (println "No Chrome profiles found. Chrome may not be installed, or the user-data directory is missing.")
              (do
                (when-let [r (:root data)]
                  (println (str "Chrome user-data: " r)))
                (render-table
                  ["NAME" "DIRECTORY" "USER"]
                  (for [{:keys [name dir user-name]} profiles]
                    [name dir (or user-name "")])))))

          ;; DevTools URL — for `spel devtools`
          (:devtools_url data)
          (do (println "DevTools:")
              (println (str "  Page:  " (:page_url data)))
              (when (:title data)
                (println (str "  Title: " (:title data))))
              (println (str "  Open:  " (:devtools_url data)))
              (println (str "  CDP:   " (:cdp_ws data))))

          ;; Screenshot
          (:base64 data)
          (println (str "Screenshot captured (" (:size data) " bytes)"))

          ;; Annotated screenshot (screenshot --annotate / overview / emulate) and
          ;; overlay-only `annotate` — print the artifact line, then a deterministic
          ;; table of labeled refs so the user (or downstream LLM) can match the
          ;; drawn boxes back to ref IDs.
          (:annotated data)
          (let [entries  (get-in data [:annotated :entries] [])
                cnt      (get-in data [:annotated :count] (count entries))
                max-role (reduce max 6 (map #(count (str (:role %))) entries))
                max-ref  (reduce max 6 (map #(count (str (:ref %))) entries))
                max-mark (reduce max 1 (map #(count (str (:mark %))) entries))]
            ;; `annotate` injects overlays and writes no file — printing a bare
            ;; "Saved: " here would advertise an empty artifact path.
            (println (if-let [shot-path (:path data)]
                       (str "Saved: " shot-path
                         (when (:size data)
                           (str " (" (:size data) " bytes, " cnt " refs annotated)")))
                       (str "Annotated: " cnt (if (= 1 cnt) " ref" " refs"))))
            ;; The drawn overlay carries the mark number only — this table is the
            ;; only thing mapping a mark back to a ref, a role and a name.
            (doseq [{:keys [mark ref role name]} entries]
              (println (format (str "  #%-" max-mark "s  @%-" max-ref "s  %-" max-role "s  %s")
                         (str mark)
                         (str ref)
                         (str role)
                         (if (str/blank? (str name)) "" (str "\"" name "\""))))))

          ;; State save/load, and `wait --load`'s reached load state.
          (string? (:state data))
          (if-let [state-path (:path data)]
            (println (str (if (= "loaded" (:state data)) "Loaded: " "Saved: ") state-path))
            ;; `wait --load` reports the state it reached and saves nothing —
            ;; printing a bare "Saved: " here would advertise an empty artifact path.
            (println (:state data)))

          (:path data)
          (println (str "Saved: " (:path data)
                     (when (:size data)
                       (str " (" (:size data) " bytes)"))))

          ;; Session list (before :session — session_list has :sessions AND :current)
          (:sessions data)
          (let [current      (:current data)
                sessions     (:sessions data)
                external-cdp (:external_cdp data)
                fmt-viewport (fn [vp]
                               (if (and (map? vp) (:width vp) (:height vp))
                                 (str (:width vp) "×" (:height vp))
                                 "—"))
                fmt-url      (fn [u]
                               (cond
                                 (str/blank? (str u)) "—"
                                 (> (count u) 48) (str (subs u 0 45) "…")
                                 :else u))
                status-cell  (fn [s]
                               (case (:status s)
                                 "timeout" "timeout"
                                 "error"   (str "error: " (or (:status_error s) "?"))
                                 ;; Busy is not broken: name the work so nobody
                                 ;; kills a daemon that is simply mid-command.
                                 "busy"    (if-let [f (first (:in_flight s))]
                                             (str "busy: " (:action f) " " (:running f))
                                             "busy")
                                 "ok"      ""
                                 ""))
                any-problem? (some #(and (:status %) (not= "ok" (:status %))) sessions)
                base-headers ["" "SESSION" "BROWSER" "URL" "VIEWPORT" "TABS" "REFS" "CDP"]
                base-row     (fn [s]
                               [(if (= (:name s) current) "→" "")
                                (:name s)
                                (or (:browser s) "—")
                                (fmt-url (:url s))
                                (fmt-viewport (:viewport s))
                                (or (:tab_count s) "—")
                                (or (:refs_count s) "—")
                                (or (:cdp_url s) "—")])]
            (if (seq sessions)
              (if any-problem?
                (render-table
                  (conj base-headers "STATUS")
                  (for [s sessions]
                    (conj (base-row s) (status-cell s))))
                (render-table base-headers (mapv base-row sessions)))
              (println "  No active sessions."))
            (when (seq external-cdp)
              (println)
              (println "  External CDP endpoints (attach without navigation: spel --auto-connect session):")
              (println)
              (render-table
                ["BROWSER" "CDP URL"]
                (for [c external-cdp]
                  [(or (:label c) "unknown") (:cdp_url c)]))))

          ;; Session info (before :url — session_info also has :url)
          (:session data)
          (let [{:keys [session browser channel headless persist tracing
                        har_recording har_path cdp_url cdp_connected device
                        url title viewport tab_count cookies_count refs_count
                        socket]} data
                vp (if (and (map? viewport) (:width viewport) (:height viewport))
                     (str (:width viewport) "×" (:height viewport))
                     "—")
                yn (fn [b] (if b "yes" "no"))
                none (fn [x] (if (or (nil? x) (str/blank? (str x))) "—" (str x)))
                rows (cond-> [["Session"    (none session)]
                              ["Browser"    (none browser)]]
                       channel        (conj ["Channel"    (none channel)])
                       true           (conj ["Headless"   (yn headless)])
                       true           (conj ["URL"        (none url)])
                       true           (conj ["Title"      (none title)])
                       true           (conj ["Viewport"   vp])
                       true           (conj ["Tabs"       (none tab_count)])
                       true           (conj ["Cookies"    (none cookies_count)])
                       true           (conj ["Refs"       (none refs_count)])
                       cdp_url        (conj ["CDP URL"    (none cdp_url)])
                       cdp_url        (conj ["CDP connected" (yn cdp_connected)])
                       device         (conj ["Device"     (none device)])
                       true           (conj ["Persist"    (yn persist)])
                       true           (conj ["Tracing"    (yn tracing)])
                       har_recording  (conj ["HAR recording" (yn har_recording)])
                       har_path       (conj ["HAR path"   (none har_path)])
                       socket         (conj ["Socket"     (none socket)]))
                label-w (apply max 0 (map #(count (first %)) rows))]
            (doseq [[k v] rows]
              (println (format (str "  %-" label-w "s   %s") k v))))

          ;; Tab list
          (:tabs data)
          (doseq [tab (:tabs data)]
            (println (str (if (:active tab) "* " "  ")
                       "[" (:index tab) "] "
                       (format "%-4s " (or (:tab tab) "-"))
                       (:title tab) " — " (:url tab))))

          ;; URL/Title
          (:url data)
          (println (:url data))

          (:title data)
          (println (:title data))

          ;; Text content
          (:text data)
          (println (:text data))

          (:html data)
          (println (:html data))

          (:markdown data)
          (do (print (:markdown data))
              (.flush *out*))

          ;; Boolean results
          (contains? data :visible)
          (println (:visible data))

          (contains? data :enabled)
          (println (:enabled data))

          (contains? data :checked)
          (println (:checked data))

          ;; Action log — the whole payload as JSON, which is what
          ;; `spel action-log --help` promises and what -o writes. Must precede
          ;; the generic :count branch, which would otherwise print only the size.
          (and (contains? data :entries) (contains? data :start))
          (println (json/write-json-str data :escape-slash false))

          ;; Count
          (:count data)
          (println (:count data))

          ;; Bounding box
          (:box data)
          (let [b (:box data)]
            (println (str "x=" (:x b) " y=" (:y b)
                       " w=" (:width b) " h=" (:height b))))

          ;; Value (get value)
          (contains? data :value)
          (println (:value data))

          ;; Evaluate (JS eval result — can be any type)
          (contains? data :result)
          (let [r (:result data)]
            (cond
              (nil? r) nil ;; void JS expressions — no output
              (or (map? r) (sequential? r))
              (println (json/write-json-str r :escape-slash false))
              :else (println r)))

          ;; Storage (localStorage/sessionStorage value or JSON entries)
          (contains? data :storage)
          (when-some [s (:storage data)]
            (println s))

          ;; Cookies
          (:cookies data)
          (doseq [c (:cookies data)]
            (println (str (:name c) "=" (:value c)
                       " (domain=" (:domain c) " path=" (:path c) ")")))

          ;; SRT subtitle output (raw text, not formatted)
          (:srt data)
          (println (:srt data))

          ;; Console messages
          (:messages data)
          (do (print-data-warning! data)
              (doseq [m (:messages data)]
                (println (str "[" (:type m) "] " (:text m)))))

          ;; Errors
          (and (contains? data :errors) (sequential? (:errors data)))
          (do (print-data-warning! data)
              (doseq [e (:errors data)]
                (println (str "ERROR: " (:message e)))))

          ;; Frames
          (:frames data)
          (doseq [f (:frames data)]
            (println (str "  " (:name f) " — " (:url f))))

          ;; States list
          (:states data)
          (doseq [s (:states data)]
            (println (str "  " s)))

          ;; Requests
          (:requests data)
          (let [reqs (:requests data)]
            (when (seq reqs)
              (render-table
                ["REF" "METHOD" "STATUS" "TYPE" "URL"]
                (for [r reqs]
                  [(:ref r "")
                   (:method r "GET")
                   (str (:status r ""))
                   (:resource-type r "")
                   (:url r)]))))

          ;; Network status (clear etc.)
          (:network data)
          (println (str "Network requests " (:network data) "."))

          ;; Cancelled in-flight daemon commands
          (contains? data :cancelled)
          (if (seq (:cancelled data))
            (do (doseq [c (:cancelled data)]
                  (println (str "Cancelled " (:id c) " " (:action c)
                             " after " (:running_ms c) "ms")))
                (when-let [n (:note data)] (println (str "Note: " n))))
            (println "Nothing in flight."))

          ;; Close
          (:closed data)
          (println "Browser closed.")

          ;; Fallback — human-friendly key: value output (never EDN)
          :else
          (let [desc (:desc data)
                data (dissoc data :desc)]
            (doseq [[k v] data]
              (let [suffix (when desc (str " — " desc))]
                (cond
                  ;; Boolean confirmations: "cookies cleared." / "headers set."
                  (true? v)
                  (println (str (str/replace (name k) "_" " ") "." suffix))
                  ;; Nested maps/vectors: format as JSON
                  (or (map? v) (sequential? v))
                  (println (str (str/replace (name k) "_" " ") ": "
                             (json/write-json-str v :escape-slash false) suffix))
                  ;; Simple scalars
                  :else
                  (println (str (str/replace (name k) "_" " ") ": " v suffix)))))))

        ;; Error
        (binding [*out* *err*]
          (println (str "Error: " (or error "unexpected browser error (no details from runtime)")))
          (when-let [hint (:hint response)]
            (println (str "Hint: " hint))))))))

(defn- print-result
  "Pretty-prints a daemon response, applying agent-safety transforms on top
   of the raw renderer.

   Transforms (all opt-in via global flags):
   - `:content-boundaries` — wraps stdout in `<untrusted-content>` delimiters
     so downstream LLMs distinguish tool output from scraped page content.
     Never applied under `:json`, whose stdout is read by a parser: a
     wrapped payload is no longer JSON.
   - `:max-output`         — truncates overly long output to protect the
     agent's context window.

   Errors still go to *err* and are NOT wrapped or truncated — agents need
   to see error details in full. Only the success-path stdout is transformed."
  [response flags]
  (let [json-mode? (:json flags)
        ;; --json is consumed by a parser, so the payload is handed over bare
        ;; even when boundaries are on — the wrapper would break every reader.
        boundaries? (and (:content-boundaries flags) (not json-mode?))
        max-chars  (:max-output flags)
        ;; Capture stdout from the inner renderer so we can post-process it.
        ;; stderr (error path) is untouched and streams directly.
        rendered   (with-out-str (print-result* response json-mode?))
        trimmed    (str/replace rendered #"\r?\n\z" "")
        truncated  (security/truncate max-chars trimmed)
        wrapped    (security/wrap-boundaries boundaries? truncated)]
    (when-not (str/blank? wrapped)
      (println wrapped))))

;; =============================================================================
;; Entry Point
;; =============================================================================

(defn run-cli!
  "Main CLI entry point. Parses args, ensures daemon, sends command, prints result.

   Returns the response map (for programmatic use) or nil on error."
  [args]
  (let [{:keys [command flags]} (parse-args args)
        ;; Recover persisted launch flags from the daemon's flags file.
        ;; This lets --cdp, --browser, etc. be specified once and reused
        ;; across commands without re-typing them every time.
        session (or (:session flags) "default")
        persisted (daemon/read-session-flags session)
        ;; Merge persisted flags as DEFAULTS — CLI args always win.
        ;; Only merge keys that the daemon actually uses as launch flags.
        flags (cond-> flags
                (and (get persisted "cdp") (not (or (:cdp flags) (:auto-connect flags))))
                (assoc :cdp (get persisted "cdp"))
                (and (get persisted "browser") (not (:browser flags)))
                (assoc :browser (get persisted "browser"))
                (and (get persisted "profile") (not (:profile flags)))
                (assoc :profile (get persisted "profile")))
        ;; open --interactive launches the browser in headed (visible) mode so you
        ;; can watch and interact with the page while commands run. This restarts
        ;; the daemon if it was previously running headless. Only applies to
        ;; the 'open' (navigate) command — snapshot -i is a different flag
        ;; that filters interactive elements in the accessibility tree.
        flags (if (and (= "navigate" (:action command)) (:interactive command))
                (assoc flags :headless false)
                flags)]
    ;; One log system: every CLI diagnostic lands in the session log file that
    ;; the daemon also appends to. Warnings are mirrored to stderr so the user
    ;; still sees them inline; `spel logs` replays the full stream.
    (log/init! {:session session :component "cli" :mirror :warn})

    ;; Check for parse errors
    ;; Regression, issue #185: parse errors ignored --json and gave no next step.
    (when-let [err (:error command)]
      (let [unknown? (str/starts-with? (str err) "Unknown command")
            hint     (if unknown?
                       "Run `spel --help` for the commands."
                       "Run `spel <command> --help` for its arguments.")]
        (if (:json flags)
          (println (json/write-json-str {:error      err
                                         :error_code (if unknown? "unknown_command" "invalid_arguments")
                                         :hint       hint}
                     :escape-slash false))
          (binding [*out* *err*]
            (println err)
            (println (str "  hint: " hint))))
        (System/exit 1)))

    ;; Subcommand --help: print help and exit
    (when (= "help" (:action command))
      (let [cmd-name  (:for command)
            resolved  (get command-aliases cmd-name cmd-name)
            help-text (get command-help resolved)]
        (cond
          help-text       (println help-text)
          (nil? cmd-name) (println (top-level-help))
          :else           (println (str "Unknown command: " cmd-name ". Run 'spel --help' for usage."))))
      (System/exit 0))
    ;; Issue #146: a socket path past the Unix limit started a
    ;; daemon that could never bind, then waited 30s and retried five times.
    ;; Resolve it once here, so the client, daemon, health and close agree.
    (try
      (daemon/socket-path session)
      (catch clojure.lang.ExceptionInfo e
        (if (:json flags)
          (println (json/write-json-str {:success false :error (.getMessage e)} :escape-slash false))
          (binding [*out* *err*] (println (str "Error: " (.getMessage e)))))
        (System/exit 1)))

    ;; Install — handled directly, not via daemon
    (when (= "install" (:action command))
      (let [extra-args (cond-> []
                         (:with-deps command) (conj "--with-deps"))]
        (println (str "Installing Playwright browsers"
                   (when (seq extra-args) (str " (" (clojure.string/join " " extra-args) ")"))
                   "..."))
        (flush)
        (driver/run-cli! (into ["install"] extra-args))
        ;; CLI/main may call System.exit — if we get here, print done
        (println "Done.")
        (flush)
        (System/exit 0)))

    ;; Inspector — launch Playwright Inspector (bypasses daemon)
    (when (= "inspector" (:action command))
      (driver/run-cli! (into ["open"] (:cli-args command)))
      (System/exit 0))

    ;; Show-trace — launch Playwright Trace Viewer (bypasses daemon)
    (when (= "show-trace" (:action command))
      (driver/run-cli! (into ["show-trace"] (:cli-args command)))
      (System/exit 0))

    ;; Batch — execute a JSON array of sub-commands against one daemon session.
    ;; Each inner array is parsed through the same parser as a normal invocation,
    ;; so every command in the batch supports the same flags and aliases. This
    ;; reuses the existing warm JVM/daemon socket and pays the CLI cold-start
    ;; cost only once.
    (when (= "batch" (:action command))
      (let [bail?    (boolean (:bail command))
            json?    (:json flags)
            ;; Read whole stdin as a JSON array of [cmd & args] vectors
            stdin    (slurp *in*)
            batch    (try
                       (json/read-json stdin)
                       (catch Exception e
                         (binding [*out* *err*]
                           (println (str "batch: invalid JSON on stdin: " (.getMessage e))))
                         (System/exit 1)))
            _        (when-not (sequential? batch)
                       (binding [*out* *err*]
                         (println "batch: stdin must be a JSON array of [cmd & args] arrays"))
                       (System/exit 1))
            session  (or (:session flags) "default")
            _        (ensure-daemon! session flags)
            flag-keys (dissoc flags :session :headless :json :command-budget)
            results  (loop [remaining (seq batch)
                            acc       []]
                       (if (empty? remaining)
                         acc
                         (let [entry       (first remaining)
                               sub-args    (mapv str entry)
                               parsed      (try (parse-args sub-args)
                                                (catch Exception e
                                                  {:command {:error (str "parse error: " (.getMessage e))}}))
                               sub-command (:command parsed)]
                           (if-let [err (:error sub-command)]
                             (let [result {:cmd sub-args :success false :error err}]
                               (if (and bail? (not (:success result)))
                                 (conj acc result)
                                 (recur (rest remaining) (conj acc result))))
                             (let [cmd-with-flags (if (seq flag-keys)
                                                    (assoc sub-command :_flags
                                                      (into {} (map (fn [[k v]] [(name k) v]) flag-keys)))
                                                    sub-command)
                                   request        (with-command-budget cmd-with-flags flags)
                                   resp           (send-command! session request (client-timeout-for request flags))
                                   result         {:cmd     sub-args
                                                   :success (boolean (:success resp))
                                                   :data    (:data resp)
                                                   :error   (:error resp)}]
                               (if (and bail? (not (:success result)))
                                 (conj acc result)
                                 (recur (rest remaining) (conj acc result))))))))
            all-ok?  (every? :success results)
            summary  {:count   (count results)
                      :success all-ok?
                      :results results}]
        (if json?
          (println (json/write-json-str summary :escape-slash false))
          (do (println (str "Batch: " (count (filter :success results)) "/" (count results) " succeeded"))
              (doseq [[i r] (map-indexed vector results)]
                (let [idx     (long i)
                      mark    (if (:success r) "✓" "✗")
                      cmd-str (str/join " " (:cmd r))
                      tail    (if-let [e (:error r)] (str " — " e) "")]
                  (println (format "  [%d] %s %s%s" (inc idx) mark cmd-str tail))))))
        (System/exit (if all-ok? 0 1))))

    ;; Markdownify — hybrid local/temporary-session command
    (when (= "markdownify" (:action command))
      (let [{:keys [url file input title readable]} command
            input-count (count (remove nil? [url file input]))]
        (cond
          (> input-count 1)
          (do (binding [*out* *err*]
                (println "Error: markdownify accepts only one of --file or --input or --url"))
              (System/exit 1))

          (or file input url)
          (let [session   (str "markdownify-" (System/currentTimeMillis))
                ;; System/exit inside the try would skip the finally below and
                ;; strand this throwaway daemon for a whole idle-timeout window,
                ;; so the exit code travels out and we exit AFTER the cleanup.
                exit-code (try
                            (ensure-daemon! session flags)
                            (let [flag-keys (dissoc flags :session :headless :json :command-budget)
                                  html      (when-not url (if file (slurp (io/file file)) input))
                    ;; Auto-prepend https:// for protocol-less URLs (issue #86)
                                  effective-url (when url
                                                  (let [lower (str/lower-case url)]
                                                    (if (or (str/starts-with? lower "http://")
                                                          (str/starts-with? lower "https://")
                                                          (str/starts-with? lower "file://")
                                                          (str/starts-with? lower "data:"))
                                                      url
                                                      (str "https://" url))))
                                  nav-url   (or effective-url
                                              (str "data:text/html;base64,"
                                                (.encodeToString (java.util.Base64/getEncoder)
                                                  (.getBytes ^String html java.nio.charset.StandardCharsets/UTF_8))))
                                  nav-cmd   (cond-> {:action "navigate" :url nav-url}
                                              (seq flag-keys) (assoc :_flags (into {} (map (fn [[k v]] [(name k) v]) flag-keys))))
                                  send!     (fn [cmd]
                                              (let [request (with-command-budget cmd flags)]
                                                (send-command! session request (client-timeout-for request flags))))
                                  _         (send! nav-cmd)
                    ;; Extra wait-for-load to handle redirects (issue #86)
                                  _         (when effective-url
                                              (send! {:action "wait" :state "load"}))
                                  resp      (send! (cond-> {:action "markdownify"}
                                                     (contains? command :title) (assoc :title title)
                                                     (contains? command :readable) (assoc :readable readable)))]
                              (print-result resp flags)
                              (if (:success resp) 0 1))
                            (finally
                              (close-session! session)))]
            (System/exit exit-code))

          :else nil)))

    ;; Close saves browser state and waits for the daemon to finish. Kill is the
    ;; explicit forced-recovery path; it does not guarantee profile persistence.
    ;; Neither command starts a new daemon.
    (when (#{"close" "kill"} (:action command))
      (let [close?   (= "close" (:action command))
            sessions (if (:all-sessions command)
                       (or (seq (discover-sessions)) [(:session flags)])
                       [(:session flags)])
            results  (mapv (if close? close-session! force-kill-daemon!) sessions)
            ;; A daemon without session files cannot be reached to close cleanly.
            ;; Only explicit `kill --all-sessions` may terminate orphan processes.
            orphans  (when (:all-sessions command)
                       (let [known (set sessions)]
                         (->> (orphan-daemon-processes)
                           (remove #(contains? known (:session %)))
                           (mapv (fn [{:keys [pid session]}]
                                   (if close?
                                     {:session (or session "?") :pid pid :closed false
                                      :error "Orphan daemon has no socket; use spel kill --all-sessions"}
                                     (do (terminate-pid! pid 1000)
                                       {:session (or session "?")
                                        :pid     pid
                                        :killed  true
                                        :method  "orphan process (no socket)"})))))))
            results  (into results (or orphans []))
            success? (every? (if close? :closed #(not (:refused %))) results)]
        (if (:json flags)
          (println (json/write-json-str (if close?
                                          {:closed success? :sessions results}
                                          {:killed results})
                     :escape-slash false))
          (doseq [{:keys [session pid closed killed method error refused]} results]
            (println (str session ": "
                       (cond
                         closed  (str "closed" (when pid (str " pid " pid)) " (" method ")")
                         killed  (str "killed pid " pid " (" method ")")
                         refused (str (if close? "not closed: " "not killed: ") error)
                         error   (str "NOT CLOSED " error)
                         :else   "no daemon running")))))
        (System/exit (if success? 0 1))))

    ;; Health — the one question a wedged daemon can still answer. Never starts
    ;; a daemon: "there is none" is a valid health answer, and spawning one to
    ;; ask how it feels turns a diagnostic into a side effect.
    (when (= "health" (:action command))
      (let [session (:session flags)
            report  (daemon-health session
                      (health-probe #(send-command! session {:action "health"} %)))]
        (if (:json flags)
          (println (json/write-json-str report :escape-slash false))
          (println (health-report report)))
        (System/exit (if (#{"ok" "busy"} (:status report)) 0 1))))

    ;; Logs — pure read of the session log file. Never starts a daemon.
    (when (= "logs" (:action command))
      (let [session (:session flags)
            path    (str (log/log-file-path session))]
        (cond
          (:path command)
          (if (:json flags)
            (println (json/write-json-str {:session session :path path} :escape-slash false))
            (println path))

          (:clear command)
          (let [cleared (log/clear! session)]
            (if (:json flags)
              (println (json/write-json-str {:session session :path path :cleared cleared}
                         :escape-slash false))
              (println (str "Cleared: " path))))

          (:follow command)
          (log/tail! session {:lines (or (:lines command) 50)})

          :else
          (let [lines (log/read-lines session {:lines (or (:lines command) 200)})]
            (if (:json flags)
              (println (json/write-json-str {:session session :path path :lines lines}
                         :escape-slash false))
              (if (seq lines)
                (doseq [l lines] (println l))
                (println (str "No log output yet for session '" session "' (" path ")")))))))
      (System/exit 0))

    ;; Session list — bypass ensure-daemon!. This is a pure read-only query
    ;; that enumerates alive sessions on disk + probes for external CDP
    ;; endpoints; there is no reason to spawn a Chromium for it.
    (when (= "session_list" (:action command))
      (let [data (build-session-list-data (:session flags))]
        (print-result {:success true :data data} flags))
      (System/exit 0))

    ;; Bare session queries stay passive. Explicit --auto-connect/--cdp may
    ;; initialize the named connection without navigating or creating a tab.
    (when (and (= "session_info" (:action command)) (not (:connect command)))
      (let [session (:session flags)]
        (if (daemon/daemon-running? session)
          nil ;; fall through to the normal send-command! path below
          (do
            (if (:json flags)
              (println (json/write-json-str
                         {:success false
                          :error (str "No active session '" session
                                   "'. Use `spel session list` to see running sessions.")}
                         :escape-slash false))
              (println (str "  No active session '" session "'.")))
            (System/exit 0)))))

    ;; Discover only when a command will actually initialize a daemon. Help,
    ;; session listing and close must not probe a user's browser, and an active
    ;; named session keeps its existing attachment even with --auto-connect.
    (let [flags (if (and (:auto-connect flags) (not (:cdp flags))
                      (not (daemon/daemon-running? session)))
                  (assoc flags :cdp (daemon/discover-cdp-endpoint))
                  flags)
          _ (ensure-daemon! session flags)
          ;; Read from stdin if eval --stdin was used.
          command (if (:stdin command)
                    (let [stdin-script (slurp *in*)]
                      (-> command
                        (assoc :script stdin-script)
                        (dissoc :stdin)))
                    command)
          ;; Extract output-file directive (CLI-side, not sent to daemon)
          output-file (:_output_file command)
          command     (dissoc command :_output_file)
          ;; Interactive action-confirmation gate. When --confirm-actions is
          ;; set, any matching action must be approved on stdin. Non-TTY stdin
          ;; auto-denies — this is the agent-safety guarantee.
          confirm-cats (security/parse-categories (:confirm-actions flags))
          action-name  (name (:action command))
          _ (when (and (seq confirm-cats)
                    (security/action-requires-confirm? confirm-cats action-name)
                    (not (security/confirm-prompt! action-name
                           (or (get {"evaluate" "eval" "sci_eval" "eval"
                                     "download" "download" "close" "close"
                                     "state_save" "state" "state_load" "state"
                                     "click" "click" "dblclick" "click"}
                                 action-name)
                             "action"))))
              (binding [*out* *err*]
                (println (str "spel: action '" action-name "' denied by --confirm-actions policy")))
              (System/exit 2))
          ;; Send command with global flags for daemon to use
          flag-keys (dissoc flags :session :headless :json :confirm-actions :command-budget)
          command-id (str "r-" (java.util.UUID/randomUUID))
          cmd-with-flags (cond-> (with-command-budget (assoc command :_command_id command-id) flags)
                           (and (= "snapshot" action-name) (not (:json flags)))
                           (assoc :_text_only true)
                           (seq flag-keys)
                           (assoc :_flags (into {} (map (fn [[k v]] [(name k) v]) flag-keys))))
          ;; The transport must outlast the daemon, including persisted defaults.
          timeout-ms (client-timeout-for cmd-with-flags
                       (merge {:timeout (get persisted "timeout") :provider (get persisted "provider")} flags))
          !daemon-failure (atom {:error nil :attempts 0})
          response (loop [retries 0]
                       (let [res (try
                                   (send-command! (:session flags) cmd-with-flags timeout-ms)
                                   (catch Exception e
                                     (swap! !daemon-failure assoc :error e :attempts retries)
                                     (if (contains? (ex-data e) :timeout-ms)
                                       {:success false
                                        :error (str "Command response timed out after "
                                                 (:timeout-ms (ex-data e)) "ms. "
                                                 "The daemon was NOT restarted; the command may still be running.")
                                        :error_code "client_timeout"
                                        :command_id command-id
                                        :hint (str "Inspect command " command-id ": spel --session " (:session flags)
                                                " health. Interrupt only this command: spel --session "
                                                (:session flags) " cancel " command-id)}
                                       (when (< retries 5)
                                         (warn-daemon-restart! (:session flags) e (inc retries))
                                         (Thread/sleep 200)
                                         ;; Re-ensure daemon is alive before retry.
                                         (ensure-daemon! (:session flags) flags)
                                         ::retry))))]
                         (cond
                           (= ::retry res) (recur (inc retries))
                         ;; nil = daemon closed connection without responding (dying/stale)
                         ;; Treat as retriable — kill stale daemon and restart
                           (and (nil? res) (< retries 5))
                           (do (swap! !daemon-failure assoc :error nil :attempts retries)
                               (warn-daemon-restart! (:session flags) nil (inc retries))
                               (Thread/sleep 200)
                               (kill-stale-daemon! (:session flags))
                               (ensure-daemon! (:session flags) flags)
                               (recur (inc retries)))
                           :else (do (swap! !daemon-failure assoc :attempts retries)
                                      res))))]
      (if response
        (if (and output-file (:success response))
          ;; Write to file: SRT as raw text, JSON for action_log
          (let [data (:data response)
                content (if (:srt data)
                          (:srt data)
                          (json/write-json-str data :escape-slash false))]
            (spit output-file content)
            (println (str "Written to: " output-file))
            (System/exit 0))
          (do (print-result response flags)
              (System/exit (if (:success response) 0 1))))
        (let [{:keys [error attempts]} @!daemon-failure]
          (log/error! "no daemon response: session=" (:session flags)
            " attempts=" attempts " cause=" (transport-cause error))
          (let [report (daemon-failure-report (:session flags) error attempts)]
            (if (:json flags)
              (println (json/write-json-str {:error      report
                                             :error_code "daemon_unreachable"
                                             :hint       (str "Run `spel --session " (:session flags)
                                                           " health` for the cause.")}
                         :escape-slash false))
              (binding [*out* *err*] (println report))))
          (System/exit 1))))))
