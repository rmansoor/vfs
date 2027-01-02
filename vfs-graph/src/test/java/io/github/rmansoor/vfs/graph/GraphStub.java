package io.github.rmansoor.vfs.graph;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A scripted stand-in for Microsoft Graph and the Microsoft Entra token endpoint, in this JVM, over plain HTTP. It keeps
 * drives in memory and answers the calls the provider makes, the way Graph documents them: path addressing
 * ({@code root:/a/b:}), item ids, {@code @odata.nextLink} paging, {@code @microsoft.graph.conflictBehavior}, upload
 * sessions with pre-authenticated upload URLs (which refuse an {@code Authorization} header) and content downloads that
 * redirect to a pre-authenticated URL. It is stricter than Graph where that shows a fault of the provider: a simple upload
 * over 4 MiB is refused, a parent folder must exist, and a DELETE of a folder is recursive (as Graph's is).
 *
 * <p>Scripts: throttling (429 with {@code Retry-After}), error bodies that repeat what they were sent, a next link to another
 * host, an upload URL on another host, and a base path ({@value #QUIRK_EMPTY_FIRST}) whose listings start with an empty
 * page.</p>
 *
 * <p>All secrets here are made up for the tests.</p>
 */
final class GraphStub implements AutoCloseable {

  static final String TENANT = "00000000-0000-4000-8000-00000000aaaa";
  static final String CLIENT_ID = "00000000-0000-4000-8000-00000000cccc";
  static final String CLIENT_SECRET = "stub-client-secret-0123456789abcdef";
  static final String DRIVE = "b!stubDrive_0123-abcd";
  /** A second base path whose listings begin with an empty page that has a next link. */
  static final String QUIRK_EMPTY_FIRST = "/quirk-empty";
  static final int SIMPLE_UPLOAD_MAX = 4 * 1024 * 1024;
  static final int CHUNK_MULTIPLE = 320 * 1024;

  /** One file or folder. */
  static final class Item {
    final String id = UUID.randomUUID().toString();
    String name;
    final boolean folder;
    byte[] data = new byte[0];
    Item parent;
    /** Children by lower-case name: SharePoint names compare without case. */
    final TreeMap<String, Item> children = new TreeMap<>();
    long version = 1;
    Instant modified = Instant.now();

    Item(String name, boolean folder) {
      this.name = name;
      this.folder = folder;
    }

    String etag() {
      return "\"{" + id + "}," + version + "\"";
    }

    void touch() {
      version++;
      modified = Instant.now();
    }
  }

  /** An upload session. */
  private static final class Session {
    final String drive;
    final String path;
    final boolean fail;
    final String auth = "tempauth-" + UUID.randomUUID();
    final ByteArrayOutputStream data = new ByteArrayOutputStream();
    long total = -1;

    Session(String drive, String path, boolean fail) {
      this.drive = drive;
      this.path = path;
      this.fail = fail;
    }
  }

  private final HttpServer server;
  private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "graph-stub");
    t.setDaemon(true);
    return t;
  });
  private final Map<String, Item> drives = new ConcurrentHashMap<>();
  private final Map<String, Item> byId = new ConcurrentHashMap<>();
  private final Map<String, Session> sessions = new ConcurrentHashMap<>();
  private final Map<String, byte[]> downloads = new ConcurrentHashMap<>();
  private final Set<String> tokens = ConcurrentHashMap.newKeySet();
  private final AtomicLong tokenSerial = new AtomicLong();

  /** Every request, as {@code METHOD path?query} and {@code [auth]} when it had an Authorization header. */
  final List<String> log = new CopyOnWriteArrayList<>();
  /** Requests that sent a bearer token where none belongs (an upload or download URL). */
  final List<String> leakedAuthorization = new CopyOnWriteArrayList<>();
  /** The certificate whose key may sign client assertions, or null. */
  volatile X509Certificate certificate;
  /** The next this many Graph requests answer 429 (or {@link #throttleStatus}). */
  final AtomicInteger throttleNext = new AtomicInteger();
  volatile int throttleStatus = 429;
  /** The next this many chunk uploads answer 429. */
  final AtomicInteger throttleUploadsNext = new AtomicInteger();
  /** Runs once, inside the DELETE of an item, before its If-Match is checked (a change made meanwhile). */
  volatile Runnable beforeDelete;
  /** The Retry-After of throttled answers, in seconds; negative for none. */
  volatile int retryAfterSeconds = 1;
  /** Error bodies repeat the request's Authorization header and the client secret. */
  volatile boolean echoSecrets;
  /** The next link of a listing points to another host. */
  volatile boolean foreignNextLink;
  /** Upload URLs point to another host. */
  volatile String uploadHost;
  /** Access tokens live this long, in seconds. */
  volatile int tokenLifetime = 3599;
  /** Every access token issued so far is refused with 401 (as if revoked), once. */
  volatile boolean revokeIssuedTokensOnce;
  /** The token endpoint answers this status with an error body, when not zero. */
  volatile int tokenEndpointStatus;

  GraphStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.setExecutor(pool);
    server.start();
    addDrive(DRIVE);
  }

  /** The origin, such as {@code http://127.0.0.1:1234}. */
  String origin() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** The endpoints for the provider. */
  GraphHttp.Endpoints endpoints() {
    return new GraphHttp.Endpoints(URI.create(origin()), URI.create(origin() + "/v1.0"));
  }

  /** The endpoints whose listings begin with an empty page. */
  GraphHttp.Endpoints quirkEndpoints() {
    return new GraphHttp.Endpoints(URI.create(origin()), URI.create(origin() + QUIRK_EMPTY_FIRST + "/v1.0"));
  }

  void addDrive(String id) {
    Item root = new Item("root", true);
    drives.put(id, root);
    byId.put(root.id, root);
  }

  void removeDrive(String id) {
    drives.remove(id);
  }

  /** How many access tokens were issued. */
  long tokensIssued() {
    return tokenSerial.get();
  }

  @Override
  public void close() {
    server.stop(0);
    pool.shutdownNow();
  }

  // ----------------------------------------------------------------------------------------- direct access

  /** Makes folders, for a test's root. */
  void mkdirs(String drive, String path) {
    Item root = drives.get(drive);
    synchronized (root) {
      Item at = root;
      for (String seg : path.split("/")) {
        Item c = at.children.get(key(seg));
        if (c == null) {
          c = new Item(seg, true);
          attach(at, c);
        }
        at = c;
      }
    }
  }

  /** Removes a folder and everything in it, for a test's cleanup. */
  void removeTree(String drive, String path) {
    Item root = drives.get(drive);
    synchronized (root) {
      Item it = find(root, segments(path));
      if (it != null && it.parent != null) {
        detach(it);
      }
    }
  }

  /** The item at a path, or null. */
  Item item(String drive, String path) {
    Item root = drives.get(drive);
    synchronized (root) {
      return find(root, segments(path));
    }
  }

  // ------------------------------------------------------------------------------------------------ model

  private static String key(String name) {
    return name.toLowerCase(Locale.ROOT);
  }

  private static List<String> segments(String path) {
    List<String> out = new ArrayList<>();
    for (String s : path.split("/")) {
      if (!s.isEmpty()) {
        out.add(s);
      }
    }
    return out;
  }

  private static Item find(Item root, List<String> segs) {
    Item at = root;
    for (String s : segs) {
      if (!at.folder) {
        return null;
      }
      at = at.children.get(key(s));
      if (at == null) {
        return null;
      }
    }
    return at;
  }

  private void attach(Item parent, Item child) {
    child.parent = parent;
    parent.children.put(key(child.name), child);
    byId.put(child.id, child);
    parent.touch();
  }

  private void detach(Item child) {
    child.parent.children.remove(key(child.name));
    child.parent.touch();
    forget(child);
  }

  private void forget(Item it) {
    byId.remove(it.id);
    for (Item c : it.children.values()) {
      forget(c);
    }
  }

  private static Item rootOf(Item it) {
    Item at = it;
    while (at.parent != null) {
      at = at.parent;
    }
    return at;
  }

  private String json(Item it) {
    StringBuilder b = new StringBuilder("{");
    b.append("\"id\":").append(Json.quote(it.id));
    b.append(",\"name\":").append(Json.quote(it.name));
    b.append(",\"eTag\":").append(Json.quote(it.etag()));
    b.append(",\"lastModifiedDateTime\":").append(Json.quote(it.modified.toString()));
    if (it.folder) {
      b.append(",\"size\":0,\"folder\":{\"childCount\":").append(it.children.size()).append('}');
    } else {
      b.append(",\"size\":").append(it.data.length).append(",\"file\":{\"mimeType\":\"application/octet-stream\"}");
    }
    return b.append('}').toString();
  }

  // ---------------------------------------------------------------------------------------------- HTTP

  private static void reply(HttpExchange x, int status, String body) throws IOException {
    // read what is left of the request first: an answer before the body is read closes the connection, and the client
    // can then see a reset instead of the answer (it did on CI, for a throttled upload chunk)
    try (InputStream rest = x.getRequestBody()) {
      rest.transferTo(OutputStream.nullOutputStream());
    }
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    if (!body.isEmpty()) {
      x.getResponseHeaders().set("Content-Type", "application/json");
    }
    x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    try (OutputStream out = x.getResponseBody()) {
      out.write(bytes);
    }
  }

  private void error(HttpExchange x, int status, String code, String message) throws IOException {
    String m = message;
    if (echoSecrets) {
      m += " (request had authorization " + x.getRequestHeaders().getFirst("Authorization") + ", client secret "
          + CLIENT_SECRET + ")";
    }
    reply(x, status, "{\"error\":{\"code\":" + Json.quote(code) + ",\"message\":" + Json.quote(m) + "}}");
  }

  /** Percent-decoding of a path segment: {@code +} stays a plus. */
  static String decode(String s) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '%' && i + 2 < s.length()) {
        out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
        i += 2;
      } else {
        byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
        if (Character.isHighSurrogate(c) && i + 1 < s.length()) {
          b = s.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
          i++;
        }
        out.write(b, 0, b.length);
      }
    }
    return out.toString(StandardCharsets.UTF_8);
  }

  private static Map<String, String> query(String raw) {
    Map<String, String> out = new LinkedHashMap<>();
    if (raw == null || raw.isEmpty()) {
      return out;
    }
    for (String kv : raw.split("&")) {
      int i = kv.indexOf('=');
      String k = decode(i < 0 ? kv : kv.substring(0, i));
      String v = i < 0 ? "" : decode(kv.substring(i + 1).replace("+", " "));
      out.put(k, v);
    }
    return out;
  }

  private void handle(HttpExchange x) throws IOException {
    try {
      String raw = x.getRequestURI().getRawPath();
      String q = x.getRequestURI().getRawQuery();
      boolean auth = x.getRequestHeaders().containsKey("Authorization");
      log.add(x.getRequestMethod() + " " + raw + (q == null ? "" : "?" + decode(q)) + (auth ? " [auth]" : ""));
      if (raw.endsWith("/oauth2/v2.0/token")) {
        token(x, raw);
      } else if (raw.startsWith("/upload/")) {
        upload(x, raw);
      } else if (raw.startsWith("/download/")) {
        download(x, raw);
      } else if (raw.startsWith("/v1.0/")) {
        graph(x, raw.substring("/v1.0".length()), q, false);
      } else if (raw.startsWith(QUIRK_EMPTY_FIRST + "/v1.0/")) {
        graph(x, raw.substring((QUIRK_EMPTY_FIRST + "/v1.0").length()), q, true);
      } else {
        error(x, 404, "notFound", "no such endpoint");
      }
    } catch (RuntimeException e) {
      error(x, 500, "generalException", String.valueOf(e));
    } finally {
      x.close();
    }
  }

  // --------------------------------------------------------------------------------------- token endpoint

  private void token(HttpExchange x, String raw) throws IOException {
    Map<String, String> form = query(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    if (tokenEndpointStatus != 0) {
      reply(x, tokenEndpointStatus, "{\"error\":\"temporarily_unavailable\",\"error_description\":\"AADSTS50196: busy\"}");
      return;
    }
    String tenant = decode(raw.substring(1, raw.indexOf('/', 1)));
    if (!tenant.equals(TENANT)) {
      tokenError(x, 400, "invalid_request", "AADSTS90002: Tenant '" + tenant + "' not found.", form);
      return;
    }
    if (!"client_credentials".equals(form.get("grant_type")) || !CLIENT_ID.equals(form.get("client_id"))) {
      tokenError(x, 400, "unauthorized_client", "AADSTS700016: Application not found in the directory.", form);
      return;
    }
    if (form.containsKey("client_secret")) {
      if (!CLIENT_SECRET.equals(form.get("client_secret"))) {
        tokenError(x, 401, "invalid_client", "AADSTS7000215: Invalid client secret provided.", form);
        return;
      }
    } else if (form.containsKey("client_assertion")) {
      String problem = assertionProblem(form, origin() + raw);
      if (problem != null) {
        tokenError(x, 401, "invalid_client", "AADSTS700027: " + problem, form);
        return;
      }
    } else {
      tokenError(x, 401, "invalid_client", "AADSTS7000216: no credential", form);
      return;
    }
    String token = "stub-access-token-" + tokenSerial.incrementAndGet() + "-" + UUID.randomUUID();
    tokens.add(token);
    reply(x, 200, "{\"token_type\":\"Bearer\",\"expires_in\":" + tokenLifetime + ",\"ext_expires_in\":" + tokenLifetime
        + ",\"access_token\":\"" + token + "\"}");
  }

  private void tokenError(HttpExchange x, int status, String error, String description, Map<String, String> form)
      throws IOException {
    String d = description;
    if (echoSecrets) {
      d += " The request was " + form;
    }
    reply(x, status, "{\"error\":" + Json.quote(error) + ",\"error_description\":" + Json.quote(d)
        + ",\"error_codes\":[7000215],\"trace_id\":\"stub\"}");
  }

  /** Checks a client assertion as Entra does: signed by the certificate's key, for this endpoint, current. */
  private String assertionProblem(Map<String, String> form, String endpoint) {
    if (!"urn:ietf:params:oauth:client-assertion-type:jwt-bearer".equals(form.get("client_assertion_type"))) {
      return "wrong assertion type";
    }
    X509Certificate cert = certificate;
    if (cert == null) {
      return "no certificate registered";
    }
    String[] parts = form.get("client_assertion").split("\\.");
    if (parts.length != 3) {
      return "not a JWT";
    }
    try {
      Map<String, Object> header = Json.object(new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
      Map<String, Object> claims = Json.object(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
      if (!"RS256".equals(header.get("alg"))) {
        return "alg";
      }
      String x5t = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-1").digest(cert.getEncoded()));
      if (!x5t.equals(header.get("x5t"))) {
        return "the thumbprint is not the registered certificate's";
      }
      PublicKey key = cert.getPublicKey();
      Signature s = Signature.getInstance("SHA256withRSA");
      s.initVerify(key);
      s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
      if (!s.verify(Base64.getUrlDecoder().decode(parts[2]))) {
        return "bad signature";
      }
      if (!CLIENT_ID.equals(claims.get("iss")) || !CLIENT_ID.equals(claims.get("sub"))) {
        return "iss/sub";
      }
      if (!endpoint.equals(claims.get("aud"))) {
        return "aud";
      }
      long now = Instant.now().getEpochSecond();
      if (((Number) claims.get("exp")).longValue() < now || ((Number) claims.get("nbf")).longValue() > now + 60) {
        return "expired";
      }
      if (!(claims.get("jti") instanceof String)) {
        return "jti";
      }
      return null;
    } catch (Exception e) {
      return "unreadable assertion";
    }
  }

  // --------------------------------------------------------------------------------------------- Graph

  private boolean authorized(HttpExchange x) throws IOException {
    String h = x.getRequestHeaders().getFirst("Authorization");
    if (h == null || !h.startsWith("Bearer ") || !tokens.contains(h.substring(7))) {
      error(x, 401, "InvalidAuthenticationToken", "Access token is empty or invalid.");
      return false;
    }
    if (revokeIssuedTokensOnce) {
      revokeIssuedTokensOnce = false;
      tokens.clear();
      error(x, 401, "InvalidAuthenticationToken", "Lifetime validation failed, the token is expired.");
      return false;
    }
    return true;
  }

  private boolean throttled(HttpExchange x) throws IOException {
    if (throttleNext.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
      if (retryAfterSeconds >= 0) {
        x.getResponseHeaders().set("Retry-After", Integer.toString(retryAfterSeconds));
      }
      error(x, throttleStatus, throttleStatus == 429 ? "activityLimitReached" : "serviceNotAvailable", "throttled");
      return true;
    }
    return false;
  }

  /** {@code rest} starts with {@code /drives/...}. */
  private void graph(HttpExchange x, String rest, String rawQuery, boolean emptyFirst) throws IOException {
    if (!authorized(x) || throttled(x)) {
      return;
    }
    String base = origin() + (emptyFirst ? QUIRK_EMPTY_FIRST : "") + "/v1.0";
    Map<String, String> q = query(rawQuery);
    if (!rest.startsWith("/drives/")) {
      error(x, 400, "invalidRequest", "Invalid request");
      return;
    }
    String after = rest.substring("/drives/".length());
    int slash = after.indexOf('/');
    String drive = decode(slash < 0 ? after : after.substring(0, slash));
    String tail = slash < 0 ? "" : after.substring(slash);
    Item root = drives.get(drive);
    if (root == null) {
      error(x, 404, "itemNotFound", "The resource could not be found.");
      return;
    }
    synchronized (root) {
      String method = x.getRequestMethod();
      if (tail.isEmpty()) {
        reply(x, 200, "{\"id\":" + Json.quote(drive) + ",\"driveType\":\"documentLibrary\"}");
        return;
      }
      // /items/{id}[/children|/content]
      if (tail.startsWith("/items/")) {
        String[] p = tail.substring("/items/".length()).split("/", 2);
        Item it = byId.get(decode(p[0]));
        if (it == null || rootOf(it) != root) {
          error(x, 404, "itemNotFound", "The resource could not be found.");
          return;
        }
        String op = p.length > 1 ? "/" + p[1] : "";
        itemOperation(x, method, it, op, q, base, drive, emptyFirst, "/items/" + p[0]);
        return;
      }
      if (!tail.startsWith("/root")) {
        error(x, 400, "invalidRequest", "Invalid request");
        return;
      }
      String r = tail.substring("/root".length());
      List<String> segs = new ArrayList<>();
      String op;
      if (r.startsWith(":/")) {
        int end = r.indexOf(':', 2);
        String path = end < 0 ? r.substring(2) : r.substring(2, end);
        op = end < 0 ? "" : r.substring(end + 1);
        for (String s : path.split("/")) {
          if (s.isEmpty()) {
            error(x, 400, "invalidRequest", "An empty segment");
            return;
          }
          segs.add(decode(s));
        }
      } else {
        op = r;
      }
      if (method.equals("PUT") && op.equals("/content")) {
        simpleUpload(x, root, segs, q);
        return;
      }
      if (method.equals("POST") && op.equals("/createUploadSession")) {
        createSession(x, drive, root, segs);
        return;
      }
      Item it = find(root, segs);
      if (it == null) {
        error(x, 404, "itemNotFound", "The resource could not be found.");
        return;
      }
      itemOperation(x, method, it, op, q, base, drive, emptyFirst, tail.substring(0, tail.length() - op.length()));
    }
  }

  private void itemOperation(HttpExchange x, String method, Item it, String op, Map<String, String> q, String base,
                             String drive, boolean emptyFirst, String self) throws IOException {
    switch (method + " " + op) {
      case "GET " -> reply(x, 200, json(it));
      case "GET /children" -> children(x, it, q, base, drive, emptyFirst, self);
      case "POST /children" -> createFolder(x, it, new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      case "GET /content" -> {
        if (it.folder) {
          error(x, 404, "itemNotFound", "A folder has no content.");
          return;
        }
        String token = UUID.randomUUID().toString();
        downloads.put(token, it.data.clone());
        x.getResponseHeaders().set("Location", origin() + "/download/" + token + "?tempauth=dl-" + token);
        reply(x, 302, "");
      }
      case "DELETE " -> {
        if (it.parent == null) {
          error(x, 403, "accessDenied", "The root can't be deleted.");
          return;
        }
        Runnable hook = beforeDelete;
        beforeDelete = null;
        if (hook != null) {
          hook.run();
        }
        String ifMatch = x.getRequestHeaders().getFirst("If-Match");
        if (ifMatch != null && !ifMatch.equals(it.etag())) {
          error(x, 412, "resourceModified", "ETag does not match current item's value");
          return;
        }
        detach(it);                                        // recursive, as Graph's is
        reply(x, 204, "");
      }
      default -> error(x, 405, "invalidRequest", "not supported by the stub: " + method + " " + op);
    }
  }

  private void children(HttpExchange x, Item folder, Map<String, String> q, String base, String drive, boolean emptyFirst,
                        String self) throws IOException {
    if (!folder.folder) {
      error(x, 400, "invalidRequest", "The item is not a folder.");
      return;
    }
    int top = q.containsKey("$top") ? Integer.parseInt(q.get("$top")) : 200;
    top = Math.min(top, 1000);
    String skip = q.get("$skiptoken");
    int from;
    if (skip == null && emptyFirst) {
      String next = base + "/drives/" + GraphHttp.encodeSegment(drive) + self + "/children?$top=" + top + "&$skiptoken=0";
      reply(x, 200, "{\"value\":[],\"@odata.nextLink\":" + Json.quote(next) + "}");
      return;
    }
    from = skip == null ? 0 : Integer.parseInt(skip);
    List<Item> all = new ArrayList<>(folder.children.values());
    // Graph's own order isn't by name; shuffle it predictably so the provider must sort
    List<Item> order = new ArrayList<>();
    for (int i = all.size() - 1; i >= 0; i--) {
      order.add(all.get(i));
    }
    StringBuilder b = new StringBuilder("{\"value\":[");
    int end = Math.min(order.size(), from + top);
    for (int i = from; i < end; i++) {
      if (i > from) {
        b.append(',');
      }
      b.append(json(order.get(i)));
    }
    b.append(']');
    if (end < order.size()) {
      String host = foreignNextLink ? "http://graph.example.invalid/v1.0" : base;
      String next = host + "/drives/" + GraphHttp.encodeSegment(drive) + self + "/children?$top=" + top + "&$skiptoken=" + end;
      b.append(",\"@odata.nextLink\":").append(Json.quote(next));
    }
    reply(x, 200, b.append('}').toString());
  }

  private void createFolder(HttpExchange x, Item parent, String body) throws IOException {
    Map<String, Object> req = Json.object(body);
    String name = (String) req.get("name");
    if (!parent.folder) {
      error(x, 400, "invalidRequest", "The parent is not a folder.");
      return;
    }
    if (!(req.get("folder") instanceof Map)) {
      error(x, 400, "invalidRequest", "folder facet missing");
      return;
    }
    Item existing = parent.children.get(key(name));
    if (existing != null) {
      String behaviour = String.valueOf(req.get("@microsoft.graph.conflictBehavior"));
      if (!behaviour.equals("fail")) {
        error(x, 400, "invalidRequest", "the stub expects conflictBehavior fail for folders");
        return;
      }
      error(x, 409, "nameAlreadyExists", "The specified item name already exists.");
      return;
    }
    Item f = new Item(name, true);
    attach(parent, f);
    reply(x, 201, json(f));
  }

  private static String behaviour(Map<String, String> q) {
    String b = q.get("@microsoft.graph.conflictBehavior");
    return b == null ? "replace" : b;                      // Graph's default for PUT content
  }

  private void simpleUpload(HttpExchange x, Item root, List<String> segs, Map<String, String> q) throws IOException {
    byte[] body = x.getRequestBody().readAllBytes();
    if (body.length > SIMPLE_UPLOAD_MAX) {
      error(x, 413, "requestTooLarge", "A simple upload takes at most 4 MB: use an upload session.");
      return;
    }
    Item parent = find(root, segs.subList(0, segs.size() - 1));
    if (parent == null || !parent.folder) {
      error(x, 404, "itemNotFound", "The parent folder does not exist.");
      return;
    }
    store(x, parent, segs.get(segs.size() - 1), body, behaviour(q).equals("fail"), 201);
  }

  private void store(HttpExchange x, Item parent, String name, byte[] body, boolean fail, int createdStatus)
      throws IOException {
    Item existing = parent.children.get(key(name));
    if (existing != null && (fail || existing.folder)) {
      error(x, 409, "nameAlreadyExists", "The specified item name already exists.");
      return;
    }
    if (existing != null) {
      existing.data = body;
      existing.touch();
      parent.touch();
      reply(x, 200, json(existing));
      return;
    }
    Item f = new Item(name, false);
    f.data = body;
    attach(parent, f);
    reply(x, createdStatus, json(f));
  }

  private void createSession(HttpExchange x, String drive, Item root, List<String> segs) throws IOException {
    Map<String, Object> req = Json.object(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    @SuppressWarnings("unchecked")
    Map<String, Object> item = (Map<String, Object>) req.getOrDefault("item", Map.of());
    boolean fail = "fail".equals(item.get("@microsoft.graph.conflictBehavior"));
    Item parent = find(root, segs.subList(0, segs.size() - 1));
    if (parent == null || !parent.folder) {
      error(x, 404, "itemNotFound", "The parent folder does not exist.");
      return;
    }
    Item existing = parent.children.get(key(segs.get(segs.size() - 1)));
    if (existing != null && (fail || existing.folder)) {
      error(x, 409, "nameAlreadyExists", "The specified item name already exists.");
      return;
    }
    Session s = new Session(drive, String.join("/", segs), fail);
    String id = UUID.randomUUID().toString();
    sessions.put(id, s);
    String host = uploadHost != null ? uploadHost : origin();
    reply(x, 200, "{\"uploadUrl\":" + Json.quote(host + "/upload/" + id + "?tempauth=" + s.auth)
        + ",\"expirationDateTime\":\"" + Instant.now().plusSeconds(3600) + "\"}");
  }

  // ----------------------------------------------------------------------------- pre-authenticated URLs

  private void upload(HttpExchange x, String raw) throws IOException {
    String id = raw.substring("/upload/".length());
    Session s = sessions.get(id);
    if (x.getRequestHeaders().containsKey("Authorization")) {
      leakedAuthorization.add(x.getRequestMethod() + " " + raw);
      error(x, 401, "unauthenticated", "An upload URL takes no Authorization header.");
      return;
    }
    Map<String, String> q = query(x.getRequestURI().getRawQuery());
    if (s == null || !s.auth.equals(q.get("tempauth"))) {
      error(x, 404, "itemNotFound", "The upload session does not exist.");
      return;
    }
    if (x.getRequestMethod().equals("DELETE")) {
      sessions.remove(id);
      reply(x, 204, "");
      return;
    }
    if (throttleUploadsNext.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
      x.getResponseHeaders().set("Retry-After", "1");
      error(x, 429, "activityLimitReached", "throttled");
      return;
    }
    byte[] body = x.getRequestBody().readAllBytes();
    String range = x.getRequestHeaders().getFirst("Content-Range");
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(range == null ? "" : range);
    if (!m.matches()) {
      error(x, 400, "invalidRange", "Content-Range is required");
      return;
    }
    long from = Long.parseLong(m.group(1));
    long to = Long.parseLong(m.group(2));
    long total = Long.parseLong(m.group(3));
    synchronized (s) {
      if (s.total >= 0 && s.total != total || from != s.data.size() || to - from + 1 != body.length) {
        error(x, 416, "invalidRange", "The range is not the next expected one.");
        return;
      }
      if (to + 1 < total && body.length % CHUNK_MULTIPLE != 0) {
        error(x, 400, "invalidRange", "A chunk other than the last must be a multiple of 320 KiB.");
        return;
      }
      if (body.length > 60 * 1024 * 1024) {
        error(x, 413, "requestTooLarge", "A chunk takes at most 60 MiB.");
        return;
      }
      s.total = total;
      s.data.write(body);
      if (to + 1 < total) {
        reply(x, 202, "{\"nextExpectedRanges\":[\"" + (to + 1) + "-\"]}");
        return;
      }
      sessions.remove(id);
    }
    Item root = drives.get(s.drive);
    synchronized (root) {
      List<String> segs = segments(s.path);
      Item parent = find(root, segs.subList(0, segs.size() - 1));
      if (parent == null) {
        error(x, 404, "itemNotFound", "The parent folder is gone.");
        return;
      }
      store(x, parent, segs.get(segs.size() - 1), s.data.toByteArray(), s.fail, 201);
    }
  }

  private void download(HttpExchange x, String raw) throws IOException {
    if (x.getRequestHeaders().containsKey("Authorization")) {
      leakedAuthorization.add(x.getRequestMethod() + " " + raw);
      error(x, 401, "unauthenticated", "A download URL takes no Authorization header.");
      return;
    }
    byte[] data = downloads.remove(raw.substring("/download/".length()));
    if (data == null) {
      error(x, 404, "itemNotFound", "gone");
      return;
    }
    x.getResponseHeaders().set("Content-Type", "application/octet-stream");
    x.sendResponseHeaders(200, data.length == 0 ? -1 : data.length);
    try (OutputStream out = x.getResponseBody()) {
      out.write(data);
    }
  }

  /** The request log lines that match a start, for assertions. */
  List<String> requests(String start) {
    List<String> out = new ArrayList<>();
    for (String l : log) {
      if (l.startsWith(start)) {
        out.add(l);
      }
    }
    return out;
  }

  /** Counts requests by method. */
  Map<String, Integer> counts() {
    Map<String, Integer> out = new HashMap<>();
    for (String l : log) {
      out.merge(l.substring(0, l.indexOf(' ')), 1, Integer::sum);
    }
    return out;
  }
}
