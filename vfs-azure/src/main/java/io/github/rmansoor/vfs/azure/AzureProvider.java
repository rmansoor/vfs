package io.github.rmansoor.vfs.azure;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.exception.ClientAuthenticationException;
import com.azure.core.http.HttpClient;
import com.azure.core.http.okhttp.OkHttpAsyncHttpClientBuilder;
import com.azure.identity.ClientSecretCredentialBuilder;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.common.StorageSharedKeyCredential;
import com.azure.storage.common.policy.RequestRetryOptions;
import com.azure.storage.common.policy.RetryPolicyType;
import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import okhttp3.OkHttpClient;
import reactor.core.publisher.Mono;

/**
 * A provider for Azure Blob Storage, and for Data Lake Storage Gen2 through its blob endpoint, on the Azure Storage Blob
 * SDK over OkHttp (no Netty).
 *
 * <p><strong>The connection.</strong> The {@linkplain VfsConnection#container() container} is the blob container, and
 * the {@linkplain VfsConnection#prefix() prefix} is a folder in it. The settings are {@code accountName} (required),
 * {@code endpoint} (a sovereign cloud, a private endpoint or Azurite; {@code https://<account>.blob.core.windows.net}
 * when empty), and for a service principal {@code tenantId} and {@code clientId}. The secrets are {@code sharedKey},
 * {@code sasToken} and {@code clientSecret}, each for its own method.</p>
 *
 * <p><strong>Authentication</strong> ({@link #authMethods()}):</p>
 * <ul>
 *   <li>{@value #AUTH_SHARED_KEY} (the default): the storage account's key. It grants everything in the account, so a
 *       connection should prefer one of the others when it can.</li>
 *   <li>{@value #AUTH_SAS}: a shared access signature, scoped to the container or the account and to a time. The
 *       provider uses it as given: a token that cannot list gives {@link VfsException.AccessDenied} on listing.</li>
 *   <li>{@value #AUTH_SERVICE_PRINCIPAL}: a Microsoft Entra ID application (tenant, client id and client secret), whose
 *       roles on the account or the container decide. The roles it needs are in the README.</li>
 * </ul>
 *
 * <p><strong>Folders.</strong> Blob storage has no folders in a flat namespace: a folder exists exactly while a blob is
 * under it, and the provider does not declare {@link Capability#NATIVE_FOLDERS}. On a storage account with a
 * hierarchical namespace (Data Lake Storage Gen2) the folders are real; the provider reads and writes through the blob
 * endpoint and has not been tried against one (the README says what is known).</p>
 *
 * <p><strong>Order of a listing.</strong> Entries come in the order of the store's names (UTF-8 byte order), in which a
 * folder sorts as its name followed by {@code /}.</p>
 *
 * <p><strong>Writing.</strong> A file of known length is uploaded from the stream in blocks of at least 8 MiB and
 * committed in one step, so it appears whole or not at all, and the largest is {@value #MAX_BLOCKS} blocks of 100 MiB
 * ({@link #maxObjectSize()}). With {@code overwrite = false} the request carries {@code If-None-Match: *}, which the
 * store checks when the blob is created: atomic ({@link Capability#CONDITIONAL_CREATE}). A file of unknown length is
 * first copied to a temporary file.</p>
 *
 * <p>Instances are thread-safe, and so are the clients they open.</p>
 */
public final class AzureProvider implements VfsProvider {

  /** The provider type, {@value}. */
  public static final String TYPE = "azure";

  /** The storage account's key. */
  public static final String AUTH_SHARED_KEY = "sharedKey";

  /** A shared access signature. */
  public static final String AUTH_SAS = "sas";

  /** A Microsoft Entra ID application with a client secret. */
  public static final String AUTH_SERVICE_PRINCIPAL = "servicePrincipal";

  /** The most blocks that a blob may have, {@value}. */
  static final int MAX_BLOCKS = 50_000;

  /** The largest block that the client stages, 100 MiB, which with {@link #MAX_BLOCKS} gives the largest file. */
  static final long MAX_BLOCK_SIZE = 100L << 20;

