# VibeSave Anime — Zero-Backend Android APK

100% on-device video & MP3 downloader with **embedded `yt-dlp` + Python + `FFmpeg`** (`io.github.junkfood02.youtubedl-android:0.18.1`), smooth anime wallpaper theme, floating sakura petals, and **Google AdMob Banner + Interstitial** ads.

## Features
- **Zero Backend Required:** Runs Python + `yt-dlp` + `FFmpeg` locally inside the Android APK.
- **Anime Theme:** Custom Makoto Shinkai twilight Tokyo rooftop wallpaper + frosted glass UI + drifting sakura petals + brightness control.
- **In-App `yt-dlp` Updater:** One-tap update inside **Engine** tab — no reinstall needed.
- **Share → VibeSave:** Share links directly from YouTube, TikTok, Instagram Reels, Facebook, or X.
- **Saves to Gallery:** Direct `MediaStore.Downloads` save into `Downloads/VibeSave`.
- **Google AdMob Ready:** Pre-configured with official Google **Test IDs**.

## How to Add Your Real AdMob IDs Later
Edit **ONLY one file**:
[`app/src/main/res/values/admob_ids.xml`](app/src/main/res/values/admob_ids.xml)

Replace these 3 strings with your real AdMob IDs:
- `admob_app_id` (contains `~`)
- `admob_banner_id` (contains `/`)
- `admob_interstitial_id` (contains `/`)

Then rebuild:
```bash
cd android
gradle assembleRelease
```
Or push to GitHub `main` — the **Build VibeSave Anime APK** Action will automatically build & attach the fresh APKs!
