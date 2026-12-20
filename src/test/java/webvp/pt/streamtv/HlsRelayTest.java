package webvp.pt.streamtv;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HlsRelayTest {
    private HttpServer server;
    private Catalog catalog;
    private HlsRelay relay;
    private final List<String> agents = new ArrayList<>();
    private final List<String> mediaRequests = new ArrayList<>();
    private boolean denied, privateRedirect;

    @BeforeEach void startProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::provider);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        catalog = new Catalog(false, base, "test-user", "test-password", "", true, "BMG4440", new ObjectMapper());
        catalog.load();
        relay = new HlsRelay(catalog);
    }

    @AfterEach void stopProvider() { server.stop(0); }

    private void provider(HttpExchange request) throws IOException {
        agents.add(request.getRequestHeaders().getFirst("User-Agent"));
        String path = request.getRequestURI().getPath();
        if (path.equals("/player_api.php")) {
            reply(request, 200, "application/json", request.getRequestURI().getQuery().contains("get_live_streams")
                    ? "[{\"stream_id\":5,\"name\":\"Test channel\",\"category_id\":\"1\"}]" : "[]");
            return;
        }
        mediaRequests.add(path);
        if (path.equals("/live/test-user/test-password/5.m3u8")) {
            if (denied) {
                reply(request, 401, "text/html", "Private failure: test-password");
            } else {
                request.getResponseHeaders().set("Location", privateRedirect
                        ? "http://127.0.0.2/private" : "/cdn/main.m3u8");
                request.sendResponseHeaders(302, -1);
                request.close();
            }
        } else if (path.equals("/cdn/main.m3u8")) {
            reply(request, 200, "application/x-mpegurl", """
                    #EXTM3U
                    #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",URI="audio.m3u8"
                    #EXT-X-KEY:METHOD=AES-128,URI="/cdn/key"
                    #EXT-X-MAP:URI="init.mp4"
                    #EXTINF:4,
                    segment.ts?token=private-provider-token
                    """);
        } else if (path.equals("/cdn/audio.m3u8")) {
            reply(request, 200, "application/vnd.apple.mpegurl", "#EXTM3U\n#EXTINF:4,\nsegment.ts\n");
        } else if (path.equals("/cdn/segment.ts")) {
            if ("bytes=0-3".equals(request.getRequestHeaders().getFirst("Range"))) {
                request.getResponseHeaders().set("Content-Range", "bytes 0-3/8");
                request.getResponseHeaders().set("Accept-Ranges", "bytes");
                reply(request, 206, "video/mp2t", "ABCD");
            } else reply(request, 200, "video/mp2t", "ABCDEFGH");
        } else if (path.equals("/cdn/key")) {
            reply(request, 200, "application/octet-stream", "0123456789ABCDEF");
        } else if (path.equals("/cdn/init.mp4")) {
            reply(request, 200, "video/mp4", "INIT");
        } else reply(request, 404, "text/plain", "Missing");
    }

    private static void reply(HttpExchange request, int status, String type, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", type);
        request.sendResponseHeaders(status, bytes.length);
        try (var body = request.getResponseBody()) { body.write(bytes); }
    }

    private MockHttpServletResponse resource(String url, String owner, String range) throws IOException {
        String[] parts = url.split("/");
        MockHttpServletResponse result = new MockHttpServletResponse();
        relay.write(parts[3], parts[4], owner, range, result);
        return result;
    }

    @Test void rewritesRedirectedManifestsAndRelaysSegmentsKeysMapsAndRanges() throws Exception {
        String url = relay.start(5, "browser");
        MockHttpServletResponse manifest = resource(url, "browser", null);
        assertEquals("application/vnd.apple.mpegurl", manifest.getContentType());
        String body = manifest.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains("test-user"));
        assertFalse(body.contains("test-password"));
        assertFalse(body.contains("127.0.0.1"));
        assertFalse(body.contains("private-provider-token"));
        var attributes = Pattern.compile("URI=\"([^\"]+)\"").matcher(body);
        List<String> urls = new ArrayList<>();
        while (attributes.find()) urls.add(attributes.group(1));
        assertEquals(3, urls.size());
        assertTrue(resource(urls.get(0), "browser", null).getContentAsString().startsWith("#EXTM3U"));
        assertEquals("0123456789ABCDEF", resource(urls.get(1), "browser", null).getContentAsString());
        assertEquals("INIT", resource(urls.get(2), "browser", null).getContentAsString());
        String segment = body.lines().filter(line -> line.startsWith("/api/media/")).findFirst().orElseThrow();
        MockHttpServletResponse media = resource(segment, "browser", "bytes=0-3");
        assertEquals(206, media.getStatus());
        assertEquals("bytes 0-3/8", media.getHeader("Content-Range"));
        assertEquals("ABCD", media.getContentAsString());
        assertTrue(mediaRequests.contains("/cdn/segment.ts"));
        assertTrue(agents.stream().allMatch("BMG4440"::equals));
    }

    @Test void rejectsOtherBrowsersUnknownResourcesAndReplacedPlaybacksBeforeContactingProvider() {
        String url = relay.start(5, "browser");
        assertEquals(404, assertThrows(HlsRelay.RelayException.class,
                () -> resource(url, "other-browser", null)).status());
        String unknown = url.replace("index.m3u8", "unknown.ts");
        assertEquals(404, assertThrows(HlsRelay.RelayException.class,
                () -> resource(unknown, "browser", null)).status());
        relay.start(5, "browser");
        assertEquals(404, assertThrows(HlsRelay.RelayException.class,
                () -> resource(url, "browser", null)).status());
        assertTrue(mediaRequests.isEmpty());
    }

    @Test void rejectsUnknownChannelsAndInvalidRanges() {
        assertThrows(IllegalArgumentException.class, () -> relay.start(6, "browser"));
        String url = relay.start(5, "browser");
        assertEquals(416, assertThrows(HlsRelay.RelayException.class,
                () -> resource(url, "browser", "bytes=0-1,4-5")).status());
        assertTrue(mediaRequests.isEmpty());
    }

    @Test void rejectsRedirectsToUnconfiguredPrivateDestinations() {
        privateRedirect = true;
        String url = relay.start(5, "browser");
        HlsRelay.RelayException error = assertThrows(HlsRelay.RelayException.class,
                () -> resource(url, "browser", null));
        assertEquals(502, error.status());
        assertTrue(error.getMessage().contains("destino privado"));
        assertEquals(1, mediaRequests.size());
    }

    @Test void controllerKeepsCredentialsAndUpstreamErrorBodiesOutOfBrowserResponses() throws Exception {
        denied = true;
        var json = new ObjectMapper();
        var mvc = MockMvcBuilders.standaloneSetup(new WebController(catalog, relay, json)).build();
        var session = new MockHttpSession();
        String play = mvc.perform(get("/api/play/5").session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertFalse(play.contains("test-user"));
        assertFalse(play.contains("test-password"));
        String url = json.readTree(play).path("url").asText();
        mvc.perform(get(url).session(session)).andExpect(status().isBadGateway())
                .andExpect(header().string("X-Upstream-Status", "401"))
                .andExpect(jsonPath("$.error").value("O fornecedor recusou o acesso ao vídeo (HTTP 401)."))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("test-password"))));
    }
}
