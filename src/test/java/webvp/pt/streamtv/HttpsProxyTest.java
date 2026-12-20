package webvp.pt.streamtv;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "vp.demo=true",
        "spring.security.user.name=proxy-test-user",
        "spring.security.user.password=proxy-test-password"
})
class HttpsProxyTest {
    @LocalServerPort int port;

    private String request(String path, String host, boolean forwardedHttps) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            String headers = "GET " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nAccept: text/html\r\nConnection: close\r\n"
                    + (forwardedHttps ? "X-Forwarded-Proto: https\r\n" : "") + "\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void preservesHttpsInLoginRedirectBehindLocalProxy() throws IOException {
        String response = request("/", "tv.webvp.pt", true);
        assertTrue(response.startsWith("HTTP/1.1 302"));
        assertTrue(response.contains("Location: https://tv.webvp.pt/login\r\n"), response);
        assertFalse(response.contains("Location: http://"));
    }

    @Test void marksSessionCookieSecureForHttpsProxyRequests() throws IOException {
        String response = request("/login", "tv.webvp.pt", true);
        assertTrue(response.startsWith("HTTP/1.1 200"));
        String cookie = response.lines().filter(line -> line.startsWith("Set-Cookie: JSESSIONID="))
                .findFirst().orElseThrow();
        assertTrue(cookie.contains("; Secure"));
        assertTrue(cookie.contains("; HttpOnly"));
        assertTrue(response.contains("Strict-Transport-Security:"));
        assertTrue(response.contains("action=\"/login\""));
    }

    @Test void keepsDirectLocalHttpAccessWorking() throws IOException {
        String response = request("/", "127.0.0.1:" + port, false);
        assertTrue(response.startsWith("HTTP/1.1 302"));
        assertTrue(response.contains("Location: http://127.0.0.1:" + port + "/login\r\n"));
    }
}
