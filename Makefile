COMPOSE = docker compose --env-file config/runtime.env
.DEFAULT_GOAL := up
RDF4J_PORT ?= 18080
PLATFORM_PORT ?= 18082
export RDF4J_PORT PLATFORM_PORT

.PHONY: up stop logs verify verify-upload check-docker prepare-app
check-docker:
	python3 scripts/check-docker.py

prepare-app:
	python3 scripts/prepare-app.py

.PHONY: lock-adapters
lock-adapters:
	python3 scripts/prepare-app.py --update-lock

# The converters the scripts run: the JARs of one release of linked-archi/converters, checked against its
# SHA256SUMS (scripts/converter_release.py).
.PHONY: converters
converters:
	python3 scripts/converter_release.py

up: check-docker prepare-app
	$(COMPOSE) up --detach --build --wait --wait-timeout 300 rdf4j app
	@echo 'Upload models: http://127.0.0.1:$(PLATFORM_PORT)/'
	@echo 'RDF4J repository: http://127.0.0.1:$(RDF4J_PORT)/rdf4j-server/repositories/linked-archi'
	@echo 'Readiness / statement count: http://127.0.0.1:$(RDF4J_PORT)/rdf4j-server/repositories/linked-archi/size'

stop: check-docker
	$(COMPOSE) stop app rdf4j

logs: check-docker
	$(COMPOSE) logs --follow app rdf4j

# The build stage of the app's image (containers/app.Dockerfile): it tests the app and builds its JAR in the pinned
# JDK image, which has no Node. The rest of the image needs the converters and Meta's files, so `make up` builds it.
# The result stays in Docker's build cache. An image would take 1.8 GB, and every run would leave one behind.
.PHONY: verify-app-image
verify-app-image: check-docker
	set -a && . config/runtime.env && set +a && docker build --file containers/app.Dockerfile --target build \
		--output type=cacheonly \
		--build-arg BUILD_JDK_IMAGE="$$BUILD_JDK_IMAGE" --build-arg TOMCAT_IMAGE="$$TOMCAT_IMAGE" .

verify:
	bash scripts/verify-rdf4j.sh

verify-upload: check-docker prepare-app
	python3 scripts/verify-upload.py

# Documentation uses its own Python environment; application environments stay separate.
DOCS_VENV ?= .local/docs-venv
DOCS_HOST ?= 127.0.0.1
DOCS_PORT ?= 8000
DOCS_ADDR ?= $(DOCS_HOST):$(DOCS_PORT)
export DOCS_ADDR
.PHONY: docs-setup docs docs-build
$(DOCS_VENV)/.ready: requirements-docs.txt
	python3 -m venv $(DOCS_VENV)
	$(DOCS_VENV)/bin/python -m pip install -r requirements-docs.txt
	touch $@

docs-setup: $(DOCS_VENV)/.ready

docs: docs-setup
	$(DOCS_VENV)/bin/python scripts/serve-docs.py

docs-build: docs-setup
	$(DOCS_VENV)/bin/python -m mkdocs build --strict

CONTRACTS_VENV ?= .local/contracts-venv
.PHONY: contracts-setup verify-contracts
$(CONTRACTS_VENV)/.ready: requirements-contracts.txt
	python3 -m venv $(CONTRACTS_VENV)
	$(CONTRACTS_VENV)/bin/python -m pip install -r requirements-contracts.txt
	touch $@

contracts-setup: $(CONTRACTS_VENV)/.ready

verify-contracts: contracts-setup
	$(CONTRACTS_VENV)/bin/python scripts/verify-contracts.py
	$(CONTRACTS_VENV)/bin/python -m unittest discover -s scripts/tests -v

.PHONY: verify-api-contracts
verify-api-contracts: contracts-setup check-docker
	$(CONTRACTS_VENV)/bin/python scripts/verify-api-contracts.py

.PHONY: qualify-hosted-foundation
qualify-hosted-foundation: check-docker
	./gradlew --no-daemon --console=plain :hosted:test :hosted:bootJar

