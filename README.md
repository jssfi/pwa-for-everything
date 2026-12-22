<img src="assets/icon.svg" width="64" height="64" alt="">

# PWA for Everything

An Android app that turns any website into a fullscreen app.

Some sites can't be installed as a real PWA. Others show Chrome's URL bar as soon as they redirect to another domain, for example a login page. This app opens each site in its own fullscreen WebView instead, with no browser UI.

## Two ways to open a site

Long-press a site in the app:

- **Add shortcut to home screen** works on every launcher and needs no install. Android badges these shortcuts with the PWA for Everything icon, and the taskbar shows PWA for Everything.
- **Install as app** builds a separate small app for that site on the device and installs it. It gets its own icon with no badge, its own splash screen, recents entry and taskbar icon, and its own cookies and storage. Android asks you to confirm each install, and you need to allow "Install unknown apps" once. The same menu offers **Update** and **Uninstall** afterwards.

The per-site apps are generated from a template APK (the `site` module) embedded in the main app. On the device, the main app patches the template's package name, label, icon and site settings, then signs it with a key kept in the Android Keystore. Updates must use the same key, so uninstalling PWA for Everything means installed site apps can no longer be updated, only reinstalled.

## Features

- Each site gets its own entry in the app switcher. The status bar and navigation bar can be hidden per site.
- Logins and redirects to other domains stay inside the app. OAuth popups, such as "Sign in with Google", open in an overlay.
- File uploads and downloads both work, including `blob:` downloads such as Excalidraw's "Save to file".
- Passkeys work on sites that list this app (see below).
- Camera, microphone and location permissions are passed through to the site.
- Site icons are fetched from the site automatically.
- To add a site, use **Share → Add as app** in your browser, or tap **+** in the app.
- On a site's first page, press Back to open a menu with Reload, Start page, Settings and Exit.
- Sites can send notifications, even while the app is closed, through a notification feed (see below). Each site has a toggle for this in its settings.

## Site notification feeds

WebView has no Web Push, so a site can declare a JSON feed that the app polls in the background instead. This works for home screen shortcuts and for installed site apps.

Put a link tag in the page. It can also be added later by JavaScript:

```html
<link rel="pwa-notification-feed" href="https://example.com/api/notifications?token=SECRET">
```

The URL must be on the site's own host or one of its subdomains. It may hold a per-user secret, which the app does not log. When the app first finds a feed, it asks for the notification permission once (on Android 13+), then polls the feed every 15 minutes while the device is online. If the link later disappears, for example on a logged-out page, the app keeps using the feed it already has. A different URL replaces it.

Each poll is a `GET` with `Accept: application/json` and the site's WebView cookies. After the first poll, the app also sends `since=<cursor>`, added to the existing query string. The response looks like this:

```json
{
  "cursor": "opaque string, sent back as ?since= next time",
  "notifications": [
    { "id": "unique id", "title": "...", "body": "...", "url": "https://example.com/page", "tag": "optional" }
  ]
}
```

The `cursor` is optional. The first poll of a feed posts nothing: it only records the ids that already exist, so a backlog never floods the device. Notifications are deduplicated by `id`, and a notification with the same `tag` as an earlier one replaces it. Tapping a notification opens `url` in the site's fullscreen app. Responses over 1 MB are ignored. If the feed returns HTTP 401, 403, 404 or 410, polling stops until the page shows the feed link again (for example after logging back in) or shows a different URL. On other errors the app tries again at the next poll.

## Passkeys

A site can use passkeys (WebAuthn) in this app only if it lists the app in `https://<domain>/.well-known/assetlinks.json`. The domain is the passkey's RP ID.

Long-press a site and choose **Passkeys** to see what to publish and whether the site already lists it. **Copy JSON** copies a complete `assetlinks.json`; if the site already has one, merge the entries into it. **Copy app line** copies the same values as `package=SHA-256,package=SHA-256`, for servers that take them as a setting.

There are two entries per site:

- Home screen shortcuts run in `fi.jss.pwa`, which has the same fingerprint on every device that uses the same release.
- A site installed as its own app has its own package name, and is signed with a key created on that device. Each device needs its own entry.

What the site's server must do:

- Serve the file with HTTP 200, `Content-Type: application/json` and no redirect. Google caches it, so changes can take a while to apply.
- Accept `android:apk-key-hash:<fingerprint as unpadded base64url>` as the `origin` in `clientDataJSON`. WebView does not send the site's `https://` origin here.

Limits:

- Passkeys need a recent Android System WebView, and Google Play services on Android 13 and older. Otherwise the page gets a normal WebAuthn error.
- Passkey suggestions in a form's autofill (conditional mediation) don't work in WebView, so the site needs a sign-in button.
- Site apps installed with version 1.4 or older need **Update installed app** first.
- Reinstalling PWA for Everything creates a new key. Site apps you then reinstall get a new fingerprint, which the site must list again. Deleting a site and adding it again also changes its package name.

## Project layout

- `core`: the fullscreen web app shell, shared by both apps.
- `app`: the main app, which holds the site list, shortcuts and per-site app generator.
- `site`: the per-site app template.

## Build

You need JDK 17+ and the Android SDK (API 36).

```sh
./gradlew :app:assembleDebug
```

For a signed release build, create a `keystore.properties` file in the repo root:

```properties
storeFile=/path/to/key.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then build it:

```sh
./gradlew :app:assembleRelease
```

Requires Android 10 or newer.
