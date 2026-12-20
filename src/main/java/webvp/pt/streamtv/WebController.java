package webvp.pt.streamtv;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
@Controller
public class WebController {
    private final Catalog catalog;
    private final HlsRelay relay;
    private final ObjectMapper json;
    public WebController(Catalog catalog, HlsRelay relay, ObjectMapper json) {
        this.catalog=catalog; this.relay=relay; this.json=json;
    }
    @GetMapping("/") public String home(){return "index";}
    @GetMapping("/api/catalog") @ResponseBody public ResponseEntity<?> catalog(){
        try {return ResponseEntity.ok(catalog.load());}
        catch(IllegalStateException ex){return ResponseEntity.status(502).body(Map.of("error",ex.getMessage()));}
    }
    @GetMapping("/api/play/{id}") @ResponseBody public ResponseEntity<?> play(@PathVariable long id, HttpSession session){
        try {
            return ResponseEntity.ok().header("Cache-Control", "private, no-store")
                    .body(Map.of("url", relay.start(id, session.getId())));
        } catch (HlsRelay.RelayException ex) {
            return ResponseEntity.status(ex.status()).body(Map.of("error", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(404).body(Map.of("error", "Canal desconhecido ou configuração inválida."));
        } catch (RuntimeException ex){return ResponseEntity.status(400).body(Map.of("error","Configuração de reprodução inválida."));}
    }

    @GetMapping("/api/media/{token}/{name}")
    public void media(@PathVariable String token, @PathVariable String name, HttpSession session,
                      HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            relay.write(token, name, session.getId(), request.getHeader("Range"), response);
        } catch (HlsRelay.RelayException ex) {
            if (!response.isCommitted()) {
                response.reset();
                response.setStatus(ex.status());
                response.setHeader("Cache-Control", "private, no-store");
                if (ex.upstreamStatus() != 0)
                    response.setHeader("X-Upstream-Status", Integer.toString(ex.upstreamStatus()));
                response.setContentType("application/json");
                response.setCharacterEncoding("UTF-8");
                json.writeValue(response.getOutputStream(), Map.of("error", ex.getMessage()));
            }
        }
    }
}
