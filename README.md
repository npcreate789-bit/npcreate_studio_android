# NPCreate Studio Receiver — Android app

Android-side companion to the [`npcreate_studio_enterprise_refactor`](https://github.com/npcreate789-bit/npcreate)
PC client. The PC encodes an MP4/MKV with FFmpeg, opens a 1-client TCP
server on port 8888, and uses `adb reverse tcp:8888 tcp:8888` to expose
that port inside the phone. This app connects to `127.0.0.1:8888` on the
phone, decodes the H.264 Annex-B stream with `MediaCodec`, and writes
I420 frames to a private file at:

```
/data/data/com.npcreate.studio.receiver/files/vcam.yuv
```

The Python-side `HealthMonitor` pulls that file via `adb` to verify
end-to-end frame delivery and to detect stalls — **do not change the
filename or layout without updating `services/health_monitor.py`.**

## File-format contract

`vcam.yuv` carries a 16-byte little-endian header followed by raw I420
bytes (Y plane, U plane, V plane — each tightly packed):

| offset | type   | value                                    |
| ------ | ------ | ---------------------------------------- |
| 0      | uint32 | magic = `0x564D4143` (`"VCAM"`)         |
| 4      | uint32 | width                                    |
| 8      | uint32 | height                                   |
| 12     | uint32 | frame counter (increments per `write()`) |
| 16     | bytes  | I420 plane data (`width × height × 3/2`) |

Atomic swap: the writer always renames `vcam.yuv.tmp` → `vcam.yuv`, so a
reader never sees a half-written frame.

## Architecture

```
TcpClient ──bytes──▶ H264Decoder ──I420──▶ YuvFileWriter (file)
                          │                    │
                          └────────────────────▼
                                       PreviewBus (UI tick)
                                            │
                            StreamPipeline watchdog (8 s):
                            if no frame in 8 s AND bytes flowing
                              → H264Decoder.flushAndRestart()
```

The 8-second stall watchdog matches the PC-side
`HealthMonitor.STALL_THRESHOLD_SEC` and recovers from MTK SoCs that
silently stop draining the decoder input port.

## Build

```bash
./gradlew :app:assembleDebug         # APK at app/build/outputs/apk/debug/
./gradlew :app:test                  # JVM unit tests
./gradlew :app:installDebug          # install on connected device
```

## Run end-to-end

1. On the phone: install + open this app, tap **Start**.
2. On the PC: open the Live Streaming page in `npcreate_studio`, pick
   the source video, tap **Start**.
3. The PC's onboarding wizard handles `adb reverse tcp:8888 tcp:8888`
   on your behalf; if you're driving manually, run it yourself.

## Repo layout

Separate repo (not a git submodule). The Python and Kotlin sides share
a wire protocol but no code. Companion projects:

- PC client: `../npcreate_studio_enterprise_refactor/` (Python 3.11+, customtkinter)
- License server: `../npcreate_studio_server/` (FastAPI)
