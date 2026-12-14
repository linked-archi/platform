#!/bin/sh
set -eu

case "${SSH_ORIGINAL_COMMAND:-}" in
    "git-upload-pack '/work-git.git'"|"git-receive-pack '/work-git.git'") repo=work-git ;;
    "git-upload-pack '/work-rdf4j.git'"|"git-receive-pack '/work-rdf4j.git'") repo=work-rdf4j ;;
    "git-upload-pack '/published-git.git'"|"git-receive-pack '/published-git.git'") repo=published-git ;;
    "git-upload-pack '/published-rdf4j.git'"|"git-receive-pack '/published-rdf4j.git'") repo=published-rdf4j ;;
    "git-upload-pack '/work-started.git'"|"git-receive-pack '/work-started.git'") repo=work-started ;;
    "git-upload-pack '/published-started.git'"|"git-receive-pack '/published-started.git'") repo=published-started ;;
    *) exit 1 ;;
esac

operation="${SSH_ORIGINAL_COMMAND%% *}"
case "$1:$operation:$repo" in
    # work-started is the binding whose service identity starts the working refs.
    *:git-upload-pack:*|editor:git-receive-pack:work-*|publisher:git-receive-pack:published-*|publisher:git-receive-pack:work-started)
        exec "$operation" "/git/$repo.git"
        ;;
    *)
        echo "This Git identity does not have permission to publish to this repository." >&2
        exit 1
        ;;
esac
