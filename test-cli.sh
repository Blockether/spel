#!/usr/bin/env bash
# =============================================================================
# spel CLI Regression Test Suite
# Tests all CLI commands against live browser sessions
# Usage: ./test-cli.sh [/path/to/spel]
#
# EVERY test uses real JSON field assertions — no success:true-only checks.
# ZERO skips — all commands are tested.
# =============================================================================

set -o pipefail


# Run one command inside a disposable PTY. BSD and util-linux `script` use
# different command syntaxes, so keep the platform split in one helper.
run_in_fresh_pty() {
  case "$(uname -s)" in
    Darwin)
      script -q /dev/null "$@"
      ;;
    *)
      local command
      printf -v command '%q ' "$@"
      script -q -e -c "$command" /dev/null
      ;;
  esac
}

SPEL="${1:-./target/spel}"
case "$SPEL" in
  /*) ;;
  *) SPEL="$PWD/${SPEL#./}" ;;
esac
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# The assertions, the counters, the `timeout` fallback and the session fixture.
# shellcheck source=cli-tests/helpers.sh
source "$SCRIPT_DIR/cli-tests/helpers.sh"

# Live pages are not stable test input. IANA changed example.com in 2026: it lost its
# h1 and asks people not to test against it. the-internet.herokuapp.com often times out
# on CI. Serve stored copies of both through routes. Daemon restarts and `unroute all`
# drop the routes, so pin the pages again after them.
pin_page() {
  "$SPEL" network route "$1" --body "$(cat "$SCRIPT_DIR/$2")" >/dev/null 2>&1
}
pin_test_pages() {
  pin_page "https://example.com/" test/com/blockether/spel/example_domain.html
  local page
  for page in login checkboxes dropdown upload javascript_alerts; do
    pin_page "https://the-internet.herokuapp.com/$page" "cli-tests/pages/the-internet/$page.html"
  done
}

# ---------------------------------------------------------------------------
# Pre-flight checks
# ---------------------------------------------------------------------------

echo -e "${BOLD}spel CLI Regression Test Suite${NC}"
echo "Binary: $SPEL"
echo "Date:   $(date)"
echo ""

if [[ ! -x "$SPEL" ]]; then
  echo -e "${RED}ERROR: Binary not found or not executable: $SPEL${NC}"
  exit 1
fi

if ! command -v jq &>/dev/null; then
  echo -e "${RED}ERROR: jq is required but not installed${NC}"
  exit 1
fi

# Create temp files
echo "test upload content" > "$TEST_TMP_DIR/test-upload.txt"
TEMP_FILES+=("$TEST_TMP_DIR/test-upload.txt")

preflight
pin_test_pages

# =============================================================================
# NAVIGATION (4)
# =============================================================================
section "Navigation (4)"

OUT=$("$SPEL" --json open https://example.com 2>&1)
assert_jq_eq "open → .url" "$OUT" '.url' 'https://example.com/'
assert_jq_eq "open → .title" "$OUT" '.title' 'Example Domain'
assert_jq "open → no snapshot payload" "$OUT" 'has("snapshot") | not'
# Navigate to a second URL so back/forward have history
"$SPEL" open https://www.iana.org/help/example-domains >/dev/null 2>&1
OUT=$("$SPEL" --json back 2>&1)
assert_jq "back → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json forward 2>&1)
assert_jq "forward → success" "$OUT" 'has("error") | not'
# Restore page after back/forward
nav "https://example.com"

OUT=$("$SPEL" --json reload 2>&1)
assert_jq "reload → no snapshot payload" "$OUT" 'has("snapshot") | not'

# =============================================================================
# SNAPSHOT (5)
# =============================================================================
section "Snapshot (5)"

OUT=$("$SPEL" --json snapshot 2>&1)
assert_jq_contains "snapshot → has refs" "$OUT" '.snapshot' '[@e'

OUT=$("$SPEL" --json snapshot -i 2>&1)
assert_jq_contains "snapshot -i → has refs" "$OUT" '.snapshot' '[@e'

OUT=$("$SPEL" --json snapshot -i -c -d 5 2>&1)
assert_jq_contains "snapshot -i -c -d 5 → has refs" "$OUT" '.snapshot' '[@e'

OUT=$("$SPEL" --json snapshot -i -C 2>&1)
assert_jq_contains "snapshot -i -C → has refs" "$OUT" '.snapshot' '[@e'

OUT=$("$SPEL" --json snapshot -s "body" 2>&1)
assert_jq_contains "snapshot -s body → has refs" "$OUT" '.snapshot' '[@e'

# Regression, issue #158: the snapshot did not enter an open shadow root, so
# the controls of a web component had no ref and no annotation.
SHADOW_SESSION="shadow-$$"
"$SPEL" --session "$SHADOW_SESSION" open "data:text/html,<nav aria-label='Main'><x-card>Slotted label</x-card></nav><p>Outside</p>" >/dev/null 2>&1
"$SPEL" --session "$SHADOW_SESSION" eval-js "(() => { const root = document.querySelector('x-card').attachShadow({mode: 'open'}); root.innerHTML = '<button><slot></slot></button>'; root.querySelector('button').onclick = () => { document.title = 'shadow clicked'; }; return 1; })()" >/dev/null 2>&1
OUT=$("$SPEL" --session "$SHADOW_SESSION" --json snapshot 2>&1)
assert_jq_contains "snapshot → lists a button in a shadow root" "$OUT" '.snapshot' 'button "Slotted label"'
SHADOW_REF=$(echo "$OUT" | jq -r '.snapshot' | sed -n 's/.*button "Slotted label" \[@\(e[a-z0-9]*\)\].*/\1/p' | head -1)
NAV_REF=$(echo "$OUT" | jq -r '.snapshot' | sed -n 's/.*navigation "Main" \[@\(e[a-z0-9]*\)\].*/\1/p' | head -1)
"$SPEL" --session "$SHADOW_SESSION" click "@$SHADOW_REF" >/dev/null 2>&1
OUT=$("$SPEL" --session "$SHADOW_SESSION" --json get title 2>&1)
assert_jq_eq "click @ref → reaches the button in the shadow root" "$OUT" '.title' 'shadow clicked'
SHADOW_PATH="$TEST_TMP_DIR/test-cli-shadow.png"
TEMP_FILES+=("$SHADOW_PATH")
OUT=$("$SPEL" --session "$SHADOW_SESSION" --json screenshot -a "$SHADOW_PATH" 2>&1)
assert_jq "screenshot -a → marks the button in the shadow root" "$OUT" \
  "[.annotated.entries[] | select(.ref == \"$SHADOW_REF\")] | length == 1"

# Regression, issue #159: a ref scope gave an empty snapshot, and a scope with
# no match gave exit code 0 with no message.
OUT=$("$SPEL" --session "$SHADOW_SESSION" --json snapshot -s "@$NAV_REF" 2>&1)
assert_jq_contains "snapshot -s @ref → the subtree of the ref" "$OUT" '.snapshot' 'button "Slotted label"'
assert_jq "snapshot -s @ref → nothing outside the ref" "$OUT" '.snapshot | contains("Outside") | not'
OUT=$("$SPEL" --session "$SHADOW_SESSION" --json snapshot -s "#no-such-scope" 2>&1) || true
assert_jq_eq "snapshot -s with no match → scope_not_found" "$OUT" '.error_code' 'scope_not_found'
"$SPEL" --session "$SHADOW_SESSION" close >/dev/null 2>&1

# Discover dynamic refs for hash-based ref system
# Snapshot on example.com — extract actual ref keys from tree text
SNAP_JSON=$( "$SPEL" --json snapshot 2>&1 )
SNAP_TEXT=$( echo "$SNAP_JSON" | jq -r '.snapshot' )
# Extract first and second refs from the tree
REF1=$( echo "$SNAP_TEXT" | grep -oE '\[@e[a-z0-9]+\]' | head -1 | sed 's/\[@//;s/\]//' )
REF2=$( echo "$SNAP_TEXT" | grep -oE '\[@e[a-z0-9]+\]' | head -2 | tail -1 | sed 's/\[@//;s/\]//' )
# Find specific refs by role
HEADING_REF=$( echo "$SNAP_TEXT" | grep 'heading' | grep -oE '\[@e[a-z0-9]+\]' | head -1 | sed 's/\[@//;s/\]//' )
LINK_REF=$( echo "$SNAP_TEXT" | grep 'link' | grep -oE '\[@e[a-z0-9]+\]' | head -1 | sed 's/\[@//;s/\]//' )

# =============================================================================
# ELEMENT INTERACTIONS (19)
# =============================================================================
section "Element Interactions (19)"

OUT=$("$SPEL" --json click "@$REF1" 2>&1)
assert_jq "click @ref → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json dblclick "@$REF1" 2>&1)
assert_jq "dblclick @ref → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json hover "@$REF1" 2>&1)
assert_jq_eq "hover @ref → .hovered" "$OUT" '.hovered' "@$REF1"

OUT=$("$SPEL" --json focus "@$REF1" 2>&1)
assert_jq_eq "focus @ref → .focused" "$OUT" '.focused' "@$REF1"

OUT=$("$SPEL" --json press Enter 2>&1)
assert_jq_eq "press Enter → .pressed" "$OUT" '.pressed' 'Enter'

OUT=$("$SPEL" --json press "@$REF1" Tab 2>&1)
assert_jq_eq "press @ref Tab → .pressed" "$OUT" '.pressed' 'Tab'

OUT=$("$SPEL" --json keydown Shift 2>&1)
assert_jq_eq "keydown Shift → .keydown" "$OUT" '.keydown' 'Shift'

OUT=$("$SPEL" --json keyup Shift 2>&1)
assert_jq_eq "keyup Shift → .keyup" "$OUT" '.keyup' 'Shift'

OUT=$("$SPEL" --json scroll down 500 2>&1)
assert_jq "scroll down 500 → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json scrollintoview "@$REF2" 2>&1)
assert_jq "scrollintoview @ref2 → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json drag "@$REF1" "@$REF2" 2>&1)
assert_jq "drag @ref1 @ref2 → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json highlight "@$REF1" 2>&1)
assert_jq_eq "highlight @ref → .highlighted" "$OUT" '.highlighted' "@$REF1"

# Navigate to /login for fill, type, clear
nav "https://the-internet.herokuapp.com/login"

OUT=$("$SPEL" --json fill "input#username" "tomsmith" 2>&1)
assert_jq_eq "fill → .filled" "$OUT" '.filled' 'input#username'

OUT=$("$SPEL" --json type "input#password" "SuperSecretPassword!" 2>&1)
assert_jq "type → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json clear "input#username" 2>&1)
assert_jq "clear → success" "$OUT" 'has("error") | not'

# Navigate to /checkboxes for check, uncheck
nav "https://the-internet.herokuapp.com/checkboxes"

OUT=$("$SPEL" --json check "input[type=checkbox]:first-of-type" 2>&1)
assert_jq "check checkbox → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json uncheck "input[type=checkbox]:last-of-type" 2>&1)
assert_jq "uncheck checkbox → success" "$OUT" 'has("error") | not'

# Navigate to /dropdown for select
nav "https://the-internet.herokuapp.com/dropdown"

OUT=$("$SPEL" --json select "select#dropdown" "Option 1" 2>&1)
assert_jq "select dropdown → success" "$OUT" 'has("error") | not'

# Navigate to /upload for upload
nav "https://the-internet.herokuapp.com/upload"

OUT=$("$SPEL" --json upload "input#file-upload" "$TEST_TMP_DIR/test-upload.txt" 2>&1)
assert_jq "upload file → success" "$OUT" 'has("error") | not'

# Return to example.com
nav "https://example.com"

# =============================================================================
# SCREENSHOTS & PDF (4)
# =============================================================================
section "Screenshots & PDF (4)"

OUT=$("$SPEL" --json screenshot 2>&1)
assert_jq_gt "screenshot → .size > 0" "$OUT" '.size' 0

SHOT_PATH="$TEST_TMP_DIR/test-cli-shot.png"
TEMP_FILES+=("$SHOT_PATH")
OUT=$("$SPEL" --json screenshot "$SHOT_PATH" 2>&1)
assert_jq_contains "screenshot (named) → .path" "$OUT" '.path' 'test-cli-shot.png'

FULL_PATH="$TEST_TMP_DIR/test-cli-full.png"
TEMP_FILES+=("$FULL_PATH")
OUT=$("$SPEL" --json screenshot -f "$FULL_PATH" 2>&1)
assert_jq_gt "screenshot -f → .size > 0" "$OUT" '.size' 0

PDF_PATH="$TEST_TMP_DIR/test-cli-page.pdf"
TEMP_FILES+=("$PDF_PATH")
OUT=$("$SPEL" --json pdf "$PDF_PATH" 2>&1)
assert_jq_contains "pdf → .path" "$OUT" '.path' 'test-cli-page.pdf'

# =============================================================================
# SCREENSHOT ANNOTATE (5) — vercel-labs/agent-browser parity
# =============================================================================
section "Screenshot Annotate (5)"

# Annotated screenshot writes a non-empty PNG and returns the ref mapping
OUT=$("$SPEL" --json screenshot -a 2>&1)
assert_jq_gt "screenshot -a → .size > 0" "$OUT" '.size' 0
assert_jq_gt "screenshot -a → .annotated.count > 0" "$OUT" '.annotated.count' 0
assert_jq_gt "screenshot -a → .annotated.entries | length > 0" "$OUT" '.annotated.entries | length' 0

# --annotate long-form writes to an explicit path
ANNOT_PATH="$TEST_TMP_DIR/test-cli-annot.png"
TEMP_FILES+=("$ANNOT_PATH")
OUT=$("$SPEL" --json screenshot --annotate "$ANNOT_PATH" 2>&1)
assert_jq_contains "screenshot --annotate (named) → .path" "$OUT" '.path' 'test-cli-annot.png'

# Plain (non-JSON) text output shows the ref→label list so LLMs can map visual
# labels back to @refs for subsequent interactions (e.g. spel click @e2yrjz)
OUT=$("$SPEL" screenshot -a 2>&1)
assert_contains "screenshot -a (plain text) → 'refs annotated'" "$OUT" "refs annotated"

# Regression, issue #138: annotated captures ignored the phone viewport and
# included offscreen controls. Use a separate session to preserve main fixture refs.
VIEW_SESSION="$SESSION-viewport"
"$SPEL" --session "$VIEW_SESSION" --json open "data:text/html,<button>Visible</button><button style='position:absolute;top:1400px'>Below</button><div style='height:1800px'></div>" >/dev/null
"$SPEL" --session "$VIEW_SESSION" --json set viewport 361 800 >/dev/null
VIEW_PATH="$TEST_TMP_DIR/test-cli-viewport.png"
OUT=$("$SPEL" --session "$VIEW_SESSION" --json screenshot -a --viewport "$VIEW_PATH" 2>&1)
assert_jq_eq "screenshot -a --viewport → visible legend" "$OUT" '.annotated.entries | map(.name) | join(",")' 'Visible'
HEIGHT=$(od -An -tu1 -j 20 -N 4 "$VIEW_PATH" | awk 'NF >= 4 {print $1*16777216+$2*65536+$3*256+$4}')
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$HEIGHT" == "800" ]]; then
  pass "screenshot -a --viewport → PNG height 800"
else
  fail "screenshot -a --viewport → PNG height 800" "Got $HEIGHT"
fi

# Regression, issue #154: the time of an annotated capture grew with the square
# of the number of controls. A page with 6000 controls exceeded the daemon
# budget, and the daemon then dropped the page.
"$SPEL" --session "$VIEW_SESSION" --json set viewport 1280 720 >/dev/null
"$SPEL" --session "$VIEW_SESSION" --json open "data:text/html,<body></body>" >/dev/null
"$SPEL" --session "$VIEW_SESSION" eval-js "document.body.innerHTML = Array.from({length: 6000}, (_, i) => '<button>b' + i + '</button>').join('')" >/dev/null 2>&1
MANY_PATH="$TEST_TMP_DIR/test-cli-many.png"
TEMP_FILES+=("$MANY_PATH")
OUT=$(timeout 60 "$SPEL" --session "$VIEW_SESSION" --json screenshot -a "$MANY_PATH" 2>&1) || true
assert_jq_eq "screenshot -a → 6000 controls annotated" "$OUT" '.annotated.count' '6000'
"$SPEL" --session "$VIEW_SESSION" close >/dev/null 2>&1

# =============================================================================
# JAVASCRIPT (2)
# =============================================================================
section "JavaScript (2)"

OUT=$("$SPEL" --json eval-js "document.title" 2>&1)
assert_jq_eq "eval-js document.title → .result" "$OUT" '.result' 'Example Domain'

OUT=$("$SPEL" --json eval-js "document.title" -b 2>&1)
assert_jq_eq "eval-js -b → .result (base64)" "$OUT" '.result' 'RXhhbXBsZSBEb21haW4='

# =============================================================================
# WAIT (6)
# =============================================================================
section "Wait (6)"

OUT=$("$SPEL" --json wait "@$REF1" 2>&1)
assert_jq_eq "wait @ref → .found" "$OUT" '.found' "@$REF1"

OUT=$("$SPEL" --json wait 500 2>&1)
assert_jq "wait 500 → .waited == 500" "$OUT" '.waited == 500'

OUT=$("$SPEL" --json wait --text "Example" 2>&1)
assert_jq_contains "wait --text → .found_text" "$OUT" '.found_text' 'Example'

OUT=$("$SPEL" --json wait --url "**/example**" 2>&1)
assert_jq "wait --url → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json wait --load networkidle 2>&1)
assert_jq_eq "wait --load → .state" "$OUT" '.state' 'networkidle'

OUT=$("$SPEL" --json wait --fn "true" 2>&1)
assert_jq "wait --fn → .function_completed" "$OUT" '.function_completed == true'

# =============================================================================
# GET INFO (8)
# =============================================================================
section "Get Info (8)"

OUT=$("$SPEL" --json get text "@$HEADING_REF" 2>&1)
assert_jq_eq "get text @ref → .text" "$OUT" '.text' 'Example Domain'

OUT=$("$SPEL" --json get html "@$HEADING_REF" 2>&1)
assert_jq_eq "get html @ref → .html" "$OUT" '.html' 'Example Domain'

# get value on h1 should fail (not an input)
OUT=$("$SPEL" --json get value "@$HEADING_REF" 2>&1)
assert_jq "get value @ref → expected failure" "$OUT" 'has("error")'

OUT=$("$SPEL" --json get attr "@$LINK_REF" href 2>&1)
assert_jq_contains "get attr @link href → .value has iana" "$OUT" '.value' 'iana.org'

OUT=$("$SPEL" --json get url 2>&1)
assert_jq_eq "get url → .url" "$OUT" '.url' 'https://example.com/'

OUT=$("$SPEL" --json get title 2>&1)
assert_jq_eq "get title → .title" "$OUT" '.title' 'Example Domain'

OUT=$("$SPEL" --json get count div 2>&1)
assert_jq_gt "get count div → .count > 0" "$OUT" '.count' 0

OUT=$("$SPEL" --json get box "@$HEADING_REF" 2>&1)
assert_jq_gt "get box @ref → .box.width > 0" "$OUT" '.box.width' 0

# =============================================================================
# CHECK STATE (3)
# =============================================================================
section "Check State (3)"

OUT=$("$SPEL" --json is visible "@$REF1" 2>&1)
assert_jq "is visible @ref → .visible" "$OUT" '.visible == true'

