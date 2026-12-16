package io.github.rmansoor.vfs.gcs;

import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.cloud.http.HttpTransportOptions;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;
import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A provider for Google Cloud Storage, on Google's storage SDK over its HTTP transport (the JSON API; no gRPC).
 *
 * <p><strong>The connection.</strong> The {@linkplain VfsConnection#container() container} is the bucket, and the
 * {@linkplain VfsConnection#prefix() prefix} is a folder in it. The one setting is {@code endpoint} (a private endpoint
 * or an emulator; Google's when empty). The one secret is {@code serviceAccountKey}, the JSON key file of a service
 * account.</p>
 *
 * <p><strong>Authentication</strong> is {@value #AUTH_SERVICE_ACCOUNT} only, as in the data-access cloud connections.
 * The key must be a service account key ({@code "type": "service_account"}). Google's general credential loader also
 * accepts "external account" files, whose content makes the server fetch addresses or run commands; such files, user
 * credentials and the server's own Application Default Credentials are not accepted.</p>
 *
 * <p><strong>Folders.</strong> A flat namespace: a folder exists exactly while an object is under it, and the provider
 * does not declare {@link Capability#NATIVE_FOLDERS}. An object whose name ends in {@code /} (a folder marker, as the
 * Cloud Console makes) is a folder, not a file.</p>
 *
 * <p><strong>Order of a listing.</strong> The store's order of names (UTF-8 bytes), in which a folder sorts as its name
 * followed by {@code /}.</p>
 *
 * <p><strong>Writing.</strong> A resumable upload, published when it completes, so a file appears whole or not at all;
 * the largest is 5 TiB ({@link #maxObjectSize()}). With {@code overwrite = false} the upload carries
 * {@code ifGenerationMatch=0}, which the store checks when it publishes: atomic ({@link Capability#CONDITIONAL_CREATE}).</p>
 *
 * <p>Instances are thread-safe, and so are the clients they open.</p>
 */
public final class GcsProvider implements VfsProvider {

  /** The provider type, {@value}. */
  public static final String TYPE = "gcs";

  /** A service account's JSON key. */
  public static final String AUTH_SERVICE_ACCOUNT = "serviceAccount";

  /** The largest object, 5 TiB. */
  static final long MAX_OBJECT_SIZE = 5L << 40;

  private static final List<VfsField> FIELDS = List.of(
      VfsField.secret("serviceAccountKey", "Service account key (JSON)").ofType(VfsField.Type.TEXT).asRequired()
          .withHelp("The JSON key file of a service account, as Google Cloud's console downloads it."),
      VfsField.string("endpoint", "Endpoint")
          .withHelp("A private endpoint or an emulator, such as https://storage.example.internal. Google's when empty."));

  /** Creates the provider; {@code ServiceLoader} uses this constructor. It reads no configuration and opens nothing. */
  public GcsProvider() {
    // nothing to set up: every setting comes with the connection
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "Google Cloud Storage";
  }

  @Override
  public List<VfsField> fields() {
    return FIELDS;
  }

  @Override
  public List<String> authMethods() {
    return List.of(AUTH_SERVICE_ACCOUNT);
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.CONDITIONAL_CREATE);
  }

  @Override
  public OptionalLong maxObjectSize() {
    return OptionalLong.of(MAX_OBJECT_SIZE);
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(VfsProvider.super.problems(connection, secrets));
    if (!TYPE.equals(connection.type())) {
      return out;
    }
    String bucket = connection.container();
    if (bucket.isBlank()) {
      out.add("The container is the bucket's name, and is required.");
    } else if (bucket.indexOf('/') >= 0 || VfsPath.nameProblem(bucket) != null) {
      out.add("The container must be a bucket name: one name, without / and without characters that a path refuses.");
    }
    String endpoint = blankToNull(connection.setting("endpoint"));
    if (endpoint != null && endpointProblem(endpoint) != null) {
      out.add("'endpoint' " + endpointProblem(endpoint));
    }
    String key = secrets.get("serviceAccountKey");
    if (key != null && !key.isBlank()) {
      try {
        credentials(key);
      } catch (VfsException e) {
        out.add(e.getMessage());
      }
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
      return "must not carry a user name, a password or a query.";
    }
    return null;
  }

  /**
   * The credentials of a service account key. Only a service account key: {@code fromStream} of this class refuses every
   * other type, and the messages never repeat the key.
   */
  static ServiceAccountCredentials credentials(String json) throws VfsException {
    try {
      return ServiceAccountCredentials.fromStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    } catch (IOException | RuntimeException e) {
      throw new VfsException.AccessDenied("The service account key isn't a Google service account key (JSON).");
    }
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    return open(connection, secrets, MAX_OBJECT_SIZE);
  }

  /** Opens with another size limit, so that a test can reach it without writing terabytes. */
  VfsClient open(VfsConnection connection, Map<String, String> secrets, long maxObjectSize) throws VfsException {
    return open(connection, secrets, maxObjectSize, java.util.function.UnaryOperator.identity());
  }

  /** Opens with the SDK client passed through {@code wrap}, so that a test can make the store misbehave. */
  VfsClient open(VfsConnection connection, Map<String, String> secrets, long maxObjectSize,
                 java.util.function.UnaryOperator<Storage> wrap) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a connection of type " + TYPE);
    }
    String json = secrets.get("serviceAccountKey");
    Scrubber scrubber = Scrubber.of(secrets);
    ServiceAccountCredentials creds = credentials(json == null ? "" : json);
    scrubber = scrubber.with(creds.getPrivateKeyId()).with(privateKeyForms(creds));
    List<String> problems = problems(connection, secrets);
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("The connection is not valid: " + String.join(" ", problems));
    }
    StorageOptions.Builder b = StorageOptions.http()
        .setCredentials(creds)
        .setProjectId(creds.getProjectId())
        .setTransportOptions(HttpTransportOptions.newBuilder().setConnectTimeout(15_000).setReadTimeout(120_000).build());
    String endpoint = blankToNull(connection.setting("endpoint"));
    if (endpoint != null) {
      b.setHost(endpoint);
    }
    Storage storage = wrap.apply(b.build().getService());
    return new GcsVfsClient(storage, connection.container(), connection.prefix(), scrubber, maxObjectSize);
  }

  /** The private key as text, whole and in the 64-character lines of its PEM form, so that no message can carry it. */
  private static String[] privateKeyForms(ServiceAccountCredentials creds) {
    List<String> out = new ArrayList<>();
    if (creds.getPrivateKey() != null && creds.getPrivateKey().getEncoded() != null) {
      String b64 = Base64.getEncoder().encodeToString(creds.getPrivateKey().getEncoded());
      out.add(b64);
      for (int i = 0; i < b64.length(); i += 64) {
        String line = b64.substring(i, Math.min(b64.length(), i + 64));
        if (line.length() >= 16) {
          out.add(line);
        }
      }
    }
    return out.toArray(new String[0]);
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }
}
