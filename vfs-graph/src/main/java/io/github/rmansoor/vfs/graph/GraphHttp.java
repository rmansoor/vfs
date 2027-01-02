package io.github.rmansoor.vfs.graph;

import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Microsoft Graph and the Microsoft Entra token endpoint over the JDK's {@link HttpClient}: the app's access token
 * (client credentials, cached until five minutes before it ends), retries of throttled calls, and the checks on the URLs
 * Graph hands back. The access token goes only to the Graph endpoint of the connection's cloud; a next-page link is
 * followed only when it is on that endpoint; upload and download URLs (pre-authenticated, on SharePoint's hosts) get no
 * token at all and must be https. Every token and pre-authenticated URL is added to the client's {@link Scrubber}.
 */
final class GraphHttp {

  /**
   * Where the token endpoint and Graph are.
   *
   * @param login the authority host, such as {@code https://login.microsoftonline.com}
   * @param graph Graph's versioned root, such as {@code https://graph.microsoft.com/v1.0}
   */
  record Endpoints(URI login, URI graph) {

    Endpoints {
      Objects.requireNonNull(login, "login");
      Objects.requireNonNull(graph, "graph");
    }

    /** The scope of an app token for this Graph: its origin and {@code /.default}. */
    String scope() {
      return graph.getScheme() + "://" + graph.getRawAuthority() + "/.default";
    }

    /** Plain http is allowed only when the endpoints themselves are http (the tests' stub). */
    boolean plainHttpAllowed() {
      return "http".equals(graph.getScheme());
    }
  }

  /** Waits; the tests replace it. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  /**
   * The knobs that tests turn.
   *
   * @param sleeper       how to wait before a retry
   * @param attempts      how many times a throttled call is sent in all
   * @param maxWaitMillis the longest single wait; a longer {@code Retry-After} is reported at once
   * @param chunkSize     the size of an upload session's chunks, a multiple of 320 KiB
   * @param listPageSize  the {@code $top} of a listing request
   * @param downloads     wraps the body of every download (the tests make reads fail)
   * @param spoolDir      where a write of unknown length over 4 MiB is spooled; null for the system's temporary folder
   */
  record Tuning(Sleeper sleeper, int attempts, long maxWaitMillis, int chunkSize, int listPageSize,
                UnaryOperator<InputStream> downloads, Path spoolDir) {

    static final Tuning DEFAULT = new Tuning(Thread::sleep, 5, 60_000, 32 * GraphVfsClient.CHUNK_MULTIPLE, 999,
        UnaryOperator.identity(), null);

    Tuning {
      if (chunkSize <= 0 || chunkSize % GraphVfsClient.CHUNK_MULTIPLE != 0) {
        throw new IllegalArgumentException("the chunk size must be a multiple of 320 KiB");
      }
    }

    Tuning withSleeper(Sleeper s) {
      return new Tuning(s, attempts, maxWaitMillis, chunkSize, listPageSize, downloads, spoolDir);
    }

    Tuning withDownloads(UnaryOperator<InputStream> d) {
      return new Tuning(sleeper, attempts, maxWaitMillis, chunkSize, listPageSize, d, spoolDir);
    }

    Tuning withChunkSize(int c) {
      return new Tuning(sleeper, attempts, maxWaitMillis, c, listPageSize, downloads, spoolDir);
    }

    Tuning withListPageSize(int n) {
      return new Tuning(sleeper, attempts, maxWaitMillis, chunkSize, n, downloads, spoolDir);
    }

    Tuning withSpoolDir(Path p) {
      return new Tuning(sleeper, attempts, maxWaitMillis, chunkSize, listPageSize, downloads, p);
    }
  }

  /** How the app proves who it is to the token endpoint. */
  interface Credential {
    /**
     * The form fields that carry the credential: {@code client_secret}, or a client assertion.
     *
     * @param tokenUrl the token endpoint, the audience of an assertion
     * @return the fields
     * @throws VfsException when the credential can't be used
     */
    Map<String, String> fields(String tokenUrl) throws VfsException;
  }

  /**
   * An answer of Graph.
   *
   * @param status  the HTTP status
   * @param body    the body as text (empty when there is none)
   * @param headers the headers
   */
  record Reply(int status, String body, HttpHeaders headers) {

    boolean ok() {
      return status >= 200 && status < 300;
    }

    Map<String, Object> json() throws VfsException {
      try {
        return Json.object(body);
      } catch (IllegalArgumentException e) {
        throw new VfsException.Unavailable("Microsoft Graph gave an answer that isn't JSON (status " + status + ").");
      }
    }

    /** Graph's error code, such as {@code itemNotFound}, or an empty text. */
    String errorCode() {
      return errorField("code");
    }

    /** Graph's error message, or an empty text. */
    String errorMessage() {
      return errorField("message");
    }

    private String errorField(String name) {
      try {
        Object e = Json.object(body).get("error");
        if (e instanceof Map<?, ?> m && m.get(name) instanceof String s) {
          return s;
        }
      } catch (IllegalArgumentException ignored) {
        // not JSON: no code
      }
      return "";
    }
  }

  private static final Pattern AADSTS = Pattern.compile("AADSTS(\\d+)");
  /** What the commonest sign-in errors mean, so that an admin knows what to fix. */
  private static final Map<String, String> AADSTS_MEANING = Map.ofEntries(
      Map.entry("7000215", "the client secret is wrong"),
      Map.entry("7000222", "the client secret has expired"),
      Map.entry("700016", "the app (client id) isn't in this tenant"),
      Map.entry("90002", "the tenant doesn't exist"),
      Map.entry("900023", "the tenant isn't valid"),
      Map.entry("700027", "the certificate isn't registered for the app, or the signature is wrong"),
      Map.entry("700024", "the client assertion isn't within its valid time (check the server's clock)"),
      Map.entry("7000112", "the app is disabled"),
      Map.entry("7000229", "the app has no service principal in this tenant (admin consent is missing)"),
      Map.entry("53003", "a Conditional Access policy blocked the app"));

  /** A token is renewed when less than this is left of it. */
  static final long TOKEN_MARGIN_MILLIS = 5 * 60_000L;

  private final Endpoints endpoints;
  private final Tuning tuning;
  private final String tenant;
  private final String clientId;
  private final Credential credential;
  private final HttpClient http;
  private volatile Scrubber scrubber;

  private String token;
  private long tokenEnds;

  GraphHttp(Endpoints endpoints, Tuning tuning, String tenant, String clientId, Credential credential, Scrubber scrubber) {
    this.endpoints = endpoints;
    this.tuning = tuning;
    this.tenant = tenant;
    this.clientId = clientId;
    this.credential = credential;
    this.scrubber = scrubber;
    this.http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NEVER)            // a redirect is followed by hand, without the token
        .version(endpoints.plainHttpAllowed() ? HttpClient.Version.HTTP_1_1 : HttpClient.Version.HTTP_2)
        .build();
  }

  Tuning tuning() {
    return tuning;
  }

  Scrubber scrubber() {
    return scrubber;
  }

  /** Adds secrets that the provider obtained (a token, a pre-authenticated URL) to the scrubber. */
  void addSecrets(String... more) {
    synchronized (this) {
      scrubber = scrubber.with(more);
    }
  }

  /** Releases the HTTP client's threads where the JDK can (21 and later). */
  void close() {
    if (http instanceof AutoCloseable c) {
      try {
        c.close();
      } catch (Exception ignored) {
        // closing anyway
      }
    }
  }

  // ------------------------------------------------------------------------------------------------- URLs

  /**
   * One path segment, percent-encoded: everything but unreserved characters, and a space as {@code %20}.
   *
   * @param s the segment
   * @return the encoded segment
   */
  static String encodeSegment(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
  }

  /** A Graph URL from a path below the versioned root, such as {@code /drives/x/root}. */
  URI graph(String pathAndQuery) {
    return URI.create(endpoints.graph().toString() + pathAndQuery);
  }

  /** A next-page link, followed only when it is on this connection's Graph endpoint. */
  URI nextLink(String link) throws VfsException {
    String base = endpoints.graph().toString() + "/";
    if (link == null || !link.startsWith(base)) {
      throw new VfsException.Unavailable("Microsoft Graph gave a next-page link outside its own address; it was not followed.");
    }
    try {
      return URI.create(link);
    } catch (IllegalArgumentException e) {
      throw new VfsException.Unavailable("Microsoft Graph gave a next-page link that isn't a URL.");
    }
  }

  /** A pre-authenticated upload or download URL: https (http only against a stub), and added to the scrubber. */
  URI preAuthenticated(String url, String what) throws VfsException {
    if (url == null) {
      throw new VfsException.Unavailable("Microsoft Graph gave no " + what + ".");
    }
    addSecrets(url, queryOf(url));
    URI u;
    try {
      u = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new VfsException.Unavailable("Microsoft Graph gave a " + what + " that isn't a URL.");
    }
    boolean https = "https".equalsIgnoreCase(u.getScheme());
    boolean http = "http".equalsIgnoreCase(u.getScheme()) && endpoints.plainHttpAllowed();
    if (!(https || http) || u.getRawAuthority() == null) {
      throw new VfsException.Unavailable("Microsoft Graph gave a " + what + " that isn't https; it was not used.");
    }
    return u;
  }

  private static String queryOf(String url) {
    int q = url.indexOf('?');
    return q < 0 ? null : url.substring(q + 1);
  }

  // ------------------------------------------------------------------------------------------------ token

  private String tokenUrl() {
    return endpoints.login().toString() + "/" + encodeSegment(tenant) + "/oauth2/v2.0/token";
  }

  /** The app's access token, from the cache or the token endpoint. */
  synchronized String token() throws VfsException {
    long now = System.currentTimeMillis();
    if (token != null && now < tokenEnds - TOKEN_MARGIN_MILLIS) {
      return token;
    }
    String url = tokenUrl();
    Map<String, String> form = new LinkedHashMap<>();
    form.put("client_id", clientId);
    form.put("scope", endpoints.scope());
    form.put("grant_type", "client_credentials");
    Map<String, String> cred = credential.fields(url);
    addSecrets(cred.values().toArray(new String[0]));
    form.putAll(cred);
    StringBuilder body = new StringBuilder();
    for (var e : form.entrySet()) {
      if (body.length() > 0) {
        body.append('&');
      }
      body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
          .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
    }
    Reply r = send("POST", URI.create(url), body.toString().getBytes(StandardCharsets.UTF_8),
        "application/x-www-form-urlencoded", Map.of(), "the token endpoint");
    if (!r.ok()) {
      throw tokenFailure(r);
    }
    Map<String, Object> j = r.json();
    if (!(j.get("access_token") instanceof String t) || t.isEmpty()) {
      throw new VfsException.Unavailable("The token endpoint gave no access token.");
    }
    long seconds = j.get("expires_in") instanceof Number n ? n.longValue() : 3599;
    addSecrets(t);
    token = t;
    tokenEnds = now + seconds * 1000;
    return t;
  }

  private synchronized void forgetToken(String used) {
    if (Objects.equals(token, used)) {
      token = null;
    }
  }

  /** Why the token endpoint refused: its {@code error} and the AADSTS code, never the rest of its text. */
  VfsException tokenFailure(Reply r) {
    String error = "";
    String code = "";
    try {
      Map<String, Object> j = Json.object(r.body());
      error = j.get("error") instanceof String s ? s : "";
      Matcher m = AADSTS.matcher(j.get("error_description") instanceof String d ? d : "");
      code = m.find() ? m.group(1) : "";
    } catch (IllegalArgumentException ignored) {
      // not JSON
    }
    String meaning = AADSTS_MEANING.get(code);
    String detail = (error.matches("[a-z_]{1,40}") ? error : "status " + r.status())
        + (code.isEmpty() ? "" : ", AADSTS" + code) + (meaning == null ? "" : ": " + meaning);
    if (r.status() == 400 || r.status() == 401 || r.status() == 403) {
      return new VfsException.AccessDenied("Microsoft Entra refused the app's sign-in (" + detail + ").");
    }
    return new VfsException.Unavailable("The Microsoft Entra token endpoint failed (" + detail + ").");
  }

  // ---------------------------------------------------------------------------------------------- sending

  /**
   * A call to Graph with the app's token. A 401 renews the token and sends once more; throttling is retried.
   *
   * @param method      the method
   * @param uri         a Graph URL
   * @param body        the body, or null
   * @param contentType the body's type, or null
   * @param headers     more headers
   * @return the answer; a status that is not 2xx is the caller's to map
   * @throws VfsException when Graph can't be reached or stays throttled, or the token can't be had
   */
  Reply graphCall(String method, URI uri, byte[] body, String contentType, Map<String, String> headers) throws VfsException {
    for (int round = 0; ; round++) {
      String t = token();
      Map<String, String> h = new LinkedHashMap<>(headers);
      h.put("Authorization", "Bearer " + t);
      Reply r = send(method, uri, body, contentType, h, "Microsoft Graph");
      if (r.status() == 401 && round == 0) {
        forgetToken(t);                                      // revoked or expired early: one fresh token
        continue;
      }
      return r;
    }
  }

  /**
   * A call to a pre-authenticated URL: no token.
   *
   * @param method      the method
   * @param uri         the URL, checked by {@link #preAuthenticated}
   * @param body        the body, or null
   * @param contentType the body's type, or null
   * @param headers     more headers
   * @return the answer
   * @throws VfsException when the host can't be reached or stays throttled
   */
  Reply plainCall(String method, URI uri, byte[] body, String contentType, Map<String, String> headers) throws VfsException {
    return send(method, uri, body, contentType, headers, "SharePoint");
  }

  /**
   * Sends, retrying throttling (429) and unavailability (502, 503, 504) as Graph asks: after {@code Retry-After} when it is
   * given, else after 1, 2, 4... seconds. After {@link Tuning#attempts()} sends, or when asked to wait longer than
   * {@link Tuning#maxWaitMillis()}, the call is {@link VfsException.Unavailable}.
   */
  private Reply send(String method, URI uri, byte[] body, String contentType, Map<String, String> headers, String who) throws VfsException {
    int attempts = Math.max(1, tuning.attempts());
    for (int attempt = 1; ; attempt++) {
      HttpResponse<String> resp;
      try {
        resp = http.send(request(method, uri, body, contentType, headers, Duration.ofMinutes(10)),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      } catch (IOException e) {
        throw new VfsException.Unavailable(who + " can't be reached: " + scrubber.describe(e));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new VfsException.Unavailable("Interrupted while waiting for " + who + ".");
      }
      Reply r = new Reply(resp.statusCode(), resp.body() == null ? "" : resp.body(), resp.headers());
      int s = r.status();
      boolean throttled = s == 429 || s == 502 || s == 503 || s == 504;
      if (!throttled) {
        return r;
      }
      long wait = waitMillis(r.headers(), attempt);
      String what = s == 429 ? "is throttling the calls" : "is unavailable (status " + s + ")";
      if (wait > tuning.maxWaitMillis()) {
        throw new VfsException.Unavailable(who + " " + what + " and asks to wait " + (wait / 1000) + " s; try again later.");
      }
      if (attempt >= attempts) {
        String code = r.errorCode();
        throw new VfsException.Unavailable(who + " " + what + " after " + attempt + " attempts"
            + (code.isEmpty() ? "" : " (" + scrubber.scrub(code) + ")") + "; try again later.");
      }
      try {
        tuning.sleeper().sleep(wait);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new VfsException.Unavailable("Interrupted while waiting to retry " + who + ".");
      }
    }
  }

  /** {@code Retry-After} in seconds or as a date; else exponential from one second. */
  static long waitMillis(HttpHeaders headers, int attempt) {
    Optional<String> ra = headers.firstValue("Retry-After");
    if (ra.isPresent()) {
      String v = ra.get().strip();
      try {
        return Math.max(0, Long.parseLong(v)) * 1000;
      } catch (NumberFormatException e) {
        try {
          long at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
          return Math.max(0, at - System.currentTimeMillis());
        } catch (RuntimeException ignored) {
          // fall through to the default
        }
      }
    }
    return 1000L << Math.min(attempt - 1, 5);
  }

  private static HttpRequest request(String method, URI uri, byte[] body, String contentType, Map<String, String> headers,
                                     Duration timeout) {
    HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout)
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
    if (contentType != null && body != null) {
      b.header("Content-Type", contentType);
    }
    headers.forEach(b::header);
    return b.build();
  }

  /**
   * The content of a file: {@code GET .../content} with the token, then the redirect it answers with, without the token.
   *
   * @param content the content URL of the item
   * @return the response, status 200, with its body unread
   * @throws VfsException for failures; a status that is not 200 is mapped by {@code failure}
   */
  InputStream download(URI content, GraphVfsClient.Failures failures) throws VfsException {
    for (int round = 0; ; round++) {
      String t = token();
      HttpResponse<InputStream> resp = stream(content, Map.of("Authorization", "Bearer " + t));
      int s = resp.statusCode();
      if (s == 401 && round == 0) {
        closeQuietly(resp.body());
        forgetToken(t);
        continue;
      }
      if (s == 200) {
        return tuning.downloads().apply(resp.body());
      }
      if (s == 301 || s == 302 || s == 303 || s == 307 || s == 308) {
        closeQuietly(resp.body());
        URI where = preAuthenticated(resp.headers().firstValue("Location").orElse(null), "download URL");
        HttpResponse<InputStream> d = stream(where, Map.of());
        if (d.statusCode() == 200) {
          return tuning.downloads().apply(d.body());
        }
        String text = readQuietly(d.body());
        throw failures.of(new Reply(d.statusCode(), text, d.headers()));
      }
      String text = readQuietly(resp.body());
      Reply r = new Reply(s, text, resp.headers());
      if (s == 429 || s == 503) {
        throw new VfsException.Unavailable("Microsoft Graph is throttling the download; try again later.");
      }
      throw failures.of(r);
    }
  }

  private HttpResponse<InputStream> stream(URI uri, Map<String, String> headers) throws VfsException {
    try {
      return http.send(request("GET", uri, null, null, headers, Duration.ofMinutes(2)), HttpResponse.BodyHandlers.ofInputStream());
    } catch (IOException e) {
      throw new VfsException.Unavailable("The download failed: " + scrubber.describe(e));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new VfsException.Unavailable("Interrupted while starting a download.");
    }
  }

  private static String readQuietly(InputStream in) {
    try (InputStream i = in) {
      return new String(i.readNBytes(64 * 1024), StandardCharsets.UTF_8);
    } catch (IOException e) {
      return "";
    }
  }

  private static void closeQuietly(InputStream in) {
    try {
      in.close();
    } catch (IOException ignored) {
      // closing anyway
    }
  }
}
