#!/usr/bin/env python3
"""Submit an uploaded iOS build for App Review through the App Store Connect API.

Xcode Cloud and scripts/ios-testflight-upload.sh only get builds into TestFlight; App Review
submission was a manual click that got skipped (the App Store sat on 3.0.9 from July to
December 2026). This does that step: wait for the build to finish processing, create (or reuse)
the App Store version, attach the build, set "What's New", and submit it for review.

Usage:
  scripts/ios-submit-for-review.py --build 47 --whats-new "Bug fixes and improvements."
  scripts/ios-submit-for-review.py --build 47 --dry-run        # read-only: show what it would do
  scripts/ios-submit-for-review.py --next-build                # print the next free build number

The version defaults to MARKETING_VERSION in iosApp/Configuration/Config.xcconfig. Once Apple
approves it, the version goes live at once, as Android does on the Play Store; pass
--release manual to hold it for a manual release instead.

Credentials (an App Store Connect API key with the App Manager role, from Users and Access ->
Integrations -> App Store Connect API):
  ASC_KEY_ID, ASC_ISSUER_ID   env vars, else macOS Keychain items with those account names in
                              service "college_executive_function"
  private key                 ASC_PRIVATE_KEY_PATH, else
                              ~/.appstoreconnect/private_keys/AuthKey_<ASC_KEY_ID>.p8
Uses only the standard library plus the openssl command for ES256 signing.
"""

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

API = "https://api.appstoreconnect.apple.com"
BUNDLE_ID = "com.borinquenterrier.cef"
KEYCHAIN_SERVICE = "college_executive_function"
REPO_ROOT = Path(__file__).resolve().parent.parent

# appStoreState values in which a version can still be edited and submitted.
EDITABLE_STATES = {"PREPARE_FOR_SUBMISSION", "READY_FOR_REVIEW", "DEVELOPER_REJECTED", "REJECTED",
                   "METADATA_REJECTED", "INVALID_BINARY"}
# States that mean a version is already with App Review; only one can be at a time.
IN_REVIEW_STATES = {"WAITING_FOR_REVIEW", "IN_REVIEW", "PENDING_APPLE_RELEASE"}


class AscError(Exception):
    pass


def version_state(version: dict) -> str | None:
    """Apple is replacing appStoreState with appVersionState; read whichever is there."""
    attrs = version["attributes"]
    return attrs.get("appVersionState") or attrs.get("appStoreState")


# ---- JWT (ES256) ---------------------------------------------------------------------------

def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def der_to_raw_signature(der: bytes, size: int = 32) -> bytes:
    """Convert openssl's DER ECDSA signature (SEQUENCE of r, s) to the raw r||s JWS wants."""
    if len(der) < 8 or der[0] != 0x30:
        raise ValueError("not a DER ECDSA signature")
    i = 2 if der[1] < 0x80 else 2 + (der[1] & 0x7F)
    parts = []
    for _ in range(2):
        if der[i] != 0x02:
            raise ValueError("expected INTEGER in DER signature")
        length = der[i + 1]
        value = der[i + 2:i + 2 + length].lstrip(b"\x00")
        if len(value) > size:
            raise ValueError("signature integer too long")
        parts.append(value.rjust(size, b"\x00"))
        i += 2 + length
    return parts[0] + parts[1]


def make_jwt(key_id: str, issuer_id: str, key_path: Path, now: int | None = None) -> str:
    now = int(time.time()) if now is None else now
    header = {"alg": "ES256", "kid": key_id, "typ": "JWT"}
    payload = {"iss": issuer_id, "iat": now, "exp": now + 15 * 60, "aud": "appstoreconnect-v1"}
    signing_input = f"{_b64url(json.dumps(header).encode())}.{_b64url(json.dumps(payload).encode())}"
    der = subprocess.run(
        ["openssl", "dgst", "-sha256", "-sign", str(key_path)],
        input=signing_input.encode(), capture_output=True, check=True,
    ).stdout
    return f"{signing_input}.{_b64url(der_to_raw_signature(der))}"


# ---- Credentials ---------------------------------------------------------------------------

