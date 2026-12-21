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
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class TestEncodingServer implements AutoCloseable {
  private final ServerSocket server;
  private final Path recordingDirectory;
  private final String ffmpeg;
  private Process recording;
  private Path recordingFile;
  private Path requestedFile;

  TestEncodingServer(int port, Path recordingDirectory, String ffmpeg) throws IOException {
    this.recordingDirectory = recordingDirectory.toRealPath();
    if (!Files.isDirectory(this.recordingDirectory)) {
      throw new IOException("Recording directory is not a directory: " + recordingDirectory);
    }
    this.ffmpeg = ffmpeg;
    server = new ServerSocket();
    server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
  }

  int port() {
    return server.getLocalPort();
  }

  void serve() throws IOException {
    while (!server.isClosed()) {
      try {
        Socket socket = server.accept();
        Thread client = new Thread(() -> handleClient(socket), "test-encoder-client");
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
          System.err.println("Encoder command failed: " + e.getMessage());
          response = "ERROR " + e.getMessage().replace('\r', ' ').replace('\n', ' ');
        }
        output.write(response);
        output.write("\r\n");
        output.flush();
      }
    } catch (java.net.SocketTimeoutException e) {
      // SageTV reconnects when an idle connection times out.
    } catch (IOException e) {
      System.err.println("Encoder connection failed: " + e.getMessage());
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
      startRecording(Paths.get(parts[3]));
      return "OK";
    }
    if (command.startsWith("GET_FILE_SIZE ")) {
      Path requested = Paths.get(command.substring("GET_FILE_SIZE ".length())).toAbsolutePath().normalize();
      if (requestedFile == null || !requestedFile.equals(requested)) return "0";
      if (recording != null && !recording.isAlive()) {
        throw new IOException("FFmpeg exited with code " + recording.exitValue());
      }
      return Long.toString(Files.size(recordingFile));
    }
    if (command.equals("GET_SIZE")) {
      if (recordingFile == null) return "0";
      if (recording != null && !recording.isAlive()) {
        throw new IOException("FFmpeg exited with code " + recording.exitValue());
      }
      return Long.toString(Files.size(recordingFile));
    }
    if (command.equals("STOP")) {
      stopRecording();
      return "OK";
    }
    return "ERROR Unsupported command";
  }

  private void startRecording(Path requested) throws IOException {
    if (recording != null) throw new IOException("A recording is already active; send STOP first");
    if (!requested.isAbsolute() || requested.getParent() == null) throw new IOException("Recording path must be absolute");
    Path parent = requested.getParent().toRealPath();
    if (!parent.startsWith(recordingDirectory)) throw new IOException("Recording path is outside the permitted directory");
    Path target = parent.resolve(requested.getFileName());
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
        (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != 0)) {
      throw new IOException("Refusing to overwrite an existing nonempty or non-regular file");
    }
    List<String> args = new ArrayList<>();
    args.add(ffmpeg);
    args.addAll(Arrays.asList("-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi", "-i",
        "testsrc2=size=640x360:rate=25", "-re", "-f", "lavfi", "-i",
        "anullsrc=channel_layout=stereo:sample_rate=48000", "-c:v", "mpeg2video", "-b:v", "600k",
        "-c:a", "mp2", "-b:a", "96k", "-flush_packets", "1", "-f", "mpeg", "-y", target.toString()));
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
    requestedFile = requested.toAbsolutePath().normalize();
    System.out.println("Started synthetic recording: " + target);
  }

  private void stopRecording() throws IOException {
    if (recording == null) return;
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
      if (process.exitValue() != 0) throw new IOException("FFmpeg exited with code " + process.exitValue());
      System.out.println("Stopped synthetic recording: " + recordingFile);
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while stopping FFmpeg", e);
    } finally {
      if (!process.isAlive()) {
        recording = null;
        recordingFile = null;
        requestedFile = null;
      }
    }
  }

  @Override
  public synchronized void close() throws IOException {
    try {
      stopRecording();
    } finally {
      server.close();
    }
  }

  public static void main(String[] args) throws IOException {
    if (args.length < 2 || args.length > 3) {
      System.err.println("Usage: java -jar sagetv-test-encoder.jar <port> <recording-directory> [ffmpeg-executable]");
      System.exit(2);
    }
    int port = Integer.parseInt(args[0]);
    if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535");
    TestEncodingServer encoder = new TestEncodingServer(port, Paths.get(args[1]), args.length == 3 ? args[2] : "ffmpeg");
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      try {
        encoder.close();
      } catch (IOException e) {
        System.err.println("Unable to stop encoder: " + e.getMessage());
      }
    }));
    System.out.println("Test encoder listening on 127.0.0.1:" + encoder.port() + "; permitted directory: " + encoder.recordingDirectory);
    encoder.serve();
  }
}
