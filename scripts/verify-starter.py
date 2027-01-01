#!/usr/bin/env python3
"""Run examples/starter as its README says, alone and then with own-ui/, and check it over HTTP.

The image is the one `make hosted-image` builds; `make verify-starter` builds it first. The release workflow runs the
starter of a release instead (--starter), whose compose.yaml names the release's image. The run is a Compose
project of its own, removed with its volumes at the end, so a starter of one's own keeps its data. It needs the
ports 8080 and 8081 of this computer. What a browser draws is not checked here: the page, its extension, the
sign-in through the development identity provider, the API with the session, and signing out of the platform and
of the identity provider are. So are the commands for a backup and a restore in docs/hosted-foundation.md, which are
run as they are written there.
"""

import argparse
import html
import http.cookiejar
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
STARTER = ROOT / "examples" / "starter"
PROJECT = "linked-archi-starter-check"
ORIGIN = "http://localhost:8080"
IDENTITY = "http://localhost:8081/realms/starter/"
SIGN_IN = "/oauth2/authorization/platform"
# What a browser sends when it opens a page. The platform sends such a request to sign-in when it has no session.
PAGE = {"Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"}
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


def shell(files, image, commands, folder):
    """Runs shell commands of the documentation in `folder`, where they write and read their files. The environment
    gives them the starter's files and this run's project, so they never reach a starter of one's own."""
    environment = dict(os.environ, PLATFORM_IMAGE=image, COMPOSE_PROJECT_NAME=PROJECT,
                       COMPOSE_FILE=os.pathsep.join(str(STARTER / name) for name in files.split(os.pathsep)))
    print(f"$ sh -e, in a folder of its own, with COMPOSE_PROJECT_NAME={PROJECT}\n{commands}", end="", flush=True)
    result = subprocess.run(["sh", "-e", "-c", commands], cwd=folder, env=environment, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout, end="", flush=True)
    expect(result.returncode == 0, f"the commands ended with {result.returncode}")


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

    def send(self, method, url, body, session):
        """A page's request that changes something, with the session's CSRF token. Returns the answer's status."""
        status, _, _, _ = self.request(method, url, data=json.dumps(body).encode(), headers={
            "Content-Type": "application/json", session["csrfHeader"]: session["csrfToken"]})
        expect(status in (200, 201), f"{method} {url} answered {status}")
        return status

    def sign_in(self, user, password, start):
        """Opens the page `start` signed out and signs in through the identity provider's form. Returns the address
        the platform sent the browser to, as a path with its query, and the page there. The form is there only if
        the identity provider has no session for this browser."""
        status, url, _, body = self.get(start, headers=PAGE)
        expect(status == 200 and url.startswith(IDENTITY), f"the sign-in went to {status} {url.split('?')[0]}")
        form = re.search(r'<form[^>]*id="kc-form-login"[^>]*action="([^"]+)"', body.decode("utf-8"))
        expect(form, "the identity provider's page has no sign-in form")
        fields = urllib.parse.urlencode({"username": user, "password": password, "credentialId": ""}).encode()
        status, url, _, body = self.request("POST", html.unescape(form.group(1)), data=fields,
                                            headers={"Content-Type": "application/x-www-form-urlencoded"})
        expect(status == 200 and url.startswith(ORIGIN), f"after the form: {status} {url.split('?')[0]}")
        return url[len(ORIGIN):], body.decode("utf-8")

    def sign_out(self, session, landing):
        """Signs out as a page does: ends the platform's session, then goes where the platform's answer says. That
        is the identity provider, which ends its session and sends the browser to the page `landing`. Returns that
        page. The answer's address carries the account's ID token, so no message here shows its query."""
        status, _, headers, body = self.request("POST", "/logout", follow=False,
                                                headers={session["csrfHeader"]: session["csrfToken"]})
        expect(status == 200, f"POST /logout answered {status}")
        expect(headers.get("Cache-Control") == "no-store", "the answer of POST /logout may be stored")
        address = json.loads(body).get("next", "")
        expect(address.startswith(IDENTITY) and "id_token_hint=" in address and "post_logout_redirect_uri=" in address,
               f"POST /logout does not lead to the identity provider's sign-out: {address.split('?')[0]}")
        status, _, _, _ = self.get("/api/v1/session")
        expect(status == 401, f"after signing out, /api/v1/session answered {status}")
        status, url, _, page = self.get(address, headers=PAGE)
        expect(status == 200 and url == ORIGIN + landing,
               f"the identity provider's sign-out ended at {status} {url.split('?')[0]}")
        return page.decode("utf-8")


def realm_users():
    realm = json.loads((STARTER / "identity" / "realm.json").read_text(encoding="utf-8"))
    return {user["username"]: user for user in realm["users"]}


