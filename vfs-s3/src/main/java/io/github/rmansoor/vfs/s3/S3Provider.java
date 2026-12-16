package io.github.rmansoor.vfs.s3;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsPreset;
import io.github.rmansoor.vfs.VfsProvider;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

/**
 * A provider for Amazon S3 and for stores that speak its API (MinIO, Wasabi, Cloudflare R2, Backblaze B2, IBM Cloud
 * Object Storage, Oracle OCI Object Storage, and others), on the AWS SDK for Java 2.x over the JDK's own HTTP client.
 *
 * <p><strong>The connection.</strong> The {@linkplain VfsConnection#container() container} is the bucket, and the
 * {@linkplain VfsConnection#prefix() prefix} is a folder inside it. The settings are listed by {@link #fields()}:
 * {@code accessKey}, {@code region} (default {@code us-east-1}), {@code endpoint} (an S3-compatible store or an
 * emulator; empty for Amazon) and {@code pathStyleAccess}. The secrets are {@code secretKey} and
 * {@code sessionToken}.</p>
 *
 * <p><strong>Authentication</strong> ({@link #authMethods()}):</p>
 * <ul>
 *   <li>{@value #AUTH_KEYS} (the default): an access key (a setting) with its secret key and, for temporary
 *       credentials, a session token.</li>
 *   <li>{@value #AUTH_IAM}: <em>the identity of the server</em>. The SDK's default credential chain: the environment
 *       variables and system properties of the server process, the profile files of its user, a web identity token, and
 *       the role of the container, instance or task it runs on. <strong>Warning:</strong> every user who may use such a
 *       connection acts with the server's identity, and gets whatever that identity may do, in every bucket, not only the
 *       connection's. A host must allow this method to administrators only, and give the server's role the least
 *       permissions that its connections need. Where the server has no identity, the first call is
 *       {@link VfsException.AccessDenied}.</li>
 * </ul>
 *
 * <p><strong>S3-compatible stores.</strong> With an endpoint the client uses path-style addresses unless
 * {@code pathStyleAccess} says otherwise, and asks for checksums only where the API requires them (several stores refuse
 * the newer ones). {@link #presets()} lists the settings of six such stores.</p>
 *
 * <p><strong>Folders.</strong> S3 has no folders: a folder exists exactly while an object is under it, and the provider
 * does not declare {@link Capability#NATIVE_FOLDERS}. An object whose key ends in {@code /} (the folder marker that some
 * consoles make) is not listed as a file, and its folder is listed. Names that {@link VfsPath} refuses (a {@code :}, a
 * {@code %}, a trailing space...) cannot be addressed, so they are left out of listings.</p>
 *
 * <p><strong>Order of a listing.</strong> Entries come in the order of the store's keys (UTF-8 byte order), in which a
 * folder sorts as its name followed by {@code /}. So a folder {@code a} comes after a file {@code a.txt} ({@code '.'} is
 * before {@code '/'}), where an order by plain name would put it first.</p>
 *
 * <p><strong>Writing.</strong> A file is one {@code PutObject} request, so it is published whole or not at all, and
 * the largest is 5 GiB ({@link #maxObjectSize()}). With {@code overwrite = false} the request carries
 * {@code If-None-Match: *}: the store refuses it when the key exists, atomically (Amazon S3 and MinIO do). That is
 * {@link Capability#CONDITIONAL_CREATE}. A store that answers {@code 501 Not Implemented} to the header does not make
 * the create atomic: the client then checks, then writes, which is <em>best effort</em> and can lose a race between two
 * writers. It remembers the answer for the life of the client.</p>
 *
 * <p>Instances are thread-safe, and so are the clients they open.</p>
 */
public final class S3Provider implements VfsProvider {

  /** The provider type, {@value}. */
  public static final String TYPE = "s3";

  /** Access keys: an access key, a secret key, and a session token for temporary credentials. */
  public static final String AUTH_KEYS = "keys";

  /** The server's own identity (the SDK's default credential chain). Read the warning of {@link S3Provider}. */
  public static final String AUTH_IAM = "iam";

  /** The largest file that one request can write, 5 GiB. */
  static final long MAX_OBJECT_SIZE = 5L << 30;

  private static final String DEFAULT_REGION = "us-east-1";

  private static final List<VfsField> FIELDS = List.of(
      VfsField.string("accessKey", "Access key").forAuth(AUTH_KEYS).asRequired(),
      VfsField.secret("secretKey", "Secret key").forAuth(AUTH_KEYS).asRequired(),
      VfsField.secret("sessionToken", "Session token").forAuth(AUTH_KEYS)
          .withHelp("For temporary credentials only."),
      VfsField.string("region", "Region").withDefault(DEFAULT_REGION)
          .withHelp("The bucket's region. S3-compatible stores that ignore it accept any value; R2 uses \"auto\"."),
      VfsField.string("endpoint", "Endpoint")
          .withHelp("The address of an S3-compatible store or an emulator, such as https://s3.us-east-1.wasabisys.com. Empty for Amazon S3."),
      VfsField.choice("pathStyleAccess", "Path-style addresses", List.of("true", "false"))
          .withHelp("With an endpoint the default is true. Amazon S3 and some stores need false."));

