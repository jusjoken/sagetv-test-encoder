import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One synthetic SageTV network encoder (one "tuner"). Several instances may run in one process
 * on different ports.
 */
public final class TestEncodingServer implements AutoCloseable {
  /** Rewrites a path prefix as sent by SageTV to a directory visible to this process. */
  static final class PathMapping {
    final String prefix;
    final Path target;
    private final boolean ignoreCase;

    PathMapping(String prefix, Path target) throws IOException {
      if (prefix.isEmpty()) throw new IllegalArgumentException("Mapping prefix must not be empty");
      this.prefix = prefix;
      this.target = target.toRealPath();
      if (!Files.isDirectory(this.target)) throw new IOException("Mapping target is not a directory: " + target);
      // Windows paths (drive letters, UNC, backslashes) are case-insensitive.
      this.ignoreCase = prefix.indexOf('\\') >= 0 || prefix.matches("^[A-Za-z]:.*");
    }

    static PathMapping parse(String spec) throws IOException {
      int eq = spec.lastIndexOf('=');
      if (eq <= 0 || eq == spec.length() - 1) {
        throw new IllegalArgumentException("Mapping must be <sagetv-prefix>=<local-directory>: " + spec);
      }
      return new PathMapping(spec.substring(0, eq), Paths.get(spec.substring(eq + 1)));
    }

    /** Returns the local path for {@code requested}, or null when the prefix does not match. */
    Path apply(String requested) {
      if (!requested.regionMatches(ignoreCase, 0, prefix, 0, prefix.length())) return null;
      String rest = requested.substring(prefix.length()).replace('\\', '/');
      while (rest.startsWith("/")) rest = rest.substring(1);
      Path local = target;
      for (String segment : rest.split("/")) {
        if (segment.isEmpty() || segment.equals(".")) continue;
        if (segment.equals("..")) return null;
        local = local.resolve(segment);
      }
      return local;
    }
  }