def subjects():
    return {name: user["id"] for name, user in realm_users().items()}


def same_as_file(browser, url, path):
    status, _, _, body = browser.get(url)
    expect(status == 200, f"GET {url} answered {status}")
    expect(body == path.read_bytes(), f"GET {url} is not the starter's {path.relative_to(STARTER)}")


def signed_in(browser, user):
    status, _, _, body = browser.get("/api/v1/session")
    expect(status == 200, f"/api/v1/session answered {status} for {user}")
    session = json.loads(body)
    expect(session.get("subject") == subjects()[user], f"the session's subject is not {user}'s")
    expect(re.fullmatch(r"oidc-[0-9a-f]{64}", session.get("actorId") or ""), "the session has no person's actorId")
    # identity/realm.json marks each account's address as verified, so the session gives the account's address.
    expect(session.get("email") == realm_users()[user]["email"], f"the session's email is not {user}'s address")
    account = realm_users()[user]
    expect(session.get("name") == f"{account['firstName']} {account['lastName']}", f"the session's name is not {user}'s name")
    expect(session.get("csrfHeader") and session.get("csrfToken"), "the session has no CSRF token")
    return session


def image_of_the_starter():
    """The image that the starter's compose.yaml names."""
    result = subprocess.run(["docker", "compose", "config", "--format", "json"], cwd=STARTER, text=True, capture_output=True)
    expect(result.returncode == 0, f"docker compose does not read {STARTER / ALONE}: {result.stderr.strip()}")
    return json.loads(result.stdout)["services"]["platform"]["image"]


def check_the_image(image):
    """The image names the platform, not the system it is built on, and holds the licence files of NOTICE."""
    inspect = ["docker", "image", "inspect", "--format", "{{json .Config.Labels}}", image]
    result = subprocess.run(inspect, text=True, capture_output=True)
    if result.returncode != 0:
        # The image of a release is in a registry. The one of a checkout is on this computer only.
        pulled = subprocess.run(["docker", "pull", "--quiet", image], text=True, capture_output=True)
        expect(pulled.returncode == 0, f"there is no image {image}, and it cannot be downloaded: {pulled.stderr.strip()}")
        result = subprocess.run(inspect, text=True, capture_output=True)
    expect(result.returncode == 0, f"there is no image {image}")
    labels = json.loads(result.stdout) or {}
    title = labels.get("org.opencontainers.image.title")
    expect(title == "Linked.Archi Platform", f"the image's title is {title!r}")
    files = ["LICENSE", "NOTICE", "node-LICENSE", "model-codec/dist/third-party-licences.txt", "/opt/java/openjdk/legal"]
    result = subprocess.run(["docker", "run", "--rm", "--network", "none", image, "ls", "-d", *files],
                            text=True, capture_output=True)
    expect(result.returncode == 0, f"the image lacks a licence file: {result.stderr.strip()}")
    ok("the image names the platform and holds the licence files")
    return labels.get("org.opencontainers.image.version")


def check_the_version(files, image, label, version):
    """The image's label and the service's first log line name the release."""
    expect(label == version, f"the image's label names the version {label!r}, not {version}")
    log = compose(files, image, "logs", "--no-color", "platform", capture=True).stdout
    expect(f"HostedPlatformAppKt v{version} using Java" in log, f"the service's log does not name the version {version}")
    ok(f"the image's label and the service's log name the version {version}")


