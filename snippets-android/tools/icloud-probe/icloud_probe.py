#!/usr/bin/env python3
"""Owner-run experiments against CloudKit Web Services (docs/spec/05-icloud.md, section 11).

Python 3.9+, standard library only. Nothing here signs in by itself: Apple's page does, in
your browser. The script never prints a token, an account name, a record name or a body.

  export SNIPPETS_CK_API_TOKEN=...            # from CloudKit Console; never commit it
  icloud_probe.py [--env development|production] COMMAND

  status      is the API token accepted, and does Apple offer a sign-in page?
  signin      open Apple's page (--android SERIAL opens it on an Android device)
  callback    paste the address the browser returned to; stores the web token
  whoami      which HTTP answer users/caller gives (--base FILE compares the scope with an
              Apple device's Sync/base.json and prints only match / no match)
  zones       how many zones, and whether SnippetLibrary and SnippetLink are there
  feed        read the SnippetLibrary feed once: counts, sizes, times. Read-only
  tokens      is an older web token still accepted after a newer one was issued?
  soak        call every --minutes until refused; prints how long the sign-in lasted
  writes      conflict, size and batch behaviour in a scratch zone. DEVELOPMENT ONLY
  linkzone    create the zone SnippetLink with one harmless record, wait for Return, delete
              it again. Asks first in Production; use a test account there

State (the web token) lives in --state, default ~/.snippets-icloud-probe, mode 0600.
Delete that file when you are done; `signout` does it.
"""
import argparse, base64, concurrent.futures, getpass, hashlib, json, os, struct, subprocess
import sys, time, urllib.error, urllib.parse, urllib.request, uuid

CONTAINER = "iCloud.com.khm.snippets"
SCHEME = "cloudkit-icloud.com.khm.snippets"
LIBRARY, LINK, SCRATCH = "SnippetLibrary", "SnippetLink", "SnippetProbe"
ROTATED = ("X-Apple-CloudKit-Web-Auth-Token", "X-Apple-CloudKit-Session")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_):
        return None


