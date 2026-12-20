package webvp.pt.streamtv;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Converts only catalog channels, using the existing validated relay as FFmpeg's input. */
@Service
public class WebmTranscoder implements AutoCloseable {
    public record Selection(String url, String stopUrl, String statusUrl, String mode) {}
    public record Status(String state, String error) {}
    private static final long IDLE_MS = Duration.ofSeconds(90).toMillis();
    private final Catalog catalog;
    private final HlsRelay relay;
    private final boolean enabled;
    private final String executable;
    private final int limit;
    private final Map<String, Playback> playbacks = new LinkedHashMap<>();
    private final HttpServer inputServer;
    private final ExecutorService inputThreads = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "vp-transcode-maintenance"); thread.setDaemon(true); return thread;
    });

    private static final class Playback {
        final String token = UUID.randomUUID().toString();
        final String owner, inputToken, inputPath;
        final boolean demo;
        volatile String state = "waiting", error = "";
        volatile long touched = System.currentTimeMillis();
        volatile Process process;
        boolean claimed;
        Playback(String owner, String path, boolean demo) {
            this.owner = owner; this.demo = demo;
            inputToken = demo ? UUID.randomUUID().toString() : path.split("/")[3];
            inputPath = demo ? "/api/media/" + inputToken + "/demo.mp4" : path;
        }
        boolean active() { return List.of("waiting", "starting", "playing").contains(state); }
    }

    public WebmTranscoder(Catalog catalog, HlsRelay relay,
            @Value("${vp.transcode.enabled:true}") boolean enabled,
            @Value("${vp.transcode.ffmpeg:tools/ffmpeg/ffmpeg-9.1-essentials_build/bin/ffmpeg.exe}") String executable,
            @Value("${vp.transcode.max-processes:2}") int limit) throws IOException {
        if (limit < 1 || limit > 8) throw new IllegalArgumentException("vp.transcode.max-processes deve estar entre 1 e 8.");
        this.catalog = catalog; this.relay = relay; this.enabled = enabled;
        this.executable = executable; this.limit = limit;
        inputServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        inputServer.setExecutor(inputThreads);
        inputServer.createContext("/api/media/", this::input);
        inputServer.start();
        maintenance.scheduleWithFixedDelay(this::expire, 15, 15, TimeUnit.SECONDS);
    }

    public Selection start(long channel, String owner) {
        if (!enabled) throw new HlsRelay.RelayException(503, "A reprodução compatível está desativada no servidor.");
        if ((executable.contains("/") || executable.contains("\\")) && !Files.isRegularFile(Path.of(executable)))
            throw new HlsRelay.RelayException(503, "Falta instalar o FFmpeg no servidor. Executa scripts/install-ffmpeg.ps1.");
        catalog.requireChannel(channel);
        synchronized (playbacks) {
            stopOwner(owner);
            if (playbacks.values().stream().filter(Playback::active).count() >= limit)
                throw new HlsRelay.RelayException(503, "O servidor atingiu o limite de conversões. Tenta novamente mais tarde.");
            if (playbacks.size() >= 32)
                throw new HlsRelay.RelayException(503, "Existem demasiadas reproduções pendentes. Tenta novamente mais tarde.");
            Playback playback = new Playback(owner, relay.start(channel, owner), catalog.demo());
            playbacks.put(playback.token, playback);
            String prefix = "/api/compatible/" + playback.token;
            return new Selection(prefix + "/live.webm", prefix + "/stop", prefix + "/status", "webm");
        }
    }

    private Playback find(String token, String owner) {
        synchronized (playbacks) {
            Playback playback = playbacks.get(token);
            if (playback == null || !playback.owner.equals(owner))
                throw new HlsRelay.RelayException(404, "A reprodução compatível terminou. Prime Reproduzir.");
            return playback;
        }
    }

    public Status status(String token, String owner) {
        Playback playback = find(token, owner);
        return new Status(playback.state, playback.error);
    }

    public void stop(String token, String owner) {
        synchronized (playbacks) {
            Playback playback = playbacks.get(token);
            if (playback != null && playback.owner.equals(owner)) {
                playbacks.remove(token); release(playback, false);
            }
        }
    }

    public void stopOwner(String owner) {
        synchronized (playbacks) {
            for (Playback playback : new ArrayList<>(playbacks.values()))
                if (playback.owner.equals(owner)) stop(playback.token, owner);
        }
    }

    public void write(String token, String owner, HttpServletResponse output) throws IOException {
        Playback playback = find(token, owner);
        synchronized (playbacks) {
            if (playbacks.get(token) != playback || playback.claimed || !playback.active())
                throw new HlsRelay.RelayException(409, "Esta reprodução já foi aberta. Prime Reproduzir para voltar a ligar.");
            playback.claimed = true; playback.state = "starting";
            try {
                playback.process = new ProcessBuilder(command(playback.inputPath))
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                playback.process.getOutputStream().close();
            } catch (IOException exception) {
                playback.error = "Não foi possível iniciar o FFmpeg. Verifica vp.transcode.ffmpeg no servidor.";
                release(playback, true);
                throw new HlsRelay.RelayException(503, playback.error);
            }
        }
        var startupTimeout = maintenance.schedule(() -> {
            if ("starting".equals(playback.state)) {
                playback.error = "A conversão demorou demasiado a arrancar. Prime Reproduzir para tentar novamente.";
                release(playback, true);
            }
        }, 30, TimeUnit.SECONDS);
        try (InputStream converted = playback.process.getInputStream()) {
            byte[] header = converted.readNBytes(4);
            if (header.length != 4 || header[0] != 0x1a || header[1] != 0x45 || header[2] != (byte) 0xdf || header[3] != (byte) 0xa3)
                throw new HlsRelay.RelayException(502, playback.error.isEmpty()
                        ? "Não foi possível converter este canal para WebM. Prime Reproduzir para tentar novamente." : playback.error);
            playback.state = "playing"; playback.touched = System.currentTimeMillis();
            startupTimeout.cancel(false);
            output.setContentType("video/webm");
            output.setHeader("Cache-Control", "private, no-store");
            output.setHeader("Accept-Ranges", "none");
            output.setHeader("X-Accel-Buffering", "no");
            OutputStream client = output.getOutputStream();
            client.write(header); client.flush();
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = converted.read(buffer)) != -1) {
                client.write(buffer, 0, count); client.flush();
                playback.touched = System.currentTimeMillis();
            }
            if (playback.process.isAlive() || playback.process.exitValue() != 0) {
                playback.error = playback.error.isEmpty() ? "A conversão do canal foi interrompida. Prime Reproduzir." : playback.error;
                release(playback, true);
            }
        } catch (HlsRelay.RelayException exception) {
            playback.error = exception.getMessage(); release(playback, true); throw exception;
        } finally {
            startupTimeout.cancel(false);
            if (!"failed".equals(playback.state)) stop(token, owner);
        }
    }

    List<String> command(String inputPath) {
        String input = "http://127.0.0.1:" + inputServer.getAddress().getPort() + inputPath;
        return List.of(executable, "-hide_banner", "-loglevel", "error", "-nostdin",
                "-rw_timeout", "20000000", "-protocol_whitelist", "http,tcp,crypto",
                "-probesize", "2000000", "-analyzeduration", "3000000", "-i", input,
                "-map", "0:v:0", "-map", "0:a:0?", "-sn", "-dn",
                "-vf", "scale=w='min(1280,iw)':h=-2", "-r", "25", "-pix_fmt", "yuv420p",
                "-c:v", "libvpx", "-deadline", "realtime", "-cpu-used", "8", "-threads", "2",
                "-b:v", "1800k", "-maxrate", "2200k", "-bufsize", "3600k", "-g", "50",
                "-c:a", "libopus", "-b:a", "96k", "-ac", "2", "-ar", "48000",
                "-f", "webm", "-live", "1", "-cluster_time_limit", "1000", "-flush_packets", "1", "pipe:1");
    }

    private void input(HttpExchange request) throws IOException {
        ExchangeOutput output = new ExchangeOutput(request);
        try {
            String[] parts = request.getRequestURI().getPath().split("/");
            if (!request.getRequestMethod().equals("GET") || parts.length != 5 || request.getRequestURI().getRawQuery() != null) {
                request.sendResponseHeaders(404, -1); return;
            }
            Playback playback;
            synchronized (playbacks) {
                playback = playbacks.values().stream().filter(p -> p.inputToken.equals(parts[3]) && p.active()).findFirst().orElse(null);
            }
            if (playback == null) { request.sendResponseHeaders(404, -1); return; }
            try {
                if (playback.demo && parts[4].equals("demo.mp4")) {
                    try (InputStream demo = getClass().getResourceAsStream("/static/media/demo.mp4")) {
                        if (demo == null) throw new IOException("Vídeo de demonstração indisponível.");
                        output.setContentType("video/mp4"); demo.transferTo(output.getOutputStream());
                    }
                } else relay.write(playback.inputToken, parts[4], playback.owner,
                        request.getRequestHeaders().getFirst("Range"), output);
            } catch (HlsRelay.RelayException exception) {
                playback.error = exception.getMessage();
                if (!output.committed) request.sendResponseHeaders(exception.status(), -1);
            }
        } catch (IOException exception) {
            if (!output.committed) request.sendResponseHeaders(502, -1);
        } finally { request.close(); }
    }

    private static final class ExchangeOutput implements RelayOutput {
        final HttpExchange exchange;
        int status = 200;
        long length;
        boolean committed;
        ExchangeOutput(HttpExchange exchange) { this.exchange = exchange; }
        public void setHeader(String name, String value) { exchange.getResponseHeaders().set(name, value); }
        public void setStatus(int status) { this.status = status; }
        public void setContentLengthLong(long length) { this.length = length; }
        public OutputStream getOutputStream() throws IOException {
            if (!committed) { exchange.sendResponseHeaders(status, length); committed = true; }
            return exchange.getResponseBody();
        }
    }

    private void release(Playback playback, boolean failed) {
        playback.state = failed ? "failed" : "stopped";
        playback.touched = System.currentTimeMillis();
        Process process = playback.process;
        if (process != null && process.isAlive()) process.destroyForcibly();
        relay.stop(playback.inputToken, playback.owner);
    }

    private void expire() {
        synchronized (playbacks) {
            long oldest = System.currentTimeMillis() - IDLE_MS;
            for (Playback playback : new ArrayList<>(playbacks.values()))
                if (playback.touched < oldest) stop(playback.token, playback.owner);
        }
    }

    @Override @PreDestroy public void close() {
        synchronized (playbacks) {
            playbacks.values().forEach(playback -> release(playback, false)); playbacks.clear();
        }
        inputServer.stop(0); inputThreads.shutdownNow(); maintenance.shutdownNow();
    }
}