def check_the_platform(browser):
    status, _, _, _ = browser.get("/health")
    expect(status == 200, f"/health answered {status}")
    delivery = browser.json("/workspace/delivery.json")
    expect(all(delivery.get(key) for key in ("version", "build", "metamodel")), f"delivery.json is {delivery}")
    ok(f"signed out: /health, /workspace/delivery.json (Workspace {delivery['version']})")
    status, _, headers, licences = browser.get(delivery["build"] + "third-party-licences.txt")
    content_type = headers.get("Content-Type", "").replace(" ", "").lower()
    expect(status == 200 and content_type == "text/plain;charset=utf-8",
           f"the licences of the Workspace's packages answered {status}, {content_type}")
    expect(b"\n@vue/runtime-core " in licences, "the list of the Workspace's packages lacks @vue/runtime-core")
    ok("signed out: the licences of the npm packages in the Workspace's build, as text")
    for path in ("/api/v1/session", "/workspace/extension/extension.js"):
        status, _, _, _ = browser.get(path, follow=False)
        expect(status == 401, f"{path} answered {status} signed out")
    status, _, _, _ = browser.get("/api/v1/session", headers=PAGE, follow=False)
    expect(status == 401, f"/api/v1/session answered {status} to a browser's page request signed out")
    ok("signed out: /api/v1/session and the shell's files answer 401")
    status, _, headers, _ = browser.get("/workspace/", headers=PAGE, follow=False)
    location = urllib.parse.urljoin(ORIGIN + "/workspace/", headers.get("Location", ""))
    expect(status == 302 and location == ORIGIN + SIGN_IN, f"/workspace/ answered {status} to a browser signed out")
    ok("signed out: a browser that opens /workspace/ is sent to sign-in")

    path, page = browser.sign_in("alex", "alex", "/workspace/")
    expect(path == "/workspace/", f"alex was sent to {path} after signing in")
    expect('href="/workspace/extension/extension.css"' in page, "the page does not load extension.css")
    expect('data-extension="/workspace/extension/extension.js"' in page, "the page does not name extension.js")
    for name in ("extension.js", "extension.css"):
        same_as_file(browser, f"/workspace/extension/{name}", STARTER / "shell" / name)
    session = signed_in(browser, "alex")
    ok("alex signs in and lands on /workspace/, which loads the shell's files as they are in shell/")

    models = browser.json(f"{API}/workspaces/architecture/models")["models"]
    # The image's own tool imported the sample, and recorded the name that the model gives itself (PD-27).
    names = {model["id"]: model.get("names") for model in models}
    expect(names == {"shop": [{"value": "Acme online shop", "language": "en"}]}, f"the workspace's models are {models}")
    branches = browser.json(f"{API}/models/shop/branches")["branches"]
    main = next((branch for branch in branches if branch["name"] == "main"), None)
    expect(main, f"the model's branches are {[branch['name'] for branch in branches]}")
    status, _, _, turtle = browser.get(f"{API}/models/shop/versions/{main['headVersion']}/turtle")
    expect(status == 200 and b"Gift wrapping" in turtle, f"the head of main answered {status} without the sample")
    ok("alex reads the sample model: its name in the list of models, the branch main, its head as Turtle")

    # The image checks and stores a model that an administrator adds (PD-29): here a copy of the sample model.
    status, _, _, rdf = browser.get(f"{API}/models/shop/versions/{main['headVersion']}/rdf")
    expect(status == 200, f"the head of main as TriG answered {status}")
    models = f"{API}/workspaces/architecture/models"
    expect(browser.json(models).get("add") is True, "alex cannot add a model")
    copy = {"id": "shop-copy", "rdf": rdf.decode("utf-8"), "access": "members"}
    answers = [browser.send("POST", models, copy, session) for _ in range(2)]
    expect(answers == [201, 200], f"adding a model twice answered {answers}")
    expect({model["id"] for model in browser.json(models)["models"]} == {"shop", "shop-copy"}, "the added model is not listed")
    ok("alex adds a model, and sending the same request again adds nothing")

    page = browser.sign_out(session, "/signed-out")
    expect("<h1>You are signed out</h1>" in page and f'href="{SIGN_IN}"' in page, "the signed-out page is not the platform's")
    expect("identity provider" not in page, "the signed-out page says that the identity provider's session stays")
    ok("alex signs out: the platform's session and the identity provider's end, and the browser lands on /signed-out")

    # The identity provider's session has ended, so it asks the same browser for an account again. A browser that
    # asked for a page comes back to that page, with the query of its address.
    link = "/workspace/?tenant=example&model=shop"
    path, _ = browser.sign_in("sam", "sam", link)
    expect(path == link, f"sam was sent to {path} after signing in")
    expect(browser.json(f"{API}/models/shop-copy/branches")["branches"], "sam cannot open the model that alex added")
    browser.sign_out(signed_in(browser, "sam"), "/signed-out")
    ok("sam signs in through a link to the model and comes back to it, reads the model that alex added, then signs out")


def commands_for_a_backup():
    """The commands that docs/hosted-foundation.md gives for a backup, and those for a restore."""
    page = (ROOT / "docs" / "hosted-foundation.md").read_text(encoding="utf-8")
    section = page.partition("\n## Back up and restore\n")[2].partition("\n## ")[0]
    commands = re.findall(r"^```sh\n(.*?)^```$", section, flags=re.DOTALL | re.MULTILINE)
    expect(len(commands) == 2, f"docs/hosted-foundation.md has {len(commands)} lists of commands for a backup, not 2")
    return commands