# The hosted service's image, with the model codec and the Workspace build it serves (containers/hosted.Dockerfile),
# from the pins of config/runtime.env. examples/starter runs it. A release sets VERSION, which the JARs, the service's
# first log line and the image's label then name. It also sets two more labels: REVISION, the commit, and CREATED, the
# time of the build, such as 2026-12-26T12:00:00Z.
HOSTED_IMAGE ?= linked-archi-hosted:local
VERSION ?=
REVISION ?=
CREATED ?=
HOSTED_BUILD = --file containers/hosted.Dockerfile \
		--build-arg BUILD_JDK_IMAGE="$$BUILD_JDK_IMAGE" --build-arg NODE_IMAGE="$$NODE_IMAGE" \
		--build-arg HOSTED_JRE_IMAGE="$$HOSTED_JRE_IMAGE" --build-arg WORKSPACE_COMMIT="$$WORKSPACE_COMMIT" \
		--build-arg VERSION="$(VERSION)" --build-arg REVISION="$(REVISION)" --build-arg CREATED="$(CREATED)" .
.PHONY: hosted-image
hosted-image: check-docker
	set -a && . config/runtime.env && set +a && docker build --tag "$(HOSTED_IMAGE)" $(HOSTED_BUILD)

# The files of a release, in RELEASE_FOLDER: the image for amd64 and arm64 as one archive, image.tar, and what
# scripts/release.py makes for that image. Nothing is published. The release workflow runs it (RELEASING.md).
# The build adds no record of itself to the archive, because registries show one as an image for an unknown system.
RELEASE_FOLDER ?= .local/release
.PHONY: release-files
release-files: check-docker
	@test -n "$(VERSION)" || { echo "Set VERSION, such as 0.1.0."; exit 2; }
	mkdir -p "$(RELEASE_FOLDER)"
	set -a && . config/runtime.env && set +a && docker buildx build --platform linux/amd64,linux/arm64 \
		--provenance=false --output type=oci,dest="$(RELEASE_FOLDER)/image.tar" $(HOSTED_BUILD)
	python3 scripts/release.py files "$(VERSION)" --folder "$(RELEASE_FOLDER)"

# Builds the image and runs examples/starter on it as its README says, alone and with own-ui/, in a Compose project
# of its own that it removes at the end; checks the page, the shell, the sign-in, the API and signing out over HTTP,
# and runs the commands for a backup and a restore that docs/hosted-foundation.md gives. With VERSION, it also
# checks that the image and the service's log name that version. It needs the ports 8080 and 8081.
.PHONY: verify-starter
verify-starter: hosted-image
	python3 scripts/verify-starter.py --image "$(HOSTED_IMAGE)" $(if $(VERSION),--version "$(VERSION)")

.PHONY: qualify-hosted-models
qualify-hosted-models: qualification-setup check-docker
	@test -n "$(LA_GRAM_GIT_CLI)" || { echo "Set LA_GRAM_GIT_CLI to the installed la-gram-git entry point."; exit 2; }
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --la-gram-cli "$(LA_GRAM_GIT_CLI)"

.PHONY: build-model-codec
build-model-codec:
	npm --prefix model-codec ci
	npm --prefix model-codec run build

.PHONY: qualify-canonical-models qualify-hosted-editing qualify-hosted-git qualify-workspace-oidc qualify-workspace-delivery qualify-hosted-two-tool qualify-source-refresh qualify-publication-recovery
.PHONY: qualify-forge-git qualify-forge-two-tool qualify-kernel-upgrade
qualify-canonical-models: qualification-setup check-docker build-model-codec
	@test -n "$(LA_GRAM_GIT_CLI)" && test -n "$(STUDIO_ENGINE)" || { \
		echo "Set LA_GRAM_GIT_CLI and STUDIO_ENGINE to the installed release entry points."; exit 2; \
	}
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --la-gram-cli "$(LA_GRAM_GIT_CLI)" \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs" --studio-engine "$(STUDIO_ENGINE)"

