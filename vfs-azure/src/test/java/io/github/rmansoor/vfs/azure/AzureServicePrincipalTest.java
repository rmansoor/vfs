package io.github.rmansoor.vfs.azure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The service principal method, as far as it can be tried without Microsoft Entra ID: the credential is built from the
 * connection, asks the authority for a token, and a failure of that ends in time, as a {@code VfsException} that
 * carries no secret. The authority is an address where nothing listens, so no real tenant is contacted. Needs no Docker.
 */
class AzureServicePrincipalTest {

  private static final String CLIENT_SECRET = "client~secret-value-0123456789";

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void anAuthorityThatCannotBeReachedEndsInTimeWithoutTheClientSecret() throws Exception {
    // nothing listens on port 9; without the provider's own timeout the identity library would wait forever
    AzureProvider provider = new AzureProvider("https://127.0.0.1:9/", Duration.ofSeconds(5));
    VfsConnection c = new VfsConnection("azure", "sp", "box", VfsPath.ROOT, "servicePrincipal",
        Map.of("accountName", "myaccount", "tenantId", "my-tenant", "clientId", "my-client", "endpoint", "https://127.0.0.1:9"));
    long start = System.nanoTime();
    try (VfsClient client = provider.open(c, Map.of("clientSecret", CLIENT_SECRET))) {
      VfsException e = assertThrows(VfsException.AccessDenied.class, client::probe);
      StringWriter w = new StringWriter();
      e.printStackTrace(new PrintWriter(w));
      String all = e + "\n" + w;
      assertFalse(all.contains(CLIENT_SECRET), all);
      assertEquals(null, e.getCause());
    }
    long seconds = (System.nanoTime() - start) / 1_000_000_000L;
    assertTrue(seconds < 90, "the call ended after " + seconds + " s (5 s for each of at most 3 tries, and the waits between)");
  }

  @Test
  void theDefaultTimeoutIsAMinute() {
    assertEquals(Duration.ofSeconds(60), AzureProvider.TOKEN_TIMEOUT);
  }
}
