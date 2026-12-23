<p align="center">
  <img src="docs/banner.png" alt="StremFlix" width="640">
</p>

<p align="center">
  A fast, remote-friendly home for your Stremio addons on Fire TV.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Fire_TV-Stick_4K_Max-7c3aed?style=flat-square" alt="Made for the Fire TV Stick 4K Max">
  <img src="https://img.shields.io/badge/Kotlin-2.0-e11d48?style=flat-square" alt="Kotlin 2.0">
  <img src="https://img.shields.io/badge/Media3-ExoPlayer-2563eb?style=flat-square" alt="Media3 ExoPlayer">
</p>

![Home screen](docs/home.jpg)

| Title page | Random picker |
|---|---|
| ![Title page with play, episodes and ratings](docs/title.jpg) | ![Play Something, with moods and filters on the left and a pick on the right](docs/picker.jpg) |
| **Browsing** | **Profiles** |
| ![Rows of shows and movies](docs/rows.jpg) | ![Profile chooser](docs/profiles.jpg) |

## What it does

**Starts videos quickly**
- Resting on a Continue Watching card looks up its stream before you press Play.
- If your debrid service already has the file, opening its title page fetches the link and the first seconds of video too. It never starts a download by itself.
- Resuming starts at the nearest point just before where you stopped, up to 12 seconds earlier, so the picture appears sooner.
- The title's artwork stays on screen until the video is ready.
- A stream that fails or isn't ready is skipped, and the next one plays.

**Plays what the Fire Stick can handle**
- Hardware playback of 4K, HDR and Dolby formats through Media3 ExoPlayer.
- Next episode autoplay, audio and subtitle choices.
- Night mode for clearer dialogue, or open the video in VLC or Nova instead.

**Fits the household**
- Profiles with their own history, list, quality settings and optional PIN.
- Continue Watching and My List follow you between devices signed in to the same Stremio account (not kids profiles). On a Mac, IINA starts where the TV stopped, and reports back where you closed it.
- A kids profile that filters mature genres.
- Home rows you can reorder, pin, rename or hide.
- "Play Something" for when nobody can decide.

## Build it

You need JDK 17 or newer and the Android SDK (platform 35).

1. Add your own [TMDB key](https://www.themoviedb.org/settings/api). It powers recommendations and the random picker.

   ```bash
   cp firestick-app/app/src/main/assets/www/keys.example.js firestick-app/app/src/main/assets/www/keys.js
   ```

   Then put the key in `keys.js`. Git ignores that file. You can also add the key later inside the app.

2. Build the app.

   ```bash
   cd firestick-app && ./gradlew assembleRelease
   ```

3. On the Fire Stick, turn on **ADB debugging** in the developer options, then install it using the Fire Stick's address.

   ```bash
   adb connect <fire-stick-ip>:5555
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```

Release builds are signed with your computer's debug key. That is fine for your own devices, but not for a store.

### iPhone, iPad and Mac

The same page runs in a small Apple app that opens videos in Outplayer, Infuse, VLC or IINA, or in its own basic player. You need Xcode.

1. Copy your `keys.js` next to the page in `apple-app/StremFlix/Resources/www/`. Git ignores it there too.
2. Open `apple-app/StremFlix.xcodeproj`, choose your own team under **Signing & Capabilities**, and run it.

`index.html` is kept in both apps, so copy it across when you change it.

Don't share a built app: your TMDB key is inside it.

## First run

Choose **Sync Stremio** on the profile screen to bring in the addons from your Stremio account, or install one by its manifest address. Without a stream addon you can browse, but not play.

## How it fits together

| Part | Job |
|---|---|
| [`index.html`](firestick-app/app/src/main/assets/www/index.html) | Everything you browse: rows, search, title pages, profiles, addon lookups |
| [`MainActivity.kt`](firestick-app/app/src/main/java/com/stremflix/firestick/MainActivity.kt) | Shows that page in a WebView and connects it to the network and the player |
| [`PlayerActivity.kt`](firestick-app/app/src/main/java/com/stremflix/firestick/PlayerActivity.kt) | The video player and its controls |
| [`StreamLinks.kt`](firestick-app/app/src/main/java/com/stremflix/firestick/StreamLinks.kt) | Fetches video links ahead of time |
| [`apple-app`](apple-app/StremFlix) | The iPhone, iPad and Mac app around the same page |

## Good to know

StremFlix is a personal project. It is not affiliated with Netflix, Stremio, Amazon or TMDB. It hosts no video and comes with no stream addons; what you can play depends on the addons you add. Use it only for content you have the right to watch.

This product uses the TMDB API but is not endorsed or certified by TMDB. Artwork in the screenshots belongs to its owners.
