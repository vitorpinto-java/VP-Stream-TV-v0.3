package webvp.pt.streamtv;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CatalogTest {
 @Test void demoWorks(){var c=new Catalog(true,"","","","",false,"BMG4440",new ObjectMapper());assertTrue(c.load().demo());assertEquals(1,c.load().channels().size());assertEquals("/media/demo.mp4",c.playback(1));assertEquals("",c.playback(2));}
 @Test void buildsEncodedBackendUrl(){var c=new Catalog(false,"https://example.invalid","user/name","pass?word","",false,"BMG4440",new ObjectMapper());assertEquals("https://example.invalid/live/user%2Fname/pass%3Fword/7.m3u8",c.playback(7));}
 @Test void missingConfiguration(){var c=new Catalog(false,"","","","",false,"BMG4440",new ObjectMapper());assertThrows(IllegalStateException.class,c::load);}
 @Test void playbackTemplate(){var c=new Catalog(false,"","","","https://example.invalid/live/{id}.m3u8",false,"BMG4440",new ObjectMapper());assertEquals("https://example.invalid/live/7.m3u8",c.playback(7));}
 @Test void httpRequiresOptIn(){var c=new Catalog(false,"http://example.invalid:8080","user","secret","",false,"BMG4440",new ObjectMapper());assertTrue(assertThrows(IllegalStateException.class,c::load).getMessage().contains("vp.allow-http"));}
 @Test void invalidBaseRejectsEndpointPath(){var c=new Catalog(false,"http://example.invalid:8080/player_api.php","user","secret","",true,"BMG4440",new ObjectMapper());assertTrue(assertThrows(IllegalStateException.class,c::load).getMessage().contains("endereço base"));}
 @Test void httpPlaybackRequiresOptIn(){var c=new Catalog(false,"http://example.invalid:8080","user","secret","http://example.invalid/live/{id}.m3u8",false,"BMG4440",new ObjectMapper());assertThrows(IllegalStateException.class,()->c.playback(7));}
}
