#!/bin/sh
# Imports the sample model into the platform's Git store with the operator's tool. The receipt it prints is
# kept beside the store, and a model that has one is not imported again.
set -eu
receipt=/var/lib/linked-archi/import-receipts/shop.json
if [ -s "$receipt" ]; then
  echo "The sample model is in the store already: $receipt"
  exit 0
fi
mkdir -p "$(dirname "$receipt")"
java -cp /opt/linked-archi/linked-archi-app.jar org.linkedarchi.platform.editing.CanonicalModelImportApp \
  /seed/import-shop.json /seed/shop.trig > "$receipt.new"
mv "$receipt.new" "$receipt"
cat "$receipt"
