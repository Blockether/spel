.PHONY: test test-cli test-cli-clj test-watch test-junit test-allure allure-serve allure \
	clean jar install deploy lint repl format preview check-regressions \
	spel uberjar install-local gen-docs init-agents validate-safe-graal

REPL_PORT ?= 7600

# =============================================================================
# Testing
# =============================================================================

test: ## ALL tests: Clojure (lazytest) + CLI bash regression
	clojure -M:test
	./test-cli.sh

test-cli: ## CLI bash regression tests only
	./test-cli.sh

test-cli-clj: ## CLI Clojure integration tests only
	clojure -M:test -n com.blockether.spel.cli-integration-test

test-watch: ## Watch mode (re-runs on file change)
	clojure -M:test --watch

test-junit: ## Tests with JUnit XML output (test-results/junit.xml)
	clojure -M:test --output nested --output com.blockether.spel.junit-reporter/junit

test-allure: ## Tests + Allure 3 HTML report (allure-results/ + allure-report/)
	clojure -M:test --output nested --output com.blockether.spel.allure-reporter/allure

allure-serve: ## Open Allure report in browser
	npx http-server allure-report -o -p 9999

allure: test-allure allure-serve ## Tests → report → open in browser

# =============================================================================
# Quality
# =============================================================================

format: ## Auto-format all source files
	clojure-lsp format

check-regressions: ## Check issue markers in tests
	bash scripts/test-check-regressions.sh
	bash scripts/check-regressions.sh

lint: check-regressions ## Check markers, Clojure diagnostics and native-image safety
	clojure-lsp diagnostics --raw
	@$(MAKE) --no-print-directory validate-safe-graal

validate-safe-graal: ## Check src for GraalVM native-image safety (reflection/boxed math)
	@echo "Checking root src for GraalVM native-image safety..."
	@output=$$(clojure -M \
		-e "(set! *warn-on-reflection* true)" \
		-e "(set! *unchecked-math* :warn-on-boxed)" \
		-e "(doseq [^java.io.File f (file-seq (clojure.java.io/file \"src\"))] (when (and (.isFile f) (.endsWith (.getName f) \".clj\")) (load-file (.getPath f))))" \
		2>&1) || { status=$$?; printf '%s\n' "$$output"; exit $$status; }; \
	if printf '%s\n' "$$output" | grep -iE '(reflection|boxed math) warning, (.*[/\\])?src[/\\]'; then \
		echo "=== FAILED: Reflection/boxed math warnings found ==="; exit 1; \
	fi; \
	echo "=== GraalVM Check Passed ==="

# =============================================================================
# Build
# =============================================================================

jar: ## Build library JAR
	clojure -T:build jar

uberjar: ## Build uberjar for native-image compilation
	clojure -T:build uberjar

spel: ## Build native 'spel' binary (requires GraalVM)
	clojure -T:build native-image

install-local: spel ## Build + install spel binary to ~/.local/bin
	@mkdir -p $(HOME)/.local/bin
	rm -f $(HOME)/.local/bin/spel
	cp target/spel $(HOME)/.local/bin/spel

gen-docs: ## Regenerate references/FULL_API.md from source introspection (run BEFORE install-local)
	clojure -T:build gen-docs

init-agents: ## Scaffold OpenCode E2E testing agents (via spel)
	./target/spel init-agents $(ARGS)


# =============================================================================
# Publish
# =============================================================================

install: ## Install JAR to local Maven repo
	clojure -T:build install

deploy: ## Deploy JAR to Clojars
	clojure -T:build deploy

# =============================================================================
# Dev
# =============================================================================

clean: ## Clean build artifacts
	clojure -T:build clean
	rm -rf .cpcache .clj-kondo/.cache

repl: ## Start nREPL on port $(REPL_PORT)
	@echo "Starting spel REPL on port $(REPL_PORT)..."
	@echo "  - Playwright Java 1.64.0 on classpath"
	@echo "  - Test sources included"
	@echo "  - Connect: clj-nrepl-log -p $(REPL_PORT)"
	@echo ""
	@clj -M:dev \
		-e "(require 'nrepl.cmdline)" \
		-e "(nrepl.cmdline/-main \"--port\" \"$(REPL_PORT)\" \"--middleware\" \"[cider.nrepl/cider-middleware]\" \"--interactive\")"

PREVIEW_PORT ?= 8765

preview: ## Preview allure landing page with mock data
	@./dev/preview-landing.sh --port=$(PREVIEW_PORT)