qualify-hosted-editing: qualification-setup check-docker build-model-codec
	@test -n "$(LA_GRAM_GIT_CLI)" && test -n "$(STUDIO_ENGINE)" || { \
		echo "Set LA_GRAM_GIT_CLI and STUDIO_ENGINE to the installed release entry points."; exit 2; \
	}
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --editing --la-gram-cli "$(LA_GRAM_GIT_CLI)" \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs" --studio-engine "$(STUDIO_ENGINE)"

qualify-source-refresh: qualification-setup check-docker build-model-codec
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --source-refresh \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs"

qualify-publication-recovery: qualification-setup check-docker build-model-codec
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --publication-recovery \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs"

qualify-kernel-upgrade: qualification-setup check-docker build-model-codec
	@test -n "$(NEXT_KERNEL)" && test -n "$(STUDIO_ENGINE)" || { \
		echo "Set NEXT_KERNEL to a later kernel release and STUDIO_ENGINE to the installed engine entry point."; exit 2; \
	}
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --next-kernel "$(NEXT_KERNEL)" \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs" --studio-engine "$(STUDIO_ENGINE)"

qualify-hosted-git qualify-forge-git: qualification-setup check-docker build-model-codec
	@test -n "$(LA_GRAM_GIT_CLI)" || { echo "Set LA_GRAM_GIT_CLI to the installed la-gram-git entry point."; exit 2; }
	@if test "$@" = qualify-forge-git && test -z "$(FORGE_CONFIG)"; then echo "Set FORGE_CONFIG to the disposable forge configuration."; exit 2; fi
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --hosted-git --la-gram-cli "$(LA_GRAM_GIT_CLI)" \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs" $(if $(filter qualify-forge-git,$@),--forge-config "$(FORGE_CONFIG)")

qualify-workspace-oidc: qualification-setup check-docker build-model-codec
	@test -n "$(WORKSPACE_CHECKOUT)" || { echo "Set WORKSPACE_CHECKOUT to the built Workspace checkout."; exit 2; }
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --workspace "$(WORKSPACE_CHECKOUT)" \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs"

qualify-workspace-delivery: qualification-setup check-docker $(if $(MODEL_CODEC),,build-model-codec)
	@test -n "$(WORKSPACE_CHECKOUT)" && test -n "$(WORKSPACE_PACKAGE)" && test -n "$(WORKSPACE_SHA256)" || { \
		echo "Set WORKSPACE_CHECKOUT, WORKSPACE_PACKAGE and WORKSPACE_SHA256."; exit 2; \
	}
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --workspace "$(WORKSPACE_CHECKOUT)" \
		--workspace-package "$(WORKSPACE_PACKAGE)" --workspace-sha256 "$(WORKSPACE_SHA256)" \
		--model-codec "$(or $(MODEL_CODEC),$(CURDIR)/model-codec/dist/model-codec.cjs)" $(if $(HOSTED_JAR),--hosted-jar "$(HOSTED_JAR)") \
		$(if $(STUDIO_ENGINE),--studio-engine "$(STUDIO_ENGINE)")

qualify-hosted-two-tool qualify-forge-two-tool: qualification-setup check-docker build-model-codec
	@test -n "$(WORKSPACE_CHECKOUT)" && test -n "$(WORKSPACE_PACKAGE)" && test -n "$(WORKSPACE_SHA256)" && \
		test -n "$(LA_GRAM_DIST)" && test -n "$(LA_GRAM_GIT_CLI)" || { \
		echo "Set WORKSPACE_CHECKOUT, WORKSPACE_PACKAGE, WORKSPACE_SHA256, LA_GRAM_DIST and LA_GRAM_GIT_CLI."; exit 2; \
	}
	@if test "$@" = qualify-forge-two-tool && test -z "$(FORGE_CONFIG)"; then echo "Set FORGE_CONFIG to the disposable forge configuration."; exit 2; fi
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-hosted-models.py --hosted-git --la-gram-web "$(LA_GRAM_DIST)" \
		--la-gram-cli "$(LA_GRAM_GIT_CLI)" --workspace "$(WORKSPACE_CHECKOUT)" \
		--workspace-package "$(WORKSPACE_PACKAGE)" --workspace-sha256 "$(WORKSPACE_SHA256)" \
		--model-codec "$(CURDIR)/model-codec/dist/model-codec.cjs" $(if $(filter qualify-forge-two-tool,$@),--forge-config "$(FORGE_CONFIG)") \
		$(if $(STUDIO_ENGINE),--studio-engine "$(STUDIO_ENGINE)")