  private static final ScheduledExecutorService FAILURES = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "test-encoder-failure");
    t.setDaemon(true);
    return t;
  });

  private final ServerSocket server;
  private final List<Path> permittedRoots;
  private final List<PathMapping> mappings;
  private final String ffmpeg;
  private final int failAfterSeconds;
  private final int failEvery;
  private int startCount;
  private Process recording;
  private Path recordingFile;
  private boolean failed;
  private ScheduledFuture<?> pendingFailure;

  TestEncodingServer(int port, Path recordingDirectory, String ffmpeg) throws IOException {
    this("127.0.0.1", port, recordingDirectory, Collections.<PathMapping>emptyList(), ffmpeg, 0, 1);
  }

  TestEncodingServer(String bindAddress, int port, Path recordingDirectory, List<PathMapping> mappings,
                     String ffmpeg, int failAfterSeconds, int failEvery) throws IOException {
    Path root = recordingDirectory.toRealPath();
    if (!Files.isDirectory(root)) {
      throw new IOException("Recording directory is not a directory: " + recordingDirectory);
    }
    List<Path> roots = new ArrayList<>();
    roots.add(root);
    for (PathMapping mapping : mappings) roots.add(mapping.target);
    this.permittedRoots = Collections.unmodifiableList(roots);
    this.mappings = Collections.unmodifiableList(new ArrayList<>(mappings));
    this.ffmpeg = ffmpeg;
    this.failAfterSeconds = failAfterSeconds;
    this.failEvery = Math.max(1, failEvery);
    server = new ServerSocket();
    server.bind(new InetSocketAddress(InetAddress.getByName(bindAddress), port));
  }

  int port() {
    return server.getLocalPort();
  }

  String description() {
    StringBuilder sb = new StringBuilder();
    sb.append(server.getInetAddress().getHostAddress()).append(':').append(port())
        .append("; permitted directory: ").append(permittedRoots.get(0));
    for (PathMapping m : mappings) sb.append("; map ").append(m.prefix).append(" -> ").append(m.target);
    if (failAfterSeconds > 0) {
      sb.append("; simulated failure after ").append(failAfterSeconds).append("s on every ");
      sb.append(failEvery == 1 ? "recording" : failEvery + ". recording");
    }
    return sb.toString();
  }

  void serve() throws IOException {
    while (!server.isClosed()) {
      try {
        Socket socket = server.accept();
        Thread client = new Thread(() -> handleClient(socket), "test-encoder-client-" + port());
        client.setDaemon(true);
        client.start();
      } catch (SocketException e) {
        if (!server.isClosed()) throw e;
      }
    }
  }

  private void handleClient(Socket socket) {
    try (Socket client = socket;
         BufferedReader input = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
         BufferedWriter output = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.ISO_8859_1))) {
      client.setSoTimeout(15000);
      String command;
      while ((command = input.readLine()) != null) {
        String response;
        try {
          response = execute(command);
        } catch (IOException | IllegalArgumentException e) {
          log("command failed: " + e.getMessage());
          response = "ERROR " + e.getMessage().replace('\r', ' ').replace('\n', ' ');
        }
        output.write(response);
        output.write("\r\n");
        output.flush();
      }
    } catch (java.net.SocketTimeoutException e) {
      // SageTV reconnects when an idle connection times out.
    } catch (IOException e) {
      log("connection failed: " + e.getMessage());
    }
  }

  private synchronized String execute(String command) throws IOException {
    if (command.equals("VERSION")) return "2.0";
    if (command.equals("NOOP") || command.startsWith("TUNE ") || command.startsWith("AUTOTUNE ")) return "OK";
    if (command.startsWith("START ")) {
      String[] parts = command.substring(6).split("\\|", -1);
      if (parts.length != 5 || parts[0].isEmpty() || parts[1].isEmpty() || parts[3].isEmpty()) {
        throw new IllegalArgumentException("Invalid START request");
      }
      startRecording(parts[3]);
      return "OK";
    }
    if (command.startsWith("GET_FILE_SIZE ")) {
      Path requested = canonical(command.substring("GET_FILE_SIZE ".length()));
      if (requested == null || recordingFile == null || !recordingFile.equals(requested)) return "0";
      return currentSize();
    }
    if (command.equals("GET_SIZE")) {
      if (recordingFile == null) return "0";
      return currentSize();
    }
    if (command.equals("STOP")) {
      stopRecording();
      return "OK";
    }
    return "ERROR Unsupported command";
  }

  private String currentSize() throws IOException {
    // After a simulated failure the size stays frozen, like a tuner that lost its signal.
    if (!failed && recording != null && !recording.isAlive()) {
      throw new IOException("FFmpeg exited with code " + recording.exitValue());
    }
    return Long.toString(Files.size(recordingFile));
  }

  /** Maps a SageTV-side path to a local absolute path (parent not yet verified to exist). */
  private Path translate(String requested) throws IOException {
    for (PathMapping mapping : mappings) {
      Path local = mapping.apply(requested);
      if (local != null) return local;
    }
    Path path = Paths.get(requested);
    if (!path.isAbsolute()) {
      throw new IOException("Recording path must be absolute or match a --map prefix: " + requested);
    }
    return path.toAbsolutePath().normalize();
  }

  /** Local path with a real (symlink-resolved) parent, or null if it cannot be resolved. */
  private Path canonical(String requested) {
    try {
      Path local = translate(requested);
      if (local.getParent() == null) return null;
      return local.getParent().toRealPath().resolve(local.getFileName());
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private void startRecording(String requestedPath) throws IOException {
    if (recording != null) throw new IOException("A recording is already active; send STOP first");
    Path requested = translate(requestedPath);
    if (requested.getParent() == null) throw new IOException("Recording path has no parent directory");
    Path parent = requested.getParent().toRealPath();
    boolean permitted = false;
    for (Path root : permittedRoots) permitted |= parent.startsWith(root);
    if (!permitted) throw new IOException("Recording path is outside the permitted directories: " + requestedPath);
    Path target = parent.resolve(requested.getFileName());
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
        (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != 0)) {
      throw new IOException("Refusing to overwrite an existing nonempty or non-regular file");
    }
    String name = target.getFileName().toString().toLowerCase(Locale.ROOT);
    String container = name.endsWith(".ts") || name.endsWith(".m2ts") ? "mpegts" : "mpeg";
    List<String> args = new ArrayList<>();
    args.add(ffmpeg);
    args.addAll(Arrays.asList("-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi", "-i",
        "testsrc2=size=640x360:rate=25", "-re", "-f", "lavfi", "-i",
        "anullsrc=channel_layout=stereo:sample_rate=48000", "-c:v", "mpeg2video", "-b:v", "600k",
        "-c:a", "mp2", "-b:a", "96k", "-flush_packets", "1", "-f", container, "-y", target.toString()));
    Process process = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT)
        .redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
    try {
      if (process.waitFor(750, TimeUnit.MILLISECONDS)) {
        throw new IOException("FFmpeg exited on startup with code " + process.exitValue());
      }
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while starting FFmpeg", e);
    }
    recording = process;
    recordingFile = target;
    failed = false;
    startCount++;
    if (failAfterSeconds > 0 && startCount % failEvery == 0) {
      pendingFailure = FAILURES.schedule(() -> simulateFailure(process), failAfterSeconds, TimeUnit.SECONDS);
    }
    log("started synthetic recording: " + target + (requestedPath.equals(target.toString()) ? "" : " (requested " + requestedPath + ")"));
  }

  private synchronized void simulateFailure(Process process) {
    if (recording != process || !process.isAlive()) return;
    failed = true;
    process.destroy();
    log("simulated tuner failure; recording stopped growing: " + recordingFile);
  }

  private void stopRecording() throws IOException {
    if (recording == null) return;
    if (pendingFailure != null) {
      pendingFailure.cancel(false);
      pendingFailure = null;
    }
    Process process = recording;
    IOException stopFailure = null;
    try {
      if (process.isAlive()) {
        try {
          process.getOutputStream().write("q\n".getBytes(StandardCharsets.US_ASCII));
          process.getOutputStream().flush();
        } catch (IOException e) {
          stopFailure = e;
          process.destroy();
        }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          process.destroy();
          if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException("FFmpeg did not stop");
          }
        }
      }
      if (stopFailure != null) throw new IOException("Unable to request FFmpeg to stop", stopFailure);
      if (!failed && process.exitValue() != 0) throw new IOException("FFmpeg exited with code " + process.exitValue());
      log("stopped synthetic recording: " + recordingFile);
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while stopping FFmpeg", e);
    } finally {
      if (!process.isAlive()) {
        recording = null;
        recordingFile = null;
        failed = false;
      }
    }
  }

  private void log(String message) {
    System.out.println("[encoder " + port() + "] " + message);
  }

  @Override
  public synchronized void close() throws IOException {
    try {
      stopRecording();
    } finally {
      server.close();
    }
  }

  private static void usage(String error) {
    if (error != null) System.err.println("Error: " + error);
    System.err.println("Usage: java -jar sagetv-test-encoder.jar [options] <port>[,<port>...] <recording-directory> [ffmpeg-executable]");
    System.err.println("  --bind <address>        listen address (default 127.0.0.1; use 0.0.0.0 in a container)");
    System.err.println("  --map <prefix>=<dir>    rewrite SageTV paths starting with <prefix> into local <dir>; repeatable");
    System.err.println("  --ffmpeg <executable>   FFmpeg executable (default: ffmpeg on PATH)");
    System.err.println("  --fail-after <seconds>  simulate a tuner failure this long into a recording (default: never)");
    System.err.println("  --fail-every <n>        only fail every n-th recording per tuner (default 1)");
    System.err.println("Each port is an independent tuner; recordings started by SageTV are written with FFmpeg test content.");
    System.exit(2);
  }

  public static void main(String[] args) throws IOException {
    String bind = "127.0.0.1";
    String ffmpeg = "ffmpeg";
    int failAfter = 0;
    int failEvery = 1;
    List<PathMapping> mappings = new ArrayList<>();
    List<String> positional = new ArrayList<>();
    try {
      for (int i = 0; i < args.length; i++) {
        String arg = args[i];
        if (arg.equals("--help") || arg.equals("-h")) usage(null);
        if (!arg.startsWith("--")) {
          positional.add(arg);
          continue;
        }
        if (i + 1 >= args.length) usage(arg + " requires a value");
        String value = args[++i];
        switch (arg) {
          case "--bind": bind = value; break;
          case "--map": mappings.add(PathMapping.parse(value)); break;
          case "--ffmpeg": ffmpeg = value; break;
          case "--fail-after": failAfter = Integer.parseInt(value); break;
          case "--fail-every": failEvery = Integer.parseInt(value); break;
          default: usage("Unknown option " + arg);
        }
      }
      if (positional.size() < 2 || positional.size() > 3) usage("expected <port(s)> <recording-directory> [ffmpeg-executable]");
      if (positional.size() == 3) ffmpeg = positional.get(2);
      if (failAfter < 0 || failEvery < 1) usage("--fail-after must be >= 0 and --fail-every >= 1");
    } catch (IllegalArgumentException e) {
      usage(e.getMessage());
    }
    Path directory = Paths.get(positional.get(1));
    List<TestEncodingServer> encoders = new ArrayList<>();
    for (String portText : positional.get(0).split(",")) {
      int port = Integer.parseInt(portText.trim());
      if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535: " + portText);
      encoders.add(new TestEncodingServer(bind, port, directory, mappings, ffmpeg, failAfter, failEvery));
    }
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      for (TestEncodingServer encoder : encoders) {
        try {
          encoder.close();
        } catch (IOException e) {
          System.err.println("Unable to stop encoder: " + e.getMessage());
        }
      }
    }));
    List<Thread> threads = new ArrayList<>();
    for (TestEncodingServer encoder : encoders) {
      System.out.println("Test encoder listening on " + encoder.description());
      Thread t = new Thread(() -> {
        try {
          encoder.serve();
        } catch (IOException e) {
          System.err.println("Encoder on port " + encoder.port() + " stopped: " + e.getMessage());
        }
      }, "test-encoder-" + encoder.port());
      t.start();
      threads.add(t);
    }
    for (Thread t : threads) {
      try {
        t.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }
}
