package webvp.pt.streamtv;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Relays only resources discovered in a provider playlist, under a browser session. */
@Service
public class HlsRelay {
    private static final int MAX_MANIFEST_BYTES = 1_000_000;
    private static final long MAX_RESOURCE_BYTES = 64L * 1024 * 1024;
    private static final long IDLE_MILLIS = Duration.ofMinutes(3).toMillis();
    private static final int MAX_PLAYBACKS = 32;
    private static final int MAX_RESOURCES = 4096;
    private static final Pattern URI_ATTRIBUTE = Pattern.compile("([,:]\\s*URI=)\"([^\"]*)\"");
    private static final Pattern RANGE = Pattern.compile("bytes=(?:[0-9]+-[0-9]*|-[0-9]+)");

    private final Catalog catalog;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, Playback> playbacks = new LinkedHashMap<>();

    public HlsRelay(Catalog catalog) { this.catalog = catalog; }

    public static final class RelayException extends RuntimeException {
        private final int status;
        private final int upstreamStatus;

        RelayException(int status, String message) { this(status, 0, message); }
        RelayException(int status, int upstreamStatus, String message) {
            super(message);
            this.status = status;
            this.upstreamStatus = upstreamStatus;
        }
        int status() { return status; }
        int upstreamStatus() { return upstreamStatus; }
    }

    private static final class Playback {
        final String owner;
        final URI root;
        final Map<String, URI> resources = new HashMap<>();
        final LinkedHashMap<URI, String> names = new LinkedHashMap<>(16, .75f, true);
        volatile long touched = System.currentTimeMillis();
        long sequence;

        Playback(String owner, URI root) { this.owner = owner; this.root = root; }

        synchronized URI resource(String name) {
            if ("index.m3u8".equals(name)) return root;
            URI uri = resources.get(name);
            if (uri != null) names.get(uri); // Keep recently requested resources in the bounded map.
            return uri;
        }

        synchronized String register(String token, URI uri) {
            if (root.equals(uri)) return local(token, "index.m3u8");
            String name = names.get(uri);
            if (name == null) {
                String path = uri.getPath().toLowerCase(Locale.ROOT);
                String suffix = List.of(".m3u8", ".ts", ".m4s", ".mp4", ".aac", ".vtt", ".key")
                        .stream().filter(path::endsWith).findFirst().orElse(".bin");
                name = "r" + (++sequence) + suffix;
                names.put(uri, name);
                resources.put(name, uri);
                if (names.size() > MAX_RESOURCES) {
                    URI oldest = names.keySet().iterator().next();
                    resources.remove(names.remove(oldest));
                }
            }
            return local(token, name);
        }
    }

    public String start(long channelId, String owner) {
        catalog.requireChannel(channelId);
        if (catalog.demo()) return catalog.playback(channelId);
        URI root = URI.create(catalog.playback(channelId));
        validate(root, root);
        String token = UUID.randomUUID().toString();
        synchronized (playbacks) {
            expire();
            // A new selection replaces any older selection in this browser session.
            playbacks.entrySet().removeIf(entry -> entry.getValue().owner.equals(owner));
            if (playbacks.size() >= MAX_PLAYBACKS)
                throw new RelayException(503, "Existem demasiadas reproduções. Tenta novamente mais tarde.");
            playbacks.put(token, new Playback(owner, root));
        }
        return local(token, "index.m3u8");
    }

    private static String local(String token, String name) { return "/api/media/" + token + "/" + name; }

    void stop(String token, String owner) {
        synchronized (playbacks) {
            Playback playback = playbacks.get(token);
            if (playback != null && playback.owner.equals(owner)) playbacks.remove(token);
        }
    }

    private void expire() {
        long oldest = System.currentTimeMillis() - IDLE_MILLIS;
        playbacks.entrySet().removeIf(entry -> entry.getValue().touched < oldest);
    }

    private Playback find(String token, String owner) {
        synchronized (playbacks) {
            expire();
            Playback playback = playbacks.get(token);
            if (playback == null || !playback.owner.equals(owner))
                throw new RelayException(404, "A reprodução terminou. Seleciona o canal e prime Reproduzir.");
            playback.touched = System.currentTimeMillis();
            return playback;
        }
    }

    public void write(String token, String name, String owner, String range, HttpServletResponse output)
            throws IOException {
        write(token, name, owner, range, RelayOutput.servlet(output));
    }

