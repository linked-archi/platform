#!/bin/sh
set -eu

case "${SSH_ORIGINAL_COMMAND:-}" in
    "git-upload-pack '/work-git.git'"|"git-receive-pack '/work-git.git'") repo=work-git ;;
    "git-upload-pack '/work-rdf4j.git'"|"git-receive-pack '/work-rdf4j.git'") repo=work-rdf4j ;;
    "git-upload-pack '/published-git.git'"|"git-receive-pack '/published-git.git'") repo=published-git ;;
    "git-upload-pack '/published-rdf4j.git'"|"git-receive-pack '/published-rdf4j.git'") repo=published-rdf4j ;;
    *) exit 1 ;;
esac

operation="${SSH_ORIGINAL_COMMAND%% *}"
case "$1:$operation:$repo" in
    *:git-upload-pack:*|editor:git-receive-pack:work-*|publisher:git-receive-pack:published-*)
        exec "$operation" "/git/$repo.git"
        ;;
    *)
        echo "This Git identity does not have permission to publish to this repository." >&2
        exit 1
        ;;
esac
