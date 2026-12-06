#!/usr/bin/env python3
"""Start MkDocs on the requested port or the next available port (up to 20)."""

import errno
import os
import socket
import sys


def main():
    address = os.environ.get("DOCS_ADDR", "127.0.0.1:8000")
    host, separator, port_text = address.rpartition(":")
    try:
        port = int(port_text)
        if not separator or not host or not 1 <= port <= 65535:
            raise ValueError
    except ValueError:
        print("DOCS_ADDR must be HOST:PORT with a port from 1 to 65535.", file=sys.stderr)
        return 2

    last_port = min(port + 19, 65535)
    for candidate in range(port, last_port + 1):
        try:
            # Match the IPv4 HTTP server used by MkDocs. Closing this probe
            # releases the port so MkDocs can bind its own live-reload server.
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                probe.bind((host, candidate))
                probe.listen(1)
        except OSError as error:
            if error.errno == errno.EADDRINUSE:
                print(f"Documentation port {candidate} is busy; trying the next port.", flush=True)
                continue
            print(f"Cannot serve documentation at {host}:{candidate}: {error}", file=sys.stderr)
            return 1

        selected = f"{host}:{candidate}"
        print(f"Starting documentation at http://{selected}/ (Ctrl+C to stop).", flush=True)
        # Replace the launcher so Ctrl+C reaches MkDocs without a child process
        # being left behind. MkDocs reports when it is actually ready to serve.
        os.execv(sys.executable, [sys.executable, "-m", "mkdocs", "serve", "--dev-addr", selected])

    print(
        f"No documentation port is available in {port}–{last_port}. "
        "Choose another starting port with make docs DOCS_PORT=8100 "
        "(or change DOCS_ADDR if set).",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    sys.exit(main())
