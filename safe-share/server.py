import os
import secrets
import sqlite3
from datetime import datetime, timezone
from pathlib import Path

from flask import Flask, jsonify, request, send_from_directory
from werkzeug.utils import secure_filename


BASE_DIR = Path(os.environ.get("SAFE_SHARE_DATA", "./safe-share-data")).resolve()
UPLOAD_DIR = BASE_DIR / "uploads"
DB_PATH = BASE_DIR / "safe-share.db"


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def get_db() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")
    conn.executescript(
        """
        CREATE TABLE IF NOT EXISTS devices (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            api_key TEXT NOT NULL,
            paired_at TEXT NOT NULL,
            last_seen TEXT
        );
        CREATE TABLE IF NOT EXISTS pairing_codes (
            code TEXT PRIMARY KEY,
            expires_at TEXT NOT NULL,
            used INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS locations (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            latitude REAL NOT NULL,
            longitude REAL NOT NULL,
            accuracy REAL,
            timestamp TEXT NOT NULL,
            FOREIGN KEY(device_id) REFERENCES devices(id)
        );
        CREATE TABLE IF NOT EXISTS status (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            battery INTEGER,
            charging INTEGER,
            network TEXT,
            timestamp TEXT NOT NULL,
            FOREIGN KEY(device_id) REFERENCES devices(id)
        );
        CREATE TABLE IF NOT EXISTS notifications (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            package_name TEXT,
            title TEXT,
            text TEXT,
            timestamp TEXT NOT NULL,
            FOREIGN KEY(device_id) REFERENCES devices(id)
        );
        CREATE TABLE IF NOT EXISTS call_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            number TEXT,
            call_type TEXT,
            duration INTEGER,
            timestamp TEXT NOT NULL,
            UNIQUE(device_id, number, call_type, duration, timestamp),
            FOREIGN KEY(device_id) REFERENCES devices(id)
        );
        CREATE TABLE IF NOT EXISTS files (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT NOT NULL,
            original_name TEXT NOT NULL,
            stored_name TEXT NOT NULL,
            size INTEGER,
            timestamp TEXT NOT NULL,
            FOREIGN KEY(device_id) REFERENCES devices(id)
        );
        """
    )
    conn.commit()
    return conn


