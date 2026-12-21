# SageTV Synthetic Test Encoder

A separate, experimental Java 8+ network encoder for testing SageTV recordings
without tuner hardware. FFmpeg generates a test pattern and silent audio; it
does not receive or record television broadcasts.

**Warning:** When the encoder becomes available, SageTV may automatically
schedule favorites and other recordings. Those files will contain synthetic
video, not the programs listed in the guide, and will use disk space.

## Requirements and build

- Java 8 or later at runtime. Build with JDK 11 or 17.
- FFmpeg with `lavfi`, `mpeg2video`, and `mp2` support, available on the machine
  running the encoder. FFmpeg and ffprobe must be on PATH to run the tests.

```sh
./gradlew test jar
```

On Windows, run `gradlew.bat test jar` instead. The Gradle wrapper downloads
Gradle 7.3.3 when needed. Tests create temporary files.

## Running

Run on the same machine as SageTV, with an existing dedicated recording
directory. Configure a SageTV network encoder on `localhost` with the same
port and a guide source. Set the directory to the directory SageTV uses for
the test recording, and supply the FFmpeg executable path if it is not on PATH:

```text
java -jar build/libs/sagetv-test-encoder.jar 5000 <recording-directory> [ffmpeg-executable]
```

The jar is produced at `build/libs/sagetv-test-encoder.jar`. The server binds
only to `127.0.0.1`. It accepts paths within the permitted directory and will
not overwrite an existing nonempty file. SageTV-created empty output files are
allowed. Stop the encoder with Ctrl+C after stopping any test recording.

The encoder has been tested with a synthetic SageTV recording on a Windows 10
VM using Java 8. Confirm SageTV and the encoder can write the same directory
before deployment. Do not run it alongside another encoder using the same port.

## Limitations

- One synthetic recording at a time; it does not simulate multiple tuners.
- Supports SageTV's version 2 `VERSION`, `NOOP`, `TUNE`, `AUTOTUNE`, `START`,
  `GET_FILE_SIZE`, `GET_SIZE`, and `STOP` commands. Buffered live TV, fast
  switching, discovery, and scanning are not implemented.
- Requires a separately installed FFmpeg executable; FFmpeg is not bundled.
- The server uses a local unauthenticated protocol and is intentionally bound
  only to loopback. Run it only on a trusted machine.
- Playback compatibility and automatic startup after a Windows reboot still
  need verification.

## License

Apache License 2.0. FFmpeg is a separate dependency and is not distributed
with this project; consult the license for the FFmpeg build you use.
