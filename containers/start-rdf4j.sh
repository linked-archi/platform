#!/bin/sh
set -eu

repository_dir=/var/rdf4j/server/repositories/linked-archi
mkdir -p "$repository_dir"
if [ ! -f "$repository_dir/config.ttl" ]; then
    if [ -n "$(ls -A "$repository_dir")" ]; then
        printf '%s\n' 'Refusing to bootstrap a nonempty repository without config.ttl.' >&2
        exit 1
    fi
    cp /opt/linked-archi/repository.ttl "$repository_dir/config.ttl"
fi
exec "$@"
