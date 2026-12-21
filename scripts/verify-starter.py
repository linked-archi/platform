#!/usr/bin/env python3
"""Run examples/starter as its README says, alone and then with own-ui/, and check it over HTTP.

The image is the one `make hosted-image` builds; `make verify-starter` builds it first. The run is a Compose
project of its own, removed with its volumes at the end, so a starter of one's own keeps its data. It needs the
ports 8080 and 8081 of this computer. What a browser draws is not checked here: the page, its extension, the
sign-in through the development identity provider, the API with the session, and signing out are.
"""

import argparse
import html
import http.cookiejar
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
STARTER = ROOT / "examples" / "starter"
PROJECT = "linked-archi-starter-check"
ORIGIN = "http://localhost:8080"
IDENTITY = "http://localhost:8081/realms/starter/"
API = f"{ORIGIN}/api/v1/tenants/example"
ALONE = "compose.yaml"
WITH_OWN_UI = os.pathsep.join(["compose.yaml", "own-ui/compose.yaml"])


class Failure(Exception):
    pass


def expect(condition, message):
    if not condition:
        raise Failure(message)


def ok(message):
    print(f"ok    {message}", flush=True)


def compose(files, image, *arguments, capture=False):
    environment = dict(os.environ, COMPOSE_FILE=files, PLATFORM_IMAGE=image)
    command = ["docker", "compose", "--project-name", PROJECT, *arguments]
    print(f"$ COMPOSE_FILE={files} {' '.join(command)}", flush=True)
    result = subprocess.run(command, cwd=STARTER, env=environment, text=True,
                            stdout=subprocess.PIPE if capture else None, stderr=subprocess.STDOUT if capture else None)
    if capture and result.stdout:
        print(result.stdout, end="" if result.stdout.endswith("\n") else "\n", flush=True)
    return result


class StayHere(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, url):
        return None


class LocalhostIsSecure(http.cookiejar.DefaultCookiePolicy):
    """Sends a Secure cookie to http://localhost, as browsers do: the identity provider marks its own so."""

    def return_ok_secure(self, cookie, request):
        return True if urllib.parse.urlsplit(request.full_url).hostname == "localhost" else \
            super().return_ok_secure(cookie, request)


class Browser:
    """A cookie jar and the requests a browser makes, without running the page's scripts."""

    def __init__(self):
        jar = http.cookiejar.CookieJar(LocalhostIsSecure())
        self.following = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
        self.staying = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar), StayHere())

    def request(self, method, url, *, data=None, headers=None, follow=True):
        url = url if url.startswith("http") else ORIGIN + url
        request = urllib.request.Request(url, data=data, headers=headers or {}, method=method)
        try:
            with (self.following if follow else self.staying).open(request, timeout=120) as response:
                return response.status, response.geturl(), response.headers, response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.geturl(), error.headers, error.read()

    def get(self, url, **options):
        return self.request("GET", url, **options)

    def json(self, url):
        status, _, _, body = self.get(url)
        expect(status == 200, f"GET {url} answered {status}")
        return json.loads(body)

    def sign_in(self, user, password):
        """Signs in through the identity provider's form and returns where the platform sent the browser."""
        status, url, _, body = self.get("/oauth2/authorization/platform")
        expect(status == 200 and url.startswith(IDENTITY), f"the sign-in went to {status} {url.split('?')[0]}")
        form = re.search(r'<form[^>]*id="kc-form-login"[^>]*action="([^"]+)"', body.decode("utf-8"))
        expect(form, "the identity provider's page has no sign-in form")
        fields = urllib.parse.urlencode({"username": user, "password": password, "credentialId": ""}).encode()
        status, url, _, body = self.request("POST", html.unescape(form.group(1)), data=fields,
                                            headers={"Content-Type": "application/x-www-form-urlencoded"})
        expect(status == 200 and url.startswith(ORIGIN), f"after the form: {status} {url.split('?')[0]}")
        return urllib.parse.urlsplit(url).path, body.decode("utf-8")

    def sign_out(self, session):
        status, _, _, _ = self.request("POST", "/logout", headers={session["csrfHeader"]: session["csrfToken"]},
                                       follow=False)
        expect(status == 204, f"POST /logout answered {status}")
        status, _, _, _ = self.get("/api/v1/session")
        expect(status == 401, f"after signing out, /api/v1/session answered {status}")


def subjects():
    realm = json.loads((STARTER / "identity" / "realm.json").read_text(encoding="utf-8"))
    return {user["username"]: user["id"] for user in realm["users"]}


def same_as_file(browser, url, path):
    status, _, _, body = browser.get(url)
    expect(status == 200, f"GET {url} answered {status}")
    expect(body == path.read_bytes(), f"GET {url} is not {path.relative_to(ROOT)}")


def signed_in(browser, user):
    status, _, _, body = browser.get("/api/v1/session")
    expect(status == 200, f"/api/v1/session answered {status} for {user}")
    session = json.loads(body)
    expect(session.get("subject") == subjects()[user], f"the session's subject is not {user}'s")
    expect(session.get("csrfHeader") and session.get("csrfToken"), "the session has no CSRF token")
    return session