  /** The S3-compatible stores offered as presets: endpoint templates as each vendor documents them. */
  private static final List<VfsPreset> PRESETS = List.of(
      new VfsPreset("minio", "MinIO", Map.of("endpoint", "http://{host}:9000", "region", "us-east-1", "pathStyleAccess", "true")),
      new VfsPreset("wasabi", "Wasabi", Map.of("endpoint", "https://s3.{region}.wasabisys.com", "region", "us-east-1", "pathStyleAccess", "false")),
      new VfsPreset("r2", "Cloudflare R2",
          Map.of("endpoint", "https://{account}.r2.cloudflarestorage.com", "region", "auto", "pathStyleAccess", "true")),
      new VfsPreset("b2", "Backblaze B2",
          Map.of("endpoint", "https://s3.{region}.backblazeb2.com", "region", "us-west-004", "pathStyleAccess", "false")),
      new VfsPreset("ibm", "IBM Cloud Object Storage",
          Map.of("endpoint", "https://s3.{region}.cloud-object-storage.appdomain.cloud", "region", "us-south", "pathStyleAccess", "false")),
      new VfsPreset("oci", "Oracle OCI Object Storage",
          Map.of("endpoint", "https://{namespace}.compat.objectstorage.{region}.oraclecloud.com", "region", "us-ashburn-1",
              "pathStyleAccess", "true")));

  /** Creates the provider; {@code ServiceLoader} uses this constructor. It reads no configuration and opens nothing. */
  public S3Provider() {
    // nothing to set up: every setting comes with the connection
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "Amazon S3 and S3-compatible";
  }

  @Override
  public List<VfsField> fields() {
    return FIELDS;
  }

  @Override
  public List<String> authMethods() {
    return List.of(AUTH_KEYS, AUTH_IAM);
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.CONDITIONAL_CREATE);
  }

  @Override
  public List<VfsPreset> presets() {
    return PRESETS;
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
    String region = blankToNull(connection.setting("region"));
    if (region != null && !region.matches("[A-Za-z0-9-]{1,40}")) {
      out.add("'region' must be letters, digits and -, such as us-east-1.");
    }
    return out;
  }

  /** Why an endpoint is not usable, or {@code null}. The message never repeats the value. */
  static String endpointProblem(String endpoint) {
    if (endpoint.indexOf('{') >= 0 || endpoint.indexOf('}') >= 0) {
      return "still has a placeholder such as {host}; fill in the preset's endpoint.";
    }
    URI uri;
    try {
      uri = new URI(endpoint);
    } catch (java.net.URISyntaxException e) {
      return "must be an http or https address.";
    }
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
      return "must be an http or https address with a host name.";
    }
    if (uri.getUserInfo() != null) {
      return "must not carry a user name or password; they belong with the secrets.";
    }
    return null;
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    return open(connection, secrets, MAX_OBJECT_SIZE);
  }

  /** Opens with another size limit, so that a test can reach it without writing 5 GiB. */
  VfsClient open(VfsConnection connection, Map<String, String> secrets, long maxObjectSize) throws VfsException {
    return open(connection, secrets, maxObjectSize, java.util.function.UnaryOperator.identity());
  }

  /** Opens with the SDK client passed through {@code wrap}, so that a test can make the store misbehave. */
  VfsClient open(VfsConnection connection, Map<String, String> secrets, long maxObjectSize,
                 java.util.function.UnaryOperator<S3Client> wrap) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a connection of type " + TYPE);
    }
    List<String> problems = problems(connection, secrets);
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("The connection is not valid: " + String.join(" ", problems));
    }
    String method = connection.authMethod() == null ? AUTH_KEYS : connection.authMethod();
    String endpoint = blankToNull(connection.setting("endpoint"));
    String region = blankToNull(connection.setting("region"));
    String pathStyle = blankToNull(connection.setting("pathStyleAccess"));

    S3ClientBuilder b = S3Client.builder()
        .httpClient(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(15)).socketTimeout(Duration.ofSeconds(120)).build())
        .region(Region.of(region == null ? DEFAULT_REGION : region))
        .overrideConfiguration(o -> o.apiCallTimeout(Duration.ofMinutes(30)));
    Scrubber scrubber = Scrubber.of(secrets);
    if (AUTH_KEYS.equals(method)) {
      String token = blankToNull(secrets.get("sessionToken"));
      String access = connection.setting("accessKey");
      String secret = secrets.get("secretKey");
      AwsCredentials creds = token == null ? AwsBasicCredentials.create(access, secret) : AwsSessionCredentials.create(access, secret, token);
      b.credentialsProvider(StaticCredentialsProvider.create(creds));
      scrubber = scrubber.with(secret, token);
    } else {
      b.credentialsProvider(DefaultCredentialsProvider.builder().build());
    }
    if (endpoint != null) {
      b.endpointOverride(URI.create(endpoint))
          .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
          .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
    }
    b.forcePathStyle(pathStyle == null ? endpoint != null : Boolean.parseBoolean(pathStyle));
    return new S3VfsClient(wrap.apply(b.build()), connection.container(), connection.prefix(), scrubber, maxObjectSize);
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }
}