    void write(String token, String name, String owner, String range, RelayOutput output)
            throws IOException {
        Playback playback = find(token, owner);
        URI uri = playback.resource(name);
        if (uri == null) throw new RelayException(404, "Recurso de reprodução desconhecido.");
        if (range != null && (range.length() > 80 || !RANGE.matcher(range).matches()))
            throw new RelayException(416, "Intervalo de vídeo inválido.");
        HttpResponse<InputStream> response = fetch(uri, playback.root, range);
        try (BufferedInputStream body = new BufferedInputStream(response.body())) {
            int status = response.statusCode();
            if (status != 200 && status != 206) {
                String reason = status == 401 || status == 403
                        ? "O fornecedor recusou o acesso ao vídeo (HTTP " + status + ")."
                        : "O fornecedor não disponibilizou o vídeo (HTTP " + status + ").";
                throw new RelayException(502, status, reason);
            }
            String type = response.headers().firstValue("Content-Type").orElse("application/octet-stream");
            body.mark(32);
            byte[] prefix = body.readNBytes(16);
            body.reset();
            boolean hls = name.endsWith(".m3u8") || type.toLowerCase(Locale.ROOT).contains("mpegurl")
                    || new String(prefix, StandardCharsets.UTF_8).replace("\uFEFF", "").startsWith("#EXTM3U");
            output.setHeader("Cache-Control", "private, no-store");
            if (hls) {
                byte[] bytes = body.readNBytes(MAX_MANIFEST_BYTES + 1);
                if (bytes.length > MAX_MANIFEST_BYTES)
                    throw new RelayException(502, "A lista de reprodução excede o tamanho permitido.");
                String manifest = new String(bytes, StandardCharsets.UTF_8).replace("\uFEFF", "");
                if (!manifest.startsWith("#EXTM3U"))
                    throw new RelayException(502, "O fornecedor não devolveu uma lista HLS válida.");
                byte[] rewritten = rewrite(manifest, response.uri(), playback, token).getBytes(StandardCharsets.UTF_8);
                output.setContentType("application/vnd.apple.mpegurl");
                output.setContentLength(rewritten.length);
                output.getOutputStream().write(rewritten);
            } else {
                if (type.toLowerCase(Locale.ROOT).contains("text/html"))
                    throw new RelayException(502, "O fornecedor devolveu uma página em vez de vídeo.");
                long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
                if (length > MAX_RESOURCE_BYTES)
                    throw new RelayException(502, "O segmento de vídeo excede o tamanho permitido.");
                output.setStatus(status);
                output.setContentType(type);
                for (String header : List.of("Content-Range", "Accept-Ranges"))
                    response.headers().firstValue(header).ifPresent(value -> output.setHeader(header, value));
                if (length >= 0) output.setContentLengthLong(length);
                byte[] buffer = new byte[32 * 1024];
                long total = 0;
                int count;
                while ((count = body.read(buffer)) != -1) {
                    total += count;
                    if (total > MAX_RESOURCE_BYTES) throw new IOException("Segmento demasiado grande.");
                    output.getOutputStream().write(buffer, 0, count);
                }
            }
        }
    }

    private HttpResponse<InputStream> fetch(URI uri, URI root, String range) {
        try {
            for (int redirects = 0; redirects <= 5; redirects++) {
                validate(uri, root);
                HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                        .header("User-Agent", catalog.userAgent()).header("Accept", "*/*");
                if (range != null) request.header("Range", range);
                HttpResponse<InputStream> response = http.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                if (!List.of(301, 302, 303, 307, 308).contains(response.statusCode())) return response;
                try (InputStream ignored = response.body()) {
                    String location = response.headers().firstValue("Location").orElseThrow(() ->
                            new RelayException(502, "Redirecionamento de vídeo inválido."));
                    uri = uri.resolve(location);
                }
            }
            throw new RelayException(502, "O fornecedor devolveu demasiados redirecionamentos.");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new RelayException(502, "Pedido de vídeo interrompido.");
        } catch (IOException | IllegalArgumentException exception) {
            // Never include upstream URLs, which may contain the account credentials.
            throw new RelayException(502, "Não foi possível contactar o servidor de vídeo.");
        }
    }

    private String rewrite(String manifest, URI source, Playback playback, String token) {
        StringBuilder result = new StringBuilder();
        for (String line : manifest.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#EXT-X-DEFINE:") || trimmed.startsWith("#EXT-X-CONTENT-STEERING:"))
                throw new RelayException(502, "Esta lista HLS usa uma extensão ainda não suportada.");
            if (trimmed.startsWith("#")) {
                if (!trimmed.startsWith("#EXT")) continue;
                Matcher matcher = URI_ATTRIBUTE.matcher(line);
                StringBuilder replaced = new StringBuilder();
                while (matcher.find()) {
                    String url = reference(matcher.group(2), source, playback, token);
                    matcher.appendReplacement(replaced, Matcher.quoteReplacement(matcher.group(1) + "\"" + url + "\""));
                }
                matcher.appendTail(replaced);
                result.append(replaced);
            } else if (!trimmed.isEmpty()) {
                result.append(reference(trimmed, source, playback, token));
            }
            result.append('\n');
        }
        return result.toString();
    }

    private String reference(String value, URI source, Playback playback, String token) {
        try {
            URI uri = source.resolve(value);
            validate(uri, playback.root);
            return playback.register(token, uri);
        } catch (IllegalArgumentException exception) {
            throw new RelayException(502, "Endereço de recurso HLS inválido.");
        }
    }

    private void validate(URI uri, URI root) {
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        if ((!https && !(catalog.allowHttp() && "http".equalsIgnoreCase(uri.getScheme())))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null)
            throw new RelayException(502, "O endereço de vídeo não é permitido pela configuração.");
        // The configured origin is trusted; a provider's CDN may use other public addresses.
        if (uri.getHost().equalsIgnoreCase(root.getHost()) && uri.getPort() == root.getPort()) return;
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                byte[] bytes = address.getAddress();
                boolean uniqueLocalV6 = bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
                if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress() || address.isMulticastAddress() || uniqueLocalV6)
                    throw new RelayException(502, "O servidor de vídeo indicou um destino privado não permitido.");
            }
        } catch (IOException exception) {
            throw new RelayException(502, "Não foi possível resolver o servidor de vídeo.");
        }
    }
}
