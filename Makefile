GRADLE := ./gradlew
WEB := npm --prefix web
JAR := server/build/libs/server-2.0.0-all.jar

.PHONY: dev web-deps e2e-deps test lint build run bench docker clean

web-deps:
	@test -d web/node_modules || npm ci --prefix web

e2e-deps: web-deps
	cd web && npx playwright install chromium

dev: web-deps
	@set -e; \
	APP_ENV=development $(GRADLE) :server:run --no-daemon -x buildWeb & backend=$$!; \
	$(WEB) run dev & frontend=$$!; \
	trap 'kill $$backend $$frontend 2>/dev/null || true' INT TERM EXIT; \
	wait $$backend $$frontend

test: e2e-deps
	$(GRADLE) test --no-daemon
	$(WEB) run lint
	$(WEB) run typecheck
	$(WEB) run test
	$(WEB) run test:e2e

lint: web-deps
	$(GRADLE) lint --no-daemon
	$(WEB) run lint
	$(WEB) run typecheck
	$(WEB) run format:check

build:
	$(GRADLE) :server:shadowJar --no-daemon

run: build
	java -jar $(JAR)

bench:
	$(GRADLE) :bench:mainBenchmarkJar --no-daemon
	java -jar bench/build/benchmarks/main/jars/*-JMH.jar -i 7 -wi 2 -r 250ms -w 250ms -f 1 -tu us -prof gc -rf json -rff docs/benchmark-results.json -foe true

docker:
	docker compose build

clean:
	$(GRADLE) clean --no-daemon
	rm -rf web/dist web/coverage web/playwright-report web/test-results
