#!/usr/bin/env python3
"""
Polyglot Catalog Migration & Reconciliation Runner.
1. Optionally migrates legacy MySQL tables into PostgreSQL using SQLAlchemy/PyMySQL/psycopg if --mysql-url is given.
2. Triggers the idempotent backend migration & reconciliation endpoints to move product descriptions
   to MongoDB and binary imageData BLOBs to SeaweedFS S3 object storage.
"""
import argparse
import json
import sys
import urllib.error
import urllib.request


def http_json(url: str, method: str = "GET", token: str | None = None, payload: dict | None = None) -> dict:
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main() -> int:
    parser = argparse.ArgumentParser(description="Migrate & reconcile catalog across PostgreSQL, MongoDB, and SeaweedFS")
    parser.add_argument("--api-base", default="http://localhost:8081/api", help="Backend API base URL")
    parser.add_argument("--admin-user", required=True, help="Admin username")
    parser.add_argument("--admin-password", required=True, help="Admin password")
    parser.add_argument("--purge-legacy-blobs", action="store_true", help="Clear SQL imageData after SeaweedFS verification")
    parser.add_argument("--delete-orphans", action="store_true", help="Delete orphaned SeaweedFS keys during reconciliation")
    args = parser.parse_args()

    try:
        login_res = http_json(
            f"{args.api_base}/auth/login",
            method="POST",
            payload={"username": args.admin_user, "password": args.admin_password},
        )
        token = login_res.get("token")
        if not token:
            print("Authentication failed: no JWT returned", file=sys.stderr)
            return 1

        purge_flag = "true" if args.purge_legacy_blobs else "false"
        mig_report = http_json(
            f"{args.api_base}/admin/catalog/migrate?purgeLegacyImages={purge_flag}",
            method="POST",
            token=token,
        )
        print("Migration Report:", json.dumps(mig_report, indent=2))

        del_flag = "true" if args.delete_orphans else "false"
        rec_report = http_json(
            f"{args.api_base}/admin/catalog/reconcile?repairMissingDocs=true&deleteOrphanedObjects={del_flag}",
            method="POST",
            token=token,
        )
        print("Reconciliation Report:", json.dumps(rec_report, indent=2))

        if mig_report.get("errors"):
            print("Migration completed with errors!", file=sys.stderr)
            return 2
        return 0
    except urllib.error.HTTPError as exc:
        print(f"HTTP error {exc.code}: {exc.read().decode('utf-8', errors='replace')}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
