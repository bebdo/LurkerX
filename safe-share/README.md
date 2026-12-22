# Safe Share Android

A consent-based Android app for sharing location, device status, notifications, call
logs, and explicitly selected files with a private server. The app does not hide
itself, and sharing is visible while active.

## Server

```bash
python3 -m pip install Flask
SAFE_SHARE_DASHBOARD_PASSWORD='choose-a-password' python3 safe-share/server.py
python3 safe-share/server.py pair
```

The dashboard requires the password environment variable and is available at
`http://localhost:5001/` for local testing. Put the server behind an HTTPS
reverse proxy before connecting a phone over a network; the Android app refuses
cleartext HTTP connections. The pairing command prints a code valid for 30 minutes.

## Android project

`safe-share/android` is a native Android project. Build it with Android Studio or
a configured Gradle/Android SDK environment.

The app requires explicit user consent, and Android access is limited to:

- foreground location
- battery and network state
- notifications (optional notification listener access)
- call logs (optional `READ_CALL_LOG` permission)
- files selected by the user through the system file picker

Android OS restrictions may prevent some data from being available. The app will
not read call audio, SMS content, contacts, or arbitrary background files.