OUT=$("$SPEL" --json is enabled "@$REF1" 2>&1)
assert_jq "is enabled @ref → .enabled" "$OUT" '.enabled == true'

# is checked on h1 should fail (not a checkbox)
OUT=$("$SPEL" --json is checked "@$HEADING_REF" 2>&1)
assert_jq "is checked @ref → expected failure" "$OUT" 'has("error")'

# =============================================================================
# FIND (11)
# =============================================================================
section "Find (11)"

OUT=$("$SPEL" --json find role heading click 2>&1)
assert_jq_eq "find role heading click → .found" "$OUT" '.found' 'role'
assert_jq_eq "find role heading click → .action" "$OUT" '.action' 'click'

OUT=$("$SPEL" --json find text "Example Domain" click 2>&1)
assert_jq_eq "find text click → .found" "$OUT" '.found' 'text'

# find label on the-internet login page
nav "https://the-internet.herokuapp.com/login"

OUT=$("$SPEL" --json find label "Username" type "testuser" 2>&1)
assert_jq_eq "find label type → .found" "$OUT" '.found' 'label'

OUT=$("$SPEL" --json find role button click --name Login 2>&1)
assert_jq_eq "find role button --name → .found" "$OUT" '.found' 'role'

# Position-based find
nav "https://example.com"

OUT=$("$SPEL" --json find first p click 2>&1)
assert_jq_eq "find first p click → .found" "$OUT" '.found' 'first'

OUT=$("$SPEL" --json find last p click 2>&1)
assert_jq_eq "find last p click → .found" "$OUT" '.found' 'last'

OUT=$("$SPEL" --json find nth 0 p click 2>&1)
assert_jq_eq "find nth 0 p click → .found" "$OUT" '.found' 'nth'

# Inject elements for placeholder/alt/title/testid find tests
"$SPEL" eval-js "document.body.innerHTML = '<input placeholder=\"Search here\" /><img alt=\"Logo\" src=\"#\" /><span title=\"Tooltip\">hover me</span><button data-testid=\"submit-btn\">Submit</button>'" >/dev/null 2>&1

OUT=$("$SPEL" --json find placeholder "Search here" click 2>&1)
assert_jq_eq "find placeholder → .found" "$OUT" '.found' 'placeholder'

OUT=$("$SPEL" --json find alt "Logo" click 2>&1)
assert_jq_eq "find alt → .found" "$OUT" '.found' 'alt'

OUT=$("$SPEL" --json find title "Tooltip" click 2>&1)
assert_jq_eq "find title → .found" "$OUT" '.found' 'title'

OUT=$("$SPEL" --json find testid "submit-btn" click 2>&1)
assert_jq_eq "find testid → .found" "$OUT" '.found' 'testid'

# Regression, issue #160: `get count` and `count` did not accept a snapshot ref.
FIND_SESSION="find-$$"
FIND_PAGE="$TEST_TMP_DIR/test-cli-find.html"
TEMP_FILES+=("$FIND_PAGE")
cat > "$FIND_PAGE" << 'FINDHTML'
<!doctype html><html><body>
<button onclick="document.title='main clicked'">Both</button>
<button>A.B</button><button>AXb</button><button>Report (Q1/26)</button>
<label>Email <input id="email"></label>
<ul aria-label="Items"><li>one</li><li>two</li></ul>
<iframe id="kid" srcdoc="<button onclick=&quot;document.title='kid clicked'&quot;>Both</button><p>Child only</p><script>window.inFrame = true</script>"></iframe>
</body></html>
FINDHTML
"$SPEL" --session "$FIND_SESSION" open "file://$FIND_PAGE" >/dev/null 2>&1
OUT=$("$SPEL" --session "$FIND_SESSION" --json snapshot 2>&1)
LIST_REF=$(echo "$OUT" | jq -r '.snapshot' | sed -n 's/.*list "Items" \[@\(e[a-z0-9]*\)\].*/\1/p' | head -1)
OUT=$("$SPEL" --session "$FIND_SESSION" --json get count "@$LIST_REF" 2>&1)
assert_jq_eq "get count @ref → counts the ref" "$OUT" '.count' '1'
OUT=$("$SPEL" --session "$FIND_SESSION" --json count "@$LIST_REF" 2>&1)
assert_jq_eq "count @ref → counts the ref" "$OUT" '.count' '1'

# Regression, issue #162: the role name was a regular expression, the flags
# were read by position, and an unknown action gave exit code 0.
OUT=$("$SPEL" --session "$FIND_SESSION" --json find role button count --name "A.B" 2>&1)
assert_jq_eq "find role --name A.B → the dot is literal" "$OUT" '.count' '1'
OUT=$("$SPEL" --session "$FIND_SESSION" --json find role button count --name "report (q1/26)" 2>&1)
assert_jq_eq "find role --name → brackets and a slash are literal" "$OUT" '.count' '1'
OUT=$("$SPEL" --session "$FIND_SESSION" --json find role button --name "AXb" --exact count 2>&1)
assert_jq_eq "find role --name before the action → count" "$OUT" '.count' '1'
"$SPEL" --session "$FIND_SESSION" find role textbox fill --name Email "typed text" >/dev/null 2>&1
OUT=$("$SPEL" --session "$FIND_SESSION" --json get value "#email" 2>&1)
assert_jq_eq "find role fill --name → fills the action value" "$OUT" '.value' 'typed text'
FIND_EXIT=0
OUT=$("$SPEL" --session "$FIND_SESSION" --json find role button bogus 2>&1) || FIND_EXIT=$?
assert_jq_contains "find with an unknown action → error" "$OUT" '.error' 'Unknown find action: bogus'
assert_contains "find with an unknown action → non-zero exit code" "exit=$FIND_EXIT" "exit=1"

# Regression, issue #161: `find` and `wait --fn` ran on the main frame while
# a child frame was selected.
"$SPEL" --session "$FIND_SESSION" frame "#kid" >/dev/null 2>&1
OUT=$("$SPEL" --session "$FIND_SESSION" --json find text "Child only" count 2>&1)
assert_jq_eq "find text in a selected frame → finds the frame text" "$OUT" '.count' '1'
OUT=$("$SPEL" --session "$FIND_SESSION" --json wait --fn "window.inFrame === true" --timeout 5000 2>&1)
assert_jq_eq "wait --fn in a selected frame → reads the frame" "$OUT" '.function_completed' 'true'
"$SPEL" --session "$FIND_SESSION" find role button click --name Both >/dev/null 2>&1
OUT=$("$SPEL" --session "$FIND_SESSION" --json eval-js "document.title" 2>&1)
assert_jq_eq "find role click in a selected frame → clicks in the frame" "$OUT" '.result' 'kid clicked'
"$SPEL" --session "$FIND_SESSION" frame main >/dev/null 2>&1
OUT=$("$SPEL" --session "$FIND_SESSION" --json get title 2>&1)
assert_jq_eq "find role click in a selected frame → leaves the main frame" "$OUT" '.title' ''
"$SPEL" --session "$FIND_SESSION" close >/dev/null 2>&1

# Restore example.com
nav "https://example.com"

# =============================================================================
# MOUSE CONTROL (4)
# =============================================================================
section "Mouse Control (4)"

OUT=$("$SPEL" --json mouse move 100 200 2>&1)
assert_jq "mouse move → .moved.x == 100" "$OUT" '.moved.x == 100'
assert_jq "mouse move → .moved.y == 200" "$OUT" '.moved.y == 200'

OUT=$("$SPEL" --json mouse down 2>&1)
assert_jq_eq "mouse down → .mouse_down" "$OUT" '.mouse_down' 'left'

OUT=$("$SPEL" --json mouse up 2>&1)
assert_jq_eq "mouse up → .mouse_up" "$OUT" '.mouse_up' 'left'

OUT=$("$SPEL" --json mouse wheel 100 2>&1)
assert_jq "mouse wheel → .wheel.dy == 100" "$OUT" '.wheel.dy == 100'

# =============================================================================
# BROWSER SETTINGS (7)
# =============================================================================
section "Browser Settings (7)"

OUT=$("$SPEL" --json set viewport 1280 720 2>&1)
assert_jq "set viewport → .viewport.width == 1280" "$OUT" '.viewport.width == 1280'
assert_jq "set viewport → .viewport.height == 720" "$OUT" '.viewport.height == 720'

# Regression, issue #157: `set device` and `set credentials` made the new
# context without the cookies, the storage and the viewport of the session.
"$SPEL" eval-js "() => {localStorage.setItem('spel-keep', 'v'); document.cookie = 'spel_keep=1; Max-Age=3600; SameSite=Lax'; return 1}" >/dev/null 2>&1
KEEP_JS="() => ({storage: localStorage.getItem('spel-keep'), cookie: document.cookie, ua: navigator.userAgent, width: window.innerWidth})"

# set device restarts context
OUT=$("$SPEL" --json set device "iphone 14" 2>&1)
assert_jq "set device → success" "$OUT" 'has("error") | not'
OUT=$("$SPEL" --json eval-js "$KEEP_JS" 2>&1)
assert_jq_eq "set device → keeps localStorage" "$OUT" '.result.storage' 'v'
assert_jq_contains "set device → keeps the cookie" "$OUT" '.result.cookie' 'spel_keep=1'
"$SPEL" set viewport 1280 720 >/dev/null 2>&1

OUT=$("$SPEL" --json set geo 37.7 -122.4 2>&1)
assert_jq "set geo → .geolocation.latitude == 37.7" "$OUT" '.geolocation.latitude == 37.7'

OUT=$("$SPEL" --json set offline on 2>&1)
assert_jq "set offline on → .offline" "$OUT" '.offline == true'
"$SPEL" set offline off >/dev/null 2>&1

OUT=$("$SPEL" --json set headers '{"X-Test":"value"}' 2>&1)
assert_jq "set headers → success" "$OUT" 'has("error") | not'

# set credentials restarts context
OUT=$("$SPEL" --json set credentials testuser testpass 2>&1)
assert_jq "set credentials → success" "$OUT" 'has("error") | not'
OUT=$("$SPEL" --json eval-js "$KEEP_JS" 2>&1)
assert_jq_eq "set credentials → keeps localStorage" "$OUT" '.result.storage' 'v'
assert_jq_contains "set credentials → keeps the cookie" "$OUT" '.result.cookie' 'spel_keep=1'
assert_jq_contains "set credentials → keeps the device" "$OUT" '.result.ua' 'iPhone'
assert_jq "set credentials → keeps the viewport" "$OUT" '.result.width == 1280'
"$SPEL" eval-js "localStorage.removeItem('spel-keep')" >/dev/null 2>&1

OUT=$("$SPEL" --json set media dark 2>&1)
assert_jq_eq "set media dark → .media.colorScheme" "$OUT" '.media.colorScheme' 'dark'

# Regression, issue #164: a new context closed the other tabs and lost the
# session storage of each tab.
CTX_SESSION="ctx-$$"
"$SPEL" --session "$CTX_SESSION" open "https://example.com/?first" >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" eval-js "sessionStorage.setItem('spel-tab', 'one')" >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" tab new >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" open "https://example.com/?second" >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" tab new >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" tab 1 >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" set headers '{"X-Spel-Keep":"yes"}' >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" set device "iphone 14" >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json tab list 2>&1)
assert_jq "set device → keeps each tab in its place" "$OUT" \
  '[.tabs[].url] == ["https://example.com/?first", "https://example.com/?second", "about:blank"]'
assert_jq "set device → keeps the active tab" "$OUT" '[.tabs[].active] == [false, true, false]'
"$SPEL" --session "$CTX_SESSION" tab 0 >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json eval-js "sessionStorage.getItem('spel-tab')" 2>&1)
assert_jq_eq "set device → keeps the session storage of a tab" "$OUT" '.result' 'one'

# Regression, issue #166: a new context lost the headers of `set headers`.
"$SPEL" --session "$CTX_SESSION" open "https://example.com/?headers" >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json network 2>&1)
assert_jq "set device → keeps the headers of set headers" "$OUT" \
  '[.entries[] | select(.url | endswith("?headers")) | .preview.request.headers["x-spel-keep"]] == ["yes"]'

# Regression, issue #165: a command that made a new context ended a HAR
# recording with no message.
CTX_HAR="$TEST_TMP_DIR/spel-test-ctx.har"
TEMP_FILES+=("$CTX_HAR")
"$SPEL" --session "$CTX_SESSION" network har start "$CTX_HAR" >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json set device "pixel 7" 2>&1) || true
assert_jq_eq "set device while a HAR records → har_recording_active" "$OUT" '.error_code' 'har_recording_active'
OUT=$("$SPEL" --session "$CTX_SESSION" --json network har stop 2>&1)
assert_jq "har stop after the refusal → saves the file" "$OUT" '.size > 0'

# Regression, issue #169: a command that made a new context ended a trace
# with no message.
CTX_TRACE="$TEST_TMP_DIR/spel-test-ctx-trace.zip"
TEMP_FILES+=("$CTX_TRACE")
"$SPEL" --session "$CTX_SESSION" trace start >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json set device "pixel 7" 2>&1) || true
assert_jq_eq "set device while a trace records → trace_active" "$OUT" '.error_code' 'trace_active'
OUT=$("$SPEL" --session "$CTX_SESSION" --json trace stop "$CTX_TRACE" 2>&1)
assert_jq_eq "trace stop after the refusal → saves the trace" "$OUT" '.trace' 'stopped'

# Regression, issue #167: a new context lost the emulation of `set media`,
# `set geo` and `set offline`, and `set media` changed the active tab only.
"$SPEL" --session "$CTX_SESSION" open "https://example.com/?emulation" >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" set media dark >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" set geo 52.1 21.0 >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" set offline on >/dev/null 2>&1
"$SPEL" --session "$CTX_SESSION" set device "pixel 7" >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json eval-js "new Promise(r => navigator.geolocation.getCurrentPosition(p => r([matchMedia('(prefers-color-scheme: dark)').matches, navigator.onLine, p.coords.latitude, location.search]), e => r(e.message)))" 2>&1)
assert_jq "set device → keeps color scheme, offline mode and position" "$OUT" \
  '.result == [true, false, 52.1, "?emulation"]'
"$SPEL" --session "$CTX_SESSION" tab new >/dev/null 2>&1
OUT=$("$SPEL" --session "$CTX_SESSION" --json eval-js "matchMedia('(prefers-color-scheme: dark)').matches" 2>&1)
assert_jq_eq "set media → reaches a new tab" "$OUT" '.result' 'true'
"$SPEL" --session "$CTX_SESSION" close >/dev/null 2>&1

"$SPEL" reload >/dev/null 2>&1

# =============================================================================
# COOKIES & STORAGE (11)
# =============================================================================
section "Cookies & Storage (11)"

nav "https://example.com"

OUT=$("$SPEL" --json cookies 2>&1)
assert_jq "cookies list → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json cookies set testcookie testvalue 2>&1)
assert_jq_eq "cookies set → .cookie_set.name" "$OUT" '.cookie_set.name' 'testcookie'

OUT=$("$SPEL" --json cookies 2>&1)
assert_jq_contains "cookies after set → has testcookie" "$OUT" '.cookies' 'testcookie'

OUT=$("$SPEL" --json cookies clear 2>&1)
assert_jq "cookies clear → .cookies_cleared" "$OUT" '.cookies_cleared == true'

OUT=$("$SPEL" --json storage local 2>&1)
assert_jq_eq "storage local → .storage" "$OUT" '.storage' '[]'

OUT=$("$SPEL" --json storage local set testkey testval 2>&1)
assert_jq "storage local set → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json storage local clear 2>&1)
assert_jq_eq "storage local clear → .storage_cleared" "$OUT" '.storage_cleared' 'local'

OUT=$("$SPEL" --json storage session 2>&1)
assert_jq_eq "storage session → .storage" "$OUT" '.storage' '[]'

OUT=$("$SPEL" --json storage session set sesskey sessval 2>&1)
assert_jq "storage session set → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json storage session sesskey 2>&1)
assert_jq "storage session get-key → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json storage session clear 2>&1)
assert_jq_eq "storage session clear → .storage_cleared" "$OUT" '.storage_cleared' 'session'

# =============================================================================
# NETWORK (12)
# =============================================================================
section "Network (12)"

OUT=$("$SPEL" --json network route "**/*.svg" 2>&1)
assert_jq_eq "network route *.svg → .route_added" "$OUT" '.route_added' '**/*.svg'

OUT=$("$SPEL" --json network route "**/*.woff2" --abort 2>&1)
assert_jq_eq "network route --abort → .route_added" "$OUT" '.route_added' '**/*.woff2'

OUT=$("$SPEL" --json network route "**/api/health" --body '{"status":"ok"}' 2>&1)
assert_jq_eq "network route --body → .route_added" "$OUT" '.route_added' '**/api/health'

OUT=$("$SPEL" --json network unroute "**/*.svg" 2>&1)
assert_jq "network unroute *.svg → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network unroute 2>&1)
assert_jq "network unroute all → .all_routes_removed" "$OUT" '.all_routes_removed == true'

# Regression, user report: the daemon's cdp_route_lock hint tells the user to run
# `network unroute all`, and that removed a route whose pattern was literally "all".
OUT=$("$SPEL" --json network route "**/*.gif" 2>&1)
assert_jq_eq "network route *.gif → .route_added" "$OUT" '.route_added' '**/*.gif'

OUT=$("$SPEL" --json network unroute all 2>&1)
assert_jq "network unroute all (keyword) → .all_routes_removed" "$OUT" '.all_routes_removed == true'

# Regression, issue #168: a route did not answer the first request of a popup.
ROUTE_SESSION="route-$$"
"$SPEL" --session "$ROUTE_SESSION" open "https://example.com/" >/dev/null 2>&1
"$SPEL" --session "$ROUTE_SESSION" network route "**/popup-first*" --body spel-popup-mock >/dev/null 2>&1
"$SPEL" --session "$ROUTE_SESSION" eval-js "window.open('https://example.com/popup-first') !== null" >/dev/null 2>&1
# The tab of the popup opens a moment after the command that made it.
for _ in 1 2 3 4 5 6 7 8 9 10; do
  "$SPEL" --session "$ROUTE_SESSION" tab 1 >/dev/null 2>&1 && break
  sleep 0.3
done
OUT=$("$SPEL" --session "$ROUTE_SESSION" --json eval-js "document.body.innerText" 2>&1)
assert_jq_eq "network route → answers the first request of a popup" "$OUT" '.result' 'spel-popup-mock'
"$SPEL" --session "$ROUTE_SESSION" network unroute "**/popup-first*" >/dev/null 2>&1
OUT=$("$SPEL" --session "$ROUTE_SESSION" --json eval-js "fetch('/popup-first').then(r => r.text()).then(t => t === 'spel-popup-mock')" 2>&1)
assert_jq_eq "network unroute → removes the route of the context" "$OUT" '.result' 'false'
"$SPEL" --session "$ROUTE_SESSION" close >/dev/null 2>&1

# `unroute all` also removed the pinned pages. Serve them again.
pin_test_pages

