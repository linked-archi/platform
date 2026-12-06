#!/usr/bin/env bash
set -euo pipefail

project_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
workspace_dir=$(CDPATH= cd -- "$project_dir/../../.." && pwd)
converter_jar=${CONVERTER_JAR:-"$workspace_dir/tools/converters/linked-archi-converters/converter-archimate/build/libs/archimate2linkedarchi.jar"}
java_bin=${JAVA_BIN:-java}
if [ -z "${JAVA_BIN:-}" ] && [ -x /opt/homebrew/opt/openjdk@25/bin/java ]; then
    java_bin=/opt/homebrew/opt/openjdk@25/bin/java
fi
if [ ! -f "$converter_jar" ]; then
    printf '%s\n' 'Build the converter first or set CONVERTER_JAR.' >&2
    exit 1
fi
mkdir -p "$project_dir/.local/proofs"
export PROOF_DIR
PROOF_DIR=$(mktemp -d "$project_dir/.local/proofs/run.XXXXXX")
run_suffix=${PROOF_DIR##*.}
compose_project="la-rdf4j-proof-$(printf '%s' "$run_suffix" | tr '[:upper:]' '[:lower:]')"
export RDF4J_PORT=0
compose_args=(--project-directory "$project_dir" --env-file "$project_dir/config/runtime.env"
    --file "$project_dir/compose.yaml" --project-name "$compose_project" --profile verify)
compose() {
    docker compose "${compose_args[@]}" "$@"
}
bounded() {
    # Bound diagnostic/cleanup calls even when the Docker engine stops responding.
    python3 - "$@" <<'PY'
import subprocess, sys
try:
    result = subprocess.run(sys.argv[2:], timeout=int(sys.argv[1]))
    sys.exit(result.returncode)
except subprocess.TimeoutExpired:
    print('Command timed out: ' + ' '.join(sys.argv[2:]), file=sys.stderr)
    sys.exit(124)
PY
}
cleanup() {
    result=$?
    trap - EXIT
    bounded 15 docker compose "${compose_args[@]}" logs --no-color > "$PROOF_DIR/server.log" 2>&1 || true
    if [ "$result" -eq 0 ]; then
        # Only this run's disposable project/volumes are removed.
        bounded 55 docker compose "${compose_args[@]}" down --volumes --remove-orphans || result=1
    else
        bounded 55 docker compose "${compose_args[@]}" stop >/dev/null 2>&1 || true
        printf 'Proof failed. Stopped test resources retained under project %s; evidence: %s\n' "$compose_project" "$PROOF_DIR" >&2
    fi
    exit "$result"
}
printf 'Project: %s\nEvidence: %s\n' "$compose_project" "$PROOF_DIR"
printf '%s\n' "$compose_project" > "$PROOF_DIR/compose-project.txt"
cp "$project_dir/config/runtime.env" "$PROOF_DIR/runtime.env"
cp "$project_dir/config/rdf4j-repository.ttl" "$PROOF_DIR/repository.ttl"
"$java_bin" -version > "$PROOF_DIR/java-version.txt" 2>&1
"$java_bin" -Xmx512m -jar "$converter_jar" convert \
    --input "$project_dir/fixtures/capability-demo.xml" --output "$PROOF_DIR/model.trig" \
    --base https://model.example.org/workspaces/demo/ --path-model archimate --model-id commerce \
    --require-id --emit-direct-rel-triples --format TRIG 2>&1 | tee "$PROOF_DIR/conversion.log"
shasum -a 256 "$converter_jar" "$PROOF_DIR/model.trig" "$PROOF_DIR/repository.ttl" > "$PROOF_DIR/sha256.txt"
bounded 15 docker info --format '{{.ServerVersion}}' > "$PROOF_DIR/docker-version.txt"
trap cleanup EXIT
compose build rdf4j proof 2>&1 | tee "$PROOF_DIR/build.log"
compose config --images rdf4j proof | sort -u | while IFS= read -r image; do
    docker image inspect "$image" --format '{{json .}}'
done > "$PROOF_DIR/images.jsonl"
compose run --rm --no-deps -T --entrypoint cat proof /opt/proof/dependencies.txt > "$PROOF_DIR/dependencies.txt"
compose up --detach --wait --wait-timeout 300 rdf4j
compose run --rm --no-deps -T proof http://rdf4j:8080/rdf4j-server linked-archi /proof/model.trig seed 2>&1 | tee "$PROOF_DIR/seed.log"

printf '%s\n' 'Checking clean restart persistence...'
compose stop rdf4j
compose up --detach --wait --wait-timeout 300 rdf4j
compose run --rm --no-deps -T proof http://rdf4j:8080/rdf4j-server linked-archi /proof/model.trig check 2>&1 | tee "$PROOF_DIR/restart.log"

printf '%s\n' 'Checking recovery after the server process is killed...'
compose run --rm --no-deps -T proof http://rdf4j:8080/rdf4j-server linked-archi /proof/model.trig commit-before-kill 2>&1 | tee "$PROOF_DIR/before-kill.log"
compose kill --signal SIGKILL rdf4j
compose up --detach --wait --wait-timeout 300 rdf4j
compose run --rm --no-deps -T proof http://rdf4j:8080/rdf4j-server linked-archi /proof/model.trig after-kill 2>&1 | tee "$PROOF_DIR/process-recovery.log"

printf '%s\n' 'Checking a cold backup restored into a separate volume...'
compose stop rdf4j
compose run --rm --no-deps -T --entrypoint tar rdf4j -C /var/rdf4j -czf - . > "$PROOF_DIR/repository.tar.gz"
shasum -a 256 "$PROOF_DIR/repository.tar.gz" >> "$PROOF_DIR/sha256.txt"
compose run --rm --no-deps -T --entrypoint tar rdf4j-restore -C /var/rdf4j -xzf - < "$PROOF_DIR/repository.tar.gz"
compose up --detach --wait --wait-timeout 300 rdf4j-restore
compose run --rm --no-deps -T proof http://rdf4j-restore:8080/rdf4j-server linked-archi /proof/model.trig recovered 2>&1 | tee "$PROOF_DIR/restore.log"
printf '%s\n' 'PASS: RDF4J HTTP queries, rollback, committed insert/delete, restart, process recovery and cold restore.' | tee "$PROOF_DIR/result.txt"