  private static final List<VfsField> FIELDS = List.of(
      VfsField.string("accountName", "Storage account name").asRequired(),
      VfsField.secret("sharedKey", "Account key").forAuth(AUTH_SHARED_KEY).asRequired(),
      VfsField.secret("sasToken", "SAS token").forAuth(AUTH_SAS).asRequired()
          .withHelp("The query string of a shared access signature, with or without the leading ?."),
      VfsField.string("tenantId", "Tenant ID").forAuth(AUTH_SERVICE_PRINCIPAL).asRequired(),
      VfsField.string("clientId", "Client ID").forAuth(AUTH_SERVICE_PRINCIPAL).asRequired(),
      VfsField.secret("clientSecret", "Client secret").forAuth(AUTH_SERVICE_PRINCIPAL).asRequired(),
      VfsField.string("endpoint", "Endpoint")
          .withHelp("A sovereign cloud, a private endpoint or Azurite. https://<account>.blob.core.windows.net when empty."));

  /** How long a service principal's token may take; the identity library itself waits without a limit. */
  static final Duration TOKEN_TIMEOUT = Duration.ofSeconds(60);

  private final String authorityHost;
  private final Duration tokenTimeout;

  /** Creates the provider; {@code ServiceLoader} uses this constructor. It reads no configuration and opens nothing. */
  public AzureProvider() {
    this(null, TOKEN_TIMEOUT);
  }

  /** With another Entra ID authority and token timeout, for tests (the public cloud's authority when {@code null}). */
  AzureProvider(String authorityHost, Duration tokenTimeout) {
    this.authorityHost = authorityHost;
    this.tokenTimeout = tokenTimeout;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "Azure Blob Storage / Data Lake Gen2";
  }

  @Override
  public List<VfsField> fields() {
    return FIELDS;
  }