def check_a_backup(files, image):
    """Backs the starter up, changes it, restores it and compares. The workspace's name is in the database, and the
    model's branches are in the model store. Neither the seed nor the sample model makes the ones compared here."""
    def alex():
        browser = Browser()
        browser.sign_in("alex", "alex", "/workspace/")
        return browser, signed_in(browser, "alex")

    def state(browser):
        workspace = browser.json(f"{API}/workspaces/architecture")
        branches = browser.json(f"{API}/models/shop/branches")["branches"]
        return workspace["name"], {branch["name"]: branch["headVersion"] for branch in branches}

    def change(name, branch):
        browser, session = alex()
        _, branches = state(browser)
        browser.send("PATCH", f"{API}/workspaces/architecture", {"name": name}, session)
        browser.send("POST", f"{API}/models/shop/branches", {"name": branch, "fromVersion": branches["main"]}, session)
        return state(browser)

    backup, restore = commands_for_a_backup()
    with tempfile.TemporaryDirectory() as folder:
        saved = change("Architecture office", "before-the-backup")
        shell(files, image, backup, folder)
        later = change("Another name", "after-the-backup")
        expect(later != saved and "before-the-backup" in later[1], f"after the backup, the starter has {later}")
        shell(files, image, restore, folder)
    restored = state(alex()[0])
    expect(restored == saved, f"the restored starter has {restored}, and the backup was made with {saved}")
    seed(files, image, "nothing written")
    ok("the documentation's commands back the starter up and restore it: the workspace's name, the model's branches")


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

    status, _, headers, _ = browser.get("/workspace/", headers=PAGE, follow=False)
    location = urllib.parse.urljoin(ORIGIN + "/workspace/", headers.get("Location", ""))
    expect(status == 302 and location == ORIGIN + SIGN_IN, f"/workspace/ answered {status} to a browser signed out")
    ok("signed out: a browser that opens /workspace/ is sent to sign-in on the web server's address")
    # The browser asked for a page of the platform itself, so sign-in comes back to that page.
    path, _ = browser.sign_in("alex", "alex", "/workspace/")
    expect(path == "/workspace/", f"alex was sent to {path} after signing in")
    browser.sign_out(signed_in(browser, "alex"), "/portal/")
    ok("alex opens /workspace/ signed out and comes back to it after signing in")

    # The page's own sign-in link starts here.
    path, _ = browser.sign_in("alex", "alex", SIGN_IN)
    expect(path == "/portal/", f"alex was sent to {path} after signing in")
    session = signed_in(browser, "alex")
    ok("alex signs in and comes back to /portal/")
    page = browser.sign_out(session, "/portal/")
    expect("portal.js" in page, "the page after signing out is not the installation's own")
    path, _ = browser.sign_in("sam", "sam", SIGN_IN)
    expect(path == "/portal/", f"sam was sent to {path} after signing in")
    signed_in(browser, "sam")
    ok("alex signs out through the web server and comes back to /portal/, and sam signs in with the same browser")


def seed(files, image, expected):
    result = compose(files, image, "run", "--rm", "registry", capture=True)
    expect(result.returncode == 0, f"the registry's seed ended with {result.returncode}")
    expect(expected in result.stdout, f"the registry's seed did not say {expected!r}")


def main():
    global STARTER
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--starter", type=Path, default=STARTER, help="the starter's folder (default: examples/starter)")
    parser.add_argument("--image", help="the platform's image (default: the one that the starter's compose.yaml names)")
    parser.add_argument("--version", help="the release that the image must be; without it, the version is not checked")
    parser.add_argument("--keep", action="store_true", help="leave the installation running at the end")
    arguments = parser.parse_args()
    STARTER = arguments.starter.resolve()

    files = ALONE
    image = arguments.image
    try:
        image = image or image_of_the_starter()
        label = check_the_image(image)
        print("== The starter alone", flush=True)
        expect(compose(files, image, "up", "--wait").returncode == 0, "docker compose up --wait failed")
        seed(files, image, "Seeded:")
        seed(files, image, "nothing written")
        ok("the registry is seeded once, and a second run writes nothing")
        if arguments.version:
            check_the_version(files, image, label, arguments.version)
        check_the_platform(Browser())
        print("== The starter's backup", flush=True)
        check_a_backup(files, image)

        print("== The starter with own-ui/", flush=True)
        files = WITH_OWN_UI
        expect(compose(files, image, "up", "--wait").returncode == 0, "docker compose up --wait failed")
        seed(files, image, "nothing written")
        check_own_ui(Browser())
        print("The starter runs as its README says, alone and with own-ui/.", flush=True)
        return 0
    except Failure as failure:
        print(f"FAILED {failure}", file=sys.stderr, flush=True)
        if image:
            compose(files, image, "--profile", "seed", "logs", "--no-color", "--tail", "200")
        return 1
    finally:
        if image and not arguments.keep:
            compose(WITH_OWN_UI, image, "--profile", "seed", "down", "--volumes", "--remove-orphans", capture=True)


if __name__ == "__main__":
    sys.exit(main())
