import static org.testng.Assert.*;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.testng.annotations.Test;

public class TestEncodingServerTest {
  private String command(int port, String... commands) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port);
         BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
         BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.ISO_8859_1))) {
      socket.setSoTimeout(10000);
      String response = null;
      for (String command : commands) {
        out.write(command + "\r\n");
        out.flush();
        response = in.readLine();
      }
      return response;
    }
  }

  @Test
  public void recordsSyntheticVideoAndRejectsUnsafeRequests() throws Exception {
    Path dir = Files.createTempDirectory("sage-test-encoder-");
    Path output = dir.resolve("Sage recording.mpg");
    Path existing = dir.resolve("existing.mpg");
    Path outside = Files.createTempFile("sage-outside-", ".mpg");
    Files.write(existing, new byte[] {1, 2, 3});
    Files.createFile(output);
    try (TestEncodingServer server = new TestEncodingServer(0, dir, "ffmpeg")) {
      Thread listener = new Thread(() -> {
        try {
          server.serve();
        } catch (IOException e) {
          throw new RuntimeException(e);
        }
      });
      listener.setDaemon(true);
      listener.start();
      int port = server.port();
      assertEquals(command(port, "VERSION"), "2.0");
      assertEquals(command(port, "VERSION", "NOOP", "NOOP"), "OK");
      assertTrue(command(port, "VERSION", "START device|1|0|" + existing + "|Great").startsWith("ERROR "));
      assertEquals(Files.size(existing), 3L);
      assertTrue(command(port, "VERSION", "START device|1|0|" + outside + "|Great").startsWith("ERROR "));
      assertEquals(command(port, "VERSION", "START device|1|0|" + output + "|Great"), "OK");
      assertTrue(command(port, "VERSION", "START device|1|0|" + output + "|Great").startsWith("ERROR "));
      long size = 0;
      for (int i = 0; i < 30 && size == 0; i++) {
        Thread.sleep(200);
        size = Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + output));
      }
      assertTrue(size > 0, "Synthetic recording did not grow");
      Thread.sleep(2000);
      assertTrue(Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + output)) > size,
          "Synthetic recording stopped growing");
      for (int i = 0; i < 100 && size <= 500000; i++) {
        Thread.sleep(200);
        size = Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + output));
      }
      assertTrue(size > 500000, "Recording did not exceed SageTV's default minimum TV file size");
      assertEquals(command(port, "VERSION", "STOP"), "OK");
      assertTrue(Files.size(output) > 0);
      Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries",
          "stream=codec_name", "-of", "csv=p=0", output.toString()).redirectErrorStream(true).start();
      assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
      String codecs;
      try (BufferedReader in = new BufferedReader(new InputStreamReader(probe.getInputStream(), StandardCharsets.UTF_8))) {
        codecs = in.lines().reduce("", (a, b) -> a + " " + b);
      }
      assertEquals(probe.exitValue(), 0, codecs);
      assertTrue(codecs.contains("mpeg2video"), codecs);
      assertTrue(codecs.contains("mp2"), codecs);
      assertEquals(command(port, "VERSION", "STOP"), "OK");
      assertTrue(command(port, "VERSION", "START device|1|0|" + output + "|Great").startsWith("ERROR "));
      assertTrue(command(port, "VERSION", "BUFFER unsupported").startsWith("ERROR "));
    } finally {
      Files.deleteIfExists(output);
      Files.deleteIfExists(existing);
      Files.deleteIfExists(outside);
      Files.deleteIfExists(dir);
    }
  }

  @Test
  public void reportsMissingFfmpeg() throws Exception {
    Path dir = Files.createTempDirectory("sage-test-encoder-no-ffmpeg-");
    try (TestEncodingServer server = new TestEncodingServer(0, dir, dir.resolve("missing-ffmpeg").toString())) {
      Thread listener = new Thread(() -> {
        try {
          server.serve();
        } catch (IOException e) {
          throw new RuntimeException(e);
        }
      });
      listener.setDaemon(true);
      listener.start();
      Path output = dir.resolve("recording.mpg");
      assertTrue(command(server.port(), "VERSION", "START device|1|0|" + output + "|Great").startsWith("ERROR "));
      assertFalse(Files.exists(output));
      assertEquals(command(server.port(), "VERSION", "STOP"), "OK");
    } finally {
      Files.deleteIfExists(dir);
    }
  }

  private static Thread listen(TestEncodingServer server) {
    Thread listener = new Thread(() -> {
      try {
        server.serve();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    });
    listener.setDaemon(true);
    listener.start();
    return listener;
  }

  private static String probeFormat(Path file) throws Exception {
    Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "format=format_name",
        "-of", "csv=p=0", file.toString()).redirectErrorStream(true).start();
    assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
    try (BufferedReader in = new BufferedReader(new InputStreamReader(probe.getInputStream(), StandardCharsets.UTF_8))) {
      return in.lines().reduce("", (a, b) -> a + b).trim();
    }
  }

  private long waitForGrowth(int port, String requestedPath, long above) throws Exception {
    long size = 0;
    for (int i = 0; i < 50 && size <= above; i++) {
      Thread.sleep(200);
      size = Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + requestedPath));
    }
    assertTrue(size > above, "Synthetic recording did not grow past " + above);
    return size;
  }

  @Test
  public void mapsWindowsPathsAndWritesTransportStreams() throws Exception {
    Path dir = Files.createTempDirectory("sage-test-encoder-map-");
    Path mapped = Files.createDirectories(dir.resolve("vm"));
    Path output = mapped.resolve("Show-1234-0.ts");
    String prefix = "\\\\unraid\\sagetest\\recordings-vm";
    TestEncodingServer.PathMapping mapping = new TestEncodingServer.PathMapping(prefix, mapped);
    assertEquals(mapping.apply("\\\\UNRAID\\sagetest\\recordings-vm\\Show-1234-0.ts"), output);
    assertNull(mapping.apply(prefix + "\\..\\escape.ts"));
    assertNull(mapping.apply("D:\\other\\Show.ts"));
    try (TestEncodingServer server = new TestEncodingServer("127.0.0.1", 0, dir,
        Collections.singletonList(mapping), "ffmpeg", 0, 1)) {
      listen(server);
      int port = server.port();
      String requested = prefix + "\\Show-1234-0.ts";
      assertTrue(command(port, "VERSION", "START device|1|0|D:\\Recordings\\x.ts|Great").startsWith("ERROR "));
      assertEquals(command(port, "VERSION", "START device|1|0|" + requested + "|Great"), "OK");
      long size = waitForGrowth(port, requested, 0);
      assertEquals(command(port, "VERSION", "GET_FILE_SIZE " + output), Long.toString(Files.size(output)));
      assertTrue(size > 0);
      assertEquals(command(port, "VERSION", "STOP"), "OK");
      assertEquals(probeFormat(output), "mpegts");
    } finally {
      Files.deleteIfExists(output);
      Files.deleteIfExists(mapped);
      Files.deleteIfExists(dir);
    }
  }

  @Test
  public void simulatesTunerFailure() throws Exception {
    Path dir = Files.createTempDirectory("sage-test-encoder-fail-");
    Path first = dir.resolve("first.mpg");
    Path second = dir.resolve("second.mpg");
    try (TestEncodingServer server = new TestEncodingServer("127.0.0.1", 0, dir,
        Collections.<TestEncodingServer.PathMapping>emptyList(), "ffmpeg", 2, 2)) {
      listen(server);
      int port = server.port();
      // First recording is not affected (--fail-every 2).
      assertEquals(command(port, "VERSION", "START device|1|0|" + first + "|Great"), "OK");
      waitForGrowth(port, first.toString(), 0);
      Thread.sleep(2500);
      long before = Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + first));
      Thread.sleep(1000);
      assertTrue(Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + first)) > before, "first recording should keep growing");
      assertEquals(command(port, "VERSION", "STOP"), "OK");
      // Second recording fails after 2 seconds: size freezes but the encoder keeps answering.
      assertEquals(command(port, "VERSION", "START device|1|0|" + second + "|Great"), "OK");
      waitForGrowth(port, second.toString(), 0);
      Thread.sleep(3000);
      long frozen = Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + second));
      Thread.sleep(1500);
      assertEquals(Long.parseLong(command(port, "VERSION", "GET_FILE_SIZE " + second)), frozen, "size should be frozen after failure");
      assertEquals(command(port, "VERSION", "STOP"), "OK");
      assertTrue(Files.size(second) > 0);
    } finally {
      Files.deleteIfExists(first);
      Files.deleteIfExists(second);
      Files.deleteIfExists(dir);
    }
  }
}
