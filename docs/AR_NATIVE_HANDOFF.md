# Glimp Android: Vuforia to ARCore + /match (handoff)

Adapted 12 Dec 2026 from the iOS brief `Glimp-iOS/docs/AR_NATIVE_HANDOFF.md` (branch `ar-native`). Same matcher, same product rules. Platform mapping: ARKit → ARCore Augmented Images, App Attest/DeviceCheck → Play Integrity.

## Why

PTC shuts down Vuforia Cloud Reco on **2 May 2027**. Glimp built its own replacement:
- a private catalog of every AR page;
- a `/match` service that recognizes the page from a camera photo.

The new app uses `/match` for "which page is this?" and Google ARCore Augmented Images for "keep the video locked onto the page". Vuforia Engine is removed. Vide (vide.website) and the iOS 3.0 scanner work the same way.

## Decisions (do not revisit without the founder)

- Branch `ar-native`. Delete all Vuforia code there. `main` stays the live Play Vuforia app (1.1.0 / versionCode 5) until the new version ships.
- ARCore only. No Unity, no second camera (`CameraX` / extra `ArSession`). One `ArSession` owns the camera; `/match` frames come from `Frame.acquireCameraImage()`.
- Native Kotlin. The C++ sample layer (`app/src/main/cpp`, `VuforiaWrapper`) existed only for Vuforia and goes away.
- Remove Cloud Reco keys (`AppController.cpp` / `VuforiaAccessKey` / `VuforiaSecretKey`) and `CloudConfig` public Storage URL construction. Those URLs must not ship.
- Keep Play `applicationId` **`com.shaybi.glimp`**. Firebase Console app **GlimpA / `com.glimp.app` is the wrong app**. App Check is registered on `com.shaybi.glimp` (display name "Glimp Android").
- The server keeps enrolling new orders in Vuforia until May 2027, because users on the live Play build still need it. That's not this app's concern.
- Keep the existing look and feel (splash, overlay flash/shop/record/info, recording, share, local notifications) unless the founder asks otherwise.
- Do not delete the Vuforia SDK off `main`. On `ar-native` it is gone so `rg -i vuforia` only hits this doc.

## The `/match` service (already live)

Base URL: `https://glimp-match-128168616723.europe-west1.run.app`. Put it in one config constant (`MatchConfig`). Region: Belgium. Server time is about 0.3-0.4 s; the round trip from the Middle East / Europe is roughly 0.6-1 s.

### Request

`POST /match`, `multipart/form-data`:
- field `photo`: a JPEG, max 2 MB.
- Send roughly **1000 px on the long edge, quality about 0.8** (about 100-200 KB). The server analyzes at 1000 px; smaller images measurably hurt accuracy.
- The image must be **upright as the user sees it**. Rotate the camera buffer to the display orientation before encoding. EXIF orientation is honored, but explicit pixels are safer.
- Header `X-Firebase-AppCheck: <token>` is sent on every call. If the token cannot be fetched, the request still goes without it. The server enforces the header (`ENFORCE_APP_CHECK=true`).

### Responses

| Status | Body | App action |
|---|---|---|
| 200 | `{"match": {...}}` | Found a page; start tracking and playback |
| 404 | `{"match": null}` | Not a Glimp page or not sure; keep scanning |
| 400 | `bad_image` | Bug in encoding; log it |
| 401 | `app_check` | Silent keep-scanning (10 s backoff, **no toast**). Enforced on the live `/match` service. |
| 413 | `too_large` | Encode smaller |
| 429 | `rate_limited` | Back off, see the scan loop |
| 503 | `warming_up` or `signing_unavailable` | Retry after about 1-2 s. The first request after idle can take a few extra seconds (cold start) |

### 200 body

```json
{
  "match": {
    "glimpTargetId": "store_JtqLf2TXkSrBxFJKJqBC_Ahh7qUmxTYyLh5LlP0dx_becfe1dead27",
    "sessionId": "JtqLf2TXkSrBxFJKJqBC",
    "widthMeters": 0.21,
    "trackingImageUrl": "https://storage.googleapis.com/glimp-ar-catalog/...(signed, 15 min)",
    "videoUrl": "https://storage.googleapis.com/glimp-ar-catalog/...(signed, 15 min)",
    "inliers": 314,
    "corners": [[0.34, 0.20], [0.69, 0.11], [0.65, 0.83], [0.31, 0.77]]
  }
}
```

- `glimpTargetId`: the stable id of the printed page. Use it for caching, analytics and logs. **Never cache video by URL** (URLs expire in 15 minutes).
- `sessionId`: the album or event. Not needed for v1.
- `widthMeters`: the printed width of the page image. Pass it to `AugmentedImageDatabase.addImage(name, bitmap, widthInMeters)`. Getting this right is what makes the video sit exactly on the photo.
- `trackingImageUrl`: the exact image that was printed, already framed and cropped the way it appears in the album. Decode it and add it to the Augmented Image database.
- `videoUrl`: the AR video. It's `ar.mp4`: H.264, short edge at most 720 px, at most 30 fps, AAC audio, `+faststart`. **Rotation is already applied** to the pixels, with no rotation metadata.
- Both URLs expire after 15 minutes. Download right away. Never store them. Don't log full signed URLs.
- `corners`: the page outline in the uploaded photo, normalized 0..1, order top-left, top-right, bottom-right, bottom-left. Optional. Useful for a "found it" animation, or to place the video before ARCore locks on.

Fail closed: **404 = keep scanning, never a best guess.**

## The flow to build

