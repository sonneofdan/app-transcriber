# Transcriber

A small Android app. You paste a public Claude link and it saves the whole page as one text file.

## Install

1. On your phone, open this repo's **Releases** page and download **Transcriber.apk**
   (direct link: `https://github.com/sonneofdan/app-transcriber/releases/latest/download/Transcriber.apk`).
2. Open the downloaded file. If Android asks, allow your browser or file app to "install unknown apps".
   A newer version installs over the old one.
3. Needs Android 10 or newer.

## Use

1. Copy a public Claude link (for example `https://claude.ai/share/...`).
2. Open Transcriber, tap **Paste**, then **Start**.
   You can also use **Share** on a link in Chrome or the Claude app and pick Transcriber, which starts right away.
3. The page opens in the lower part of the screen.
   If a "verify you are human" box appears, tap it, and it carries on.
4. When it finishes, the text is in **Downloads/Transcriber**. Use **Open file** or **Share file(s)** to get at it.

To do several pages in one go, paste one link per line. You get one file per link.

## How it copies

- **Claude chat links:** a share page downloads the whole chat as data before it shows anything. Transcriber keeps a copy of that same download (it makes no extra requests) and writes it out as text. This is quick even for huge chats: a 7,000-message chat takes seconds once downloaded. The status line shows the download in MB.
- **Anything else, or if that doesn't work:** it waits until the page is really showing its content, then scrolls it from top to bottom, collecting the text as it goes.
- It never saves a loading screen. If the page shows an error, needs signing in, or never loads, you get a clear message instead of a file.

## What you get

```
Geopolitical strategic simulation
Source: https://claude.ai/share/...
Copied: 21/11/2026, 17:40:00
Messages: 7421 (2026-10-03 to 2026-11-23)

======== 1. USER · 2026-10-03 17:54 ========

...

======== 2. CLAUDE · 2026-10-03 18:09 ========

[Searched the web: ...]

...
```

- Every message is numbered and labelled, with the date and time it was sent.
- Messages are kept as written (markdown), so headings and **bold** survive.
- Tool use shows as one line, e.g. `[Ran a command: ...]` or `[Searched the web: ...]`.
- Files and images attached to the chat are not part of a shared link. Where they were attached, you see a note such as `[2 attached files, not included in shared links]`.
- **One file per chat**, however long: `Downloads/Transcriber/<chat name>_<date and time>.txt`. A very long chat makes a big file (a 7,400-message chat is about 45 MB), which some phone text viewers open slowly. Behind the scenes the page hands the text to the app in ~2 MB pieces, all added to that one file, so phone memory stays low.

## Build it yourself

GitHub builds the APK automatically on every push (see `.github/workflows/build.yml`).
Locally: install the Android SDK, then run `./gradlew assembleDebug`. The APK lands in `app/build/outputs/apk/debug/`.

- `app/src/main/assets/hook.js` keeps the copy of a share page's chat data (installed for claude.ai only).
- `app/src/main/assets/extract.js` turns that data, or the scrolled page, into text.
- `app/src/main/java/app/transcriber/MainActivity.java` drives the page and saves the files.

`app/debug.keystore` is a throwaway debug signing key, kept in the repo on purpose so every build has the same signature and installs over the previous one. It protects nothing.
