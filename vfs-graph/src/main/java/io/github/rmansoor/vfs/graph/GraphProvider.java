package io.github.rmansoor.vfs.graph;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsProvider;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * SharePoint document libraries and OneDrive drives through Microsoft Graph (CWBA-1085), over the JDK's HTTP client.
 *
 * <p>The container is the <strong>drive id</strong> (a document library's or a OneDrive's, as Graph gives it, such as
 * {@code b!...}); the prefix is a folder in the drive. The app signs in as itself (client credentials) with an app
 * registration of Microsoft Entra: settings {@code tenant}, {@code clientId} and {@code cloud}; the secret is
 * {@code clientSecret} (method {@value #AUTH_SECRET}) or {@code certificate}, a PEM text with the RSA private key and its
 * certificate (method {@value #AUTH_CERTIFICATE}). No setting names a host: the token goes only to the Microsoft Entra
 * and Graph endpoints of the chosen cloud.</p>
 *
 * <p>Folders are the drive's own ({@link Capability#NATIVE_FOLDERS}). A write without overwrite sends
 * {@code @microsoft.graph.conflictBehavior=fail}, so of two creators exactly one wins ({@link Capability#CONDITIONAL_CREATE}).
 * Files over 4 MiB go through an upload session. {@link #open} signs in and checks that the drive exists, so wrong
 * credentials are {@link VfsException.AccessDenied} and a missing drive {@link VfsException.NotFound} of the container
 * from there. Throttling (429, and 502/503/504) is retried after {@code Retry-After},
 * then reported as {@link VfsException.Unavailable}.</p>
 */
public final class GraphProvider implements VfsProvider {

  /** The type of the connections. */
  public static final String TYPE = "graph";
  /** Sign in with the app registration's client secret. */
  public static final String AUTH_SECRET = "secret";
  /** Sign in with a certificate registered for the app: a client assertion signed with its key. */
  public static final String AUTH_CERTIFICATE = "certificate";
  /** The clouds and their endpoints. */
  public static final List<String> CLOUDS = List.of("global", "usgov", "usgov-dod", "china");
  /** The largest file SharePoint and OneDrive take: 250 GB. */
  static final long MAX_OBJECT_SIZE = 250L * 1024 * 1024 * 1024;

  private static final String GUID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
  private static final String DOMAIN = "(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+";
  private static final String DRIVE_ID = "[A-Za-z0-9!_-]{1,200}";

  private static final List<VfsField> FIELDS = List.of(
      VfsField.string("tenant", "Tenant").asRequired().withHelp("The directory (tenant) id of Microsoft Entra, or a "
          + "domain of the tenant such as contoso.onmicrosoft.com."),
      VfsField.string("clientId", "Application (client) id").asRequired().withHelp("The app registration's "
          + "application (client) id."),
      VfsField.choice("cloud", "Cloud", CLOUDS).withDefault("global").withHelp("global: Microsoft 365; usgov: GCC High; "
          + "usgov-dod: DoD; china: operated by 21Vianet."),
      VfsField.secret("clientSecret", "Client secret").forAuth(AUTH_SECRET).asRequired().withHelp("A client secret of "
          + "the app registration (its value, not its id)."),
      VfsField.secret("certificate", "Certificate and private key (PEM)").ofType(VfsField.Type.TEXT)
          .forAuth(AUTH_CERTIFICATE).asRequired().withHelp("The RSA private key (PKCS #8, not encrypted) and its "
              + "certificate, both as PEM. Upload the certificate (without the key) to the app registration."));

  private final GraphHttp.Endpoints endpointsOverride;
  private final GraphHttp.Tuning tuning;

  /** The provider, with Microsoft's endpoints. */
  public GraphProvider() {
    this(null, GraphHttp.Tuning.DEFAULT);
  }

  /** For tests: other endpoints (a stub) for every cloud, and other waits and sizes. */
  GraphProvider(GraphHttp.Endpoints endpointsOverride, GraphHttp.Tuning tuning) {
    this.endpointsOverride = endpointsOverride;
    this.tuning = tuning;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "SharePoint and OneDrive (Microsoft Graph)";
  }

  @Override
  public List<VfsField> fields() {
    return FIELDS;
  }

  @Override
  public List<String> authMethods() {
    return List.of(AUTH_SECRET, AUTH_CERTIFICATE);
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.NATIVE_FOLDERS, Capability.CONDITIONAL_CREATE);
  }

  @Override
  public OptionalLong maxObjectSize() {
    return OptionalLong.of(MAX_OBJECT_SIZE);
  }

  /**
   * The Microsoft Entra and Graph endpoints of a cloud.
   *
   * @param cloud one of {@link #CLOUDS}; null or blank for {@code global}
   * @return the endpoints
   */
  static GraphHttp.Endpoints endpointsFor(String cloud) {
    String c = cloud == null || cloud.isBlank() ? "global" : cloud.strip().toLowerCase(Locale.ROOT);
    return switch (c) {
      case "usgov" -> new GraphHttp.Endpoints(URI.create("https://login.microsoftonline.us"), URI.create("https://graph.microsoft.us/v1.0"));
      case "usgov-dod" -> new GraphHttp.Endpoints(URI.create("https://login.microsoftonline.us"), URI.create("https://dod-graph.microsoft.us/v1.0"));
      case "china" -> new GraphHttp.Endpoints(URI.create("https://login.chinacloudapi.cn"), URI.create("https://microsoftgraph.chinacloudapi.cn/v1.0"));
      case "global" -> new GraphHttp.Endpoints(URI.create("https://login.microsoftonline.com"), URI.create("https://graph.microsoft.com/v1.0"));
      default -> throw new IllegalArgumentException("not a cloud: one of " + CLOUDS);
    };
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(VfsProvider.super.problems(connection, secrets));
    if (!TYPE.equals(connection.type())) {
      return out;
    }
    if (!connection.container().matches(DRIVE_ID)) {
      out.add("The container must be a drive id as Microsoft Graph gives it (such as b!...): letters, digits, !, _ and -.");
    }
    String tenant = connection.setting("tenant");
    if (tenant != null && !tenant.isBlank()) {
      String t = tenant.strip();
      if (List.of("common", "organizations", "consumers").contains(t.toLowerCase(Locale.ROOT))) {
        out.add("'tenant' must name one tenant (its id or a domain): common, organizations and consumers don't work for "
            + "an app that signs in on its own.");
      } else if (!t.matches(GUID) && !t.matches(DOMAIN)) {
        out.add("'tenant' must be a tenant id (a GUID) or a domain of the tenant.");
      }
    }
    String clientId = connection.setting("clientId");
    if (clientId != null && !clientId.isBlank() && !clientId.strip().matches(GUID)) {
      out.add("'clientId' must be the application (client) id, a GUID.");
    }
    String method = connection.authMethod() == null ? AUTH_SECRET : connection.authMethod();
    String pem = secrets.get("certificate");
    if (AUTH_CERTIFICATE.equals(method) && pem != null && !pem.isBlank()) {
      try {
        Certificates.parse(pem);
      } catch (IllegalArgumentException e) {
        out.add("'certificate' " + e.getMessage());
      }
    }
    return out;
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a connection of type " + TYPE);
    }
    List<String> problems = problems(connection, secrets);
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("The connection is not valid: " + String.join(" ", problems));
    }
    Scrubber scrubber = Scrubber.of(secrets);
    String method = connection.authMethod() == null ? AUTH_SECRET : connection.authMethod();
    String clientId = connection.setting("clientId").strip();
    GraphHttp.Credential credential;
    if (AUTH_CERTIFICATE.equals(method)) {
      Certificates.KeyAndCertificate kc = Certificates.parse(secrets.get("certificate"));
      if (kc.certificate().getNotAfter().toInstant().isBefore(Instant.now())) {
        throw new VfsException.AccessDenied("The certificate expired on " + kc.certificate().getNotAfter().toInstant()
            + ": make a new one and register it for the app.");
      }
      credential = tokenUrl -> Map.of(
          "client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer",
          "client_assertion", Certificates.assertion(kc, clientId, tokenUrl, Instant.now()));
    } else {
      String secret = secrets.get("clientSecret");
      credential = tokenUrl -> Map.of("client_secret", secret);
    }
    GraphHttp.Endpoints endpoints = endpointsOverride != null ? endpointsOverride : endpointsFor(connection.setting("cloud"));
    GraphHttp http = new GraphHttp(endpoints, tuning, connection.setting("tenant").strip(), clientId, credential, scrubber);
    GraphVfsClient client = new GraphVfsClient(http, connection.container(), connection.prefix(), MAX_OBJECT_SIZE);
    try {
      client.checkDrive();                                 // signs in; a missing drive is known now, as the container
      return client;
    } catch (VfsException | RuntimeException e) {
      client.close();
      throw e;
    }
  }
}
