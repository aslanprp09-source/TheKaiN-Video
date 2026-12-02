# Controlled MDN progressive source in the internal APK

The authorized fixture is one public MDN Learning Area page and one file on
the same HTTPS origin. [HTML page](https://mdn.github.io/learning-area/html/multimedia-and-embedding/video-and-audio-content/multiple-video-formats.html) · [MP4](https://mdn.github.io/learning-area/html/multimedia-and-embedding/video-and-audio-content/rabbit320.mp4)

## Fixture provenance

Host HTTP/1.1 requests with `Accept-Encoding: identity` received status 200,
one `Content-Length` per response, and no redirect. The 543-byte HTML has
SHA-256 `c8e5e9e0b238ea864398da91c9c272c69e0177853a4eb8b9aabe90ed9d496cd7`
and matches the upstream HTML at `3ecaba0915c55c67bf7328fad48aaf8f64c74b16`.
The HTML contains a literal `<video>` with relative MP4 and WebM sources.
[Upstream HTML](https://github.com/mdn/learning-area/blob/3ecaba0915c55c67bf7328fad48aaf8f64c74b16/html/multimedia-and-embedding/video-and-audio-content/multiple-video-formats.html)

The MP4 response declared `video/mp4` and `Content-Length: 834563`. Its SHA-256
is `d0502ba7824940e90424847cd6094c858bab778703e382a0fbb71db533e4ad30`.
Its Git blob matches the file added in upstream `7d049d2cc310b81ec812630a02a20a0a020c0a53`.
FFprobe found H.264 video at 320 × 240 and 30 fps, AAC audio, and a duration
of 7.8 s. Pages reported `Last-Modified: Tue, 20 Oct 2026 11:05:00 GMT` for
both responses. The upstream repository publishes a CC0 license. Separate
attribution for the clip remains unknown. [Upstream MP4](https://github.com/mdn/learning-area/blob/7d049d2cc310b81ec812630a02a20a0a020c0a53/html/multimedia-and-embedding/video-and-audio-content/rabbit320.mp4) · [Repository license](https://github.com/mdn/learning-area/blob/21973263ba859ff3477919087b488157f9d618a6/LICENSE)

The existing pinned yt-dlp 2026.10.26 pipeline read the captured HTML through
its offline transport harness and returned one same-origin MP4. Its format
size, dimensions, frame rate and codecs were unknown, so the UI keeps those
fields unknown. The FFprobe values establish the downloaded file's expected
properties for verification and testing.

## Runtime contract

The internal app sends the exact page URL through the isolated analyzer and
the existing HTTPS broker. The extractor returns `download_enabled=false`.
The app issues a separate grant for the exact `rabbit320.mp4` URL after analysis
and verified retirement. The transfer path checks the persisted URL, backend
and MIME before broker admission. The broker applies its existing public DNS,
socket pinning, TLS, framing, redirect, and operation limits.

The downloader verifies 834,563 bytes and the pinned MP4 SHA-256 in staging
before publication. The same check applies on restart and recovery paths that
can finalize publication, including MediaStore. A changed file fails
verification before the job can complete. Pages can change its contents or
HTTP behavior, so record upstream drift separately from app behavior. The
standard routes retain their existing behavior, and D2 keeps its two exact
owned variants. [Analyzer](MAIN_ANALYZER.md) · [Transfer](PROGRESSIVE_TRANSFER.md) · [D2](FORMAT_SELECTION.md)

## Reproduction and acceptance

1. On a disposable emulator, use `main-internal.apk` from the same exact-commit
   native source-build run. On Home, paste the exact page URL and select
   Analyze. [MDN page](https://mdn.github.io/learning-area/html/multimedia-and-embedding/video-and-audio-content/multiple-video-formats.html)
2. Select the available MP4 and download it. Verify the published file's
   length, SHA-256 and playable video and audio. Recreate the Activity and
   reopen the result from Downloads.
3. Run the native matrix on API 26, 29, 35 and 36, including the API 36 guest
   with measured 16 KiB pages. The two added Android cases cover the public
   fixture path and exact-grant refusals. Keep all 99 existing native cases
   for 101 per API, plus the separate standard app test gates.

Evidence so far covers host network framing, upstream bytes and offline
extractor output. Android CI must record the exact app build, actual page
size, transfer and media verification, playback, history, and scope refusals
before this path is accepted. Physical-device and release validation remain
separate.