def create_app() -> Flask:
    BASE_DIR.mkdir(parents=True, exist_ok=True)
    UPLOAD_DIR.mkdir(parents=True, exist_ok=True)

    app = Flask(__name__)
    app.config["MAX_CONTENT_LENGTH"] = 50 * 1024 * 1024

    @app.after_request
    def security_headers(response):
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["X-Frame-Options"] = "DENY"
        response.headers["Referrer-Policy"] = "no-referrer"
        return response

    @app.get("/health")
    def health():
        return jsonify({"status": "ok"})

    @app.post("/api/v1/pair")
    def pair():
        data = request.get_json(silent=True) or {}
        code = str(data.get("code", "")).strip().upper()
        name = str(data.get("name", "Android")).strip()[:80]
        if not code:
            return jsonify({"error": "Pairing code required"}), 400

        conn = get_db()
        row = conn.execute(
            "SELECT expires_at, used FROM pairing_codes WHERE code = ?", (code,)
        ).fetchone()
        if not row or row["used"]:
            conn.close()
            return jsonify({"error": "Invalid or already used pairing code"}), 401
        if row["expires_at"] < utc_now():
            conn.close()
            return jsonify({"error": "Pairing code expired"}), 401

        device_id = secrets.token_hex(16)
        api_key = secrets.token_urlsafe(32)
        conn.execute(
            "UPDATE pairing_codes SET used = 1 WHERE code = ?", (code,)
        )
        conn.execute(
            "INSERT INTO devices(id, name, api_key, paired_at) VALUES (?, ?, ?, ?)",
            (device_id, name, api_key, utc_now()),
        )
        conn.commit()
        conn.close()
        return jsonify({"device_id": device_id, "api_key": api_key})

    def authenticate():
        auth = request.headers.get("Authorization", "")
        if not auth.startswith("Bearer "):
            return None
        key = auth.removeprefix("Bearer ").strip()
        conn = get_db()
        row = conn.execute(
            "SELECT id, name FROM devices WHERE api_key = ?", (key,)
        ).fetchone()
        if row:
            conn.execute(
                "UPDATE devices SET last_seen = ? WHERE id = ?", (utc_now(), row["id"])
            )
            conn.commit()
        conn.close()
        return dict(row) if row else None

    @app.post("/api/v1/location")
    def upload_location():
        device = authenticate()
        if not device:
            return jsonify({"error": "Unauthorized"}), 401
        data = request.get_json(silent=True) or {}
        try:
            latitude = float(data["latitude"])
            longitude = float(data["longitude"])
        except (KeyError, TypeError, ValueError):
            return jsonify({"error": "latitude and longitude required"}), 400
        conn = get_db()
        conn.execute(
            "INSERT INTO locations(device_id, latitude, longitude, accuracy, timestamp) "
            "VALUES (?, ?, ?, ?, ?)",
            (
                device["id"],
                latitude,
                longitude,
                data.get("accuracy"),
                data.get("timestamp") or utc_now(),
            ),
        )
        conn.commit()
        conn.close()
        return jsonify({"status": "ok"})

    @app.post("/api/v1/status")
    def upload_status():
        device = authenticate()
        if not device:
            return jsonify({"error": "Unauthorized"}), 401
        data = request.get_json(silent=True) or {}
        conn = get_db()
        conn.execute(
            "INSERT INTO status(device_id, battery, charging, network, timestamp) "
            "VALUES (?, ?, ?, ?, ?)",
            (
                device["id"],
                data.get("battery"),
                1 if data.get("charging") else 0,
                data.get("network"),
                data.get("timestamp") or utc_now(),
            ),
        )
        conn.commit()
        conn.close()
        return jsonify({"status": "ok"})

    @app.post("/api/v1/notifications")
    def upload_notifications():
        device = authenticate()
        if not device:
            return jsonify({"error": "Unauthorized"}), 401
        data = request.get_json(silent=True) or {}
        rows = data.get("items")
        if not isinstance(rows, list):
            return jsonify({"error": "items must be an array"}), 400
        conn = get_db()
        for item in rows[:100]:
            conn.execute(
                "INSERT INTO notifications(device_id, package_name, title, text, timestamp) "
                "VALUES (?, ?, ?, ?, ?)",
                (
                    device["id"],
                    item.get("package"),
                    item.get("title"),
                    item.get("text"),
                    item.get("timestamp") or utc_now(),
                ),
            )
        conn.commit()
        conn.close()
        return jsonify({"status": "ok"})

    @app.post("/api/v1/calls")
    def upload_calls():
        device = authenticate()
        if not device:
            return jsonify({"error": "Unauthorized"}), 401
        data = request.get_json(silent=True) or {}
        rows = data.get("items")
        if not isinstance(rows, list):
            return jsonify({"error": "items must be an array"}), 400
        conn = get_db()
        for item in rows[:500]:
            conn.execute(
                "INSERT OR IGNORE INTO call_logs(device_id, number, call_type, duration, timestamp) "
                "VALUES (?, ?, ?, ?, ?)",
                (
                    device["id"],
                    item.get("number"),
                    item.get("type"),
                    item.get("duration"),
                    item.get("timestamp") or utc_now(),
                ),
            )
        conn.commit()
        conn.close()
        return jsonify({"status": "ok"})

    @app.post("/api/v1/files")
    def upload_file():
        device = authenticate()
        if not device:
            return jsonify({"error": "Unauthorized"}), 401
        uploaded = request.files.get("file")
        if uploaded is None:
            return jsonify({"error": "file is required"}), 400
        original = secure_filename(uploaded.filename or "file")
        stored = f"{secrets.token_hex(16)}_{original}"
        uploaded.save(UPLOAD_DIR / stored)
        size = (UPLOAD_DIR / stored).stat().st_size
        conn = get_db()
        conn.execute(
            "INSERT INTO files(device_id, original_name, stored_name, size, timestamp) "
            "VALUES (?, ?, ?, ?, ?)",
            (device["id"], original, stored, size, utc_now()),
        )
        conn.commit()
        conn.close()
        return jsonify({"status": "ok", "name": original})

    @app.get("/")
    def dashboard():
        dashboard_password = os.environ.get("SAFE_SHARE_DASHBOARD_PASSWORD")
        if not dashboard_password:
            return "Set SAFE_SHARE_DASHBOARD_PASSWORD before exposing the dashboard", 503
        auth = request.authorization
        if not auth or auth.username != "admin" or auth.password != dashboard_password:
            return "Authentication required", 401, {"WWW-Authenticate": 'Basic realm="Safe Share"'}

        conn = get_db()
        devices = [dict(row) for row in conn.execute(
            "SELECT id, name, paired_at, last_seen FROM devices ORDER BY paired_at DESC"
        ).fetchall()]
        selected_id = request.args.get("device") or (devices[0]["id"] if devices else None)
        location = conn.execute(
            "SELECT * FROM locations WHERE device_id = ? ORDER BY id DESC LIMIT 1",
            (selected_id,),
        ).fetchone() if selected_id else None
        status = conn.execute(
            "SELECT * FROM status WHERE device_id = ? ORDER BY id DESC LIMIT 1",
            (selected_id,),
        ).fetchone() if selected_id else None
        notifications = conn.execute(
            "SELECT * FROM notifications WHERE device_id = ? ORDER BY id DESC LIMIT 50",
            (selected_id,),
        ).fetchall() if selected_id else []
        calls = conn.execute(
            "SELECT * FROM call_logs WHERE device_id = ? ORDER BY id DESC LIMIT 50",
            (selected_id,),
        ).fetchall() if selected_id else []
        files = conn.execute(
            "SELECT * FROM files WHERE device_id = ? ORDER BY id DESC LIMIT 50",
            (selected_id,),
        ).fetchall() if selected_id else []
        conn.close()

        def esc(value):
            import html
            return html.escape("" if value is None else str(value))

        device_options = "".join(
            f'<option value="{esc(d["id"])}" {"selected" if d["id"] == selected_id else ""}>'
            f'{esc(d["name"])}</option>'
            for d in devices
        )
        location_html = (
            f'{esc(location["latitude"])}, {esc(location["longitude"])} '
            f'(accuracy {esc(location["accuracy"])} m)'
            if location else "No location yet"
        )
        status_html = (
            f'{esc(status["battery"])}% · {"charging" if status["charging"] else "not charging"} · '
            f'{esc(status["network"])}'
            if status else "No status yet"
        )
        notification_html = "".join(
            f"<li><strong>{esc(row['title'])}</strong> — {esc(row['text'])}"
            f"<small>{esc(row['package_name'])} · {esc(row['timestamp'])}</small></li>"
            for row in notifications
        ) or "<li>No notifications yet</li>"
        call_html = "".join(
            f"<li>{esc(row['number'])} · {esc(row['call_type'])} · {esc(row['duration'])} s"
            f"<small>{esc(row['timestamp'])}</small></li>"
            for row in calls
        ) or "<li>No call logs yet</li>"
        file_html = "".join(
            f"<li>{esc(row['original_name'])} · {esc(row['size'])} bytes"
            f"<small>{esc(row['timestamp'])}</small></li>"
            for row in files
        ) or "<li>No files yet</li>"

        template = Path(__file__).with_name("templates") / "dashboard.html"
        html_text = template.read_text(encoding="utf-8")
        return (
            html_text.replace("{{DEVICE_OPTIONS}}", device_options)
            .replace("{{LOCATION}}", location_html)
            .replace("{{STATUS}}", status_html)
            .replace("{{NOTIFICATIONS}}", notification_html)
            .replace("{{CALLS}}", call_html)
            .replace("{{FILES}}", file_html)
        )

    return app


def create_pairing_code() -> str:
    BASE_DIR.mkdir(parents=True, exist_ok=True)
    UPLOAD_DIR.mkdir(parents=True, exist_ok=True)
    code = secrets.token_hex(4).upper()
    expires = datetime.now(timezone.utc).replace(microsecond=0)
    expires_at = expires.fromtimestamp(expires.timestamp() + 30 * 60).isoformat()
    conn = get_db()
    conn.execute(
        "INSERT INTO pairing_codes(code, expires_at) VALUES (?, ?)",
        (code, expires_at),
    )
    conn.commit()
    conn.close()
    return code


if __name__ == "__main__":
    import sys

    if len(sys.argv) > 1 and sys.argv[1] == "pair":
        print(create_pairing_code())
    else:
        create_app().run(host="0.0.0.0", port=int(os.environ.get("PORT", "5001")), debug=False)