class Probe:
    def __init__(self, args):
        self.args = args
        self.api_token = os.environ.get("SNIPPETS_CK_API_TOKEN", "")
        if not self.api_token:
            sys.exit("set SNIPPETS_CK_API_TOKEN first")
        self.path = os.path.expanduser(args.state) + "." + args.env
        try:
            with open(self.path) as f:
                self.state = json.load(f)
        except FileNotFoundError:
            self.state = {}
        self.opener = urllib.request.build_opener(NoRedirect)

    def save(self):
        fd = os.open(self.path + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(self.state, f)
        os.replace(self.path + ".tmp", self.path)

    def call(self, database, path, body=None, token="current", keep=True):
        """Returns (status, json, headers, seconds). Raises nothing for HTTP errors."""
        token = self.state.get("token") if token == "current" else token
        query = {"ckAPIToken": self.api_token}
        if token:
            query["ckWebAuthToken"] = token
        url = f"{self.args.base_url}/database/1/{CONTAINER}/{self.args.env}/{database}/{path}?" + \
            urllib.parse.urlencode(query, quote_via=urllib.parse.quote, safe="")
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(url, data=data, headers={"Content-Type": "text/plain"})
        started = time.monotonic()
        try:
            with self.opener.open(request, timeout=120) as r:
                status, headers, raw = r.status, r.headers, r.read()
        except urllib.error.HTTPError as e:
            status, headers, raw = e.code, e.headers, e.read()
        except OSError as e:
            sys.exit(f"no answer: {type(e).__name__}")  # never the URL: it carries tokens
        seconds = time.monotonic() - started
        fresh = next((headers[h] for h in ROTATED if headers.get(h)), None)
        if fresh and token and keep:
            self.state["token"] = fresh
            self.save()
        try:
            answer = json.loads(raw)
        except ValueError:
            answer = {}
        answer = answer if isinstance(answer, dict) else {}
        return status, answer, {"rotated": bool(fresh), "retry-after": headers.get("Retry-After")}, seconds


def show(label, status, answer, headers, seconds):
    code = answer.get("serverErrorCode", "-")
    reason = str(answer.get("reason", ""))[:120]
    print(f"{label:<34} HTTP {status}  {code}  {seconds:.2f}s  rotated={headers['rotated']}"
          + (f"  retryAfter={answer.get('retryAfter') or headers['retry-after']}" if answer.get("retryAfter") or headers["retry-after"] else "")
          + (f"  reason={reason!r}" if reason else ""))


def record_results(answer):
    return [r.get("serverErrorCode", "saved") for r in answer.get("records", [])] or [answer.get("serverErrorCode", "?")]


def sign_in_url(p):
    status, answer, headers, seconds = p.call("public", "users/caller", token=None)
    show("users/caller without a web token", status, answer, headers, seconds)
    return answer.get("redirectURL", "")


def status(p):
    url = sign_in_url(p)
    print("sign-in page:", urllib.parse.urlsplit(url).hostname if url else "none offered")


def signin(p):
    url = sign_in_url(p)
    if not url.startswith("https://"):
        sys.exit("Apple offered no sign-in page")
    if p.args.android:
        subprocess.run(["adb", "-s", p.args.android, "shell", "am", "start", "-a", "android.intent.action.VIEW",
                        "-d", "'" + url.replace("'", "%27") + "'"], check=True, stdout=subprocess.DEVNULL)
    else:
        subprocess.run(["open" if sys.platform == "darwin" else "xdg-open", url], check=True)
    print("Sign in there. Note whether the page shows 'Keep me signed in'. Then run: callback")


def callback(p):
    address = getpass.getpass("Address the browser returned to (hidden): ").strip()
    if not address.startswith((SCHEME + "://", "https://", "http://localhost")):
        sys.exit("that is not a callback address")
    where = "fragment" if "ckWebAuthToken=" in address.partition("#")[2] else "query"
    pairs = [x.partition("=") for x in address.replace("#", "?").split("?", 1)[-1].replace("?", "&").split("&")]
    token = next((urllib.parse.unquote(v) for k, _, v in pairs if k == "ckWebAuthToken"), "")
    if not token:
        sys.exit("no ckWebAuthToken in it")
    print(f"token found in the {where}, {len(token)} characters, contains '+': {'+' in token}")
    p.state = {"token": token, "first": token, "since": time.time()}
    p.save()
    show("users/caller right after sign-in", *p.call("public", "users/caller"))


def user_name(p):
    result = p.call("public", "users/caller")
    show("users/caller", *result)
    answer = result[1]
    return answer.get("userRecordName") or next((u.get("userRecordName") for u in answer.get("users", [])), None)


def whoami(p):
    name = user_name(p)
    print("shape of the answer: userRecordName", "present" if name else "missing")
    if p.args.base and name:
        digest = hashlib.sha256()
        for field in ("snippets-cloudkit-account-v1", CONTAINER, "private", p.args.env, name):
            digest.update(struct.pack(">Q", len(field.encode())) + field.encode())
        with open(os.path.expanduser(p.args.base)) as f:
            stored = json.load(f).get("accountIdentity", {}).get("data")
        print("same scope as that device:", "MATCH" if stored == base64.b64encode(digest.digest()).decode() else "NO MATCH")


def zones(p):
    status_, answer, headers, seconds = p.call("private", "zones/list")
    show("zones/list", status_, answer, headers, seconds)
    names = [z.get("zoneID", {}).get("zoneName") for z in answer.get("zones", [])]
    print(f"zones: {len(names)}  {LIBRARY}: {LIBRARY in names}  {LINK}: {LINK in names}")


def feed(p):
    token, pages, live, tombstones, removed, largest, bytes_, types = None, 0, 0, 0, 0, 0, 0, set()
    started = time.monotonic()
    while True:
        zone = {"zoneID": {"zoneName": p.args.zone}, "resultsLimit": 200}
        if token:
            zone["syncToken"] = token
        status_, answer, headers, seconds = p.call("private", "changes/zone", {"zones": [zone]})
        show(f"changes/zone page {pages + 1}", status_, answer, headers, seconds)
        page = (answer.get("zones") or [{}])[0]
        if page.get("serverErrorCode") or status_ != 200:
            print("zone answer:", page.get("serverErrorCode", "-"))
            return
        for r in page.get("records", []):
            if r.get("deleted"):
                removed += 1
                continue
            types.add((r.get("recordType"), tuple(sorted((k, v.get("type")) for k, v in r.get("fields", {}).items()))))
            fields = r.get("fields", {})
            size = len(fields.get("blob", {}).get("value", "")) * 3 // 4
            largest, bytes_ = max(largest, size), bytes_ + size
            if fields.get("deleted", {}).get("value"):
                tombstones += 1
            else:
                live += 1
        token, pages = page.get("syncToken"), pages + 1
        if not page.get("moreComing"):
            break
    owner = page.get("zoneID", {}).get("ownerRecordName")
    print(f"pages={pages} live={live} tombstones={tombstones} physically-removed={removed} "
          f"bytes={bytes_} largest={largest} total={time.monotonic() - started:.1f}s")
    print("record shapes:", sorted(types))
    print("zoneID.ownerRecordName:", "same as users/caller" if owner and owner == user_name(p) else "missing or different")
    zone["syncToken"] = token
    show("idle poll", *p.call("private", "changes/zone", {"zones": [zone]}))
    zone["syncToken"] = base64.b64encode(b"never issued").decode()
    result = p.call("private", "changes/zone", {"zones": [zone]})
    show("a cursor never issued", *result)
    print("  zone answer:", (result[1].get("zones") or [{}])[0].get("serverErrorCode", "-"))


def tokens(p):
    first, before = p.state.get("first"), p.state.get("token")
    show("current token", *p.call("public", "users/caller"))
    print("a new token was issued:", p.state.get("token") != before)
    show("the token just replaced", *p.call("public", "users/caller", token=before, keep=False))
    show("the first token of this sign-in", *p.call("public", "users/caller", token=first, keep=False))
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        shared = p.state["token"]
        results = list(pool.map(lambda _: p.call("public", "users/caller", token=shared, keep=False)[0], range(4)))
    print("four reads at once with one token:", results)
    show("current token afterwards", *p.call("public", "users/caller"))


def soak(p):
    while True:
        result = p.call("public", "users/caller")
        first = p.call("public", "users/caller", token=p.state.get("first"), keep=False)
        hours = (time.time() - p.state.get("since", time.time())) / 3600
        print(f"{hours:7.2f} h  renewed: HTTP {result[0]} {result[1].get('serverErrorCode', 'ok')}   "
              f"first token: HTTP {first[0]} {first[1].get('serverErrorCode', 'ok')}", flush=True)
        if result[0] != 200:
            return
        time.sleep(p.args.minutes * 60)


def writes(p):
    if p.args.env != "development":
        sys.exit("writes runs in Development only")

    def zone_op(kind):
        return p.call("private", "zones/modify", {"operations": [{"operationType": kind, "zone": {"zoneID": {"zoneName": SCRATCH}}}]})

    def modify(ops, **extra):
        return p.call("private", "records/modify", {"zoneID": {"zoneName": SCRATCH}, "atomic": False, "desiredKeys": ["rev", "deleted"], "operations": ops, **extra})

    def op(kind, name, size=16, tag=None, deleted=0):
        r = {"recordName": name, "recordType": "SnippetRecord", "fields": {
            "rev": {"value": "probe", "type": "STRING"}, "deleted": {"value": deleted, "type": "INT64"},
            "blob": {"value": base64.b64encode(os.urandom(size)).decode(), "type": "BYTES"}}}
        if tag:
            r["recordChangeTag"] = tag
        return {"operationType": kind, "record": r}

    def step(label, result):
        show(label, *result)
        print("  records:", sorted(set(record_results(result[1]))))
        return result

    a = str(uuid.uuid4())
    step("write before the zone exists", modify([op("create", a)]))
    show("create scratch zone", *zone_op("create"))
    try:
        created = step("create", modify([op("create", a)]))
        first = created[1]["records"][0].get("recordChangeTag")
        step("create again (want a conflict)", modify([op("create", a)]))
        step("update with the right tag", modify([op("update", a, tag=first)]))
        step("update with a stale tag", modify([op("update", a, tag=first)]))
        step("update of a missing record", modify([op("update", str(uuid.uuid4()), tag=first)]))
        step("mixed batch: 1 stale, 2 creates", modify([op("update", a, tag=first), op("create", str(uuid.uuid4())), op("create", str(uuid.uuid4()))]))
        for size in (500_000, 700_000, 900_000):
            step(f"one record of {size} bytes", modify([op("create", str(uuid.uuid4()), size)]))
        step("200 small records", modify([op("create", str(uuid.uuid4())) for _ in range(200)]))
        step("201 records (over the limit)", modify([op("create", str(uuid.uuid4())) for _ in range(201)]))
        step("1.5 MB in 3 records", modify([op("create", str(uuid.uuid4()), 500_000) for _ in range(3)]))
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            both = list(pool.map(lambda _: modify([op("create", str(uuid.uuid4()))]), range(2)))
        for i, result in enumerate(both):
            step(f"two writes at once, #{i + 1}", result)
        p.args.zone = SCRATCH
        feed(p)
        step("physical delete", modify([{"operationType": "forceDelete", "record": {"recordName": a}}]))
        feed(p)
    finally:
        show("delete scratch zone", *zone_op("delete"))
    feed(p)


def linkzone(p):
    if p.args.env == "production" and input("Production. Is this a TEST account? Type yes: ").strip() != "yes":
        sys.exit("nothing was changed")

    def zone_op(kind):
        return p.call("private", "zones/modify", {"operations": [{"operationType": kind, "zone": {"zoneID": {"zoneName": LINK}}}]})

    names = [z.get("zoneID", {}).get("zoneName") for z in p.call("private", "zones/list")[1].get("zones", [])]
    if LINK in names:
        sys.exit(f"{LINK} exists already; it is not this script's, so it was left alone")
    show("create SnippetLink", *zone_op("create"))
    try:
        result = p.call("private", "records/modify", {"zoneID": {"zoneName": LINK}, "atomic": False, "operations": [
            {"operationType": "create", "record": {"recordName": "link", "recordType": "SnippetRecord", "fields": {
                "rev": {"value": "link-v1", "type": "STRING"}, "deleted": {"value": 0, "type": "INT64"},
                "blob": {"value": base64.b64encode(b"probe").decode(), "type": "BYTES"}}}}]})
        show("save the record named link", *result)
        print("  records:", record_results(result[1]))
        input("Now sync and edit on the Apple devices and watch their status. Return deletes the zone: ")
    finally:
        show("delete SnippetLink", *zone_op("delete"))
    print("Sync the Apple devices once more: they must still say synced.")


def signout(p):
    if os.path.exists(p.path):
        os.remove(p.path)
    print("the stored web token is gone from this computer")


COMMANDS = {f.__name__: f for f in (status, signin, callback, whoami, zones, feed, tokens, soak, writes, linkzone, signout)}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", choices=("development", "production"), default="development")
    parser.add_argument("--state", default="~/.snippets-icloud-probe")
    parser.add_argument("--base-url", default="https://api.apple-cloudkit.com", help=argparse.SUPPRESS)
    parser.add_argument("--android", metavar="SERIAL")
    parser.add_argument("--base", metavar="FILE")
    parser.add_argument("--zone", default=LIBRARY)
    parser.add_argument("--minutes", type=float, default=20)
    parser.add_argument("command", choices=COMMANDS)
    args = parser.parse_args()
    host = urllib.parse.urlsplit(args.base_url).hostname
    if host not in ("api.apple-cloudkit.com", "127.0.0.1"):
        sys.exit("tokens go to Apple or to a loopback test server only")
    COMMANDS[args.command](Probe(args))


if __name__ == "__main__":
    main()
