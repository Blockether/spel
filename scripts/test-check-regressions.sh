#!/usr/bin/env bash
set -euo pipefail

check=$(cd "$(dirname "$0")" && pwd)/check-regressions.sh
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
cd "$scratch"
git init -q
mkdir test
file=test/marker_test.clj
cat > "$file" <<'EOF'
;; Regression, issue 99999: Options were ignored.
(defdescribe marker-test
  (it "uses the options" true))
EOF
git add "$file"
if bash "$check" > diagnostic; then
  echo 'A marker without # must fail.' >&2
  exit 1
fi
grep -Fq "$file:1: Use ;; Regression, issue #N:" diagnostic

printf '%s\n' ';; Regression, issue #99999: Options were ignored.' \
  '(defdescribe marker-test' '  (it "uses the options (issue #99999)" true))' > "$file"
bash "$check"

printf '%s\n' ';; Regression, issue Blockether/vis#99999: Options were ignored.' \
  '(defdescribe marker-test (it "uses the options" true))' > "$file"
bash "$check"
