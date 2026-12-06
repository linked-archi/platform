#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
project_dir=$(CDPATH= cd -- "$script_dir/.." && pwd)
workspace_dir=$(CDPATH= cd -- "$script_dir/../../../.." && pwd)
converter_jar=${CONVERTER_JAR:-"$workspace_dir/tools/converters/linked-archi-converters/converter-archimate/build/libs/archimate2linkedarchi.jar"}
semantic_assets=${SEMANTIC_ASSETS:-"$workspace_dir/linked-archi-meta"}
java_bin=${JAVA_BIN:-java}
output_dir=$(mktemp -d "${TMPDIR:-/tmp}/linked-archi-proof.XXXXXX")

trap 'rm -rf "$output_dir"' EXIT HUP INT TERM

if [ ! -f "$converter_jar" ]; then
    printf '%s\n' 'Build the ArchiMate converter first or set CONVERTER_JAR.' >&2
    exit 1
fi

"$java_bin" -Xmx512m -jar "$converter_jar" convert \
    --input "$project_dir/fixtures/capability-demo.xml" \
    --output "$output_dir/model.trig" \
    --base https://model.example.org/workspaces/demo/ \
    --path-model archimate \
    --model-id commerce \
    --require-id \
    --emit-direct-rel-triples \
    --format TRIG

"$java_bin" -Xmx768m -jar "$converter_jar" validate \
    --input "$output_dir/model.trig" \
    --shapes "$semantic_assets/core/core-shapes.ttl" \
    --shapes "$semantic_assets/modelingLanguages/archimate/3.2/archimate3.2-element-shapes.ttl" \
    --shapes "$semantic_assets/modelingLanguages/archimate/3.2/archimate3.2-relationship-shapes.ttl" \
    --ontology "$semantic_assets/core/core-onto.ttl" \
    --ontology "$semantic_assets/modelingLanguages/archimate/3.2/archimate3.2-onto.ttl" \
    --offline \
    --report "$output_dir/validation.ttl"

"$java_bin" -Xmx512m -cp "$converter_jar" \
    "$project_dir/spikes/VerifyDataset.java" "$output_dir/model.trig" "$output_dir/projection.json"

printf '%s\n' 'Conversion, offline SHACL validation, fixture projection and RDF4J MemoryStore query/rollback checks passed.'
