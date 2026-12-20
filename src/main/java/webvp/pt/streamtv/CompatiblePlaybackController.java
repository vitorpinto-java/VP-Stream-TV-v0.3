package webvp.pt.streamtv;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api/compatible")
public class CompatiblePlaybackController {
    private final WebmTranscoder transcoder;
    private final ObjectMapper json;
    public CompatiblePlaybackController(WebmTranscoder transcoder, ObjectMapper json) {
        this.transcoder = transcoder; this.json = json;
    }
    @GetMapping("/play/{id}") public ResponseEntity<?> play(@PathVariable long id, HttpSession session) {
        try { return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(transcoder.start(id, session.getId())); }
        catch (HlsRelay.RelayException exception) { return ResponseEntity.status(exception.status()).body(Map.of("error", exception.getMessage())); }
        catch (IllegalArgumentException exception) { return ResponseEntity.status(404).body(Map.of("error", "Canal desconhecido.")); }
    }
    @GetMapping("/{token}/live.webm") public void video(@PathVariable String token, HttpSession session, HttpServletResponse response) throws IOException {
        try { transcoder.write(token, session.getId(), response); }
        catch (HlsRelay.RelayException exception) {
            if (!response.isCommitted()) {
                response.reset(); response.setStatus(exception.status());
                response.setContentType("application/json"); response.setHeader("Cache-Control", "private, no-store");
                json.writeValue(response.getOutputStream(), Map.of("error", exception.getMessage()));
            }
        }
    }
    @GetMapping("/{token}/status") public ResponseEntity<?> status(@PathVariable String token, HttpSession session) {
        try { return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(transcoder.status(token, session.getId())); }
        catch (HlsRelay.RelayException exception) { return ResponseEntity.status(exception.status()).body(Map.of("error", exception.getMessage())); }
    }
    @GetMapping("/{token}/stop") public ResponseEntity<Void> stop(@PathVariable String token, HttpSession session) {
        transcoder.stop(token, session.getId());
        return ResponseEntity.noContent().header("Cache-Control", "private, no-store").build();
    }
}
