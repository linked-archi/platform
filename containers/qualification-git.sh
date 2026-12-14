#!/bin/sh
set -eu

for backend in git rdf4j started; do
    for role in work published; do
        repo="/git/$role-$backend.git"
        git init --bare --quiet --template= --initial-branch=main "$repo"
        if [ "$role" = published ]; then
            git --git-dir="$repo" config receive.denyNonFastForwards true
            git --git-dir="$repo" config receive.denyDeletes true
        fi
        chown -R git:git "$repo"
    done
done

exec /usr/sbin/sshd -D -e -f /fixture/sshd_config
