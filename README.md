# SageTV Synthetic Test Encoder

A small Java 8+ **network encoder** for testing SageTV recordings without tuner hardware.
FFmpeg generates a test pattern with silent audio; it does not receive or record television.
Each listening port is one independent simulated tuner.

**Warning:** when the encoder becomes available, SageTV will schedule favorites and other
recordings on it. Those files contain synthetic video, not the programs in the guide, and use
disk space. Use it only with a dedicated test SageTV server or a dedicated recording directory.

## How it fits SageTV

SageTV talks to a network encoder with a line protocol over TCP. On `START` it sends the
**absolute path of the file it expects**, in SageTV's own notation (`/var/tv/Show-1234-0.mpg`
on Linux, `D:\Recordings\...` or `\\server\share\...` on Windows). The encoder must be able to
write exactly that file, so SageTV and the encoder need shared storage, and the encoder needs to
see it either under the same path or through a `--map` rule.

Supported commands (protocol version 2): `VERSION`, `NOOP`, `TUNE`, `AUTOTUNE`, `START`,
`GET_FILE_SIZE`, `GET_SIZE`, `STOP`. Buffered live TV, fast switching (`SWITCH`), discovery and
channel scanning are not implemented; SageTV falls back to `STOP`/`START` for back-to-back
recordings. Output is MPEG-2 video + MP2 audio in an MPEG-PS container, or MPEG-TS when the
requested filename ends in `.ts`/`.m2ts`.

In SageTV, set `network_encoder_discovery=false` (edit `Sage.properties` while SageTV is stopped)
and add the encoder manually in Setup → Video Sources as `<host>:<port>`, assign a guide lineup,
and give the tuner's recording directory. Any channel tunes successfully.

## Build

Requires JDK 11–17 to build (Gradle 7.3.3 wrapper), Java 8+ to run, and FFmpeg with `lavfi`,
`mpeg2video` and `mp2` support on PATH (ffprobe too, for the tests).

```sh
./gradlew test jar        # gradlew.bat on Windows; tests write temporary files
```

Produces `build/libs/sagetv-test-encoder.jar`.

## Run

```text
java -jar sagetv-test-encoder.jar [options] <port>[,<port>...] <recording-directory> [ffmpeg-executable]

  --bind <address>        listen address (default 127.0.0.1; use 0.0.0.0 in a container)
  --map <prefix>=<dir>    rewrite SageTV paths starting with <prefix> into local <dir>; repeatable
  --ffmpeg <executable>   FFmpeg executable (default: ffmpeg on PATH)
  --fail-after <seconds>  simulate a tuner failure this long into a recording (default: never)
  --fail-every <n>        only fail every n-th recording per tuner (default 1)
```

Examples:

```sh
# Same machine as SageTV (Windows or Linux), one tuner on port 5000
java -jar sagetv-test-encoder.jar 5000 D:\Recordings

# Two tuners, reachable from other hosts, SageTV on Windows recording to an SMB share
# that this machine sees as /mnt/recordings
java -jar sagetv-test-encoder.jar --bind 0.0.0.0 \
  --map '\\unraid\sagetest\recordings=/mnt/recordings' 9000,9001 /mnt/recordings

# Produce multi-segment recordings: every second recording stops growing after 5 minutes
java -jar sagetv-test-encoder.jar --fail-after 300 --fail-every 2 5000 /var/tv
```

Safety rules: `START` paths must resolve inside the recording directory or a `--map` target;
`..` segments are rejected; an existing non-empty file is never overwritten (SageTV-created empty
files are fine). Mapping prefixes containing a drive letter or backslash match case-insensitively.
Stop with Ctrl+C; any active recording is stopped cleanly.

### Simulated tuner failure

With `--fail-after`, FFmpeg is killed at the given time but the encoder keeps answering
`GET_FILE_SIZE` with the frozen size, exactly like a tuner that lost its signal. SageTV's
halt detection should then restart the recording, which creates a new file segment
(`-1`, `-2`, …) — useful for testing software that has to handle multi-segment recordings.

## Docker

Image: `ghcr.io/jusjoken/sagetv-test-encoder:latest` (built by GitHub Actions from `main`).
Configuration via environment variables (or pass full arguments instead):

| Variable | Default | Meaning |
|---|---|---|
| `PORTS` | `9000` | comma-separated ports, one tuner each (publish each one) |
| `BIND` | `0.0.0.0` | listen address |
| `RECORDING_DIR` | `/var/tv` | permitted root for `START` paths; mount SageTV's recording dir here, **at the same container path SageTV uses** |
| `MAPPINGS` | | semicolon-separated `<prefix>=<dir>` rules (mount each `<dir>`) |
| `FAIL_AFTER` / `FAIL_EVERY` | `0` / `1` | see above |

```sh
docker run -d --name sagetv-test-encoder --user 99:100 \
  -p 9000:9000 -p 9001:9001 -e PORTS=9000,9001 \
  -v /mnt/user/sagetest/recordings:/var/tv \
  ghcr.io/jusjoken/sagetv-test-encoder:latest
```

Run with `--user <PUID>:<PGID>` matching your SageTV container so the recordings have the right
owner. An Unraid Community Applications template is in `unraid/sagetv-test-encoder.xml`
(Docker → Add Container → Template dropdown after copying it to
`/boot/config/plugins/dockerMan/templates-user/`).

Using the Unraid container from a SageTV on **another machine** (e.g. a Windows VM): point that
SageTV's recording directory at a share the container mounts, and add a `MAPPINGS` rule such as
`\\unraid\sagetest\recordings-vm=/var/tv-vm` with `/var/tv-vm` mounted to the same share.

## Limitations

- One recording per tuner (port) at a time.
- No `SWITCH`/`BUFFER`/discovery/scan commands.
- FFmpeg must be installed separately when running the jar directly (the image bundles it).
- The protocol is unauthenticated: only expose it on a trusted network.

## License

Apache License 2.0. FFmpeg is a separate dependency and is not distributed with this project;
consult the license for the FFmpeg build you use.