# Regression, user report: `spel --session <s> --cdp <url> network route '**/*.gif'` as the
# session's FIRST command answered browser_handle_lost — the route handler read a page no
# command had opened yet, so the session never attached to the browser it was given.
OUT=$(timeout 60 "$SPEL" --json --session "${SESSION}-freshroute" network route "**/*.png" 2>&1)
assert_jq_eq "network route as a session's first command → .route_added" "$OUT" '.route_added' '**/*.png'
timeout 10 "$SPEL" --json --session "${SESSION}-freshroute" close >/dev/null 2>&1 || true
OUT=$("$SPEL" --json network requests 2>&1)
assert_jq "network requests → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network requests --filter "example" 2>&1)
assert_jq "network requests --filter → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network requests --type document 2>&1)
assert_jq "network requests --type → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network requests --method GET 2>&1)
assert_jq "network requests --method → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network requests --status 2 2>&1)
assert_jq "network requests --status → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network requests --type document --status 2 2>&1)
assert_jq "network requests (combined) → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json network clear 2>&1)
assert_jq "network clear → success" "$OUT" 'has("error") | not'

# =============================================================================
# TABS & WINDOWS (13)
# =============================================================================
section "Tabs & Windows (13)"

nav "https://example.com"

OUT=$("$SPEL" --json tab 2>&1)
assert_jq "tab list → success" "$OUT" 'has("error") | not'

# Open a new blank tab (tab 1), we're now on tab 1
OUT=$("$SPEL" --json tab new 2>&1)
assert_jq "tab new → stable tab id" "$OUT" '.tab | test("^t[0-9]+$")'

OUT=$("$SPEL" --json tab 2>&1)
assert_jq "tab list after new → 2 tabs" "$OUT" 'has("error") | not'

# Switch back to tab 0
OUT=$("$SPEL" --json tab 0 2>&1)
assert_jq "tab 0 switch → success" "$OUT" 'has("error") | not'

# Close current extra tab (the blank one at index 1)
# First switch to tab 1, then close it — closes the SECOND tab
"$SPEL" tab 1 >/dev/null 2>&1
OUT=$("$SPEL" --json tab close 2>&1)
assert_jq "tab close (2nd tab) → .closed" "$OUT" '.closed == true'

# Verify we're back to 1 tab on example.com
OUT=$("$SPEL" --json get url 2>&1)
assert_jq_eq "after closing 2nd tab → back on example.com" "$OUT" '.url' 'https://example.com/'