def check_the_platform(browser):
    status, _, _, _ = browser.get("/health")
    expect(status == 200, f"/health answered {status}")
    delivery = browser.json("/workspace/delivery.json")
    expect(all(delivery.get(key) for key in ("version", "build", "metamodel")), f"delivery.json is {delivery}")
    ok(f"signed out: /health, /workspace/delivery.json (Workspace {delivery['version']})")
    for path in ("/api/v1/session", "/workspace/extension/extension.js"):
        status, _, _, _ = browser.get(path, follow=False)
        expect(status == 401, f"{path} answered {status} signed out")
    ok("signed out: /api/v1/session and the shell's files answer 401")

    path, page = browser.sign_in("alex", "alex")
    expect(path == "/workspace/", f"alex was sent to {path} after signing in")
    expect('href="/workspace/extension/extension.css"' in page, "the page does not load extension.css")
    expect('data-extension="/workspace/extension/extension.js"' in page, "the page does not name extension.js")
    for name in ("extension.js", "extension.css"):
        same_as_file(browser, f"/workspace/extension/{name}", STARTER / "shell" / name)
    session = signed_in(browser, "alex")
    ok("alex signs in and lands on /workspace/, which loads the shell's files as they are in shell/")

    models = browser.json(f"{API}/workspaces/architecture/models")["models"]
    expect(any(model["id"] == "shop" for model in models), f"the workspace's models are {models}")
    branches = browser.json(f"{API}/models/shop/branches")["branches"]
    main = next((branch for branch in branches if branch["name"] == "main"), None)
    expect(main, f"the model's branches are {[branch['name'] for branch in branches]}")
    status, _, _, turtle = browser.get(f"{API}/models/shop/versions/{main['headVersion']}/turtle")
    expect(status == 200 and b"Gift wrapping" in turtle, f"the head of main answered {status} without the sample")
    ok("alex reads the sample model: the workspace's models, the branch main, its head as Turtle")

    browser.sign_out(session)
    ok("alex signs out: POST /logout answers 204, the session is gone")

    # Signing out ends the platform's session, not the identity provider's: another browser for sam.
    other = Browser()
    path, _ = other.sign_in("sam", "sam")
    expect(path == "/workspace/", f"sam was sent to {path} after signing in")
    other.sign_out(signed_in(other, "sam"))
    ok("sam signs in and out in another browser")


def check_own_ui(browser):
    status, _, headers, _ = browser.get("/", follow=False)
    expect(status == 302 and headers.get("Location", "").endswith("/portal/"), f"/ answered {status}")
    status, _, headers, page = browser.get("/portal/")
    policy = headers.get("Content-Security-Policy", "")
    expect(status == 200 and b"portal.js" in page, f"/portal/ answered {status}")
    expect("script-src 'self' 'wasm-unsafe-eval'" in policy, f"/portal/ has the policy {policy!r}")
    for name in ("portal.js", "portal.css"):
        same_as_file(browser, f"/portal/{name}", STARTER / "own-ui" / "portal" / name)
    ok("signed out: / goes to /portal/, which is served with its content security policy")
    browser.json("/workspace/delivery.json")
    status, _, _, _ = browser.get("/api/v1/session")
    expect(status == 401, f"/api/v1/session answered {status} signed out")
    ok("signed out: the platform answers behind the web server")

    path, _ = browser.sign_in("alex", "alex")
    expect(path == "/portal/", f"alex was sent to {path} after signing in")
    session = signed_in(browser, "alex")
    ok("alex signs in and comes back to /portal/")
    browser.sign_out(session)
    ok("alex signs out through the web server")


def seed(files, image, expected):
    result = compose(files, image, "run", "--rm", "registry", capture=True)
    expect(result.returncode == 0, f"the registry's seed ended with {result.returncode}")
    expect(expected in result.stdout, f"the registry's seed did not say {expected!r}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--image", default="linked-archi-hosted:local", help="the platform's image")
    parser.add_argument("--keep", action="store_true", help="leave the installation running at the end")
    arguments = parser.parse_args()

    files = ALONE
    try:
        print("== The starter alone", flush=True)
        expect(compose(files, arguments.image, "up", "--wait").returncode == 0, "docker compose up --wait failed")
        seed(files, arguments.image, "Seeded:")
        seed(files, arguments.image, "nothing written")
        ok("the registry is seeded once, and a second run writes nothing")
        check_the_platform(Browser())

        print("== The starter with own-ui/", flush=True)
        files = WITH_OWN_UI
        expect(compose(files, arguments.image, "up", "--wait").returncode == 0, "docker compose up --wait failed")
        seed(files, arguments.image, "nothing written")
        check_own_ui(Browser())
        print("The starter runs as its README says, alone and with own-ui/.", flush=True)
        return 0
    except Failure as failure:
        print(f"FAILED {failure}", file=sys.stderr, flush=True)
        compose(files, arguments.image, "--profile", "seed", "logs", "--no-color", "--tail", "200")
        return 1
    finally:
        if not arguments.keep:
            compose(WITH_OWN_UI, arguments.image, "--profile", "seed", "down", "--volumes", "--remove-orphans",
                    capture=True)


if __name__ == "__main__":
    sys.exit(main())
