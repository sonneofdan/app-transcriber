# Transcriber

A small Android app. You paste a public Claude link, it scrolls through the whole page from top to bottom and saves everything on it as a `.txt` file.

## Install

1. On your phone, open this repo's **Releases** page and download **Transcriber.apk**
   (direct link: `https://github.com/sonneofdan/app-transcriber/releases/latest/download/Transcriber.apk`).
2. Open the downloaded file. If Android asks, allow your browser or file app to "install unknown apps".
3. Needs Android 10 or newer.

## Use

1. Copy a public Claude link (for example `https://claude.ai/share/...`).
2. Open Transcriber, tap **Paste**, then **Start**.
   You can also use **Share** on a link in Chrome or the Claude app and pick Transcriber, which starts right away.
3. The page appears in the lower half of the screen and scrolls itself to the bottom.
   If a "verify you are human" box appears, tap it, and it carries on.
4. When it finishes, the file is in **Downloads/Transcriber**. Use **Open file** or **Share file(s)** to get at it.

To do several pages in one go, paste one link per line. You get one text file per link.

## What the text file looks like

On a Claude chat page every message is kept in order and labelled:

```
Boats and rivers chat
Source: https://claude.ai/share/...
Copied: 21/11/2026, 12:30:00
Messages: 120

======== 1. USER ========

...

======== 2. CLAUDE ========

...
```

On any other page it saves the page's visible text as it appears.

## Notes

- It copies what the page shows. Collapsed "Show more" messages are opened first. Files attached to a chat are not part of a shared link, so they are not copied.
- Pages that only keep the on-screen part loaded are still copied in full: the text is collected screen by screen as it scrolls.
- If the page changes layout and messages stop being labelled, it falls back to copying the page text line by line. The selectors live at the top of `app/src/main/assets/extract.js`.

## Build it yourself

GitHub builds the APK automatically on every push (see `.github/workflows/build.yml`).
Locally: install the Android SDK, then run `./gradlew assembleDebug`. The APK lands in `app/build/outputs/apk/debug/`.

`app/debug.keystore` is a throwaway debug signing key, kept in the repo on purpose so every build has the same signature and installs over the previous one. It protects nothing.
