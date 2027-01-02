package io.github.rmansoor.vfs.graph;

import io.github.rmansoor.vfs.testkit.TestRoot;
import java.util.Map;
import java.util.Optional;

/**
 * The contract kit against the scripted Graph, signing in with a certificate: the provider signs a client assertion with
 * the key, and the stub checks it against the registered certificate as Entra does.
 */
class GraphCertificateContractTest extends GraphContractTest {

  static {
    STUB.certificate = TestCertificates.good().certificate();
  }

  @Override
  protected String authMethod() {
    return GraphProvider.AUTH_CERTIFICATE;
  }

  @Override
  protected Map<String, String> secrets() {
    return Map.of("certificate", TestCertificates.good().pem());
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("certificate", TestCertificates.other().pem()));   // a key Entra doesn't know
  }
}