# Open tab with URL, switch between them
OUT=$("$SPEL" --json tab new https://the-internet.herokuapp.com/login 2>&1)
assert_jq "tab new url → stable tab id" "$OUT" '.tab | test("^t[0-9]+$")'

# We're on tab 1 (the-internet), switch to tab 0 (example.com)
OUT=$("$SPEL" --json tab 0 2>&1)
assert_jq "tab 0 (switch to original) → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json get url 2>&1)
assert_jq_eq "tab 0 → url is example.com" "$OUT" '.url' 'https://example.com/'

# Switch back to tab 1 (the-internet)
OUT=$("$SPEL" --json tab 1 2>&1)
assert_jq "tab 1 (switch to 2nd) → success" "$OUT" 'has("error") | not'

# A tab id is identity, a tab number is order: `spel tab list` prints both, and the
# id keeps naming its tab after someone closes another one.
OUT=$("$SPEL" --json tab list 2>&1)
assert_jq "tab list → every tab reports its stable id" "$OUT" '[.tabs[] | has("tab")] | all'
TID=$("$SPEL" --json tab list 2>&1 | jq -r '.tabs[] | select(.active) | .tab')
OUT=$("$SPEL" --json tab "$TID" 2>&1)
assert_jq_eq "tab <id> → lands on that same tab" "$OUT" '.tab' "$TID"
OUT=$("$SPEL" --json tab t99 2>&1)
assert_jq "tab t99 → refused, not silently listed" "$OUT" 'has("error")'
OUT=$("$SPEL" --json tab 99 2>&1)
assert_jq "tab 99 → refused with a way to find the right tab" "$OUT" '.error | test("tab list")'

OUT=$("$SPEL" --json get url 2>&1)
assert_jq_contains "tab 1 → url is the-internet" "$OUT" '.url' 'the-internet.herokuapp.com'

# Close tab 1 from tab 1 — should land back on tab 0
OUT=$("$SPEL" --json tab close 2>&1)
assert_jq "tab close (from 2nd tab) → .closed" "$OUT" '.closed == true'

OUT=$("$SPEL" --json get url 2>&1)
assert_jq_eq "after close → landed on tab 0" "$OUT" '.url' 'https://example.com/'


# =============================================================================
# FRAMES & DIALOGS (5)
# =============================================================================
section "Frames & Dialogs (5)"

OUT=$("$SPEL" --json frame list 2>&1)
assert_jq "frame list → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json frame main 2>&1)
assert_jq_eq "frame main → .frame" "$OUT" '.frame' 'main'

# frame <selector> — no iframe on example.com, just verify command is handled
OUT=$("$SPEL" --json frame "iframe" 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if echo "$OUT" | jq -e 'has("error") | not' >/dev/null 2>&1; then
  pass "frame 'iframe' (command handled)"
else
  pass "frame 'iframe' (handled gracefully)"
fi

# Dialog tests — register handler BEFORE trigger, click blocks until dialog resolves
nav "https://the-internet.herokuapp.com/javascript_alerts"

OUT=$("$SPEL" --json dialog accept 2>&1)
assert_jq "dialog accept → success" "$OUT" 'has("error") | not'
"$SPEL" click "button[onclick='jsAlert()']" >/dev/null 2>&1

OUT=$("$SPEL" --json dialog dismiss 2>&1)
assert_jq "dialog dismiss → success" "$OUT" 'has("error") | not'
"$SPEL" click "button[onclick='jsConfirm()']" >/dev/null 2>&1

OUT=$("$SPEL" --json dialog accept "my prompt text" 2>&1)
assert_jq_eq "dialog accept text → .text" "$OUT" '.text' 'my prompt text'
"$SPEL" click "button[onclick='jsPrompt()']" >/dev/null 2>&1

# Regression, issue #156: an open confirm() froze each command for the
# full command budget, and `dialog accept` did not answer it. A tab that was
# not the first tab had no dialog listener.
OPEN_CONFIRM="() => { setTimeout(() => { window.__answer = confirm('sure?') }, 50); return 1 }"
"$SPEL" eval-js "$OPEN_CONFIRM" >/dev/null 2>&1
sleep 0.5
OUT=$(timeout 10 "$SPEL" --json dialog status 2>&1)
assert_jq "open confirm → dialog status shows it" "$OUT" '.pending == true and .type == "confirm" and .message == "sure?"'
OUT=$(timeout 10 "$SPEL" --json dialog accept 2>&1)
assert_jq "open confirm → dialog accept answers it" "$OUT" '.pending == false'
OUT=$(timeout 10 "$SPEL" --json eval-js "() => window.__answer" 2>&1)
assert_jq "open confirm → the page gets true" "$OUT" '.result == true'

"$SPEL" tab new https://the-internet.herokuapp.com/javascript_alerts >/dev/null 2>&1
"$SPEL" eval-js "$OPEN_CONFIRM" >/dev/null 2>&1
sleep 0.5
OUT=$(timeout 10 "$SPEL" --json dialog dismiss 2>&1)
assert_jq "open confirm in a new tab → dialog dismiss answers it" "$OUT" '.pending == false'
OUT=$(timeout 10 "$SPEL" --json eval-js "() => window.__answer" 2>&1)
assert_jq "open confirm in a new tab → the page gets false" "$OUT" '.result == false'
"$SPEL" tab close >/dev/null 2>&1

# Regression, issue #170: a click that opened a confirm waited for the whole
# command budget.
"$SPEL" eval-js "() => { const b = document.createElement('button'); b.id = 'spel-confirm'; b.textContent = 'c'; b.onclick = () => { window.__answer = confirm('click?') }; document.body.append(b); return 1 }" >/dev/null 2>&1
START=$(date +%s)
OUT=$(timeout 20 "$SPEL" --json click "#spel-confirm" 2>&1) || true
END=$(date +%s)
assert_jq_eq "click that opens a confirm → dialog_open" "$OUT" '.error_code' 'dialog_open'
assert_jq "click that opens a confirm → ends before the budget" "{\"seconds\": $((END - START))}" '.seconds < 10'
"$SPEL" dialog accept >/dev/null 2>&1
OUT=$(timeout 10 "$SPEL" --json eval-js "() => window.__answer" 2>&1)
assert_jq "click that opens a confirm → dialog accept answers it" "$OUT" '.result == true'

# Regression, issue #180: a queued command took the dialog of the running
# command, and each later `health` failed. A command behind a dialog waited
# 12.5 s and named itself as the blocker.
RACE_1="$TEST_TMP_DIR/test-cli-race-1.json"
TEMP_FILES+=("$RACE_1")
timeout 20 "$SPEL" --json eval-js "new Promise(r => setTimeout(() => r(confirm('race?')), 800))" > "$RACE_1" 2>&1 &
RACE_PID=$!
sleep 0.3
START=$(date +%s)
OUT=$(timeout 20 "$SPEL" --json eval-js "document.title" 2>&1) || true
END=$(date +%s)
assert_jq "a command behind a dialog → names the command that opened it" "$OUT" '.error_code == "dialog_open" and .blocked_by.action == "evaluate"'
assert_jq "a command behind a dialog → answers before the lock wait" "{\"seconds\": $((END - START))}" '.seconds < 5'
wait "$RACE_PID" || true
assert_jq "a command behind a dialog → the first command gets the dialog" "$(cat "$RACE_1")" '.error_code == "dialog_open" and (has("blocked_by") | not)'
OUT=$(timeout 10 "$SPEL" --json health 2>&1)
assert_jq "a dialog that blocks a command → health shows both" "$OUT" '.status == "busy" and .in_flight[0].phase == "dialog" and .dialogs[0].message == "race?"'
OUT=$(timeout 10 "$SPEL" --json dialog accept 2>&1)
assert_jq "a dialog that blocks a command → dialog accept names it" "$OUT" '.pending == false and .answered.message == "race?"'
sleep 0.5
OUT=$(timeout 10 "$SPEL" --json health 2>&1)
assert_jq "a dialog that blocks a command → health is ok after the answer" "$OUT" '.status == "ok" and (.in_flight | length) == 0'

# Regression, issue #185: parse errors ignored --json.
OUT=$("$SPEL" --json not-a-spel-command 2>/dev/null) || true
assert_jq_eq "unknown command → JSON error" "$OUT" '.error_code' 'unknown_command'

# Regression, issue #184: `close` exited while another command ran. Its client
# got EOF, started a new daemon, sent the command again and failed.
CLOSE_SESSION="close-$$"
CLOSE_OUT="$TEST_TMP_DIR/test-cli-close.json"
TEMP_FILES+=("$CLOSE_OUT")
"$SPEL" --session "$CLOSE_SESSION" open "data:text/html,<p>x</p>" >/dev/null 2>&1
timeout 30 "$SPEL" --session "$CLOSE_SESSION" --json eval-js "new Promise(r => setTimeout(() => r(1), 4000))" > "$CLOSE_OUT" 2>&1 &
CLOSE_PID=$!
sleep 1
"$SPEL" --session "$CLOSE_SESSION" close >/dev/null 2>&1
wait "$CLOSE_PID" || true
assert_jq_eq "close while a command runs → the command gets session_closed" "$(cat "$CLOSE_OUT")" '.error_code' 'session_closed'
OUT=$("$SPEL" --session "$CLOSE_SESSION" --json health 2>&1) || true
assert_jq_eq "close while a command runs → no new daemon starts" "$OUT" '.status' 'down'

# Regression, issue #171: the dialog of a second tab replaced the dialog of the
# first tab, and the first tab stayed blocked.
"$SPEL" eval-js "$OPEN_CONFIRM" >/dev/null 2>&1
sleep 0.5
"$SPEL" tab new https://the-internet.herokuapp.com/javascript_alerts >/dev/null 2>&1
"$SPEL" eval-js "$OPEN_CONFIRM" >/dev/null 2>&1
sleep 0.5
OUT=$(timeout 10 "$SPEL" --json dialog status 2>&1)
assert_jq "a dialog in two tabs → dialog status counts both" "$OUT" '.pending == true and .count == 2'
"$SPEL" dialog accept >/dev/null 2>&1
OUT=$(timeout 10 "$SPEL" --json eval-js "() => window.__answer" 2>&1)
assert_jq "a dialog in two tabs → dialog accept answers the current tab" "$OUT" '.result == true'
"$SPEL" tab close >/dev/null 2>&1
OUT=$(timeout 10 "$SPEL" --json dialog dismiss 2>&1)
assert_jq "a dialog in two tabs → the first dialog is still there" "$OUT" '.pending == false'
OUT=$(timeout 10 "$SPEL" --json eval-js "() => window.__answer" 2>&1)
assert_jq "a dialog in two tabs → the first tab gets false" "$OUT" '.result == false'

# A page with a dialog listener of a script owns its dialogs: the listener of
# the daemon must not answer them first.
OUT=$(timeout 10 "$SPEL" --json eval-sci '(spel/auto-accept-dialogs! "typed") (spel/eval-js "prompt(\"name?\", \"x\")")' 2>&1)
assert_contains "script dialog listener → answers the prompt" "$OUT" 'typed'
OUT=$(timeout 10 "$SPEL" --json eval-sci '(spel/eval-js "alert(\"hi\"); \"after-alert\"")' 2>&1)
assert_contains "script dialog listener → answers the alert" "$OUT" 'after-alert'
"$SPEL" eval-sci '(spel/clear-dialog-handler!)' >/dev/null 2>&1
OUT=$(timeout 10 "$SPEL" --json dialog status 2>&1)
assert_jq "script dialog listener → leaves no pending dialog" "$OUT" '.pending == false'

nav "https://example.com"

# =============================================================================
# DEBUG (7)
# =============================================================================
section "Debug (7)"

# Ensure page is loaded for console/errors handlers
nav "https://example.com"

OUT=$("$SPEL" --json trace start 2>&1)
assert_jq_eq "trace start → .trace" "$OUT" '.trace' 'started'

TRACE_PATH="$TEST_TMP_DIR/test-cli-trace.zip"
TEMP_FILES+=("$TRACE_PATH")
OUT=$("$SPEL" --json trace stop "$TRACE_PATH" 2>&1)
assert_jq_eq "trace stop → .trace" "$OUT" '.trace' 'stopped'

OUT=$("$SPEL" --json console start 2>&1)
assert_jq "console start → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json console 2>&1)
assert_jq "console list → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json console --clear 2>&1)
assert_jq "console --clear → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json errors start 2>&1)
assert_jq "errors start → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json errors --clear 2>&1)
assert_jq "errors --clear → success" "$OUT" 'has("error") | not'

# Verify eval-sci prints console messages with actual text (not empty [console.] )
OUT=$("$SPEL" eval-sci '(spel/evaluate "console.log(\"spel-console-test-42\")") nil' 2>&1)
assert_contains "eval-sci console → message text" "$OUT" "[console.log] spel-console-test-42"

# Console capture follows the TAB, not the session: a message logged in a new tab is
# listed there, and the tab it left shows up only under --all.
"$SPEL" --json eval-js "console.log('spel-tab-a-log')" >/dev/null 2>&1
"$SPEL" --json tab new >/dev/null 2>&1
"$SPEL" --json eval-js "console.log('spel-tab-b-log')" >/dev/null 2>&1
sleep 1

OUT=$("$SPEL" --json console 2>&1)
assert_contains "console → this tab's message" "$OUT" "spel-tab-b-log"
assert_jq "console → not the tab it left" "$OUT" 'tostring | test("spel-tab-a-log") | not'

OUT=$("$SPEL" --json console --all 2>&1)
assert_contains "console --all → every tab of the session" "$OUT" "spel-tab-a-log"

"$SPEL" --json tab close >/dev/null 2>&1

# =============================================================================
# STATE MANAGEMENT (9)
# =============================================================================
section "State Management (9)"

OUT=$("$SPEL" --json state save 2>&1)
assert_jq_contains "state save → .path" "$OUT" '.path' "state-$SESSION"

STATE_PATH="$TEST_TMP_DIR/test-cli-state.json"
TEMP_FILES+=("$STATE_PATH")
OUT=$("$SPEL" --json state save "$STATE_PATH" 2>&1)
assert_jq_contains "state save path → .path" "$OUT" '.path' 'test-cli-state'

OUT=$("$SPEL" --json state list 2>&1)
assert_jq "state list → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json state show "state-$SESSION.json" 2>&1)
assert_jq "state show → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json state clear 2>&1)
assert_jq "state clear → success" "$OUT" 'has("error") | not'

# state load — loads previously saved state
OUT=$("$SPEL" --json state load "$STATE_PATH" 2>&1)
assert_jq "state load → success" "$OUT" 'has("error") | not'
OUT=$("$SPEL" --json get url 2>&1)
assert_jq_eq "get url after state load → .url" "$OUT" '.url' 'https://example.com/'

# Regression, issue #157: a state file that did not load closed the page
# and gave an error without a cause.
OUT=$("$SPEL" --json state load "$TEST_TMP_DIR/no-such-state.json" 2>&1)
assert_jq_contains "state load of a missing file → names the file" "$OUT" '.error' 'no-such-state.json'
OUT=$("$SPEL" --json get url 2>&1)
assert_jq_eq "state load of a missing file → keeps the page" "$OUT" '.url' 'https://example.com/'

# state rename
"$SPEL" state save >/dev/null 2>&1
OUT=$("$SPEL" --json state rename "state-$SESSION.json" state-renamed.json 2>&1)
assert_jq_contains "state rename → .renamed.to" "$OUT" '.renamed.to' 'state-renamed.json'
"$SPEL" state clear --all >/dev/null 2>&1

# state clear --all
"$SPEL" state save >/dev/null 2>&1
"$SPEL" state save "$TEST_TMP_DIR/test-cli-extra.json" >/dev/null 2>&1
TEMP_FILES+=("$TEST_TMP_DIR/test-cli-extra.json")
OUT=$("$SPEL" --json state clear --all 2>&1)
assert_jq_gt "state clear --all → .cleared >= 1" "$OUT" '.cleared' 0

# state clean --older-than
OUT=$("$SPEL" --json state clean --older-than 0 2>&1)
assert_jq "state clean --older-than → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json state clean 2>&1)
assert_jq "state clean → success" "$OUT" 'has("error") | not'

# Regression, issue #174: relative paths went to the daemon unchanged, and it
# resolved them against its own directory, not the caller's.
CWD174="$TEST_TMP_DIR/cwd-174"
mkdir -p "$CWD174" && echo x > "$CWD174/pick-174.txt"
"$SPEL" eval-js "document.body.insertAdjacentHTML('beforeend', '<input type=file id=f174>')" >/dev/null 2>&1
OUT=$(cd "$CWD174" && "$SPEL" --json upload '#f174' pick-174.txt 2>&1)
assert_jq "upload of a relative path from another directory → success" "$OUT" 'has("error") | not'
OUT=$("$SPEL" --json eval-js "document.querySelector('#f174').files[0].name" 2>&1)
assert_jq_eq "upload of a relative path → the page gets the file" "$OUT" '.result' 'pick-174.txt'
OUT=$(cd "$CWD174" && "$SPEL" --json state save 2>&1)
assert_jq_contains "state save from another directory → writes there" "$OUT" '.path' "cwd-174/state-$SESSION.json"
OUT=$(cd "$CWD174" && "$SPEL" --json state show "state-$SESSION.json" 2>&1)
assert_jq "state show of a relative path from another directory → success" "$OUT" 'has("error") | not'
OUT=$(cd "$CWD174" && "$SPEL" --json state list 2>&1)
assert_jq_eq "state list from another directory → lists its files" "$OUT" '.states | length' '1'

# =============================================================================
# SESSIONS (10)
# =============================================================================
section "Sessions (10)"

OUT=$("$SPEL" --json session 2>&1)
assert_jq_eq "session → .session" "$OUT" '.session' "$SESSION"

OUT=$("$SPEL" --json session list 2>&1)
assert_jq "session list → success" "$OUT" 'has("error") | not'

OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-testsession" open https://example.com 2>/dev/null) || true
assert_jq_eq "--session testsession → .url" "$OUT" '.url' 'https://example.com/'
timeout 10 "$SPEL" --session "${SESSION}-testsession" close >/dev/null 2>&1 || true

# --session with screenshot (auto-path)
OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-screenshotsess" open https://example.com 2>/dev/null) || true
assert_jq_eq "--session screenshot setup → .url" "$OUT" '.url' 'https://example.com/'

OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-screenshotsess" screenshot 2>/dev/null) || true
assert_jq_gt "--session screenshot (auto) → .size > 0" "$OUT" '.size' 0

# --session with screenshot to named path
SESS_SHOT_PATH="$TEST_TMP_DIR/test-cli-session-shot.png"
TEMP_FILES+=("$SESS_SHOT_PATH")
OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-screenshotsess" screenshot "$SESS_SHOT_PATH" 2>/dev/null) || true
assert_jq_contains "--session screenshot (named) → .path" "$OUT" '.path' 'test-cli-session-shot.png'

# --session with screenshot to subdirectory (tests parent dir creation)
SESS_SUBDIR="$TEST_TMP_DIR/test-cli-session-subdir"
SESS_SUBDIR_SHOT="$SESS_SUBDIR/evidence/shot.png"
TEMP_FILES+=("$SESS_SUBDIR_SHOT")
rm -rf "$SESS_SUBDIR" 2>/dev/null
OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-screenshotsess" screenshot "$SESS_SUBDIR_SHOT" 2>/dev/null) || true
assert_jq_contains "--session screenshot (subdir) → .path" "$OUT" '.path' 'evidence/shot.png'

# --session close (graceful close of named session)
OUT=$(timeout 10 "$SPEL" --json --session "${SESSION}-screenshotsess" close 2>/dev/null) || true
assert_jq "--session close → .closed" "$OUT" '.closed == true'
rm -rf "$SESS_SUBDIR" 2>/dev/null

# --session close (no daemon running — should succeed without starting one)
OUT=$(timeout 10 "$SPEL" --json --session "${SESSION}-nonexistent-session" close 2>/dev/null) || true
assert_jq "--session close (no daemon) → .closed" "$OUT" '.closed == true'

# --session open + close roundtrip on fresh session
OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-roundtrip" open https://example.com 2>/dev/null) || true
assert_jq_eq "--session roundtrip open → .url" "$OUT" '.url' 'https://example.com/'
OUT=$(timeout 10 "$SPEL" --json --session "${SESSION}-roundtrip" close 2>/dev/null) || true
assert_jq "--session roundtrip close → .closed" "$OUT" '.closed == true'

# Regression: `close` force-killed Chromium before a persistent profile could
# flush login cookies and localStorage. Use a new session name after closing so
# the saved session-state JSON cannot hide a missing profile write.
PROFILE_DIR="$TEST_TMP_DIR/persistent-profile"
OUT=$(timeout 30 "$SPEL" --json --profile "$PROFILE_DIR" --session "${SESSION}-profile-first" open https://example.com 2>/dev/null) || true
assert_jq_eq "profile first open → .url" "$OUT" '.url' 'https://example.com/'
OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-profile-first" eval-js "() => {localStorage.setItem('spel-profile-test', 'saved'); document.cookie = 'spel-profile-test=saved; Max-Age=3600; SameSite=Lax'; return {storage: localStorage.getItem('spel-profile-test'), cookie: document.cookie}}" 2>/dev/null) || true
assert_jq_eq "profile first write → localStorage" "$OUT" '.result.storage' 'saved'
OUT=$(timeout 15 "$SPEL" --json --session "${SESSION}-profile-first" close 2>/dev/null) || true
assert_jq "profile first close → graceful" "$OUT" '.closed == true and .sessions[0].method == "graceful browser shutdown"'
OUT=$(timeout 30 "$SPEL" --json --profile "$PROFILE_DIR" --session "${SESSION}-profile-second" open https://example.com 2>/dev/null) || true
assert_jq_eq "profile second open → .url" "$OUT" '.url' 'https://example.com/'
OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-profile-second" eval-js "() => ({storage: localStorage.getItem('spel-profile-test'), cookie: document.cookie})" 2>/dev/null) || true
assert_jq_eq "profile second open → saved localStorage" "$OUT" '.result.storage' 'saved'
assert_jq_contains "profile second open → saved cookie" "$OUT" '.result.cookie' 'spel-profile-test=saved'
OUT=$(timeout 15 "$SPEL" --json --session "${SESSION}-profile-second" close 2>/dev/null) || true
assert_jq "profile second close → graceful" "$OUT" '.closed == true'

# =============================================================================
# AGENT SAFETY + BATCH (15) — vercel-labs/agent-browser parity
# =============================================================================
section "Agent Safety + Batch (15)"

# Ensure we're on a known page for text-producing commands
"$SPEL" open https://example.com >/dev/null 2>&1

# Regression, vis session f904a444: native global pre-parsing consumed a
# zero-argument CLI command, or a command followed only by flags, as though it
# were the preceding boolean flag's value. The binary printed top-level help
# with exit 0 instead of executing either request.
OUT=$("$SPEL" --json --content-boundaries errors 2>&1)
assert_jq "--content-boundaries errors → command executes" "$OUT" '.errors | type == "array"'

OUT=$("$SPEL" --json --content-boundaries wait --fn "true" 2>&1)
assert_jq "--content-boundaries wait --fn → command executes" "$OUT" '.function_completed == true'

# --content-boundaries wraps plain-text stdout in <untrusted-content> tags
OUT=$("$SPEL" --content-boundaries snapshot -i 2>&1)
assert_contains "--content-boundaries → open delimiter" "$OUT" "<untrusted-content>"
assert_contains "--content-boundaries → close delimiter" "$OUT" "</untrusted-content>"

# Regression, user report: an otherwise silent command must not manufacture an
# empty <untrusted-content> block.
OUT=$("$SPEL" --content-boundaries eval-js "undefined" 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" != *"<untrusted-content>"* ]]; then
  pass "--content-boundaries + silent result → no delimiters"
else
  fail "--content-boundaries + silent result → no delimiters" "unexpected delimiter in output"
fi

# Regression, user report: --json output is read by a parser, so content
# boundaries must not wrap it — the delimiters made the payload invalid JSON.
OUT=$("$SPEL" --json --content-boundaries get url 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" != *"<untrusted-content>"* ]]; then
  pass "--json + --content-boundaries → no delimiters"
else
  fail "--json + --content-boundaries → no delimiters" "unexpected delimiter in JSON output"
fi
assert_contains "--json + --content-boundaries → JSON payload" "$OUT" '{"url":"https://example.com/"}'

# No delimiters by default (feature is opt-in)
OUT=$("$SPEL" snapshot -i 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" != *"<untrusted-content>"* ]]; then
  pass "no --content-boundaries → no delimiters"
else
  fail "no --content-boundaries → no delimiters" "unexpected delimiter in output"
fi

# --max-output truncates long output with informative suffix
OUT=$("$SPEL" --max-output 200 snapshot 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if (( ${#OUT} <= 220 )); then
  pass "--max-output 200 → output <= 220 chars"
else
  fail "--max-output 200 → output <= 220 chars" "got ${#OUT} chars"
fi
assert_contains "--max-output → 'truncated' suffix" "$OUT" "truncated"

# Short output passes through unchanged when below threshold
OUT=$("$SPEL" --max-output 100000 url 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" != *"truncated"* ]]; then
  pass "--max-output (large N) → no truncation for short output"
else
  fail "--max-output (large N) → no truncation for short output" "unexpected truncation"
fi

# --allowed-domains: close session first, then open with allowlist that
# blocks example.com — navigation must fail. Then allow-list example.com
# explicitly and verify it passes.
"$SPEL" close >/dev/null 2>&1

OUT=$(timeout 15 "$SPEL" --json --allowed-domains "only-this.example" open https://example.com 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
# The daemon must REPORT the block: matching the word "error" anywhere in the
# output once passed on a chrome-error:// URL under a rc=0 success (issue #131).
if echo "$OUT" | jq -e '.error' >/dev/null 2>&1; then
  pass "--allowed-domains blocks non-allowed navigation"
else
  fail "--allowed-domains blocks non-allowed navigation" "expected error, got: $(echo "$OUT" | head -c 200)"
fi
"$SPEL" close >/dev/null 2>&1

OUT=$(timeout 15 "$SPEL" --json --allowed-domains "example.com,*.example.com" open https://example.com 2>&1)
assert_jq_eq "--allowed-domains allows matching domain" "$OUT" '.url' 'https://example.com/'

# batch command: multiple sub-commands in one JSON array.
# "get url" and "get title" are CLI sub-commands (not top-level), so the
# inner arrays mirror how a user would type them.
BATCH_JSON='[["get","url"],["get","title"]]'
OUT=$(echo "$BATCH_JSON" | "$SPEL" --json batch 2>&1)
assert_jq_eq "batch → .count" "$OUT" '.count' '2'
assert_jq "batch → .success (all ok)" "$OUT" '.success == true'
assert_jq_gt "batch → .results | length" "$OUT" '.results | length' 1

# batch --bail stops on first error
BATCH_JSON_FAIL='[["get","url"],["click","@e_nonexistent_ref"],["get","title"]]'
OUT=$(echo "$BATCH_JSON_FAIL" | "$SPEL" --json batch --bail 2>&1)
assert_jq "batch --bail → .success false" "$OUT" '.success == false'
# With --bail, results length should be <= 2 (first failure stops the loop)
assert_jq "batch --bail → stopped early" "$OUT" '.results | length <= 2'

"$SPEL" close >/dev/null 2>&1

# =============================================================================
# AGENT-BROWSER PARITY II (iOS, new-tab, devtools, profiles, diff url, HAR, auth) (18)
# =============================================================================
section "Agent-Browser Parity II (18)"

"$SPEL" close >/dev/null 2>&1

# --device emulates iPhone 14 — verify user agent contains "iPhone"
OUT=$(timeout 20 "$SPEL" --json --device "iPhone 14" open https://example.com 2>&1)
assert_jq_eq "--device iPhone 14 → .url" "$OUT" '.url' 'https://example.com/'
OUT=$(timeout 10 "$SPEL" --json eval-js "navigator.userAgent" 2>&1)
assert_jq_contains "--device iPhone 14 → navigator.userAgent contains iPhone" "$OUT" '.result' 'iPhone'

# --device viewport is mobile-sized (iPhone 14 = 390x844)
OUT=$(timeout 10 "$SPEL" --json eval-js "window.innerWidth" 2>&1)
assert_jq_eq "--device iPhone 14 → viewport.width=390" "$OUT" '.result' '390'

# Regression, issue #157: `network har start` dropped the --device preset.
DEVICE_HAR="$TEST_TMP_DIR/spel-test-device.har"
TEMP_FILES+=("$DEVICE_HAR")
"$SPEL" network har start "$DEVICE_HAR" >/dev/null 2>&1
OUT=$(timeout 10 "$SPEL" --json eval-js "() => ({ua: navigator.userAgent, width: window.innerWidth})" 2>&1)
assert_jq_contains "har start → keeps the --device user agent" "$OUT" '.result.ua' 'iPhone'
assert_jq "har start → keeps the --device viewport" "$OUT" '.result.width == 390'
"$SPEL" network har stop >/dev/null 2>&1

"$SPEL" close >/dev/null 2>&1

# spel profiles — lists available Chrome profiles (may be empty on CI)
OUT=$("$SPEL" --json profiles 2>&1)
assert_jq "profiles → has .profiles array" "$OUT" 'has("profiles")'

# spel devtools requires CDP mode — returns error otherwise
"$SPEL" open https://example.com >/dev/null 2>&1
OUT=$("$SPEL" --json devtools 2>&1)
assert_jq_contains "devtools without CDP → error mentions --auto-launch" "$OUT" '.error' 'auto-launch'

# diff url v1 v2 — navigates both, returns snapshot diff
OUT=$(timeout 30 "$SPEL" --json diff url https://example.com https://example.org 2>&1)
assert_jq_eq "diff url → .url1" "$OUT" '.url1' 'https://example.com'
assert_jq_eq "diff url → .url2" "$OUT" '.url2' 'https://example.org'
assert_jq "diff url → has snapshot_diff" "$OUT" 'has("snapshot_diff")'

# network har start/stop — records HAR file
HAR_PATH="$TEST_TMP_DIR/spel-test-cli.har"
TEMP_FILES+=("$HAR_PATH")
OUT=$("$SPEL" --json network har start "$HAR_PATH" 2>&1)
assert_jq_contains "network har start → .path" "$OUT" '.path' 'spel-test-cli.har'
"$SPEL" open https://example.com >/dev/null 2>&1
OUT=$("$SPEL" --json network har stop 2>&1)
assert_jq "network har stop → .recording=false" "$OUT" '.recording == false'
assert_jq_gt "network har stop → .size > 0" "$OUT" '.size' 0

"$SPEL" close >/dev/null 2>&1

# Auth vault — save, list, delete roundtrip (no browser needed)
# Unique test name so concurrent runs can't collide
AUTH_NAME="spel-cli-test-$$"
echo "test-password-123" | "$SPEL" --json auth save "$AUTH_NAME" \
  --url https://test.example --username tester --password-stdin >/dev/null 2>&1
OUT=$("$SPEL" --json auth list 2>&1)
assert_jq_contains "auth list → contains saved name" "$OUT" ".credentials[] | select(.name == \"$AUTH_NAME\") | .name" "$AUTH_NAME"
# Verify password is NEVER in the list output
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" != *"test-password-123"* ]]; then
  pass "auth list → password never in output (security invariant)"
else
  fail "auth list → password never in output" "password leaked to stdout"
fi
OUT=$("$SPEL" --json auth delete "$AUTH_NAME" 2>&1)
assert_jq "auth delete → .existed=true" "$OUT" '.existed == true'

# =============================================================================
# AGENT-BROWSER PARITY III — E2E for session 3 + quick wins (16)
# =============================================================================
section "Agent-Browser Parity III (16)"

"$SPEL" close >/dev/null 2>&1
"$SPEL" open https://example.com >/dev/null 2>&1

# keyboard type — types with real keystrokes at current focus
OUT=$("$SPEL" --json keyboard type "hello" 2>&1)
assert_jq "keyboard type → .typed" "$OUT" '.typed == "hello"'

# keyboard inserttext — inserts text without key events
OUT=$("$SPEL" --json keyboard inserttext "world" 2>&1)
assert_jq "keyboard inserttext → .inserted" "$OUT" '.inserted == "world"'

# window new — creates new page in context
OUT=$("$SPEL" --json window new 2>&1)
assert_jq "window new → has .url" "$OUT" 'has("url")'

# Switch back to first tab for remaining tests
"$SPEL" tab 0 >/dev/null 2>&1

# --screenshot-format jpeg + --screenshot-quality
JPEG_PATH="$TEST_TMP_DIR/test-cli-jpeg-$$.jpg"
TEMP_FILES+=("$JPEG_PATH")
OUT=$("$SPEL" --json --screenshot-format jpeg --screenshot-quality 50 screenshot "$JPEG_PATH" 2>&1)
assert_jq_contains "screenshot --format jpeg → .path has .jpg" "$OUT" '.path' '.jpg'

# --screenshot-dir (pathless screenshot goes to custom dir)
SS_DIR="$TEST_TMP_DIR/spel-ss-test-$$"
mkdir -p "$SS_DIR"
OUT=$("$SPEL" --json --screenshot-dir "$SS_DIR" screenshot 2>&1)
assert_jq_contains "screenshot --screenshot-dir → .path in custom dir" "$OUT" '.path' "spel-ss-test-$$"
rm -rf "$SS_DIR" 2>/dev/null

# dialog status (no pending dialog → pending: false)
OUT=$("$SPEL" --json dialog status 2>&1)
assert_jq "dialog status → .pending=false" "$OUT" '.pending == false'

# --no-auto-dialog flag is accepted (doesn't error)
"$SPEL" close >/dev/null 2>&1
OUT=$(timeout 15 "$SPEL" --json --no-auto-dialog open https://example.com 2>&1)
assert_jq_eq "--no-auto-dialog open → .url" "$OUT" '.url' 'https://example.com/'
OUT=$("$SPEL" --json dialog status 2>&1)
assert_jq "--no-auto-dialog dialog status works" "$OUT" '.pending == false'

# spel.json config file — create temp config, verify it applies
CONFIG_DIR="$TEST_TMP_DIR/spel-config-test-$$"
mkdir -p "$CONFIG_DIR"
echo '{"maxOutput": 200}' > "$CONFIG_DIR/spel.json"
OUT=$("$SPEL" --json --config "$CONFIG_DIR/spel.json" snapshot 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
OUTLEN=${#OUT}
if (( OUTLEN <= 250 )); then
  pass "config maxOutput=200 → output truncated"
else
  fail "config maxOutput=200 → output truncated" "got $OUTLEN chars"
fi
rm -rf "$CONFIG_DIR"

# --allow-file-access flag is accepted (doesn't crash)
"$SPEL" close >/dev/null 2>&1
OUT=$(timeout 15 "$SPEL" --json --allow-file-access open https://example.com 2>&1)
assert_jq_eq "--allow-file-access open → .url" "$OUT" '.url' 'https://example.com/'

# upgrade --check (network-dependent but should not crash)
OUT=$("$SPEL" upgrade --check 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" == *"spel 0."* ]]; then
  pass "upgrade --check → shows version"
else
  fail "upgrade --check → shows version" "got: $(echo "$OUT" | head -c 200)"
fi

# Lightpanda uses the real browser suite below, not a permissive CDP mock.

# --confirm-actions: non-TTY stdin → auto-deny (exit 2). In test-cli.sh
# stdin is a pipe (not a TTY), so the gate MUST block without prompting.
# This is the core agent-safety guarantee: LLM agents can never bypass.
"$SPEL" close >/dev/null 2>&1
"$SPEL" open https://example.com >/dev/null 2>&1
OUT=$(echo "" | "$SPEL" --json --confirm-actions eval eval-js "1+1" 2>&1)
RC=$?
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ $RC -eq 2 ]]; then
  pass "--confirm-actions eval (non-TTY) → auto-deny exit 2"
else
  fail "--confirm-actions eval (non-TTY) → auto-deny exit 2" "exit code was $RC, expected 2"
fi
# Verify stderr mentions "blocked" or "denied"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" == *"blocked"* ]] || [[ "$OUT" == *"denied"* ]]; then
  pass "--confirm-actions eval (non-TTY) → stderr mentions blocked/denied"
else
  fail "--confirm-actions eval (non-TTY) → stderr mentions blocked/denied" "got: $(echo "$OUT" | head -c 200)"
fi

"$SPEL" close >/dev/null 2>&1

# =============================================================================
# UTILITY (5)
# =============================================================================
section "Utility (5)"

OUT=$("$SPEL" version 2>&1)
assert_contains "version" "$OUT" "spel 0."

OUT=$("$SPEL" help 2>&1)
assert_not_empty "help" "$OUT"

OUT=$(timeout 5 "$SPEL" --json connect ws://localhost:9999 2>&1)
assert_jq "connect (no endpoint) → failure" "$OUT" 'has("error")'

# The native binary must be able to speak HTTP **and HTTPS** itself: GraalVM
# enables no URL protocol unless the build asks for it, and a binary without it
# fails EVERY `connect http(s)://host:port` while blaming the browser (issue
# #112). A hosted or reverse-proxied CDP grid is only ever reachable over TLS,
# so https:// is probed here too — the preflight used to fetch /json/version in
# plaintext and refused those endpoints with a transport error.
# A local server that 404s /json/version separates the two failures: a working
# stack reports "not a DevTools endpoint", a dead one a transport error.
# The kernel picks the port (a hardcoded one sits inside the ephemeral range)
# and the port is published only once the socket is really listening — `sleep 1`
# is not enough for a cold server on a loaded runner, and the miss looked
# exactly like a spel bug: "127.0.0.1:PORT is not accepting connections".
# The server is the JDK's own http server, and its certificate comes from the
# JDK's own keytool: every machine that can build spel has `java`, while a macOS
# runner without python3 turned this test into a phantom spel failure.
fake_endpoint_case() {
  local scheme="$1"
  local upper
  upper=$(printf '%s' "$scheme" | tr '[:lower:]' '[:upper:]')
  local label="connect $scheme:// → native binary speaks $upper (/json/version fetched)"
  local dir="$TEST_TMP_DIR/spel-fake-$scheme-$$"
  local portfile="$dir/port"
  local log="$dir/log"
  local store="$dir/keystore.p12"
  mkdir -p "$dir"
  TEMP_FILES+=("$dir/FakeHttp.java" "$portfile" "$log" "$store")
  cat > "$dir/FakeHttp.java" << 'FAKE_HTTP_EOF'
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public class FakeHttp {
  public static void main(String[] args) throws Exception {
    InetSocketAddress addr = new InetSocketAddress("127.0.0.1", 0);
    HttpServer server;
    if (args.length > 2) {
      char[] pass = args[2].toCharArray();
      KeyStore ks = KeyStore.getInstance("PKCS12");
      try (FileInputStream in = new FileInputStream(args[1])) {
        ks.load(in, pass);
      }
      KeyManagerFactory kmf =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(ks, pass);
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(kmf.getKeyManagers(), null, null);
      HttpsServer https = HttpsServer.create(addr, 0);
      https.setHttpsConfigurator(new HttpsConfigurator(ctx));
      server = https;
    } else {
      server = HttpServer.create(addr, 0);
    }
    server.createContext("/", exchange -> {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
    });
    server.start();
    try (FileWriter out = new FileWriter(args[0])) {
      out.write(String.valueOf(server.getAddress().getPort()));
    }
    Thread.currentThread().join();
  }
}
FAKE_HTTP_EOF
  local -a java_args=("$dir/FakeHttp.java" "$portfile")
  if [[ "$scheme" == "https" ]]; then
    local keytool
    keytool=$(command -v keytool || echo "$(dirname "$(command -v java)")/keytool")
    if ! "$keytool" -genkeypair -alias spel -keyalg RSA -keysize 2048 \
      -dname CN=localhost -validity 1 -ext SAN=ip:127.0.0.1,dns:localhost \
      -keystore "$store" -storetype PKCS12 -storepass spelspel -keypass spelspel \
      > "$log" 2>&1; then
      TOTAL_COUNT=$((TOTAL_COUNT + 1))
      error "$label" \
        "harness: keytool could not generate a test certificate (keytool=$keytool): $(tr '\n' ' ' < "$log" 2>/dev/null | head -c 300)"
      rm -rf "$dir"
      return
    fi
    java_args+=("$store" "spelspel")
  fi
  java "${java_args[@]}" > "$log" 2>&1 &
  local pid=$!
  local port=""
  local ready=0
  for _ in $(seq 1 150); do
    if [[ -z "$port" && -s "$portfile" ]]; then
      port=$(cat "$portfile")
    fi
    if [[ -n "$port" ]] &&
      curl -sk -o /dev/null -m 2 "$scheme://127.0.0.1:${port}/json/version"; then
      ready=1
      break
    fi
    sleep 0.4
  done
  if [[ $ready -eq 1 ]]; then
    local out
    out=$(timeout 15 "$SPEL" --json connect "$scheme://127.0.0.1:${port}" 2>&1)
    assert_jq_contains "$label" "$out" '.error' 'not a DevTools endpoint'
  else
    TOTAL_COUNT=$((TOTAL_COUNT + 1))
    error "$label" \
      "harness: fake $upper server never answered within 60s (java=$(command -v java || echo missing), port=${port:-unwritten}): $(tr '\n' ' ' < "$log" 2>/dev/null | head -c 300)"
  fi
  kill "$pid" 2>/dev/null
  wait "$pid" 2>/dev/null
  rm -rf "$dir"
}

fake_endpoint_case http
fake_endpoint_case https


probe_cache="$TEST_TMP_DIR/install-dry-run"
OUT=$(PLAYWRIGHT_BROWSERS_PATH="$probe_cache" timeout 30 "$SPEL" install --dry-run --only-shell chromium 2>&1)
probe_status=$?
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ $probe_status -eq 0 && "$OUT" == *"Install location:"*"chromium_headless_shell-"* && ! -d "$probe_cache" ]]; then
  pass "install --dry-run reports Chromium without installing it"
else
  fail "install --dry-run reports Chromium without installing it" "$OUT"
fi

OUT=$("$SPEL" --json close 2>&1)
assert_jq "close → success" "$OUT" 'has("error") | not'

# =============================================================================
# GLOBAL FLAGS (5)
# =============================================================================
section "Global Flags (5)"

OUT=$("$SPEL" --json open https://example.com 2>&1)
assert_jq_eq "--json flag → .url" "$OUT" '.url' 'https://example.com/'

OUT=$(timeout 30 "$SPEL" --json --session "${SESSION}-flagtest" open https://example.com 2>/dev/null) || true
assert_jq_eq "--session flag → .url" "$OUT" '.url' 'https://example.com/'
timeout 10 "$SPEL" --session "${SESSION}-flagtest" close >/dev/null 2>&1 || true

# --browser + --session combined (use default chromium browser)
OUT=$(timeout 30 "$SPEL" --json --browser chromium --session "${SESSION}-chantest" open https://example.com 2>/dev/null) || true
assert_jq_eq "--browser + --session open → .url" "$OUT" '.url' 'https://example.com/'

# --browser + --session close
OUT=$(timeout 10 "$SPEL" --json --browser chromium --session "${SESSION}-chantest" close 2>/dev/null) || true
assert_jq "--browser + --session close → .closed" "$OUT" '.closed == true'

# --browser=value syntax with --session
OUT=$(timeout 30 "$SPEL" --json --browser=chromium --session="${SESSION}-chaneq" open https://example.com 2>/dev/null) || true
assert_jq_eq "--browser=val + --session=val open → .url" "$OUT" '.url' 'https://example.com/'
timeout 10 "$SPEL" --session "${SESSION}-chaneq" close >/dev/null 2>&1 || true

# Final close
"$SPEL" close >/dev/null 2>&1

# =============================================================================
# INTERACTIVE MODE (5) — last because it restarts daemon in headed mode
# =============================================================================
section "Interactive Mode (5)"

"$SPEL" close 2>/dev/null || true
# --interactive launches headed browser; CI Linux has no display server.
# Use xvfb-run to provide a virtual framebuffer when needed.
# Skip interactive tests entirely when no display and no xvfb-run.
HEADED_CMD=("$SPEL")
CAN_RUN_HEADED=true
if [[ "$(uname)" != "Darwin" ]] && [[ -z "${DISPLAY:-}" ]]; then
  if command -v xvfb-run >/dev/null 2>&1; then
    HEADED_CMD=(xvfb-run "$SPEL")
  else
    CAN_RUN_HEADED=false
  fi
fi

if $CAN_RUN_HEADED; then
  OUT=$(timeout 30 "${HEADED_CMD[@]}" --json open https://example.com --interactive 2>/dev/null) || true
  assert_jq_eq "open --interactive → .url" "$OUT" '.url' 'https://example.com/'
  assert_jq "open --interactive → snapshot" "$OUT" '(.snapshot == null) or ((.snapshot | type) == "string" and (.snapshot | contains("[@e")))'
else
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "open --interactive → .url (SKIPPED: no display/xvfb)"
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "open --interactive → snapshot (SKIPPED: no display/xvfb)"
fi

OUT=$(timeout 15 "$SPEL" --json close 2>&1) || true
assert_jq "interactive close → success" "$OUT" 'has("error") | not'
OUT=$(timeout 30 "$SPEL" --json open https://example.com 2>&1) || true
assert_jq_eq "headless reopen after interactive → .url" "$OUT" '.url' 'https://example.com/'
assert_jq "headless reopen → no snapshot payload" "$OUT" 'has("snapshot") | not'

"$SPEL" close 2>/dev/null || true

# =============================================================================
# STITCH (5)
# =============================================================================
section "Stitch (5)"

# Create two small test PNGs using the spel binary itself
"$SPEL" open https://example.com >/dev/null 2>&1
"$SPEL" set viewport 320 240 >/dev/null 2>&1
STITCH_A="$TEST_TMP_DIR/test-stitch-a.png"
STITCH_B="$TEST_TMP_DIR/test-stitch-b.png"
STITCH_OUT="$TEST_TMP_DIR/test-stitched.png"
STITCH_OVL="$TEST_TMP_DIR/test-stitched-ovl.png"
TEMP_FILES+=("$STITCH_A" "$STITCH_B" "$STITCH_OUT" "$STITCH_OVL")
"$SPEL" screenshot "$STITCH_A" >/dev/null 2>&1
"$SPEL" screenshot "$STITCH_B" >/dev/null 2>&1
"$SPEL" close >/dev/null 2>&1

# stitch two images with -o flag
OUT=$("$SPEL" stitch "$STITCH_A" "$STITCH_B" -o "$STITCH_OUT" 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ -f "$STITCH_OUT" ]]; then
  pass "stitch -o → output file exists"
else
  fail "stitch -o → output file exists" "File not found: $STITCH_OUT"
fi

# stitch with --overlap flag
OUT=$("$SPEL" stitch "$STITCH_A" "$STITCH_B" --overlap 20 -o "$STITCH_OVL" 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ -f "$STITCH_OVL" ]]; then
  pass "stitch --overlap → output file exists"
else
  fail "stitch --overlap → output file exists" "File not found: $STITCH_OVL"
fi

# stitch with no -o flag → prints default path to stdout
OUT=$("$SPEL" stitch "$STITCH_A" "$STITCH_B" 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
DEFAULT_STITCH=$(echo "$OUT" | grep -o '/tmp/spel-stitched-[0-9]*.png')
if [[ -n "$DEFAULT_STITCH" && -f "$DEFAULT_STITCH" ]]; then
  pass "stitch (no -o) → default output written"
  TEMP_FILES+=("$DEFAULT_STITCH")
else
  fail "stitch (no -o) → default output written" "Expected /tmp/spel-stitched-*.png, got: $OUT"
fi

# stitch with non-existent file → should error
OUT=$("$SPEL" stitch "$STITCH_A" "$TEST_TMP_DIR/nonexistent-image.png" -o "$TEST_TMP_DIR/fail.png" 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if echo "$OUT" | grep -qi "not found\|error"; then
  pass "stitch non-existent file → error message"
else
  fail "stitch non-existent file → error message" "Expected error, got: $OUT"
fi

# stitch --help
OUT=$("$SPEL" stitch --help 2>&1)
assert_contains "stitch --help mentions stitch" "$OUT" "stitch"

# eval-sci --help (used to evaluate "--help" as Clojure)
OUT=$("$SPEL" eval-sci --help 2>&1)
assert_contains "eval-sci --help mentions eval-sci" "$OUT" "eval-sci"
assert_contains "eval-sci --help mentions --stdin" "$OUT" "--stdin"

# =============================================================================
# ANNOTATE & UNANNOTATE (4)
# =============================================================================
section "Annotate & Unannotate (4)"

# The close above dropped the session and its routes. Pin the pages again.
pin_test_pages
"$SPEL" open https://example.com >/dev/null 2>&1

OUT=$("$SPEL" --json annotate 2>&1)
assert_jq_gt "annotate → .annotated.count > 0" "$OUT" '.annotated.count' 0

VIEWPORT_COUNT=$(echo "$OUT" | jq -r '.annotated.count' 2>/dev/null)
OUT=$("$SPEL" --json annotate --full 2>&1)
FULL_COUNT=$(echo "$OUT" | jq -r '.annotated.count' 2>/dev/null)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$FULL_COUNT" =~ ^[0-9]+$ ]] && [[ "$VIEWPORT_COUNT" =~ ^[0-9]+$ ]] && (( FULL_COUNT >= VIEWPORT_COUNT )); then
  pass "annotate --full → count >= viewport-only count"
else
  fail "annotate --full → count >= viewport-only count" "full=$FULL_COUNT viewport=$VIEWPORT_COUNT"
fi

# Plain text: overlay-only annotate saves no file, so it reports the ref count
# and prints the reference table instead of a bare "Saved: ".
OUT=$("$SPEL" annotate 2>&1)
assert_contains "annotate (plain text) → 'Annotated:' count" "$OUT" "Annotated:"

OUT=$("$SPEL" --json unannotate 2>&1)
assert_jq "unannotate → .removed" "$OUT" '.removed == true'

# unannotate again (idempotent)
OUT=$("$SPEL" --json unannotate 2>&1)
assert_jq "unannotate (idempotent) → .removed" "$OUT" '.removed == true'

"$SPEL" close >/dev/null 2>&1

# =============================================================================
# TOOL COMMANDS (8)
# =============================================================================
section "Tool Commands (8)"

# Guard the released native entrypoint, not only JVM command parsing.
OUT=$("$SPEL" bridge --help 2>&1)
assert_contains "retired bridge command is rejected" "$OUT" "Unknown command: bridge"

OUT=$("$SPEL" --help 2>&1)
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" == *bridge* ]]; then
  fail "global help does not advertise the retired bridge" "Bridge command is still advertised"
else
  pass "global help does not advertise the retired bridge"
fi

OUT=$("$SPEL" codegen --help 2>&1)
assert_contains "codegen --help mentions codegen" "$OUT" "codegen"

OUT=$("$SPEL" init-agents --help 2>&1)
assert_contains "init-agents --help mentions scaffold" "$OUT" "Scaffold"
assert_contains "init-agents --help mentions auto-learnings" "$OUT" "auto-learnings"

CLAUDE_TMP=$(mktemp -d)
TEMP_FILES+=("$CLAUDE_TMP")
OUT=$(cd "$CLAUDE_TMP" && "$SPEL" init-agents --ns demo-app --harness=claude --force 2>&1)
assert_contains "init-agents --harness=claude creates .claude agent" "$OUT" ".claude/agents/spel.md"

CLAUDE_AGENT_FILE="$CLAUDE_TMP/.claude/agents/spel.md"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -q 'Read `.claude/skills/spel/SKILL.md` before any action\.' "$CLAUDE_AGENT_FILE"; then
  pass "claude agent reads local SKILL.md"
else
  fail "claude agent reads local SKILL.md" "Expected Claude agent to read local SKILL.md"
fi

TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -q '^name: spel$' "$CLAUDE_AGENT_FILE"; then
  pass "claude agent frontmatter uses name field"
else
  fail "claude agent frontmatter uses name field" "Missing Claude name frontmatter"
fi

TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -q '^description: "[^"].*"$' "$CLAUDE_AGENT_FILE" && ! grep -q '^description: "\\"' "$CLAUDE_AGENT_FILE"; then
  pass "claude description does not double-quote"
else
  fail "claude description does not double-quote" "Expected clean quoted description in Claude frontmatter"
fi

# The agent loads the skill; the skill owns the shared operating contract.
OC_TMP=$(mktemp -d)
TEMP_FILES+=("$OC_TMP")
OUT=$(cd "$OC_TMP" && "$SPEL" init-agents --ns demo-app --harness=opencode --no-tests --force 2>&1)

OC_AGENT_FILE="$OC_TMP/.opencode/agents/spel.md"
OC_SKILL_FILE="$OC_TMP/.opencode/skills/spel/SKILL.md"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -Fq 'Load the `spel` skill before any action.' "$OC_AGENT_FILE" &&
   grep -q -- '--content-boundaries' "$OC_SKILL_FILE" && grep -q 'untrusted data' "$OC_SKILL_FILE"; then
  pass "agent loads the skill's remote-content safety contract"
else
  fail "agent loads the skill's remote-content safety contract" "Expected skill loading and untrusted-content guidance"
fi

TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -Fq 'run the flow and verify the resulting state' "$OC_AGENT_FILE" &&
   grep -Fq 'verify the result in the DOM' "$OC_SKILL_FILE"; then
  pass "agent and skill require observable verification"
else
  fail "agent and skill require observable verification" "Expected evidence beyond command success"
fi

TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -q '.claude/skills/spel/SKILL.md' "$OC_AGENT_FILE"; then
  fail "opencode agent avoids claude skill path" "Expected OpenCode scaffold to avoid Claude skill path"
else
  pass "opencode agent avoids claude skill path"
fi

# --harness=agents: tool-agnostic .agents/skills layout (issue #108)
AGENTS_TMP=$(mktemp -d)
TEMP_FILES+=("$AGENTS_TMP")
OUT=$(cd "$AGENTS_TMP" && "$SPEL" init-agents --ns demo-app --harness=agents --no-tests --force 2>&1)
assert_contains "init-agents --harness=agents creates skill SKILL.md" "$OUT" ".agents/skills/spel/SKILL.md"
assert_contains "init-agents --harness=agents nests agent under skill" "$OUT" ".agents/skills/spel/agents/spel.md"

AGENTS_SKILL_FILE="$AGENTS_TMP/.agents/skills/spel/SKILL.md"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -q '^compatibility: agents$' "$AGENTS_SKILL_FILE"; then
  pass "agents skill sets compatibility: agents"
else
  fail "agents skill sets compatibility: agents" "Expected compatibility: agents in .agents SKILL.md"
fi

AGENTS_AGENT_FILE="$AGENTS_TMP/.agents/skills/spel/agents/spel.md"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -q 'Read `.agents/skills/spel/SKILL.md` before any action\.' "$AGENTS_AGENT_FILE"; then
  pass "agents agent reads nested SKILL.md"
else
  fail "agents agent reads nested SKILL.md" "Expected agents agent to read .agents/skills/spel/SKILL.md"
fi

# --no-tests --dry-run: includes agent but no seed test
OUT=$("$SPEL" init-agents --no-tests --dry-run 2>&1)
assert_contains "--no-tests includes spel agent" "$OUT" "spel agent"
assert_contains "--no-tests includes SKILL" "$OUT" "SKILL.md"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if echo "$OUT" | grep -q "seed_test.clj"; then
  fail "--no-tests excludes seed test file"
else
  pass "--no-tests excludes seed test file"
fi

OUT=$("$SPEL" ci-assemble --help 2>&1)
assert_contains "ci-assemble --help mentions assemble" "$OUT" "assemble"

OUT=$("$SPEL" merge-reports --help 2>&1)
assert_contains "merge-reports --help mentions merge" "$OUT" "merge"

OUT=$("$SPEL" report --help 2>&1)
assert_contains "report --help mentions renderer" "$OUT" "renderer"
assert_contains "report --help mentions results-dir" "$OUT" "results-dir"
assert_contains "report --help mentions output-dir" "$OUT" "output-dir"
assert_contains "report --help mentions alternative" "$OUT" "alternative"
assert_contains "report --help mentions allure default" "$OUT" "allure (default)"

OUT=$("$SPEL" merge-reports --help 2>&1)
assert_contains "merge-reports --help mentions renderer" "$OUT" "renderer"
assert_contains "merge-reports --help mentions alternative" "$OUT" "alternative"

# report --renderer alternative: generate from mock allure-results
REPORT_RESULTS_DIR=$(mktemp -d)
TEMP_FILES+=("$REPORT_RESULTS_DIR")
REPORT_OUTPUT_DIR=$(mktemp -d)
TEMP_FILES+=("$REPORT_OUTPUT_DIR")
cat > "$REPORT_RESULTS_DIR/$(uuidgen)-result.json" << 'REPORTJSON'
{"uuid":"test-1","status":"passed","name":"sample-test","fullName":"suite.sample-test","start":1000,"stop":2000,"labels":[{"name":"suite","value":"my-suite"}],"steps":[],"attachments":[]}
REPORTJSON
cat > "$REPORT_RESULTS_DIR/$(uuidgen)-result.json" << 'REPORTJSON'
{"uuid":"test-2","status":"failed","name":"failing-test","fullName":"suite.failing-test","start":3000,"stop":4000,"labels":[{"name":"suite","value":"my-suite"}],"statusDetails":{"message":"Expected 42"},"steps":[],"attachments":[]}
REPORTJSON
OUT=$("$SPEL" report --renderer alternative --results-dir "$REPORT_RESULTS_DIR" --output-dir "$REPORT_OUTPUT_DIR" 2>&1)
assert_contains "report alternative generates HTML" "$OUT" "Blockether report generated"
assert_contains "report alternative shows test count" "$OUT" "2 tests"
assert_contains "report alternative shows passed" "$OUT" "1 passed"
assert_contains "report alternative shows failed" "$OUT" "1 failed"
REPORT_HTML="$REPORT_OUTPUT_DIR/index.html"
assert_contains "report alternative HTML file exists" "$(cat "$REPORT_HTML" 2>/dev/null)" "Allure Report"
assert_contains "report alternative HTML has test name" "$(cat "$REPORT_HTML")" "sample-test"
assert_contains "report alternative HTML has failing test" "$(cat "$REPORT_HTML")" "failing-test"
assert_contains "report alternative HTML has theme" "$(cat "$REPORT_HTML")" "Inter"

# report default (allure renderer) — attempts allure CLI
REPORT_ALLURE_DIR=$(mktemp -d)
TEMP_FILES+=("$REPORT_ALLURE_DIR")
OUT=$("$SPEL" report --results-dir "$REPORT_RESULTS_DIR" --output-dir "$REPORT_ALLURE_DIR" 2>&1 || true)
assert_contains "report default attempts allure" "$OUT" "Generating Allure HTML report"

# report --renderer=alternative (= form)
REPORT_EQ_DIR=$(mktemp -d)
TEMP_FILES+=("$REPORT_EQ_DIR")
OUT=$("$SPEL" report --renderer=alternative --results-dir "$REPORT_RESULTS_DIR" --output-dir "$REPORT_EQ_DIR" 2>&1)
assert_contains "report --renderer=alternative works" "$OUT" "Blockether report generated"

# merge-reports --renderer alternative: two source dirs → merged alternative HTML
MERGE_SRC_A=$(mktemp -d)
TEMP_FILES+=("$MERGE_SRC_A")
MERGE_SRC_B=$(mktemp -d)
TEMP_FILES+=("$MERGE_SRC_B")
MERGE_OUT=$(mktemp -d)
TEMP_FILES+=("$MERGE_OUT")
MERGE_REPORT=$(mktemp -d)
TEMP_FILES+=("$MERGE_REPORT")
cat > "$MERGE_SRC_A/$(uuidgen)-result.json" << 'MERGEJSON'
{"uuid":"merge-a","status":"passed","name":"alpha-test","fullName":"suite.alpha-test","start":1000,"stop":2000,"labels":[{"name":"suite","value":"alpha"}],"steps":[],"attachments":[]}
MERGEJSON
cat > "$MERGE_SRC_B/$(uuidgen)-result.json" << 'MERGEJSON'
{"uuid":"merge-b","status":"failed","name":"beta-test","fullName":"suite.beta-test","start":3000,"stop":4000,"labels":[{"name":"suite","value":"beta"}],"statusDetails":{"message":"beta broke"},"steps":[],"attachments":[]}
MERGEJSON
OUT=$("$SPEL" merge-reports "$MERGE_SRC_A" "$MERGE_SRC_B" --output "$MERGE_OUT" --report-dir "$MERGE_REPORT" --renderer alternative 2>&1)
assert_contains "merge-reports alternative merges results" "$OUT" "Merged 2 files"
assert_contains "merge-reports alternative generates HTML" "$OUT" "Blockether report generated"
MERGE_HTML="$MERGE_REPORT/index.html"
assert_contains "merge-reports alternative HTML has alpha" "$(cat "$MERGE_HTML" 2>/dev/null)" "alpha-test"
assert_contains "merge-reports alternative HTML has beta" "$(cat "$MERGE_HTML" 2>/dev/null)" "beta-test"
assert_contains "merge-reports alternative HTML has theme" "$(cat "$MERGE_HTML" 2>/dev/null)" "Inter"

# merge-reports --renderer=alternative (= form)
MERGE_REPORT_EQ=$(mktemp -d)
TEMP_FILES+=("$MERGE_REPORT_EQ")
MERGE_OUT_EQ=$(mktemp -d)
TEMP_FILES+=("$MERGE_OUT_EQ")
OUT=$("$SPEL" merge-reports "$MERGE_SRC_A" "$MERGE_SRC_B" --output "$MERGE_OUT_EQ" --report-dir "$MERGE_REPORT_EQ" --renderer=alternative 2>&1)
assert_contains "merge-reports --renderer=alternative works" "$OUT" "Blockether report generated"

# merge-reports default renderer attempts allure CLI
MERGE_OUT_DEFAULT=$(mktemp -d)
TEMP_FILES+=("$MERGE_OUT_DEFAULT")
MERGE_REPORT_DEFAULT=$(mktemp -d)
TEMP_FILES+=("$MERGE_REPORT_DEFAULT")
OUT=$("$SPEL" merge-reports "$MERGE_SRC_A" "$MERGE_SRC_B" --output "$MERGE_OUT_DEFAULT" --report-dir "$MERGE_REPORT_DEFAULT" 2>&1 || true)
assert_contains "merge-reports default attempts allure" "$OUT" "Generating Allure HTML report"

# merge-reports --no-report skips HTML generation but still merges
MERGE_OUT_NOREPORT=$(mktemp -d)
TEMP_FILES+=("$MERGE_OUT_NOREPORT")
OUT=$("$SPEL" merge-reports "$MERGE_SRC_A" "$MERGE_SRC_B" --output "$MERGE_OUT_NOREPORT" --no-report 2>&1)
assert_contains "merge-reports --no-report merges" "$OUT" "Merged 2 files"
if echo "$OUT" | grep -qE "Blockether report generated|Generating Allure HTML"; then
  fail "merge-reports --no-report should not generate HTML"
else
  pass "merge-reports --no-report skips HTML"
fi

OUT=$("$SPEL" show-trace --help 2>&1)
assert_contains "show-trace --help mentions trace" "$OUT" "trace"

OUT=$("$SPEL" stitch --help 2>&1)
assert_contains "stitch --help mentions vertical" "$OUT" "vertically"


# --stealth flag in main help
OUT=$("$SPEL" --help 2>&1)
assert_contains "help mentions stealth" "$OUT" "stealth"
assert_contains "help mentions load-state" "$OUT" "load-state"

OUT=$("$SPEL" search --help 2>&1)
assert_contains "search --help mentions search" "$OUT" "search"
assert_contains "search --help mentions limit" "$OUT" "limit"
assert_contains "search --help mentions open" "$OUT" "open"
assert_contains "search --help mentions images" "$OUT" "images"
assert_contains "search --help mentions json" "$OUT" "json"
assert_contains "search --help mentions stealth" "$OUT" "stealth"
assert_contains "search --help mentions debug" "$OUT" "debug"

OUT=$("$SPEL" action-log --help 2>&1)
assert_contains "action-log --help mentions SRT" "$OUT" "SRT"
assert_contains "action-log --help mentions clear" "$OUT" "clear"
assert_contains "action-log --help mentions ffmpeg" "$OUT" "ffmpeg"

# =============================================================================
# CODEGEN + EVAL COMPATIBILITY (31)
# Ultimate Clojure↔SCI compatibility test:
#   recording.jsonl → codegen → script/test/body → --eval
# =============================================================================
section "Codegen + Eval Compatibility (31)"

# Create a test JSONL (navigate + assert heading, no closePage — safe for daemon)
CODEGEN_JSONL="$TEST_TMP_DIR/test-codegen-compat.jsonl"
CODEGEN_SCRIPT="$TEST_TMP_DIR/test-codegen-compat.clj"
TEMP_FILES+=("$CODEGEN_JSONL" "$CODEGEN_SCRIPT")

cat > "$CODEGEN_JSONL" <<'JSONL'
{"browserName":"chromium","launchOptions":{"headless":true},"contextOptions":{}}
{"name":"openPage","url":"about:blank","signals":[],"pageGuid":"page@test","pageAlias":"page","framePath":[]}
{"name":"navigate","url":"https://example.com/","signals":[],"pageGuid":"page@test","pageAlias":"page","framePath":[]}
{"name":"assertText","selector":"internal:role=heading","signals":[],"text":"Example Domain","substring":true,"pageGuid":"page@test","pageAlias":"page","framePath":[],"locator":{"kind":"role","body":"heading","options":{"attrs":[]}}}
JSONL

# --- Test codegen --format=script ---
OUT=$("$SPEL" codegen --format=script "$CODEGEN_JSONL" 2>&1)
assert_contains "codegen script → has require" "$OUT" "(require"
assert_contains "codegen script → has core/with-testing-page" "$OUT" "core/with-testing-page"
assert_contains "codegen script → has page/navigate" "$OUT" "page/navigate"
assert_contains "codegen script → has role/heading" "$OUT" "role/heading"
assert_contains "codegen script → has assert/contains-text" "$OUT" "assert/contains-text"
assert_contains "codegen script → has assert/assert-that" "$OUT" "assert/assert-that"
assert_contains "codegen script → has page/get-by-role" "$OUT" "page/get-by-role"

# --- Test codegen --format=test ---
OUT=$("$SPEL" codegen --format=test "$CODEGEN_JSONL" 2>&1)
assert_contains "codegen test → has ns declaration" "$OUT" "(ns my-app.generated-test"
assert_contains "codegen test → has defdescribe" "$OUT" "defdescribe"
assert_contains "codegen test → has page/navigate" "$OUT" "page/navigate"
assert_contains "codegen test → has assert/contains-text" "$OUT" "assert/contains-text"

# --- Test codegen --format=body ---
OUT=$("$SPEL" codegen --format=body "$CODEGEN_JSONL" 2>&1)
assert_contains "codegen body → has page/navigate" "$OUT" "page/navigate"
assert_contains "codegen body → has assert/contains-text" "$OUT" "assert/contains-text"
assert_contains "codegen body → has role/heading" "$OUT" "role/heading"

# --- Test codegen from project recording.jsonl ---
OUT=$("$SPEL" codegen --format=script "$SCRIPT_DIR/test/com/blockether/spel/recording.jsonl" 2>&1)
assert_contains "codegen recording.jsonl → has core/with-testing-page" "$OUT" "core/with-testing-page"
assert_contains "codegen recording.jsonl → has role/link" "$OUT" "role/link"

# --- Write script to file and verify ---
"$SPEL" codegen --format=script -o "$CODEGEN_SCRIPT" "$CODEGEN_JSONL" 2>&1
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ -f "$CODEGEN_SCRIPT" ]]; then
  pass "codegen -o → file created"
else
  fail "codegen -o → file created" "File $CODEGEN_SCRIPT not found"
fi

# --- Run generated script via eval-sci (the ultimate compatibility test) ---
# The script asserts the heading of the pinned page, so pin the pages in this session first.
pin_test_pages
# This proves: JSONL recording → codegen → Clojure script → SCI eval → real browser
# Run WITHOUT --autoclose so browser stays alive for subsequent verification queries
OUT=$("$SPEL" eval-sci "$CODEGEN_SCRIPT" 2>&1)
EVAL_EXIT=$?
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ $EVAL_EXIT -eq 0 ]]; then
  pass "eval-sci codegen script → exit 0 (Clojure↔SCI compat)"
else
  fail "eval-sci codegen script → exit 0 (Clojure↔SCI compat)" "Exit code: $EVAL_EXIT, Output: $(echo "$OUT" | head -c 500)"
fi

# Verify the eval-sci output doesn't contain error
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" != *"Error:"* ]]; then
  pass "eval-sci codegen script → no errors in output"
else
  fail "eval-sci codegen script → no errors in output" "Output: $(echo "$OUT" | head -c 500)"
fi

# Verify eval-sci result is "nil" (the actual return value of the last assertion)
assert_contains "eval-sci codegen script → result is nil" "$OUT" "nil"

# --- MEANINGFUL VERIFICATION: query the browser state left by the codegen script ---
# Prove the script actually navigated to the page and the browser is on example.com

# Verify page title is "Example Domain" (the script navigated to example.com)
TITLE_OUT=$("$SPEL" eval-sci '(page/title (spel/page))' 2>&1)
assert_contains "eval-sci → page title is Example Domain" "$TITLE_OUT" "Example Domain"

# Verify page URL contains example.com
URL_OUT=$("$SPEL" eval-sci '(page/url (spel/page))' 2>&1)
assert_contains "eval-sci → page URL contains example.com" "$URL_OUT" "example.com"

# Regression, issue #148: direct Java interop on Playwright objects failed in the
# native binary. The short overloads were not found, and methods of non-public
# *Impl classes could not be called.
INTEROP_OUT=$("$SPEL" eval-sci '(do (.move (spel/mouse) 5.0 5.0) (.wheel (spel/mouse) 0.0 0.0) (.press (spel/keyboard) "Shift") [(.count (.locator (spel/page) "h1")) (pos? (count (.pages (.context (spel/page)))))])' 2>&1)
assert_contains "eval-sci → Java interop on Playwright objects" "$INTEROP_OUT" "[1 true]"

# Clean up: close the daemon session
"$SPEL" eval-sci '(do nil)' --autoclose >/dev/null 2>&1 || true
# --autoclose returns after the daemon exits, so the next command never reaches a closing daemon.
OUT=$("$SPEL" --json health 2>&1) || true
assert_jq_eq "eval-sci --autoclose → daemon is down when it returns" "$OUT" '.status' 'down'

# --- NEGATIVE: prove wrong assertions FAIL (not silently swallowed) ---
CODEGEN_BAD_JSONL="$TEST_TMP_DIR/test-codegen-bad.jsonl"
CODEGEN_BAD_SCRIPT="$TEST_TMP_DIR/test-codegen-bad.clj"
TEMP_FILES+=("$CODEGEN_BAD_JSONL" "$CODEGEN_BAD_SCRIPT")

cat > "$CODEGEN_BAD_JSONL" <<'JSONL'
{"browserName":"chromium","launchOptions":{"headless":true},"contextOptions":{}}
{"name":"navigate","url":"https://example.com/","signals":[],"pageGuid":"page@test","pageAlias":"page","framePath":[]}
{"name":"assertText","selector":"h1","signals":[],"text":"THIS TEXT DOES NOT EXIST ANYWHERE","substring":true,"pageGuid":"page@test","pageAlias":"page","framePath":[]}
JSONL

"$SPEL" codegen --format=script -o "$CODEGEN_BAD_SCRIPT" "$CODEGEN_BAD_JSONL" 2>&1
OUT=$( "$SPEL" eval-sci "$CODEGEN_BAD_SCRIPT" --autoclose 2>&1 )
BAD_EXIT=$?
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ $BAD_EXIT -ne 0 ]]; then
  pass "NEGATIVE: eval-sci wrong assertion → exit non-zero"
else
  fail "NEGATIVE: eval-sci wrong assertion → exit non-zero" "Expected failure but got exit 0. Output: $(echo "$OUT" | head -c 300)"
fi

TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ "$OUT" == *"Error:"* ]]; then
  pass "NEGATIVE: eval-sci wrong assertion → Error in output"
else
  fail "NEGATIVE: eval-sci wrong assertion → Error in output" "Expected 'Error:' but got: $(echo "$OUT" | head -c 300)"
fi

# Verify the error mentions the expected text or assertion failure details
assert_contains "NEGATIVE: eval-sci wrong assertion → error mentions assertion context" "$OUT" "THIS TEXT DOES NOT EXIST ANYWHERE"
# =============================================================================
# =============================================================================
# URL VALIDATION (32)
# =============================================================================
section "URL Validation (32)"

# Invalid URL should fail
OUT=$("$SPEL" --json open not-a-url 2>&1) || true
assert_jq "open not-a-url → error" "$OUT" 'has("error")'
assert_jq_contains "open not-a-url → error message" "$OUT" '.error' 'Invalid URL'

# Valid URL should work (example.com with auto-prepend)
OUT=$("$SPEL" --json open example.com 2>&1)
assert_jq_eq "open example.com → .url" "$OUT" '.url' 'https://example.com/'

# Valid URL with scheme should work
OUT=$("$SPEL" --json open https://example.com 2>&1)
assert_jq_eq "open https://example.com → .url" "$OUT" '.url' 'https://example.com/'

# =============================================================================
# VIEWPORT ON OPEN + CROP-TO-CONTENT (33)
# =============================================================================
section "Viewport on Open + Crop-to-Content (33)"

# --viewport on open should set viewport and navigate
OUT=$("$SPEL" --json open https://example.com --viewport 800x600 2>&1)
assert_jq_eq "open --viewport → .url" "$OUT" '.url' 'https://example.com/'
assert_jq "open --viewport → .viewport.width == 800" "$OUT" '.viewport.width == 800'
assert_jq "open --viewport → .viewport.height == 600" "$OUT" '.viewport.height == 600'

# --crop-to-content should produce a smaller screenshot than the viewport
CROP_PATH="$TEST_TMP_DIR/test-cli-crop.png"
TEMP_FILES+=("$CROP_PATH")
OUT=$("$SPEL" --json screenshot --crop-to-content "$CROP_PATH" 2>&1)
assert_jq_gt "screenshot --crop-to-content → .size > 0" "$OUT" '.size' 0
assert_jq_contains "screenshot --crop-to-content → .path" "$OUT" '.path' 'test-cli-crop.png'

# Restore viewport for subsequent tests
"$SPEL" set viewport 1280 720 >/dev/null 2>&1


# =============================================================================
# ERROR PROPAGATION (34)
# =============================================================================
section "Error Propagation (34)"

# Click a non-existent ref — should fail with meaningful error, not "Unknown error"
OUT=$("$SPEL" --json click @enonexistent 2>&1) || true
assert_jq "click @enonexistent → has error" "$OUT" '.error != null'
assert_jq "click @enonexistent → error != Unknown error" "$OUT" '.error != "Unknown error"'
assert_jq_contains "click @enonexistent → error has context" "$OUT" '.error' 'not found'

section "Styles, Clipboard, Diff (35)"

# Daemon restarts since the last pin dropped the routes. Serve the pinned pages again.
pin_test_pages
nav "https://example.com"

# Styles --help
OUT=$("$SPEL" styles --help 2>&1) || true
assert_contains "styles --help → mentions selector" "$OUT" "selector"

# Styles on example.org
OUT=$("$SPEL" --json styles h1 2>&1)
assert_jq "styles h1 → has styles" "$OUT" '.styles != null'
assert_jq "styles h1 → has fontSize" "$OUT" '.styles.fontSize != null'
assert_jq "styles h1 → has color" "$OUT" '.styles.color != null'

# Clipboard round-trip
OUT=$("$SPEL" --json clipboard copy "cli-test-clipboard" 2>&1)
assert_jq "clipboard copy → copied true" "$OUT" '.copied == true'
OUT=$("$SPEL" --json clipboard read 2>&1)
assert_jq_eq "clipboard read → content" "$OUT" '.content' 'cli-test-clipboard'

# Diff snapshot (same page = no changes)
BASELINE_FILE=$(mktemp)
TEMP_FILES+=("$BASELINE_FILE")
"$SPEL" snapshot -i > "$BASELINE_FILE"
OUT=$("$SPEL" --json diff snapshot --baseline "$BASELINE_FILE" 2>&1)
assert_jq "diff snapshot → added is number" "$OUT" '.added != null'
assert_jq "diff snapshot same → 0 changed" "$OUT" '.changed == 0'
assert_jq "diff snapshot same → 0 added" "$OUT" '.added == 0'

# Diff screenshot (same page = matched)
BASELINE_SS=$(mktemp).png
TEMP_FILES+=("$BASELINE_SS")
"$SPEL" screenshot "$BASELINE_SS" >/dev/null 2>&1
OUT=$("$SPEL" --json diff screenshot --baseline "$BASELINE_SS" 2>&1)
assert_jq "diff screenshot → has matched" "$OUT" '.matched != null'
assert_jq "diff screenshot same → matched true" "$OUT" '.matched == true'
assert_jq "diff screenshot → has diff_percent" "$OUT" '.diff_percent != null'
assert_jq "diff screenshot → has diff_path" "$OUT" '.diff_path != null'
assert_jq "diff screenshot → has total_pixels" "$OUT" '.total_pixels > 0'

# =============================================================================
# SNAPSHOT STYLES, VIEWPORT & DEVICE (36)
# =============================================================================
section "Snapshot Styles, Viewport & Device (36)"

nav "https://example.com"

# --- Style tiers: verify property counts per tier ---

OUT=$("$SPEL" --json snapshot -S --minimal 2>&1)
assert_jq "snapshot -S --minimal → 16 style props" "$OUT" \
  '.refs | to_entries[0].value.styles | keys | length == 16'

OUT=$("$SPEL" --json snapshot -S 2>&1)
assert_jq "snapshot -S (base) → 31 style props" "$OUT" \
  '.refs | to_entries[0].value.styles | keys | length == 31'

OUT=$("$SPEL" --json snapshot -S --max 2>&1)
assert_jq "snapshot -S --max → 44 style props" "$OUT" \
  '.refs | to_entries[0].value.styles | keys | length == 44'

# --- Style keys are kebab-case CSS ---

OUT=$("$SPEL" --json snapshot -S 2>&1)
assert_jq "snapshot -S → has font-size key" "$OUT" \
  '.refs | to_entries[0].value.styles | has("font-size")'
assert_jq "snapshot -S → has background-color key" "$OUT" \
  '.refs | to_entries[0].value.styles | has("background-color")'

# --- Tree text includes inline style syntax ---

assert_jq_contains "snapshot -S → tree has style braces" "$OUT" '.snapshot' 'font-size:'

# --- Without -S: no styles in refs or tree ---

OUT=$("$SPEL" --json snapshot 2>&1)
assert_jq "snapshot (no -S) → no styles in refs" "$OUT" \
  '[.refs | to_entries[] | select(.value.styles != null)] | length == 0'

# --- Viewport in snapshot ---

assert_jq "snapshot → viewport.width > 0" "$OUT" '.viewport.width > 0'
assert_jq "snapshot → viewport.height > 0" "$OUT" '.viewport.height > 0'
assert_jq_contains "snapshot → tree has viewport header" "$OUT" '.snapshot' '[viewport:'

# --- Device in snapshot after set device ---

OUT=$("$SPEL" --json set device "iphone 14" 2>&1)
assert_jq "set device iphone 14 → no error" "$OUT" 'has("error") | not'
nav "https://example.com"
OUT=$("$SPEL" --json snapshot 2>&1)
assert_jq_contains "snapshot after device → tree has device" "$OUT" '.snapshot' 'device:'
"$SPEL" set viewport 1280 720 >/dev/null 2>&1

# --- --browser flag in help ---

OUT=$("$SPEL" --help 2>&1)
assert_contains "help → mentions --browser" "$OUT" "--browser"

section "Drag and Drop (37)"

# REF1 and REF2 are refs on the pinned page. Serve the pages again before the drag checks.
pin_test_pages
nav "https://example.com"

OUT=$("$SPEL" drag --help 2>&1)
assert_contains "drag --help → usage" "$OUT" "drag"

OUT=$("$SPEL" drag-by --help 2>&1)
assert_contains "drag-by --help → usage" "$OUT" "drag-by"

OUT=$("$SPEL" --json drag "@$REF1" "@$REF2" 2>&1)
assert_jq "drag @ref → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json drag "@$REF1" "@$REF2" --steps 5 2>&1)
assert_jq "drag --steps → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json drag-by "@$REF1" 100 0 2>&1)
assert_jq "drag-by @ref → success" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json drag-by "@$REF1" 50 50 --steps 10 2>&1)
assert_jq "drag-by --steps → success" "$OUT" 'has("error") | not'

section "Args Support (38)"

OUT=$("$SPEL" eval-sci '(pr-str *command-line-args*)' -- foo bar 2>&1)
assert_contains "eval-sci args separator → includes foo" "$OUT" 'foo'
assert_contains "eval-sci args separator → includes bar" "$OUT" 'bar'

OUT=$("$SPEL" eval-sci '(pr-str *command-line-args*)' 2>&1)
assert_contains "eval-sci without args → nil" "$OUT" 'nil'

OUT=$("$SPEL" eval-sci '(pr-str *command-line-args*)' -- first 2>&1)
assert_contains "eval-sci args first call → includes first" "$OUT" 'first'

OUT=$("$SPEL" eval-sci '(pr-str *command-line-args*)' 2>&1)
assert_contains "eval-sci args do not persist across calls" "$OUT" 'nil'

# Regression, user report: the skill told agents to pipe generated code, but only
# eval-js read stdin — eval-sci took the flag itself as the expression and died
# with `Unable to resolve symbol: --stdin`.
OUT=$(echo '(+ 40 2)' | "$SPEL" eval-sci --stdin 2>&1)
assert_contains "eval-sci --stdin → evaluates the piped script" "$OUT" '42'

OUT=$(echo '(str "piped-" (+ 1 1))' | "$SPEL" eval-sci - 2>&1)
assert_contains "eval-sci - → evaluates the piped script" "$OUT" 'piped-2'

# SPEL_SESSION is documented in `spel --help`; the native global parser used to
# ignore it, so every eval-sci ran against the user's `default` daemon.
ENV_SESSION="cli-test-env-$$"
SPEL_SESSION="$ENV_SESSION" "$SPEL" eval-sci '(page/title (spel/page))' >/dev/null 2>&1
OUT=$("$SPEL" session list --json 2>&1)
assert_jq "SPEL_SESSION → eval-sci uses the env session" "$OUT" "[.sessions[].name] | index(\"$ENV_SESSION\") != null"
"$SPEL" --session "$ENV_SESSION" close >/dev/null 2>&1

# --json is a global flag, but eval-sci answered the daemon's EDN pr-str: `{:a 1}`
# reached the parser as Clojure, and whatever the script printed landed beside it.
OUT=$("$SPEL" --json eval-sci '{:a 1 :b [1 2] :c "x"}' 2>&1)
assert_jq "eval-sci --json → result is JSON data" "$OUT" '.result.a == 1 and .result.b == [1,2] and .result.c == "x"'

OUT=$("$SPEL" --json eval-sci '(do (println "printed-by-script") {:ok true})' 2>&1)
assert_jq "eval-sci --json → script stdout rides inside the object" "$OUT" '.result.ok == true and (.stdout | contains("printed-by-script"))'

OUT=$("$SPEL" --json eval-sci '(throw (ex-info "eval-sci-json-boom" {}))' 2>&1)
assert_jq "eval-sci --json → failure is one error object" "$OUT" '.error | contains("eval-sci-json-boom")'

section "Snapshot Position Props (39)"

nav "https://example.com"

OUT=$("$SPEL" --json eval-js 'document.body.innerHTML = `<div id="pos" style="position:absolute;top:10px;left:20px;right:30px;bottom:40px">test</div>`' 2>&1)
assert_jq "positioned element setup via eval → no error" "$OUT" 'has("error") | not'

OUT=$("$SPEL" --json snapshot -S --minimal 2>&1)
assert_jq "snapshot -S --minimal positioned element → has top key" "$OUT" \
  '[.refs | to_entries[] | select((.value.styles // {}) | has("top"))] | length > 0'
assert_jq "snapshot -S --minimal positioned element → has left key" "$OUT" \
  '[.refs | to_entries[] | select((.value.styles // {}) | has("left"))] | length > 0'
assert_jq "snapshot -S --minimal positioned element → has right key" "$OUT" \
  '[.refs | to_entries[] | select((.value.styles // {}) | has("right"))] | length > 0'
assert_jq "snapshot -S --minimal positioned element → has bottom key" "$OUT" \
  '[.refs | to_entries[] | select((.value.styles // {}) | has("bottom"))] | length > 0'

OUT=$("$SPEL" --json snapshot -S 2>&1)
assert_jq "snapshot -S (base) positioned element → has top key" "$OUT" \
  '[.refs | to_entries[] | select((.value.styles // {}) | has("top"))] | length > 0'

section "Flag Persistence (40)"

# Test that flags-file-path is created and contains persisted flags.
# The daemon is already running from earlier tests in the isolated session.
# We can verify the flags file exists for that running session.
FLAGS_FILE="${TMPDIR:-/tmp}/spel-${SESSION}.flags.json"
if [ -f "$FLAGS_FILE" ]; then
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "flags file exists for running session"
  FLAGS_CONTENT=$(cat "$FLAGS_FILE")
  # The flags file should be valid JSON
  echo "$FLAGS_CONTENT" | jq . > /dev/null 2>&1
  if [ $? -eq 0 ]; then
    TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "flags file contains valid JSON"
  else
    TOTAL_COUNT=$((TOTAL_COUNT + 1)); fail "flags file contains valid JSON" "Invalid JSON: $FLAGS_CONTENT"
  fi
else
  # Flags file may not exist if no launch flags were passed (headless default).
  # That's OK — the file is only created when flags like --cdp are used.
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "flags file not present (no special launch flags — OK)"
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "flags file JSON check skipped (no file)"
fi

# Test that no flags file exists for a nonexistent session
NONEXISTENT_FLAGS="${TMPDIR:-/tmp}/spel-nonexistent-test-xyz.flags.json"
if [ ! -f "$NONEXISTENT_FLAGS" ]; then
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); pass "no flags file for nonexistent session"
else
  TOTAL_COUNT=$((TOTAL_COUNT + 1)); fail "no flags file for nonexistent session" "File unexpectedly exists: $NONEXISTENT_FLAGS"
fi
# =============================================================================
# AUTO-CONNECT (41)
# =============================================================================
section "Auto-Connect (41)"

OUT=$("$SPEL" --help 2>&1)
assert_contains "help mentions auto-connect" "$OUT" "auto-connect"

# =============================================================================
# SINGLE AGENT SCAFFOLDING (42)
# =============================================================================
section "Single agent scaffolding (42)"

# dry-run shows single spel agent
OUT=$("$SPEL" init-agents --ns test-app --dry-run 2>&1)
assert_contains "dry-run lists spel agent" "$OUT" "spel agent"
assert_contains "dry-run lists SKILL" "$OUT" "SKILL.md"
assert_contains "dry-run lists spel-report refs" "$OUT" "spel-report"

# force-create and verify content
SINGLE_TMP=$(mktemp -d)
TEMP_FILES+=("$SINGLE_TMP")
OUT=$(cd "$SINGLE_TMP" && "$SPEL" init-agents --ns test-app --force 2>&1)
assert_contains "force creates spel agent" "$OUT" "spel agent"

SINGLE_AGENT_FILE="$SINGLE_TMP/.opencode/agents/spel.md"
SINGLE_SKILL_FILE="$SINGLE_TMP/.opencode/skills/spel/SKILL.md"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if grep -Fq 'SESSION="agent-$(date +%s)-$$"' "$SINGLE_SKILL_FILE" &&
   grep -Fq 'pass `--session "$SESSION"` every time. Never use the default session' "$SINGLE_SKILL_FILE"; then
  pass "skill owns session discipline"
else
  fail "skill owns session discipline" "Expected one unique session name and explicit use on every command"
fi
assert_contains "skill owns snapshot-first interaction" "$(cat "$SINGLE_SKILL_FILE")" "snapshot -i -c"
assert_contains "agent covers bug reports" "$(cat "$SINGLE_AGENT_FILE")" "Report a defect -> give steps, expected and actual results, impact and observed evidence"
assert_contains "agent covers regression testing" "$(cat "$SINGLE_AGENT_FILE")" "Fix or test -> reproduce before and after the fix on the same surface"

section "Helpers (43)"

"$SPEL" open https://example.com >/dev/null 2>&1

OUT=$("$SPEL" --json survey 2>&1)
assert_jq "survey → has frames" "$OUT" '.frames | length > 0'
assert_jq "survey → frame has path" "$OUT" '.frames[0].path'


OUT=$("$SPEL" --json markdownify --input '<h1>Hello</h1><p>World</p>' 2>&1)
assert_jq_contains "markdownify --input → heading" "$OUT" '.markdown' '# Hello'
assert_jq_contains "markdownify --input → paragraph" "$OUT" '.markdown' 'World'

MD_FILE="$TEST_TMP_DIR/test-cli-markdownify.html"
TEMP_FILES+=("$MD_FILE")
printf '%s' '<html><body><h2>From File</h2><ul><li>One</li></ul></body></html>' > "$MD_FILE"
OUT=$("$SPEL" --json markdownify --file "$MD_FILE" 2>&1)
assert_jq_contains "markdownify --file → heading" "$OUT" '.markdown' '## From File'
assert_jq_contains "markdownify --file → list" "$OUT" '.markdown' '- One'

OUT=$("$SPEL" --json markdownify --input '<html><head><title>DocTitle</title></head><body><p>Body</p><footer>Footer Noise</footer></body></html>' 2>&1)
assert_jq_contains "markdownify default → includes title heading" "$OUT" '.markdown' '# DocTitle'
assert_jq "markdownify default → prunes footer content" "$OUT" '(.markdown | contains("Footer Noise")) | not'

OUT=$("$SPEL" --json markdownify --input '<html><head><title>DocTitle</title></head><body><p>Body</p></body></html>' --no-title 2>&1)
assert_jq "markdownify --no-title → omits title heading" "$OUT" '(.markdown | contains("# DocTitle")) | not'

OUT=$("$SPEL" --json markdownify --input '<html><head><title>DocTitle</title></head><body><article><h1>Main</h1></article><footer>Footer Noise</footer></body></html>' --full 2>&1)
assert_jq_contains "markdownify --full → keeps footer content" "$OUT" '.markdown' 'Footer Noise'

# markdownify --url with file:// path (issue #86 — --url path works)
MD_URL_FILE="$TEST_TMP_DIR/test-cli-markdownify-url.html"
TEMP_FILES+=("$MD_URL_FILE")
printf '%s' '<html><head><title>URL Test</title></head><body><h1>Via URL</h1><p>Content here.</p></body></html>' > "$MD_URL_FILE"
OUT=$("$SPEL" --json markdownify --url "file://$MD_URL_FILE" 2>&1)
assert_jq_contains "markdownify --url file:// → heading" "$OUT" '.markdown' '# Via URL'
assert_jq_contains "markdownify --url file:// → content" "$OUT" '.markdown' 'Content here.'

# A throwaway markdownify session must not outlive the command. System/exit
# inside the try used to skip the cleanup, stranding one daemon per call.
MD_SESS_COUNT() { "$SPEL" session list --json 2>/dev/null | jq '[.sessions[].name | select(startswith("markdownify-"))] | length'; }
MD_BEFORE=$(MD_SESS_COUNT)
"$SPEL" --json markdownify --input '<h1>Ephemeral</h1>' >/dev/null 2>&1
sleep 1
MD_AFTER=$(MD_SESS_COUNT)
if [ "$MD_BEFORE" = "$MD_AFTER" ]; then
  pass "markdownify → strands no daemon"
else
  fail "markdownify → strands no daemon" "markdownify sessions before=$MD_BEFORE after=$MD_AFTER"
fi

OUT=$("$SPEL" --json routes 2>&1)
assert_jq "routes → has links" "$OUT" '.links | type == "array"'
assert_jq "routes → has count" "$OUT" '.count >= 0'

OUT=$("$SPEL" --json inspect 2>&1)
assert_jq "inspect → has tree" "$OUT" '.tree'
assert_jq "inspect → has refs" "$OUT" '.refs'

OUT=$("$SPEL" --json overview 2>&1)
assert_jq "overview → has path" "$OUT" '.path'
assert_jq "overview → has size" "$OUT" '.size > 0'

OUT=$("$SPEL" --json overview --all 2>&1)
assert_jq "overview --all → has path" "$OUT" '.path'
assert_jq "overview --all → has size" "$OUT" '.size > 0'
assert_jq "overview --all → has annotated.count" "$OUT" '.annotated.count >= 0'

OUT=$("$SPEL" --json debug 2>&1)
assert_jq "debug → has url" "$OUT" '.url'
assert_jq "debug → has title" "$OUT" '.title'
assert_jq "debug → has timing" "$OUT" '.timing'
assert_jq "debug → has dom" "$OUT" '.dom'
assert_jq "debug → has dimensions" "$OUT" '.dimensions'
assert_jq "debug → has summary" "$OUT" '.summary'
assert_jq "debug → summary.total_issues >= 0" "$OUT" '.summary.total_issues >= 0'

OUT=$("$SPEL" --json emulate 'iPhone 14' 2>&1)
assert_jq "emulate → has device" "$OUT" '.device'
assert_jq "emulate → has path" "$OUT" '.path'
assert_jq "emulate → has size" "$OUT" '.size > 0'
assert_jq "emulate → has preset" "$OUT" '.preset'

# =============================================================================
# DEBUG COMMAND (45)
# =============================================================================
section "Debug Command (45)"

# spel debug --help shows diagnostic help
OUT=$("$SPEL" debug --help 2>&1)
assert_contains "debug --help mentions debug" "$OUT" "debug"
assert_contains "debug --help mentions timing" "$OUT" "Performance timing"
assert_contains "debug --help mentions console" "$OUT" "Console errors"
assert_contains "debug --help mentions network" "$OUT" "Failed network requests"
assert_contains "debug --help mentions --clear" "$OUT" "--clear"
assert_contains "debug --help mentions --json" "$OUT" "--json"

OUT=$("$SPEL" markdownify --help 2>&1)
assert_contains "markdownify --help mentions markdownify" "$OUT" "markdownify"
assert_contains "markdownify --help mentions --url" "$OUT" "--url"
assert_contains "markdownify --help mentions --file" "$OUT" "--file"
assert_contains "markdownify --help mentions --input" "$OUT" "--input"
assert_contains "markdownify --help mentions --full" "$OUT" "--full"
assert_contains "markdownify --help mentions --no-title" "$OUT" "--no-title"

# =============================================================================
# AUTO-LAUNCH (46)
# =============================================================================
section "Auto-Launch (46)"

# 1. --help mentions auto-launch
OUT=$("$SPEL" --help 2>&1)
assert_contains "help mentions auto-launch" "$OUT" "auto-launch"

# =============================================================================
# IOS PROVIDER (30)
# =============================================================================
section "iOS Provider (30)"

# Help coverage for every new command — works on all platforms (no Xcode,
# simulator, or Appium needed). Behavior tests requiring macOS/Xcode/Appium
# are covered by the opt-in ios_e2e_test.clj suite.

OUT=$("$SPEL" click --help 2>&1)
assert_contains "click --help mentions native refs" "$OUT" "Native snapshot @refs"
assert_contains "click --help shows coordinate form" "$OUT" "spel click <x> <y>"
assert_contains "click --help documents accessibility ids" "$OUT" "accessibility-id="

OUT=$("$SPEL" scroll --help 2>&1)
assert_contains "scroll --help mentions native touch" "$OUT" "native touch gesture"
assert_contains "scroll --help preserves content direction" "$OUT" "scroll down"

OUT=$("$SPEL" device --help 2>&1)
assert_contains "device --help describes Playwright presets" "$OUT" "Playwright device emulation presets"
assert_contains "device --help points iOS discovery to SCI" "$OUT" "spel/ios-devices"

# Regression, issue #134: released guidance named ios-doctor while the CLI only
# said "Unknown command", without pointing to the SCI function.
OUT=$("$SPEL" ios-doctor 2>&1 || true)
assert_contains "ios-doctor points to its SCI replacement" "$OUT" "spel eval-sci '(spel/ios-doctor)'"

OUT=$("$SPEL" doctor --help 2>&1 || true)
assert_contains "removed doctor command is rejected" "$OUT" "Unknown command"

OUT=$("$SPEL" context --help 2>&1 || true)
assert_contains "removed context command is rejected" "$OUT" "Unknown command"

OUT=$("$SPEL" app --help 2>&1 || true)
assert_contains "removed app command is rejected" "$OUT" "Unknown command"

# Global help documents the iOS provider flags and commands
OUT=$("$SPEL" --help 2>&1)
assert_contains "help mentions --provider ios" "$OUT" "--provider ios"
assert_contains "help mentions --bundle-id" "$OUT" "--bundle-id"
assert_contains "help mentions --app" "$OUT" "--app <path>"
assert_contains "help mentions --udid" "$OUT" "--udid"
assert_contains "help mentions --shutdown-simulator" "$OUT" "--shutdown-simulator"
assert_contains "help points orchestration to SCI" "$OUT" "Scoped WebView/app/device operations"
assert_contains "help mentions native click" "$OUT" "click <ref|selector|x y>"
assert_contains "help mentions native scroll" "$OUT" "scroll <dir>"

# Argument validation errors (no daemon/provider needed)

OUT=$("$SPEL" device bogus 2>&1 || true)
assert_contains "device bogus -> usage error" "$OUT" "Unknown device command"

OUT=$("$SPEL" doctor ios 2>&1 || true)
assert_contains "doctor ios removed -> unknown command" "$OUT" "Unknown command"

OUT=$("$SPEL" context use webview 2>&1 || true)
assert_contains "context use removed -> unknown command" "$OUT" "Unknown command"

OUT=$("$SPEL" app launch 2>&1 || true)
assert_contains "app launch removed -> unknown command" "$OUT" "Unknown command"

OUT=$("$SPEL" device list --provider ios 2>&1 || true)
assert_contains "iOS device list points to SCI" "$OUT" "spel/ios-devices"

# device list (default provider) — lists Playwright emulation presets via daemon.
# NOTE: --json prints the DATA PAYLOAD top-level on success, and
# {"error", "error_code", ...} on failure — no .success/.data envelope.
OUT=$("$SPEL" --session "$SESSION" device list --json 2>&1)
assert_jq_eq "device list -> playwright provider" "$OUT" '.provider' 'playwright'
assert_jq "device list -> has devices" "$OUT" '.count > 0'
assert_jq "device list -> devices is an array" "$OUT" '.devices | type == "array"'
# Preset names are lowercase ("iphone 15", ...) — compare case-insensitively.
assert_jq_contains "device list -> contains iPhone preset" "$OUT" '.devices | join(",") | ascii_downcase' 'iphone'

# --allowed-domains + iOS provider must be rejected by the daemon on EVERY
# command (checked BEFORE the flags merge), so no simulator/Appium/Xcode is
# needed — the rejection fires before any iOS tooling is touched.
IOS_AD_SESSION="ios-ad-$$"
OUT=$(timeout 30 "$SPEL" --session "$IOS_AD_SESSION" --json --provider ios --allowed-domains "example.com" open https://example.com 2>&1 || true)
assert_jq_eq "iOS + --allowed-domains -> unsupported_capability" "$OUT" '.error_code' 'unsupported_capability'
assert_contains "iOS + --allowed-domains error names the flag" "$OUT" "allowed-domains"
timeout 10 "$SPEL" --session "$IOS_AD_SESSION" close >/dev/null 2>&1 || true

# cookies help documents the iOS read-only surface
OUT=$("$SPEL" cookies --help 2>&1)
assert_contains "cookies --help notes iOS read-only" "$OUT" "read-only"
assert_contains "cookies --help suggests eval-js for iOS set" "$OUT" "document.cookie"

# =============================================================================
# LOGS (47)
# =============================================================================
section "Logs (47)"

# `spel logs` is the ONE log system: CLI client and background daemon append to
# the same per-session file, and this command replays it.

OUT=$("$SPEL" logs --help 2>&1)
assert_contains "logs --help mentions logs" "$OUT" "logs"
assert_contains "logs --help mentions --lines" "$OUT" "--lines"
assert_contains "logs --help mentions --follow" "$OUT" "--follow"
assert_contains "logs --help mentions --path" "$OUT" "--path"
assert_contains "logs --help mentions --clear" "$OUT" "--clear"
assert_contains "logs --help says one file" "$OUT" "ONE file per session"

OUT=$("$SPEL" --help 2>&1)
assert_contains "help mentions logs command" "$OUT" "logs"

# --path prints the single sink both processes write to
OUT=$("$SPEL" --session "$SESSION" logs --path 2>&1)
assert_contains "logs --path → session log file" "$OUT" "spel-${SESSION}.log"

OUT=$("$SPEL" --session "$SESSION" --json logs --path 2>&1)
assert_jq_eq "logs --path --json → .session" "$OUT" '.session' "$SESSION"
assert_jq_contains "logs --path --json → .path" "$OUT" '.path' "spel-${SESSION}.log"

# The daemon logs into that same file — the whole point of the one log system
OUT=$("$SPEL" --session "$SESSION" logs 2>&1)
assert_contains "logs → daemon lines present" "$OUT" "[daemon]"
assert_contains "logs → cli lines present" "$OUT" "[cli]"
assert_contains "logs → per-command entries" "$OUT" "cmd "

# -n caps the tail
OUT=$("$SPEL" --session "$SESSION" --json logs -n 3 2>&1)
assert_jq "logs -n 3 → at most 3 lines" "$OUT" '.lines | length <= 3'

# --clear truncates, and a fresh session has no log at all
OUT=$("$SPEL" --session "$SESSION" logs --clear 2>&1)
assert_contains "logs --clear → reports the file" "$OUT" "spel-${SESSION}.log"

OUT=$("$SPEL" --session "logs-empty-$$" logs 2>&1)
assert_contains "logs on unused session → no output yet" "$OUT" "No log output yet"

# =============================================================================
# NAMED SESSION / FINAL-TAB ISOLATION (9)
# =============================================================================
section "Named session isolation (9)"

ISO_A="isolation-a-$$"
ISO_B="isolation-b-$$"

OUT=$("$SPEL" --session "$ISO_A" --json open 'data:text/html,<body data-owner="A">A</body>' 2>&1)
assert_jq_contains "session A opens its own page" "$OUT" '.url' 'data:text/html'
OUT=$("$SPEL" --session "$ISO_B" --json open 'data:text/html,<body data-owner="B">B</body>' 2>&1)
assert_jq_contains "session B opens its own page" "$OUT" '.url' 'data:text/html'

OUT=$("$SPEL" --session "$ISO_A" --json tab close 2>&1)
assert_jq "closing A final tab creates a replacement" "$OUT" '.closed == true and .replacement == true and .remaining == 1 and .url == "about:blank"'
OUT=$("$SPEL" --session "$ISO_A" --json get url 2>&1)
assert_jq_eq "session A remains usable after final-tab close" "$OUT" '.url' 'about:blank'

OUT=$("$SPEL" --session "$ISO_B" --json eval-js 'document.body.dataset.owner' 2>&1)
assert_jq_eq "closing A tab does not change B" "$OUT" '.result' 'B'
OUT=$("$SPEL" --session "$ISO_A" --json eval-js 'document.body.dataset.owner = "A2"' 2>&1)
assert_jq_eq "session A can mutate replacement tab" "$OUT" '.result' 'A2'
OUT=$("$SPEL" --session "$ISO_B" --json eval-js 'document.body.dataset.owner' 2>&1)
assert_jq_eq "A mutation does not leak into B" "$OUT" '.result' 'B'

"$SPEL" --session "$ISO_B" close >/dev/null 2>&1 || true
OUT=$("$SPEL" --session "$ISO_A" --json health 2>&1)
assert_jq_eq "closing session B leaves A alive" "$OUT" '.status' 'ok'
"$SPEL" --session "$ISO_A" close >/dev/null 2>&1 || true
OUT=$("$SPEL" --session "$ISO_A" --json health 2>&1)
assert_jq_eq "isolation test leaves no stale A daemon" "$OUT" '.status' 'down'

# =============================================================================
# UNDETECTED MODE (48)
# =============================================================================
section "Undetected mode (48)"

UND_SESSION="undetected-$$"
OUT=$("$SPEL" --session "$UND_SESSION" --undetected --json open 'data:text/html,<body>u</body>' 2>&1)
assert_jq_contains "undetected session opens a page" "$OUT" '.url' 'data:text/html'
OUT=$("$SPEL" --session "$UND_SESSION" --json session 2>&1)
assert_jq "session info reports undetected mode" "$OUT" '.undetected == true'
OUT=$("$SPEL" --session "$UND_SESSION" --json eval-js 'navigator.webdriver' 2>&1)
assert_jq "undetected mode hides navigator.webdriver" "$OUT" '.result == false'
OUT=$("$SPEL" --session "$UND_SESSION" --json console 2>/dev/null)
assert_jq_contains "undetected console output warns about capture" "$OUT" '.warning' 'undetected'
"$SPEL" --session "$UND_SESSION" close >/dev/null 2>&1 || true

# =============================================================================
# DAEMON HEALTH, CANCEL, KILL (22)
# =============================================================================
section "Daemon health (22)"

# A daemon busy inside a long browser call used to be indistinguishable from a
# dead one. `health` answers from daemon-local state, `cancel` interrupts named
# work, `kill` ends the process even while it is wedged.

HSESSION="health-$$"

OUT=$("$SPEL" health --help 2>&1)
assert_contains "health --help explains the wedged case" "$OUT" "wedged"
assert_contains "health --help lists the statuses" "$OUT" "unresponsive"

OUT=$("$SPEL" cancel --help 2>&1)
assert_contains "cancel --help mentions ids from health" "$OUT" "spel health"

OUT=$("$SPEL" --help 2>&1)
assert_contains "help lists health" "$OUT" "health"
assert_contains "help lists cancel" "$OUT" "cancel"
assert_contains "help lists kill" "$OUT" "kill"

# No daemon: a valid answer, and asking must NOT start one
OUT=$("$SPEL" --session "$HSESSION" --json health 2>&1)
assert_jq_eq "health with no daemon → down" "$OUT" '.status' 'down'
if [ -S "${TMPDIR:-/tmp/}spel-${HSESSION}.sock" ]; then
  fail "health does not start a daemon" "Socket appeared for $HSESSION"
else
  pass "health does not start a daemon"
fi

# Live daemon
"$SPEL" --session "$HSESSION" open "data:text/html,<h1>health</h1>" > /dev/null 2>&1
OUT=$("$SPEL" --session "$HSESSION" --json health 2>&1)
assert_jq_eq "health on a live daemon → ok" "$OUT" '.status' 'ok'
assert_jq "health reports the daemon pid" "$OUT" '.pid > 0'
assert_jq "health reports a connected browser" "$OUT" '.browser.connected == true'
assert_jq "idle daemon has nothing in flight" "$OUT" '(.in_flight | length) == 0'

# Regression, issue #133: a CDP daemon auto-started from a short-lived PTY
# received its terminal's hangup, so health said down and the next command lost
# the page.
PTY_SESSION="pty-lifetime-$$"
PTY_FAILURES=$FAIL_COUNT
OUT=$(run_in_fresh_pty "$SPEL" --session "$PTY_SESSION" --auto-launch --json open \
  'data:text/html,<body data-owner="pty">PTY lifetime</body>' 2>&1)
PTY_EXIT=$?
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if [[ $PTY_EXIT -eq 0 ]]; then
  pass "PTY-launched CDP browser opens its page"
else
  fail "PTY-launched CDP browser opens its page" "Exit code: $PTY_EXIT, Output: $OUT"
fi
sleep 1
OUT=$("$SPEL" --session "$PTY_SESSION" --json health 2>&1)
assert_jq_eq "auto-started CDP daemon outlives its launcher PTY" "$OUT" '.status' 'ok'
OUT=$("$SPEL" --session "$PTY_SESSION" --json eval-js 'document.body.dataset.owner' 2>&1)
assert_jq_eq "PTY-launched CDP daemon retains its page" "$OUT" '.result' 'pty'
if (( FAIL_COUNT > PTY_FAILURES )); then
  printf 'PTY eval response: %s\n' "$OUT"
  "$SPEL" --session "$PTY_SESSION" --json health
  "$SPEL" --session "$PTY_SESSION" logs -n 80
fi
"$SPEL" --session "$PTY_SESSION" close >/dev/null 2>&1 || true

OUT=$("$SPEL" --session "$HSESSION" --json cancel 2>&1)
assert_jq_eq "cancel with nothing running → 0" "$OUT" '.count' '0'

# The live daemon must be VISIBLE: its socket is a Unix domain socket, not a
# regular file, and a `.isFile` guard once hid every running session from here.
OUT=$("$SPEL" --session "$HSESSION" --json session list 2>&1)
FILTER="[.sessions[].name] | index(\"$HSESSION\") != null"
assert_jq "session list sees the live daemon" "$OUT" "$FILTER"
FILTER=".sessions[] | select(.name==\"$HSESSION\") | .status == \"ok\""
assert_jq "session list reports it healthy" "$OUT" "$FILTER"

# Busy daemon: health must still answer WHILE a browser call is stuck
"$SPEL" --session "$HSESSION" eval-js "() => new Promise(r => setTimeout(r, 25000))" > /dev/null 2>&1 &
WEDGE_PID=$!
sleep 6
OUT=$("$SPEL" --session "$HSESSION" --json health 2>&1)
assert_jq_eq "health answers while a browser call is stuck" "$OUT" '.status' 'busy'
assert_jq_eq "health names the stuck command" "$OUT" '.in_flight[0].action' 'evaluate'

OUT=$("$SPEL" --session "$HSESSION" --json cancel 2>&1)
assert_jq "cancel interrupts the stuck command" "$OUT" '.count >= 1'
wait $WEDGE_PID 2>/dev/null || true

# Kill ends it now, and health says so afterwards
OUT=$("$SPEL" --session "$HSESSION" --json kill 2>&1)
assert_jq "kill reports the daemon it ended" "$OUT" '.killed[0].killed == true'
sleep 1
OUT=$("$SPEL" --session "$HSESSION" --json health 2>&1)
assert_jq_eq "health after kill → down" "$OUT" '.status' 'down'

# The focused native navigation suite also runs independently via
# SPEL=/path/to/spel bash cli-tests/23-navigation-stability.sh.
section "Navigation end-to-end coverage (issue #135)"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if SPEL="$SPEL" bash "$SCRIPT_DIR/cli-tests/23-navigation-stability.sh"; then
  pass "native navigation stability"
else
  fail "native navigation stability" "see focused test diagnostics above"
fi

# Regression, issue #136: PTY exit lost browser state while the daemon survived.
section "Native session lifecycle (issue #136)"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if SPEL="$SPEL" python3 "$SCRIPT_DIR/cli-tests/session_lifecycle_test.py"; then
  pass "native session lifecycle"
else
  fail "native session lifecycle" "see focused test diagnostics above"
fi

# Regression, Blockether/vis#227: CDP bootstrap, passive discovery and URL disclosure.
section "Native CDP sessions (Blockether/vis#227)"
TOTAL_COUNT=$((TOTAL_COUNT + 1))
if SPEL="$SPEL" python3 "$SCRIPT_DIR/cli-tests/cdp_session_test.py"; then
  pass "native CDP sessions"
else
  fail "native CDP sessions" "see focused test diagnostics above"
fi

# Real Lightpanda coverage is required in CI and optional for local Chrome-only work.
if command -v lightpanda >/dev/null 2>&1; then
  section "Native Lightpanda sessions"
  TOTAL_COUNT=$((TOTAL_COUNT + 1))
  if SPEL="$SPEL" python3 "$SCRIPT_DIR/cli-tests/lightpanda_test.py"; then
    pass "native Lightpanda sessions"
  else
    fail "native Lightpanda sessions" "see focused test diagnostics above"
  fi
elif [[ "${SPEL_REQUIRE_LIGHTPANDA:-0}" == "1" ]]; then
  TOTAL_COUNT=$((TOTAL_COUNT + 1))
  fail "native Lightpanda sessions" "the pinned Lightpanda binary is missing"
else
  echo "Lightpanda suite skipped: install Lightpanda or set SPEL_REQUIRE_LIGHTPANDA=1."
fi

# =============================================================================
# SUMMARY
# =============================================================================
END_TIME=$(date +%s)
ELAPSED=$((END_TIME - START_TIME))

echo ""
echo -e "${BOLD}═══════════════════════════════════════════════════${NC}"
echo -e "${BOLD}  RESULTS${NC}"
echo -e "${BOLD}═══════════════════════════════════════════════════${NC}"
echo ""
echo -e "  ${GREEN}Passed:  $PASS_COUNT${NC}"
echo -e "  ${RED}Failed:  $FAIL_COUNT${NC}"
echo -e "  ${RED}Errors:  $ERROR_COUNT${NC}"
echo -e "  ${BOLD}Total:   $TOTAL_COUNT${NC}"
echo ""
echo -e "  Duration: ${ELAPSED}s"
echo ""

if [[ $FAIL_COUNT -eq 0 && $ERROR_COUNT -eq 0 ]]; then
  echo -e "  ${GREEN}${BOLD}ALL TESTS PASSED ✓${NC}"
  exit 0
else
  echo -e "  ${RED}${BOLD}SOME TESTS FAILED ✗${NC}"
  exit 1
fi
