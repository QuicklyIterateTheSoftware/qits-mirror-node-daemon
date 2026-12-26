package eu.wohlben.qits.mirrornode;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.http.HttpClient;
import org.junit.jupiter.api.Test;

/** qits-5360: one HTTP/1.1 connection per concurrent request, not one multiplexed HTTP/2 connection. */
class HttpVersionTest {

  @Test
  void artifactsProxyClientSpeaksHttp11() {
    assertEquals(HttpClient.Version.HTTP_1_1, ArtifactsProxy.client().version());
  }

  @Test
  void sharedClientSpeaksHttp11() {
    assertEquals(HttpClient.Version.HTTP_1_1, Main.httpClient().version());
  }
}
