# TightLine Cam for Android (APK) 🎣

The native version of TightLine Cam. Compared with the web app, it can:

- **Hear the volume button** on your Bluetooth remote. No extra apps are needed.
- **Record with the screen properly locked/off.** The camera runs in the background with a notification showing.
- Film **landscape or portrait** (auto-detected when you ARM, then locked), with **separate quality** for each: landscape defaults to **4K 30fps**, portrait to **1080p 30fps**.
- Save straight to your **Gallery → Movies/TightLine**, named like `TightLine_Landscape_4K30_2026-12-12_14-05-33.mp4`.
- Watch the **DJI mic**. It shows when the receiver is connected, warns with a buzz if it drops out mid-recording, and the clip carries on with the phone mic.
- **Update itself** from your GitHub repo with an *Update* button.

---

## 1. Get the APK built (one time, about 10 minutes)

GitHub builds the app for you for free. You never need a computer program.

1. On github.com click **New repository**. Name it `tightline-android` and set it to **Public** (the update button needs that). Create it.
2. Click **uploading an existing file** and drag in **everything** from this zip, including the hidden **`.github`** folder. On a computer, drag the folder's contents; on Windows, turn on "show hidden items" if you can't see `.github`. Click **Commit changes**.
3. Open the **Actions** tab. A "Build APK" run starts by itself and takes about 5–8 minutes. A green tick means it's done.
4. Open the repo's **Releases** (right-hand side of the main page) → download **TightLineCam-v2.0.X.apk** on each phone.

> If the Actions run shows a red ❌, open it, tap the failed step, copy the error text and send it to Claude. It's a quick fix.

## 2. Install on each phone

1. Open the downloaded APK. Android asks to allow installs from your browser/Files app: allow it.
2. Tap **Install**. Play Protect may warn about an unknown developer: tap **Install anyway**.
3. Open TightLine Cam and allow **Camera, Microphone and Notifications**.
4. Tap **🔋 Battery setting** in the app and set TightLine Cam to **Unrestricted / Don't optimise**. This stops Android (especially Samsung) from closing it in your pocket.

## 3. Using it

1. Put the phone on the tripod the way it will film (landscape or portrait). Plug in the DJI receiver if you're using it.
2. Tap **🎣 ARM**. The preview appears and the screen locks to that orientation.
3. Then either:
   - **⬛ Black screen**: the screen stays on but black and very dim. This is the most reliable mode. Tap = status, double-tap = record, hold = exit.
   - or set *Standby style → Screen off* and just **press the power button** to lock the phone.
4. **Fish on → press the remote** (beep + buzz). **Landed → press again** (double beep). The clip is in your Gallery.
5. The notification also has **Record/Stop** and **Disarm** buttons.

### Good to know
- While armed, the **phone's own volume buttons also start/stop recording**, as well as the remote's. Disarm to use them for volume again.
- Each phone keeps its own settings, so set one to landscape 4K and the other to portrait 1080p.
- If the remote ever doesn't trigger with the screen fully off on your phone model, use **Black screen** mode. It always works.
- If a phone can't do 4K, the app says so under *Camera* and uses the best it can.
- *Eco* mode keeps the camera asleep until you press (about 1 second delay) for much better battery life.

## 4. Updates

Tap **Check for updates** in the app. It also checks quietly on launch. To publish a new version, upload changed files to the same repo; GitHub builds it automatically and every phone sees "Update available". New versions install over the old one, and your videos and settings are kept.

## Notes
- `app/tightline.jks` is the app's signing key. It has to stay the same for updates to install over the old version, so don't delete it. Because the repo is public, someone could technically sign an app with it, so only ever install TightLine updates from your own repo.
- The web app's "pre-roll" (keeping footage from before the press) isn't in this Android version yet.
