# Phase-0 spike result — GO

Date: 2026-12-25

## Setup
- Receiver: Fire TV Stick HD (model AFTSS), Fire OS 7.7.1.8 (Android 9 / API 28), ABI armeabi-v7a only, 1080p TV, 5 GHz Wi-Fi.
- Sender: iPhone 16 family (iPhone17,5), latest iOS.
- Build: debug APK, UxPlay master 026f9ba, internal mdnsd, hls disabled.

## Result
- Discovery: "TV Mirror Receiver" (the spike-time label; now "Laura FireTV AirScreen") shows in Control Center → Screen Mirroring.
- Pairing + FairPlay handshake: OK.
- Video: H.264 decoded by hardware MediaCodec to SurfaceView, steady ~45–60 fps (dips to ~33 fps briefly).
- Stream sizes: portrait 500x1080 (SPS crop of a 1920x1088 buffer), landscape 1920x888. Size changes arrive as new SPS; the
  decoder's output-format crop rect is the reliable displayed size.
- Aspect ratio: first run stretched to full screen; fixed by sizing the SurfaceView from the crop rect (letterbox/pillarbox).
  Owner confirmed correct in both orientations.
- Audio: iOS sends AAC-ELD (`ct=8 spf=480`) as expected. Not rendered in the spike (Task 5).
- Latency: owner reports it is usable; not measured precisely.

## First SPS (head)
`0000000127640020ac1314502002279e59b8086808100000000128ee3cb0...` (High profile 100, level 3.2)

## Notes for later tasks
- Task 6 renderer must aspect-fit from the output-format crop rect, not from `onVideoFormat` alone.
- Device is 32-bit only: arm64 build is still shipped for other Fire TV models.
