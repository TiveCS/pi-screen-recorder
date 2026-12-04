# Pi Recorder

A tiny Android screen recorder made for recording games: **screen + game/app sound only (no microphone)**, with
small output files.

- ~70 KB APK, no third-party libraries — only Android's own hardware encoders.
- **H.265 / HEVC** by default: about half the file size of H.264 at the same quality.
- Adjustable resolution, frame rate and bitrate, with a live "MB per minute" estimate.
- Portrait and landscape (auto-detected when recording starts, or forced).
- Records internal audio (Android `AudioPlaybackCapture`), never the microphone.
- **Game only** recording (Android 14+): only the chosen app is recorded, so the notification shade / Control Center
  you pull down to stop never shows up in the video. Entire-screen recording is still available.
- Quick Settings tile to start/stop while in-game.
- Saves to `Movies/PiRecorder`.

Requires Android 10 or newer (internal-audio capture needs it).

## Recommended settings (POCO X6 Pro, 60 fps game)

| Goal | Resolution | FPS | Codec | Bitrate | Approx. size |
|---|---|---|---|---|---|
| Small, good quality (default) | 1080p | 60 | HEVC | 8 Mbps | ~60 MB/min |
| Smaller | 1080p | 60 | HEVC | 6 Mbps | ~45 MB/min |
| Smallest, still watchable | 720p | 60 | HEVC | 4 Mbps | ~30 MB/min |
| Best quality | Native | 60 | HEVC | 16 Mbps | ~120 MB/min |

Sizes are upper bounds; variable bitrate makes calm scenes smaller. The screen is 1220 × 2712, so "1080p" records at
1080 × 2400 (or 2400 × 1080 in landscape).

Frame rate: match the game (60 fps game → record 60 fps). Recording above the game's frame rate only makes files
bigger. If the screen runs at 90/120 Hz while recording at 60 fps, motion can look slightly uneven; setting the screen
to 60 Hz while recording avoids that.

## Using it

1. Install the APK, open **Pi Recorder**, pick your settings.
2. Tap **Add Quick Settings tile** (or add "Pi Record" by editing the Quick Settings panel).
3. Open the game, pull down Control Center, tap **Pi Record**.
4. In the system dialog choose **A single app**, pick the game, and start.
5. Stop with the tile again or the **Stop** button in the notification.

With **What to record: Game only** (the default), only the game's window and sound are recorded, so pulling down
Control Center or the notifications to stop is not in the video. If you switch away from the game, that part of the
video is black. Whether the dialog offers "A single app" depends on the phone's Android/HyperOS version; without it,
the whole screen is recorded.

When recording the **Entire screen**, the panel you pull down to stop is recorded. The optional **Cut the end of the
video** setting (off by default) removes the last 1–5 seconds to hide it, but it also removes any gameplay in those
seconds and only works if you stop within that time.

The recording's size and orientation are fixed when it starts. Starting from the tile while the game is open makes
**Auto** pick the right orientation. If you start from the app's button, choose **Landscape** for landscape games.

The app asks for the "record audio" permission because Android requires it for capturing *app* sound; the microphone
is never used. Some games block sound capture; their recordings will be silent.

## Lag and heat

Recording makes Android draw every screen refresh a second time (into the recording), at the recording resolution,
plus hardware video encoding. When the phone gets hot it slows itself down (thermal throttling) and the game can lag.
What helps most:

- Set the screen to **60 Hz** while recording a 60 fps game (fewer extra redraws, nothing lost).
- Don't charge while playing; keep the phone cool.
- Lower resolution means less work (1080 × 2400 is ~78% of the pixels of native 1220 × 2712).
- **Power saving encoder (experimental)**: stops asking the video encoder for realtime priority so it may run at lower
  clocks. If it can't keep up, the video skips frames (the game is not slowed). Compare on your phone with it on/off.

## Building

Needs JDK 17+ and the Android SDK (platform 35).

```bash
./gradlew assembleRelease
```

The APK is at `app/build/outputs/apk/release/app-release.apk`. GitHub Actions builds it on every push
(Actions tab → latest run → `pi-recorder-apk` artifact).

### Signing

Without a key configured, release builds are signed with the debug key, so they install fine but a build from another
machine has a different signature (you would need to uninstall before updating). To sign with your own stable key, set
`PI_KEYSTORE_FILE`, `PI_KEYSTORE_PASSWORD`, `PI_KEY_ALIAS` and `PI_KEY_PASSWORD` (environment variables locally, or the
repository secrets listed in `.github/workflows/build.yml` for CI).

## How it works

`MediaProjection` mirrors the screen into a `VirtualDisplay` whose surface feeds a hardware `MediaCodec` video encoder
(VBR, frames above the chosen FPS are dropped). Game audio comes from `AudioRecord` with an
`AudioPlaybackCaptureConfiguration` (media, game and unknown usages), encoded to AAC. Both go into one MP4 through
`MediaMuxer`, written straight into MediaStore.

| File | Role |
|---|---|
| `MainActivity.kt` | Settings screen |
| `ProjectionRequestActivity.kt` | Invisible; asks permissions and the system capture consent |
| `RecorderService.kt` | Foreground service, notification, saving to MediaStore |
| `ScreenRecorder.kt` | Video + audio capture and encoding |
| `MuxerSink.kt` | Thread-safe MP4 writer |
| `RecordTileService.kt` | Quick Settings tile |
