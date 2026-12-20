package webvp.pt.streamtv;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;

/** Output shared by the authenticated relay and the private FFmpeg input server. */
interface RelayOutput {
    void setHeader(String name, String value);
    void setStatus(int status);
    void setContentLengthLong(long length);
    OutputStream getOutputStream() throws IOException;
    default void setContentType(String type) { setHeader("Content-Type", type); }
    default void setContentLength(int length) { setContentLengthLong(length); }

    static RelayOutput servlet(HttpServletResponse response) {
        return new RelayOutput() {
            public void setHeader(String name, String value) { response.setHeader(name, value); }
            public void setStatus(int status) { response.setStatus(status); }
            public void setContentLengthLong(long length) { response.setContentLengthLong(length); }
            public OutputStream getOutputStream() throws IOException { return response.getOutputStream(); }
        };
    }
}
