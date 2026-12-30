# Asset Optimization

Both MediaPipe task models are currently bundled in `app/src/main/assets/` for offline-first reliability:
- `hand_landmarker.task` (~7.5 MB) — used whenever hand tracking is enabled.
- `face_landmarker.task` (~3.6 MB) — initialized only when Eye Tracking ("Eye is Mouse") is enabled.

`FaceTracker.validateModelFile()` checks model availability and safely no-ops initialization if missing.

## Planned (Not Yet Implemented)
Play Asset Delivery (install-time vs on-demand download of `face_landmarker.task` into `filesDir`) is a future roadmap item requiring an `asset_pack` module. No network download is performed in the current app.