```
camera (ArSession) -> scan loop -> POST /match -> 200
  -> download tracking image (+ start video download / use cache)
  -> AugmentedImageDatabase.addImage(glimpTargetId, bitmap, widthMeters)
  -> session.configure(config with that database)
  -> AugmentedImage TRACKING + FULL_TRACKING
  -> video quad on the image pose, sized to extentX × extentZ (widthMeters drives extentX)
  -> play; cache video under glimpTargetId
```

1. **One ArSession from the start.** `Config` with autofocus, planes/depth/instant placement off, `augmentedImageDatabase` attached. Scan frames come from `Frame.acquireCameraImage()`: YUV_420_888, convert, rotate upright, downscale, then JPEG. Close the `Image` immediately; do not hold the `Frame`.
2. **Scan loop.** About one request in flight at a time:
   - Send the next frame only after the previous response.
   - Wait about 0.4-0.6 s between frames, and skip frames while the phone is moving fast (pose motion check), to save bandwidth and server load.
   - On 404, keep going. On 429 or 503, back off 2 s. On 401, silent 10 s backoff, **no toast**.
   - Stop the loop once a match is being tracked; restart when the user leaves or the page is lost for a few seconds.
   - The server limit is currently 30 requests per minute per IP, burst 10. If the loop needs more, ask the server side to raise it rather than hammering.
3. **Tracking.** Add the matched page as a reference image. ARCore usually detects it quickly because it is already in view. Keep previously matched pages in the database for the session (up to about 25), so returning to an earlier page needs no network call.
4. **Video on the page.** GL camera background + ExoPlayer `GL_TEXTURE_EXTERNAL_OES` quad on the `AugmentedImage` pose. Size the plane to the tracked image extents (`extentX` × `extentZ`), which come from `widthMeters`. Hide the plane until the first decoded frame (spinner on the page until then).
5. **Cache.** Key by `glimpTargetId`. On a match with a cached video, play from disk immediately; the fresh `videoUrl` is only needed when not cached.
6. **Recording / sharing.** Keep the 1.1.0 behavior: record the GL scene without overlay chrome, then preview / save / share.

## Hard pages

- The server scores how trackable each page is (`good` / `fair` / `low`); it's not in the `/match` response yet.
- Pages that are mostly sky, water or plain walls track poorly in ARCore. Example: a sea photo in album #10067.
- If such a page is matched but ARCore doesn't lock on within about 4 s, restart scanning rather than showing nothing. If lock still fails, fall back to playing the video using `corners` or flat on screen.
- If the score would help the app, ask the server side to add `trackabilityLevel` to the response. Do **not** change Glimp-2 unless `/match` is missing a field.

## App Check

The app sends `X-Firebase-AppCheck` on every `/match` call (`AppCheckSetup` + `MatchClient`). Release builds use **Play Integrity**. DEBUG builds use the App Check debug provider.

- **401 is silent.** No alert, toast, or copy. `ScanController` waits 10 s and retries. Release users keep seeing the live camera, same as a miss.
- Live `/match` enforces App Check (`ENFORCE_APP_CHECK=true` on Cloud Run `glimp-match`). Requests without a valid token are refused.
- Firebase project: `glimp-fa17d` (number `128168616723`). Android app: **Glimp Android** / `com.shaybi.glimp` (`1:128168616723:android:3156b8ca5e41e1d39bb0e6`).
- Console work still needed (cannot be done from this repo):
  1. App Check → Apps → `com.shaybi.glimp` → register **Play Integrity**.
  2. Paste the DEBUG log line `Enter this debug secret into the allow list...` under App Check → Manage debug tokens.
  3. Add the Play App signing SHA-256 (and upload-key SHA if using Play App Signing) on the Firebase Android app. Debug SHA-256 is also required for local DEBUG Play Integrity / debug provider.
- To roll back the gate: set `ENFORCE_APP_CHECK=false` on that Cloud Run service.

## Security reminders

- Never embed storage URLs, Vuforia keys or service credentials in the app.
- Don't log full signed URLs. They're short-lived, but still grant access while valid.

## Removing Vuforia (on `ar-native`)

Delete:
- Vuforia Engine (`build/java/VuforiaEngine.jar`, `build/lib`, `build/include`);
- Sample C++ (`app/src/main/cpp`, CMake, `VuforiaWrapper`);
- `VuforiaActivity`, `MainActivity` target picker, `CloudConfig` Storage URL construction and metadata parsing;
- Cloud Reco keys.

Rename leftover "Vuforia" types to neutral names. When done, the project must build with no Vuforia references: `rg -i vuforia` should only find this doc.

The Gradle project lives at the repo root (`:app`). That replaces the old sample path `samples/vuforia-sample-11-4-4/Android`.

## Testing

- Live albums in the catalog (photograph or hold these): #10067 Thailand, #10107 Morocco, #10110 Thailand, #10056 Italy, #10066 Our Relocation (36 pages total).
- Quick server check without the app (will 401 while App Check is enforced):
  ```bash
  curl -F photo=@page.jpg https://glimp-match-128168616723.europe-west1.run.app/match
  ```
- Things to watch: time from pointing to video, wrong page (must never happen), dim light, glare, angles, moving between pages, a page partially out of frame.

## Server-side contact

Server code lives in `~/Glimp-2` (`services/match` for the service, `functions/catalog*.js` for the catalog, `SETUP.md` for operations). Ask the Glimp-2 side for:
- rate-limit changes;
- adding response fields;
- App Check enforcement;
- threshold tuning, if real-world scans miss.

Do **not** change Glimp-2 unless `/match` is missing a field.
