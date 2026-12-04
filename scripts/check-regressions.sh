#!/usr/bin/env bash
set -euo pipefail

# A marker on a suite also covers tests for the same issue in that suite.
# shellcheck disable=SC2016
git ls-files -z -- 'test/*.clj' 'test/*.cljc' | xargs -0 awk '
  FNR == 1 { depth = 0; marked = "" }
  /^[[:space:]]*$/ { marked = ""; next }
  {
    match($0, /^[[:space:]]*/)
    indent = RLENGTH
    line = substr($0, indent + 1)
    while (depth && indent <= start[depth]) depth--
    if (marked != "" && indent != marker_indent) marked = ""
  }
  /^[[:space:]]*;; Regression[^,]*, issue([[:space:]#:]|$)/ {
    if (line !~ /^;; Regression, issue ([[:alnum:]_.-]+\/[[:alnum:]_.-]+)?#[0-9]+: [^[:space:]]/) {
      printf "%s:%d: Use ;; Regression, issue #N: <what used to happen>\n", FILENAME, FNR
      failed = 1
    }
    if (line ~ /^;; Regression, issue #[0-9]+:/ && match(line, /#[0-9]+:/)) {
      marker_indent = indent
      marked = marked " " substr(line, RSTART, RLENGTH - 1) " "
    }
    next
  }
  {
    if (line ~ /^\(([^[:space:]()]+\/)?(defdescribe|deftest|it)[[:space:]]/) {
      start[++depth] = indent
      header[depth] = marked
      row[depth] = FNR
    }
    if (line !~ /^;/) marked = ""
    text = tolower(line)
    while (depth && match(text, /issue[[:space:]]+#[0-9]+/)) {
      issue = substr(text, RSTART, RLENGTH)
      text = substr(text, RSTART + RLENGTH)
      sub(/^issue[[:space:]]+/, "", issue)
      for (i = depth; i && !index(header[i], " " issue " "); i--) {}
      key = FILENAME ":" row[depth] ":" issue
      if (!i && !(key in seen)) {
        printf "%s:%d: Add ;; Regression, issue %s: <what used to happen>\n", FILENAME, row[depth], issue
        seen[key] = failed = 1
      }
    }
  }
  END { exit failed }
'
