package webvp.pt.streamtv;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebmTranscoderTest {
    private Catalog catalog;
    private HlsRelay relay;
    private WebmTranscoder transcoder;

    @BeforeEach void setup() throws Exception {
        catalog = mock(Catalog.class); relay = mock(HlsRelay.class);
        when(relay.start(5, "owner")).thenReturn("/api/media/private-input-token/index.m3u8");
        when(relay.start(5, "other")).thenReturn("/api/media/other-private-token/index.m3u8");
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        if (!System.getProperty("os.name").startsWith("Windows")) java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        // A real executable that immediately rejects FFmpeg's arguments; never contacts a provider.
        transcoder = new WebmTranscoder(catalog, relay, true, java, 1);
    }
    @AfterEach void close() { transcoder.close(); }
    private String token(WebmTranscoder.Selection selection) { return selection.url().split("/")[3]; }

    @Test void outputDoesNotRevealThePrivateInputTokenAndIsBoundToItsOwner() {
        var selection = transcoder.start(5, "owner");
        String token = token(selection);
        assertFalse(selection.url().contains("private-input-token"));
        assertEquals("webm", selection.mode());
        assertEquals("waiting", transcoder.status(token, "owner").state());
        assertEquals(404, assertThrows(HlsRelay.RelayException.class, () -> transcoder.status(token, "other")).status());
        assertEquals(404, assertThrows(HlsRelay.RelayException.class,
                () -> transcoder.write(token, "other", new MockHttpServletResponse())).status());
        transcoder.stop(token, "other");
        assertEquals("waiting", transcoder.status(token, "owner").state());
    }
    @Test void stopIsIdempotentAndReleasesOnlyTheOwnedRelay() {
        var selection = transcoder.start(5, "owner");
        transcoder.stop(token(selection), "owner");
        transcoder.stop(token(selection), "owner");
        verify(relay, times(1)).stop("private-input-token", "owner");
        assertThrows(HlsRelay.RelayException.class, () -> transcoder.status(token(selection), "owner"));
    }
    @Test void aNewSelectionReplacesThePreviousSelection() {
        var first = transcoder.start(5, "owner");
        var second = transcoder.start(5, "owner");
        assertNotEquals(first.url(), second.url());
        assertThrows(HlsRelay.RelayException.class, () -> transcoder.status(token(first), "owner"));
        assertEquals("waiting", transcoder.status(token(second), "owner").state());
    }
    @Test void processLimitIsCheckedBeforeAnotherRelayIsStarted() {
        transcoder.start(5, "owner");
        assertEquals(503, assertThrows(HlsRelay.RelayException.class, () -> transcoder.start(5, "other")).status());
        verify(relay, never()).start(5, "other");
    }
    @Test void ffmpegSeesOnlyTheLoopbackRelayAndNoProviderCredentials() throws Exception {
        var selection = transcoder.start(5, "owner");
        var command = transcoder.command("/api/media/private-input-token/index.m3u8");
        URI input = URI.create(command.get(command.indexOf("-i") + 1));
        assertEquals("127.0.0.1", input.getHost());
        assertEquals("http,tcp,crypto", command.get(command.indexOf("-protocol_whitelist") + 1));
        assertTrue(command.contains("libvpx")); assertTrue(command.contains("libopus"));
        URI unknown = input.resolve("/api/media/not-a-valid-token/index.m3u8");
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(unknown).build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(404, response.statusCode());
        transcoder.stop(token(selection), "owner");
        response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(input).build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(404, response.statusCode());
    }
    @Test void conversionFailureIsSanitizedAndItsSlotCanBeReused() {
        var selection = transcoder.start(5, "owner");
        var failure = assertThrows(HlsRelay.RelayException.class,
                () -> transcoder.write(token(selection), "owner", new MockHttpServletResponse()));
        assertEquals(502, failure.status());
        assertFalse(failure.getMessage().contains("private-input-token"));
        assertEquals("failed", transcoder.status(token(selection), "owner").state());
        assertNotNull(transcoder.start(5, "other"));
    }
    @Test void unknownChannelsAreRejectedBeforeAllocatingAConversion() {
        doThrow(new IllegalArgumentException()).when(catalog).requireChannel(999);
        assertThrows(IllegalArgumentException.class, () -> transcoder.start(999, "owner"));
        verify(relay, never()).start(anyLong(), anyString());
    }
}
