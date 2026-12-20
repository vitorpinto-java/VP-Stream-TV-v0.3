package webvp.pt.streamtv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class Catalog {
    public record Category(String id, String name) {}
    public record Channel(long id, String name, String categoryId) {}
    public record Data(boolean demo, List<Category> categories, List<Channel> channels) {}
    private final boolean demo, allowHttp;
    private final String base, user, password, playback, userAgent;
    private volatile Set<Long> channelIds = Set.of();
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    public Catalog(@Value("${vp.demo}") boolean demo, @Value("${vp.api-base}") String base,
                   @Value("${vp.username}") String user, @Value("${vp.password}") String password,
                   @Value("${vp.playback-template}") String playback,
                   @Value("${vp.allow-http:false}") boolean allowHttp,
                   @Value("${vp.user-agent:VP Stream TV/0.3}") String userAgent, ObjectMapper json) {
        this.demo=demo; this.allowHttp=allowHttp; this.base=base; this.user=user; this.password=password; this.playback=playback; this.json=json;
        this.userAgent = userAgent;
    }
    public Data load() {
        if (demo) return new Data(true, List.of(new Category("demo", "Demonstração")),
                List.of(new Channel(1,"VP Stream TV — Vídeo de teste","demo")));
        if (base.isBlank() || user.isBlank() || password.isBlank())
            throw new IllegalStateException("Falta configurar o endereço e as credenciais do fornecedor.");
        validateBase();
        try {
            List<Category> categories = new ArrayList<>();
            List<Channel> channels = new ArrayList<>();
            for (JsonNode n : request("get_live_categories")) {
                categories.add(new Category(n.path("category_id").asText(), n.path("category_name").asText("Categoria")));
            }
            for (JsonNode n : request("get_live_streams")) {
                long id = n.path("stream_id").asLong(-1);
                if (id > 0) channels.add(new Channel(id, n.path("name").asText("Canal " + id), n.path("category_id").asText()));
            }
            channelIds = channels.stream().map(Channel::id).collect(Collectors.toUnmodifiableSet());
            return new Data(false, categories, channels);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("Pedido interrompido.");
        } catch (Exception ex) {
            throw new IllegalStateException("Não foi possível consultar a API autorizada. Verifica endereço, credenciais e permissões.");
        }
    }
    private void validateBase() {
        final URI root;
        try { root = URI.create(base); }
        catch (IllegalArgumentException ex) { throw new IllegalStateException("Endereço base da API inválido."); }
        if (root.getHost()==null || root.getRawUserInfo()!=null || root.getRawQuery()!=null || root.getRawFragment()!=null
                || (root.getRawPath()!=null && !root.getRawPath().isEmpty() && !"/".equals(root.getRawPath())))
            throw new IllegalStateException("Configura apenas o endereço base da API, sem player_api.php, parâmetros ou credenciais.");
        if ("https".equalsIgnoreCase(root.getScheme())) return;
        if ("http".equalsIgnoreCase(root.getScheme()) && allowHttp) return;
        throw new IllegalStateException("A API exige HTTPS, salvo autorização explícita de HTTP em vp.allow-http.");
    }
    private JsonNode request(String action) throws Exception {
        URI uri = UriComponentsBuilder.fromUriString(base.replaceAll("/+$", ""))
                .path("/player_api.php").queryParam("username", "{user}")
                .queryParam("password", "{password}").queryParam("action", action)
                .encode().buildAndExpand(user, password).toUri();
        var response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json").header("User-Agent", userAgent)
                .GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var in = response.body()) {
            if (response.statusCode()!=200) throw new IllegalStateException();
            byte[] body = in.readNBytes(16_000_001);
            if (body.length>16_000_000) throw new IllegalStateException();
            JsonNode result = json.readTree(body);
            if (result==null || !result.isArray()) throw new IllegalStateException();
            return result;
        }
    }
    // This address is for the backend only. WebController returns an opaque relay URL.
    String playback(long id) {
        if (demo) return id==1 ? "/media/demo.mp4" : "";
        if (id<=0) return "";
        String url;
        if (playback.isBlank()) {
            validateBase();
            if (user.isBlank() || password.isBlank())
                throw new IllegalStateException("Falta configurar as credenciais do fornecedor.");
            url = UriComponentsBuilder.fromUriString(base.replaceAll("/+$", ""))
                    .pathSegment("live", "{user}", "{password}", id + ".m3u8")
                    .encode().buildAndExpand(user, password).toUriString();
        } else {
            if (!playback.contains("{id}"))
                throw new IllegalStateException("O modelo de reprodução tem de conter {id}.");
            url = playback.replace("{id}", Long.toString(id));
        }
        URI uri=URI.create(url);
        if (!("https".equalsIgnoreCase(uri.getScheme()) || (allowHttp && "http".equalsIgnoreCase(uri.getScheme())))
                || uri.getHost()==null || uri.getRawUserInfo()!=null || uri.getRawFragment()!=null)
            throw new IllegalStateException("URL de reprodução inválido.");
        return url;
    }

    void requireChannel(long id) {
        if (demo) {
            if (id != 1) throw new IllegalArgumentException("Canal desconhecido.");
            return;
        }
        if (channelIds.isEmpty()) load();
        if (!channelIds.contains(id)) throw new IllegalArgumentException("Canal desconhecido.");
    }

    boolean demo() { return demo; }
    boolean allowHttp() { return allowHttp; }
    String userAgent() { return userAgent; }
}
