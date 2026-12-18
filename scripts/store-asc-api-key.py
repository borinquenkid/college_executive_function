#!/usr/bin/env python3
"""Store the App Store Connect API key IDs in the macOS Keychain without ever displaying them.

scripts/ios-submit-for-review.py reads ASC_KEY_ID and ASC_ISSUER_ID from the Keychain (service
"college_executive_function") and the private key from
~/.appstoreconnect/private_keys/AuthKey_<KEY_ID>.p8. This script:

  - takes the key ID from that file's name, so it is never typed or printed,
  - asks for the issuer ID at a hidden prompt (App Store Connect -> Users and Access ->
    Integrations -> App Store Connect API, shown above the key list),
  - writes both through `security -i` on stdin, so neither appears in a command line or `ps`,
  - then makes one read-only API call and reports only whether the key works for this app.

Run it yourself in a terminal: python3 scripts/store-asc-api-key.py
"""

import getpass
import importlib.util
import re
import subprocess
import sys
from pathlib import Path

SERVICE = "college_executive_function"
KEY_DIR = Path.home() / ".appstoreconnect" / "private_keys"
KEY_ID_RE = re.compile(r"^[A-Z0-9]{10}$")
ISSUER_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


def mask(value: str) -> str:
    return "*" * (len(value) - 2) + value[-2:]


def pick_key_file() -> Path:
    keys = sorted(KEY_DIR.glob("AuthKey_*.p8"))
    if not keys:
        sys.exit(f"No AuthKey_*.p8 in {KEY_DIR}. Download the key from App Store Connect and save it there.")
    if len(keys) == 1:
        return keys[0]
    print("Several API keys found (IDs masked):")
    for i, k in enumerate(keys, 1):
        print(f"  {i}. AuthKey_{mask(k.stem.removeprefix('AuthKey_'))}.p8")
    choice = input("Which one is the Borinquen Terrier LLC key? Number: ").strip()
    if not choice.isdigit() or not 1 <= int(choice) <= len(keys):
        sys.exit("No key chosen.")
    return keys[int(choice) - 1]


def store(account: str, value: str) -> None:
    # -U updates an existing item. The command goes over stdin, never argv.
    cmd = f'add-generic-password -U -s "{SERVICE}" -a "{account}" -w "{value}"\n'
    result = subprocess.run(["security", "-i"], input=cmd, capture_output=True, text=True)
    if result.returncode != 0 or "error" in (result.stdout + result.stderr).lower():
        sys.exit(f"Could not store {account} in the Keychain.")


def check_key() -> None:
    spec = importlib.util.spec_from_file_location(
        "submit", Path(__file__).resolve().parent / "ios-submit-for-review.py")
    submit = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(submit)
    try:
        asc = submit.Asc(*submit.load_credentials(), dry_run=True)
        submit.find_app(asc)
    except submit.AscError as e:
        # Errors name the HTTP status and Apple's message, never the IDs.
        sys.exit(f"Stored, but the key doesn't work for {submit.BUNDLE_ID}: {e}")
    print(f"Key works: App Store Connect found {submit.BUNDLE_ID}.")


def main() -> None:
    key_file = pick_key_file()
    key_id = key_file.stem.removeprefix("AuthKey_")
    if not KEY_ID_RE.match(key_id):
        sys.exit("The key file name doesn't look like AuthKey_<10-character key ID>.p8.")
    if key_file.stat().st_mode & 0o077:
        key_file.chmod(0o600)
        print("Restricted the key file to your user (chmod 600).")

    issuer = getpass.getpass("Issuer ID (hidden; paste and press Return): ").strip().lower()
    if not ISSUER_RE.match(issuer):
        sys.exit("That doesn't look like an issuer ID (a UUID like xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx).")

    store("ASC_KEY_ID", key_id)
    store("ASC_ISSUER_ID", issuer)
    print(f"Stored ASC_KEY_ID ({mask(key_id)}) and ASC_ISSUER_ID ({mask(issuer)}) in the Keychain.")
    check_key()


if __name__ == "__main__":
    main()