  @Override
  public List<String> authMethods() {
    return List.of(AUTH_SHARED_KEY, AUTH_SAS, AUTH_SERVICE_PRINCIPAL);
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.CONDITIONAL_CREATE);
  }

  @Override
  public OptionalLong maxObjectSize() {
    return OptionalLong.of(MAX_BLOCKS * MAX_BLOCK_SIZE);
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(VfsProvider.super.problems(connection, secrets));
    if (!TYPE.equals(connection.type())) {
      return out;
    }
    String container = connection.container();
    if (container.isBlank()) {
      out.add("The container is the blob container's name, and is required.");
    } else if (container.indexOf('/') >= 0 || VfsPath.nameProblem(container) != null) {
      out.add("The container must be a container name: one name, without / and without characters that a path refuses.");
    }
    String account = blankToNull(connection.setting("accountName"));
    if (account != null && !account.matches("[a-z0-9]{3,24}")) {
      out.add("'accountName' must be 3 to 24 lower case letters and digits.");
    }
    String endpoint = blankToNull(connection.setting("endpoint"));
    if (endpoint != null && endpointProblem(endpoint) != null) {
      out.add("'endpoint' " + endpointProblem(endpoint));
    }
    for (String id : new String[] {"tenantId", "clientId"}) {
      String value = blankToNull(connection.setting(id));
      if (value != null && !value.matches("[A-Za-z0-9._-]{1,128}")) {
        out.add("'" + id + "' must be letters, digits, dots, dashes and underscores.");
      }
    }
    String method = connection.authMethod() == null ? AUTH_SHARED_KEY : connection.authMethod();
    if (AUTH_SERVICE_PRINCIPAL.equals(method) && endpoint != null && endpointProblem(endpoint) == null
        && endpoint.regionMatches(true, 0, "http://", 0, 7)) {
      out.add("'endpoint' must be an https address: a service principal's token is never sent over http.");
    }
    return out;
  }

  /** Why an endpoint is not usable, or {@code null}. The message never repeats the value. */
  static String endpointProblem(String endpoint) {
    URI uri;
    try {
      uri = new URI(endpoint);
    } catch (URISyntaxException e) {
      return "must be an http or https address.";
    }
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
      return "must be an http or https address with a host name.";
    }
    if (uri.getUserInfo() != null || uri.getQuery() != null) {
      return "must not carry a user name, a password or a query (a SAS token belongs with the secrets).";
    }
    return null;
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    return open(connection, secrets, MAX_BLOCKS * MAX_BLOCK_SIZE);
  }

  /** Opens with another size limit, so that a test can reach it without writing terabytes. */
  VfsClient open(VfsConnection connection, Map<String, String> secrets, long maxObjectSize) throws VfsException {
    return open(connection, secrets, maxObjectSize, List.of());
  }

  /** Opens with more HTTP pipeline policies, so that a test can make the store misbehave. */
  VfsClient open(VfsConnection connection, Map<String, String> secrets, long maxObjectSize,
                 List<com.azure.core.http.policy.HttpPipelinePolicy> policies) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a connection of type " + TYPE);
    }
    List<String> problems = problems(connection, secrets);
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("The connection is not valid: " + String.join(" ", problems));
    }
    String method = connection.authMethod() == null ? AUTH_SHARED_KEY : connection.authMethod();
    String account = connection.setting("accountName").trim();
    String endpoint = blankToNull(connection.setting("endpoint"));

    OkHttpClient ok = new OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(15))
        .readTimeout(Duration.ofMinutes(2))
        .writeTimeout(Duration.ofMinutes(2))
        .build();
    HttpClient http = new OkHttpAsyncHttpClientBuilder(ok).build();
    Scrubber scrubber = Scrubber.of(secrets);
    BlobServiceClientBuilder b = new BlobServiceClientBuilder()
        .endpoint(endpoint != null ? endpoint : "https://" + account + ".blob.core.windows.net")
        .httpClient(http)
        // 3 tries, waiting 1 s and then 2 s: a store that cannot be reached answers in seconds, not in minutes
        .retryOptions(new RequestRetryOptions(RetryPolicyType.EXPONENTIAL, 3, null, 1000L, 8000L, null));
    switch (method) {
      case AUTH_SAS -> {
        String token = secrets.get("sasToken").trim();
        scrubber = scrubber.with(token.startsWith("?") ? token.substring(1) : token).with(signatureOf(token));
        b.sasToken(token);
      }
      case AUTH_SERVICE_PRINCIPAL -> {
        ClientSecretCredentialBuilder cb = new ClientSecretCredentialBuilder()
            .tenantId(connection.setting("tenantId").trim())
            .clientId(connection.setting("clientId").trim())
            .clientSecret(secrets.get("clientSecret"))
            .httpClient(http);
        if (authorityHost != null) {
          cb.authorityHost(authorityHost);
        }
        b.credential(new TimedCredential(cb.build(), tokenTimeout));
      }
      default -> b.credential(new StorageSharedKeyCredential(account, secrets.get("sharedKey")));
    }
    policies.forEach(b::addPolicy);
    BlobContainerClient container = b.buildClient().getBlobContainerClient(connection.container());
    return new AzureVfsClient(container, connection.prefix(), scrubber, maxObjectSize, () -> {
      ok.dispatcher().executorService().shutdown();
      ok.connectionPool().evictAll();
    });
  }

  /**
   * A credential whose token requests end after a time. The identity library waits for its authority without a limit,
   * so an authority that cannot be reached would hold the caller's thread forever.
   */
  static final class TimedCredential implements TokenCredential {
    private final TokenCredential inner;
    private final Duration timeout;

    TimedCredential(TokenCredential inner, Duration timeout) {
      this.inner = inner;
      this.timeout = timeout;
    }

    @Override
    public Mono<AccessToken> getToken(TokenRequestContext request) {
      return inner.getToken(request).timeout(timeout, Mono.error(() -> new ClientAuthenticationException(
          "No token from Microsoft Entra ID within " + timeout.toSeconds() + " seconds.", null)));
    }

    @Override
    public AccessToken getTokenSync(TokenRequestContext request) {
      return getToken(request).block();
    }
  }

  /** The value of the {@code sig} parameter of a SAS token, raw and decoded: the part that proves the right to use it. */
  private static String[] signatureOf(String token) {
    List<String> out = new ArrayList<>();
    for (String pair : token.replaceFirst("^\\?", "").split("&")) {
      if (pair.startsWith("sig=")) {
        String raw = pair.substring(4);
        out.add(raw);
        out.add(java.net.URLDecoder.decode(raw, java.nio.charset.StandardCharsets.UTF_8));
      }
    }
    return out.toArray(new String[0]);
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }
}
