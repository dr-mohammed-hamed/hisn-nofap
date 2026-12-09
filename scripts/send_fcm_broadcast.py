#!/usr/bin/env python3
"""
Automated FCM HTTP v1 Broadcast & Release Notification Sender for Hisn (AntiPorn).

Uses Google OAuth2 Service Account credentials (.secrets/serviceAccountKey.json)
to send topic-targeted notifications or silent OTA check triggers via FCM HTTP v1 API.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

import requests
from google.auth.transport.requests import Request
from google.oauth2 import service_account

FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
DEFAULT_SERVICE_ACCOUNT = Path(__file__).resolve().parent.parent / ".secrets" / "serviceAccountKey.json"
DEFAULT_TOPIC = "all_users"
ANNOUNCEMENTS_CHANNEL_ID = "antiporn_announcements"


def load_credentials(service_account_path: Path) -> tuple[str, str]:
    """Loads service account credentials and returns (project_id, bearer_token)."""
    if not service_account_path.is_file():
        raise FileNotFoundError(f"Service account key not found: {service_account_path}")

    with service_account_path.open("r", encoding="utf-8") as fh:
        raw_info = json.load(fh)

    project_id = str(raw_info.get("project_id", "")).strip()
    if not project_id:
        raise ValueError("Missing 'project_id' in service account JSON.")

    creds = service_account.Credentials.from_service_account_file(
        str(service_account_path),
        scopes=[FCM_SCOPE],
    )
    creds.refresh(Request())
    if not creds.token:
        raise RuntimeError("Failed to obtain OAuth2 access token from Google.")

    return project_id, creds.token


def send_fcm_message(project_id: str, token: str, message_body: dict[str, Any], dry_run: bool = False) -> dict[str, Any]:
    """Sends a single FCM HTTP v1 message payload."""
    url = f"https://fcm.googleapis.com/v1/projects/{project_id}/messages:send"
    payload: dict[str, Any] = {"message": message_body}
    if dry_run:
        payload["validate_only"] = True

    response = requests.post(
        url,
        headers={
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json; charset=UTF-8",
        },
        json=payload,
        timeout=20,
    )
    if not response.ok:
        raise RuntimeError(f"FCM HTTP {response.status_code}: {response.text}")
    return response.json()


def build_broadcast_message(
    topic: str,
    title: str,
    body: str,
    action_type: str = "NONE",
    url: str | None = None,
    cta_label: str | None = None,
    direct: bool = False,
    announcement_id: str | None = None,
) -> dict[str, Any]:
    """Constructs an FCM v1 visible + data broadcast message compatible with Hisn."""
    data: dict[str, str] = {
        "action": "BROADCAST_ANNOUNCEMENT",
        "title": title,
        "body": body,
        "action_type": action_type,
        "direct": "true" if direct else "false",
    }
    if url:
        data["url"] = url
    if cta_label:
        data["cta_label"] = cta_label
    if announcement_id:
        data["announcement_id"] = announcement_id

    return {
        "topic": topic,
        "notification": {
            "title": title,
            "body": body,
        },
        "data": data,
        "android": {
            "priority": "HIGH",
            "notification": {
                "channel_id": ANNOUNCEMENTS_CHANNEL_ID,
                "icon": "ic_notification_bell",
            },
        },
    }


def build_ota_check_message(topic: str) -> dict[str, Any]:
    """Constructs a silent high-priority FCM v1 data-only message to trigger OTA update checks."""
    return {
        "topic": topic,
        "data": {
            "action": "OTA_CHECK_UPDATE",
        },
        "android": {
            "priority": "HIGH",
        },
    }


def load_release_metadata(version_json_path: Path) -> tuple[str, str, str]:
    """Extracts (title, body, announcement_id) from version.json for stable release broadcasts."""
    if not version_json_path.is_file():
        raise FileNotFoundError(f"Version metadata file not found: {version_json_path}")

    with version_json_path.open("r", encoding="utf-8-sig") as fh:
        meta = json.load(fh)

    version_code = meta.get("versionCode", "")
    version_name = str(meta.get("versionName", "")).strip() or "New"
    release_notes = str(meta.get("releaseNotes", "")).strip()

    title = f"تحديث جديد لتطبيق حصن (v{version_name})"
    body = release_notes if release_notes else f"الإصدار الجديد v{version_name} متاح الآن مع تحسينات في الأداء والاستقرار."
    announcement_id = f"release_v{version_code}_{version_name}"
    return title, body, announcement_id


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Send FCM v1 broadcast notifications for Hisn.")
    parser.add_argument("--service-account", type=Path, default=DEFAULT_SERVICE_ACCOUNT, help="Path to serviceAccountKey.json")
    parser.add_argument("--topic", default=DEFAULT_TOPIC, help="Target FCM topic (e.g. all_users, lang_ar, lang_en)")
    parser.add_argument("--from-version-json", type=Path, help="Read release title/notes from version.json and use OPEN_OTA action")
    parser.add_argument("--title", help="Notification title (required unless --from-version-json is set)")
    parser.add_argument("--body", help="Notification body (required unless --from-version-json is set)")
    parser.add_argument("--action-type", default="NONE", help="Action type: NONE, OPEN_WAQF_SUPPORT, OPEN_URL, OPEN_OTA")
    parser.add_argument("--url", help="Optional HTTPS URL when action-type is OPEN_URL")
    parser.add_argument("--cta-label", help="Optional custom button label in announcement sheet")
    parser.add_argument("--direct", action="store_true", help="Navigate directly on tap without showing sheet first")
    parser.add_argument("--announcement-id", help="Optional deduplication ID")
    parser.add_argument("--trigger-ota-check", action="store_true", help="Also send silent OTA_CHECK_UPDATE data message")
    parser.add_argument("--dry-run", action="store_true", help="Validate OAuth2 & FCM payload without delivering to devices")
    return parser.parse_args()


def main() -> int:
    args = parse_args()

    if args.from_version_json:
        title, body, announcement_id = load_release_metadata(args.from_version_json)
        action_type = "OPEN_OTA" if args.action_type == "NONE" else args.action_type
        cta_label = args.cta_label or "تحديث التطبيق"
    else:
        if not args.title or not args.body:
            print("Error: --title and --body are required unless --from-version-json is provided.", file=sys.stderr)
            return 2
        title = args.title
        body = args.body
        announcement_id = args.announcement_id
        action_type = args.action_type
        cta_label = args.cta_label

    project_id, bearer_token = load_credentials(args.service_account)

    broadcast_msg = build_broadcast_message(
        topic=args.topic,
        title=title,
        body=body,
        action_type=action_type,
        url=args.url,
        cta_label=cta_label,
        direct=args.direct,
        announcement_id=announcement_id,
    )
    resp = send_fcm_message(project_id, bearer_token, broadcast_msg, dry_run=args.dry_run)
    mode_label = "DRY-RUN" if args.dry_run else "SENT"
    print(f"[{mode_label}] Broadcast notification -> topic={args.topic}, response={json.dumps(resp, ensure_ascii=False)}")

    if args.trigger_ota_check:
        ota_msg = build_ota_check_message(args.topic)
        ota_resp = send_fcm_message(project_id, bearer_token, ota_msg, dry_run=args.dry_run)
        print(f"[{mode_label}] Silent OTA_CHECK_UPDATE -> topic={args.topic}, response={json.dumps(ota_resp, ensure_ascii=False)}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