QUALIFICATION_VENV ?= .local/qualification-venv
.PHONY: qualification-setup qualify-converters lock-converter-qualification record-converter-qualification
$(QUALIFICATION_VENV)/.ready: requirements-qualification.txt
	python3 -m venv $(QUALIFICATION_VENV)
	$(QUALIFICATION_VENV)/bin/python -m pip install -r requirements-qualification.txt
	touch $@

qualification-setup: $(QUALIFICATION_VENV)/.ready

.PHONY: verify-branch-interop
verify-branch-interop: qualification-setup
	@test -n "$(LA_GRAM_GIT_CLI)" || { echo "Set LA_GRAM_GIT_CLI to the built la-gram-git entry point."; exit 2; }
	$(QUALIFICATION_VENV)/bin/python scripts/verify-branch-interop.py --la-gram-cli "$(LA_GRAM_GIT_CLI)"

.PHONY: qualify-editing-backends
qualify-editing-backends: qualification-setup check-docker
	@test -n "$(LA_GRAM_GIT_CLI)" || { echo "Set LA_GRAM_GIT_CLI to the built la-gram-git entry point."; exit 2; }
	./gradlew --no-daemon --console=plain :app:shadowJar
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-editing-backends.py --la-gram-cli "$(LA_GRAM_GIT_CLI)"

.PHONY: qualify-git-browser
qualify-git-browser: qualification-setup check-docker
	@test -n "$(WORKSPACE_CHECKOUT)" && test -n "$(LA_GRAM_DIST)" && test -n "$(LA_GRAM_GIT_CLI)" || { \
		echo "Set WORKSPACE_CHECKOUT, LA_GRAM_DIST and LA_GRAM_GIT_CLI for the browser round trip."; exit 2; \
	}
	./gradlew --no-daemon --console=plain :app:shadowJar
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-git-browser.py --workspace "$(WORKSPACE_CHECKOUT)" \
		--la-gram-web "$(LA_GRAM_DIST)" --la-gram-cli "$(LA_GRAM_GIT_CLI)"

qualify-converters: qualification-setup
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-converters.py

lock-converter-qualification: qualification-setup
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-converters.py --update-lock

record-converter-qualification: qualification-setup
	$(QUALIFICATION_VENV)/bin/python scripts/qualify-converters.py --write-summary

# Parser/mapping/API tests need no converter assets; the HTTP proof uses only its synthetic converter fixture.
.PHONY: verify-rdf-compatibility
verify-rdf-compatibility: verify-api-contracts
	bash scripts/verify-rdf4j.sh

.PHONY: qualify-rules lock-rule-qualification record-rule-qualification
qualify-rules: check-docker
	python3 scripts/qualify-rules.py

lock-rule-qualification:
	python3 scripts/qualify-rules.py --update-lock

record-rule-qualification: check-docker
	python3 scripts/qualify-rules.py --write-summary

# Meta for the scripts that read it: meta-index assembles the module checkouts beside it, every file at the path
# the locks name (scripts/meta_assets.py). Run it again after a change to Meta.
META_ROOT ?= $(abspath ../../../meta)
META_VENV ?= .local/meta-venv
$(META_VENV)/.ready: $(META_ROOT)/meta-index/requirements.txt
	python3 -m venv $(META_VENV)
	$(META_VENV)/bin/python -m pip install -r $(META_ROOT)/meta-index/requirements.txt
	touch $@

.PHONY: meta-assets
meta-assets: $(META_VENV)/.ready
	python3 scripts/meta_assets.py --meta-root "$(META_ROOT)" --python "$(META_VENV)/bin/python"

# Content refresh: the running app captures the new bundle only for new imports.
.PHONY: refresh-semantic-assets
refresh-semantic-assets:
	python3 scripts/prepare-app.py --semantic-only