def _keychain(account: str) -> str | None:
    result = subprocess.run(
        ["security", "find-generic-password", "-s", KEYCHAIN_SERVICE, "-a", account, "-w"],
        capture_output=True, text=True,
    )
    return result.stdout.strip() or None if result.returncode == 0 else None


def load_credentials() -> tuple[str, str, Path]:
    key_id = os.environ.get("ASC_KEY_ID") or _keychain("ASC_KEY_ID")
    issuer_id = os.environ.get("ASC_ISSUER_ID") or _keychain("ASC_ISSUER_ID")
    if not key_id or not issuer_id:
        raise AscError(
            "ASC_KEY_ID and ASC_ISSUER_ID are needed (env vars, or Keychain service "
            f"'{KEYCHAIN_SERVICE}'). See docs/ops/release-and-store.md.")
    key_path = Path(os.environ.get("ASC_PRIVATE_KEY_PATH")
                    or Path.home() / ".appstoreconnect" / "private_keys" / f"AuthKey_{key_id}.p8")
    if not key_path.is_file():
        raise AscError(f"API private key not found at {key_path}")
    return key_id, issuer_id, key_path


# ---- API client ----------------------------------------------------------------------------

class Asc:
    def __init__(self, key_id: str, issuer_id: str, key_path: Path, dry_run: bool):
        self._creds = (key_id, issuer_id, key_path)
        self._token, self._token_at = None, 0
        self.dry_run = dry_run

    def _auth(self) -> str:
        if not self._token or time.time() - self._token_at > 10 * 60:
            self._token, self._token_at = make_jwt(*self._creds), time.time()
        return self._token

    def request(self, method: str, path: str, body: dict | None = None, params: dict | None = None) -> dict:
        url = API + path + ("?" + urllib.parse.urlencode(params) if params else "")
        if method != "GET" and self.dry_run:
            print(f"  [dry run] would {method} {path}")
            return {"data": {"id": "DRY-RUN", "attributes": {}}}
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(url, data=data, method=method, headers={
            "Authorization": f"Bearer {self._auth()}", "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                raw = resp.read()
        except urllib.error.HTTPError as e:
            detail = e.read().decode(errors="replace")
            try:
                errors = json.loads(detail).get("errors", [])
                # "Not in valid state" hides the real reasons (missing metadata, unanswered
                # age-rating questions) in meta.associatedErrors.
                associated = [y.get("detail") for x in errors
                              for ys in ((x.get("meta") or {}).get("associatedErrors") or {}).values()
                              for y in ys]
                detail = "; ".join(f"{x.get('title')}: {x.get('detail')}" for x in errors) or detail
                if associated:
                    detail += " Reasons: " + "; ".join(filter(None, associated))
            except ValueError:
                pass
            raise AscError(f"{method} {path} -> HTTP {e.code}: {detail}") from None
        return json.loads(raw) if raw else {}

    def get(self, path, **params):
        return self.request("GET", path, params=params or None)


# ---- Steps ---------------------------------------------------------------------------------

def marketing_version() -> str:
    text = (REPO_ROOT / "iosApp/Configuration/Config.xcconfig").read_text()
    match = re.search(r"^MARKETING_VERSION=(\S+)", text, re.M)
    if not match:
        raise AscError("MARKETING_VERSION not found in Config.xcconfig")
    return match.group(1)


def find_app(asc: Asc) -> str:
    apps = asc.get("/v1/apps", **{"filter[bundleId]": BUNDLE_ID})["data"]
    if not apps:
        raise AscError(f"No App Store Connect app with bundle ID {BUNDLE_ID}")
    return apps[0]["id"]


def next_build_number(asc: Asc, app_id: str) -> int:
    """One more than the highest build number in use by any upload or Xcode Cloud run.

    Local uploads and Xcode Cloud share one sequence, so taking the larger of the two keeps
    them from colliding (App Store Connect rejects a repeated build number within a version).
    Xcode Cloud counts runs that never uploaded, such as failed builds, so it can be ahead.
    """
    highest = 0
    path, params = "/v1/builds", {"filter[app]": app_id, "limit": "200", "fields[builds]": "version"}
    while path:
        page = asc.get(path, **params)
        highest = max([highest] + [int(b["attributes"]["version"]) for b in page["data"]
                                   if str(b["attributes"].get("version", "")).isdigit()])
        nxt = page.get("links", {}).get("next")
        path, params = (nxt.removeprefix(API), {}) if nxt else (None, {})
    try:
        product = asc.get(f"/v1/apps/{app_id}/ciProduct")["data"]
        runs = asc.get(f"/v1/ciProducts/{product['id']}/buildRuns",
                       **{"limit": "1", "sort": "-number", "fields[ciBuildRuns]": "number"})["data"]
        highest = max([highest] + [int(r["attributes"]["number"]) for r in runs
                                   if r["attributes"].get("number") is not None])
    except AscError as e:
        # No Xcode Cloud product, or the key can't read it: uploads alone still give a safe floor.
        print(f"Note: couldn't read Xcode Cloud build numbers ({e}); using uploaded builds only.",
              file=sys.stderr)
    return highest + 1


def wait_for_build(asc: Asc, app_id: str, version: str, build: str, wait_minutes: int) -> str:
    deadline = time.time() + wait_minutes * 60
    while True:
        builds = asc.get("/v1/builds", **{
            "filter[app]": app_id, "filter[version]": build,
            "filter[preReleaseVersion.version]": version, "filter[preReleaseVersion.platform]": "IOS",
        })["data"]
        state = builds[0]["attributes"].get("processingState") if builds else "NOT_FOUND"
        if state == "VALID":
            if builds[0]["attributes"].get("expired"):
                raise AscError(f"Build {version} ({build}) has expired in TestFlight")
            print(f"Build {version} ({build}) is processed.")
            return builds[0]["id"]
        if state in {"FAILED", "INVALID"}:
            raise AscError(f"Build {version} ({build}) processing ended as {state}; check App Store Connect")
        if time.time() > deadline or asc.dry_run:
            raise AscError(f"Build {version} ({build}) is {state}; not ready after {wait_minutes} min")
        print(f"Build {version} ({build}) is {state}; checking again in 60 s...")
        time.sleep(60)


def prepare_version(asc: Asc, app_id: str, version: str, release_type: str) -> str:
    versions = asc.get(f"/v1/apps/{app_id}/appStoreVersions",
                       **{"filter[platform]": "IOS", "limit": "20"})["data"]
    busy = [v for v in versions if version_state(v) in IN_REVIEW_STATES
            and v["attributes"]["versionString"] != version]
    if busy:
        raise AscError(f"{busy[0]['attributes']['versionString']} is already {version_state(busy[0])}; "
                       "only one version can be "
                       "with App Review. Remove it from review in App Store Connect first.")
    existing = next((v for v in versions if v["attributes"]["versionString"] == version), None)
    if existing:
        state = version_state(existing)
        if state not in EDITABLE_STATES:
            raise AscError(f"Version {version} already exists in state {state}; nothing to submit")
        print(f"Reusing App Store version {version} ({state}).")
        asc.request("PATCH", f"/v1/appStoreVersions/{existing['id']}", {"data": {
            "type": "appStoreVersions", "id": existing["id"], "attributes": {"releaseType": release_type}}})
        return existing["id"]
    print(f"Creating App Store version {version} (release: {release_type}).")
    created = asc.request("POST", "/v1/appStoreVersions", {"data": {
        "type": "appStoreVersions",
        "attributes": {"platform": "IOS", "versionString": version, "releaseType": release_type},
        "relationships": {"app": {"data": {"type": "apps", "id": app_id}}}}})
    return created["data"]["id"]


def set_whats_new(asc: Asc, version_id: str, text: str) -> None:
    if version_id == "DRY-RUN":
        print("  [dry run] would set What's New on every localization")
        return
    localizations = asc.get(f"/v1/appStoreVersions/{version_id}/appStoreVersionLocalizations")["data"]
    if not localizations:
        raise AscError("The version has no localizations to put What's New on")
    for loc in localizations:
        asc.request("PATCH", f"/v1/appStoreVersionLocalizations/{loc['id']}", {"data": {
            "type": "appStoreVersionLocalizations", "id": loc["id"], "attributes": {"whatsNew": text}}})
        print(f"Set What's New ({loc['attributes'].get('locale')}).")


def submit(asc: Asc, app_id: str, version_id: str) -> None:
    open_subs = asc.get("/v1/reviewSubmissions", **{
        "filter[app]": app_id, "filter[platform]": "IOS", "filter[state]": "READY_FOR_REVIEW"})["data"]
    if open_subs:
        sub_id = open_subs[0]["id"]
        print("Reusing the open review submission.")
    else:
        sub_id = asc.request("POST", "/v1/reviewSubmissions", {"data": {
            "type": "reviewSubmissions", "attributes": {"platform": "IOS"},
            "relationships": {"app": {"data": {"type": "apps", "id": app_id}}}}})["data"]["id"]
    items = [] if sub_id == "DRY-RUN" else asc.get(
        f"/v1/reviewSubmissions/{sub_id}/items", **{"include": "appStoreVersion"})["data"]
    has_version = any((i.get("relationships", {}).get("appStoreVersion", {}).get("data") or {}).get("id")
                      == version_id for i in items)
    if not has_version:
        asc.request("POST", "/v1/reviewSubmissionItems", {"data": {
            "type": "reviewSubmissionItems", "relationships": {
                "reviewSubmission": {"data": {"type": "reviewSubmissions", "id": sub_id}},
                "appStoreVersion": {"data": {"type": "appStoreVersions", "id": version_id}}}}})
    asc.request("PATCH", f"/v1/reviewSubmissions/{sub_id}", {"data": {
        "type": "reviewSubmissions", "id": sub_id, "attributes": {"submitted": True}}})


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--build", help="build number, e.g. 47")
    parser.add_argument("--next-build", action="store_true",
                        help="print the next free build number (uploads and Xcode Cloud) and exit")
    parser.add_argument("--version", help="defaults to MARKETING_VERSION in Config.xcconfig")
    parser.add_argument("--whats-new", help="release notes shown on the App Store (required unless --dry-run)")
    parser.add_argument("--release", choices=["manual", "after-approval"], default="after-approval",
                        help="after approval: release at once (default) or wait for a manual release")
    parser.add_argument("--wait-minutes", type=int, default=60, help="how long to wait for processing")
    parser.add_argument("--dry-run", action="store_true", help="read-only: report what would happen")
    args = parser.parse_args(argv)
    if args.next_build:
        try:
            asc = Asc(*load_credentials(), dry_run=True)
            print(next_build_number(asc, find_app(asc)))
        except AscError as e:
            print(f"ERROR: {e}", file=sys.stderr)
            return 1
        return 0
    if not args.build:
        parser.error("--build is required")
    if not args.dry_run and not (args.whats_new or "").strip():
        parser.error("--whats-new is required (App Review needs release notes for an update)")

    version = args.version or marketing_version()
    release_type = {"manual": "MANUAL", "after-approval": "AFTER_APPROVAL"}[args.release]
    try:
        asc = Asc(*load_credentials(), dry_run=args.dry_run)
        app_id = find_app(asc)
        build_id = wait_for_build(asc, app_id, version, args.build, args.wait_minutes)
        version_id = prepare_version(asc, app_id, version, release_type)
        if version_id != "DRY-RUN":
            print(f"Attaching build {args.build} to version {version}.")
        asc.request("PATCH", f"/v1/appStoreVersions/{version_id}/relationships/build",
                    {"data": {"type": "builds", "id": build_id}})
        set_whats_new(asc, version_id, args.whats_new or "")
        submit(asc, app_id, version_id)
    except AscError as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 1
    if args.dry_run:
        print(f"Dry run complete: {version} ({args.build}) can be submitted.")
    else:
        print(f"Submitted {version} ({args.build}) for App Review. "
              f"{'It releases when you choose' if release_type == 'MANUAL' else 'It releases as soon as it is approved'}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
