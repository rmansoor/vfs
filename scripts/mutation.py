#!/usr/bin/env python3
"""Mutation check for the VFS library.

Removes one protection at a time from the source (a "mutant"), runs the tests that must notice, and requires them to fail.
The groups and the tests that judge them:

  path, scrub, provider, filter, model   vfs-core: the rules of VfsPath, the Scrubber, providers, NameFilter, the model
                                         (judged by the vfs-core tests)
  kitcore    VfsPath rules that the kit's corpus of refused paths must notice (judged by the kit's own test of the corpus)
  kit        vfs-testkit: every test of the contract kit made to pass without checking anything, and the kit's helpers for
             exceptions and secrets (judged by FaultsAreCaughtTest, which injects a defect for each kit test)
  commons    vfs-commons: path checks, secret handling, closing, threading (judged by the commons tests and the kit
             through the adapter)
  local      vfs-local: confinement to the root, allowed folders, writes (judged by the local tests and the kit)
  s3, azure, gcs   the cloud providers: the prefix join, conditional create, size limits, page tokens, folders, order,
             secret scrubbing and the authentication methods (judged by each module's tests against its emulator, and
             its stub servers). They need Docker.
  graph      vfs-graph: the prefix join, create-only, the folder delete, upload sessions, where the token goes, scrubbing,
             throttling and the token's cache (judged by its tests against the scripted Graph; no Docker) Without it the emulator tests are skipped and the mutants survive, so a
             missing Docker shows as survivors, never as a false "killed".

A mutant the tests do not catch is a "survivor": either a missing test, or an equivalent change that is explained
below. Each mutant must change the source exactly once, so a refactoring that moves the code makes this script fail
loudly instead of silently testing nothing. The source is restored after every mutant.

  scripts/mutation.py              run every mutant
  scripts/mutation.py path scrub   run the mutants whose group is "path" or "scrub"
  scripts/mutation.py --only TEXT  run the mutants whose id contains TEXT
  scripts/mutation.py --list       list them
  scripts/mutation.py --check      check that every mutant applies to the source (no Maven; quick)

Needs Maven and JDK 17 or later on the path, and Docker for the s3, azure and gcs groups. Takes a few minutes per group. Not part of CI (it is slow); run it when the
rules in VfsPath, Scrubber, NameFilter or VfsProviders change.
"""
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "vfs-core/src/main/java/io/github/rmansoor/vfs"
MVN_FLAGS = os.environ.get("MVN_FLAGS", "").split()   # for example MVN_FLAGS=-o to run Maven offline


def source(file):
    """A file name with a slash is relative to the repository; a bare name is in vfs-core."""
    return ROOT / file if "/" in file else SRC / file

# (group, id, file, old text, new text)
M = []


def mutant(group, mid, file, old, new):
    M.append((group, mid, file, old, new))


# ------------------------------------------------------------------------------------------------ VfsPath rules
P = "VfsPath.java"
mutant("path", "null: a null path is accepted as the root", P, 'if (path == null) {  ', 'if (false) {  ')
mutant("path", "length: no limit", P, 'if (path.length() > MAX_LENGTH) {', 'if (false) {')
mutant("path", "length: limit off by one (>=)", P, 'path.length() > MAX_LENGTH) {', 'path.length() >= MAX_LENGTH) {')
mutant("path", "length: limit off by one (+1)", P, 'path.length() > MAX_LENGTH) {', 'path.length() > MAX_LENGTH + 1) {')
mutant("path", "absolute: a leading / is accepted", P, 'if (path.startsWith("/")) {', 'if (false) {')
mutant("path", "control: nothing is a control character", P, 'if (Character.isISOControl(ch)) {', 'if (false) {')
mutant("path", "control: only C0 controls (DEL and C1 pass)", P, 'if (Character.isISOControl(ch)) {', 'if (ch < 0x20) {')
mutant("path", "control: C1 controls pass", P, 'if (Character.isISOControl(ch)) {', 'if (ch < 0x20 || ch == 0x7f) {')
mutant("path", "format: format characters pass", P, 'type == Character.FORMAT || type == Character.LINE_SEPARATOR', 'type == Character.LINE_SEPARATOR')
mutant("path", "format: line separators pass", P, 'type == Character.FORMAT || type == Character.LINE_SEPARATOR', 'type == Character.FORMAT')
mutant("path", "format: paragraph separators pass", P, '|| type == Character.PARAGRAPH_SEPARATOR) {', ') {')
mutant("path", "surrogate: an unpaired surrogate passes", P, 'if (Character.isSurrogate(ch)) {', 'if (false) {')
mutant("path", "surrogate: a valid pair is refused", P, 'if (Character.isHighSurrogate(ch) && i + 1 < path.length() && Character.isLowSurrogate(path.charAt(i + 1))) {', 'if (false) {')
mutant("path", "empty name: // is accepted", P, 'if (name.isEmpty()) {', 'if (false) {')
mutant("path", "dot: a . name is accepted", P, 'if (name.equals(".")) {', 'if (false) {')
mutant("path", "dotdot: a .. name is accepted", P, 'if (name.equals("..")) {', 'if (false) {')
mutant("path", "tilde: a name starting with ~ is accepted", P, 'if (name.startsWith("~")) {', 'if (false) {')
mutant("path", "space: leading space accepted", P, 'if (edgeSpace(name.charAt(0)) || edgeSpace', 'if (edgeSpace')
mutant("path", "space: trailing space accepted", P, 'edgeSpace(name.charAt(0)) || edgeSpace(name.charAt(name.length() - 1))', 'edgeSpace(name.charAt(0))')
mutant("path", "space: only a plain space counts", P, 'return Character.isSpaceChar(ch);', "return ch == ' ';")
mutant("path", "space: nothing counts", P, 'return Character.isSpaceChar(ch);', 'return false;')
mutant("path", "trailing slash: not dropped when checking", P, 'String clean = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;\n    for (String name', 'String clean = path;\n    for (String name')
mutant("path", "trailing slash: not dropped in of()", P, 'String clean = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;\n    return new VfsPath', 'String clean = path;\n    return new VfsPath')
mutant("path", "name: a missing name is accepted", P, 'if (name == null || name.isEmpty()) {  ', 'if (false) {  ')
mutant("path", "name: a name may contain /", P, "if (name.indexOf('/') >= 0) {", 'if (false) {')
# every refused ASCII character, one at a time
for ch in '\\%?#@:$*"<>|':
    mutant("path", f"forbidden: {ch!r} is accepted", P, 'static final String FORBIDDEN = "\\\\%?#@:$*\\"<>|";',
           'static final String FORBIDDEN = "' + ''.join(c for c in '\\%?#@:$*"<>|' if c != ch).replace('\\', '\\\\').replace('"', '\\"') + '";')
# operations
mutant("path", "child: the name is not checked", P, 'String problem = nameProblem(name);\n    if (problem != null) {', 'String problem = null;\n    if (problem != null) {')
mutant("path", "startsWith: compares text, not whole names", P, 'return segments.size() >= prefix.segments.size() && segments.subList(0, prefix.segments.size()).equals(prefix.segments);', 'return text.startsWith(prefix.text);')
mutant("path", "relativeTo: no check that it is below", P, 'if (!startsWith(prefix)) {', 'if (false) {')
mutant("path", "resolve: the joined path is not length-checked", P, 'return of(text + "/" + other.text);', 'return new VfsPath(List.copyOf(java.util.stream.Stream.concat(segments.stream(), other.segments.stream()).toList()), text + "/" + other.text);')
mutant("path", "compareTo: compares text", P, 'int n = Math.min(segments.size(), o.segments.size());', 'if (true) { return text.compareTo(o.text); }\n    int n = Math.min(segments.size(), o.segments.size());')

# ------------------------------------------------------------------------------------------------ Scrubber
S = "Scrubber.java"
mutant("scrub", "the raw secret is not masked", S, '      all.add(v);\n', '')
mutant("scrub", "a stripped secret is not masked", S, '      all.add(v.strip());\n', '')
mutant("scrub", "URL-encoded form not masked", S, '      all.add(URLEncoder.encode(v, StandardCharsets.UTF_8));\n', '')
mutant("scrub", "URL-encoded form with %20 not masked", S, '      all.add(URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20"));\n', '')
mutant("scrub", "Base64 form not masked", S, '      all.add(Base64.getEncoder().encodeToString(bytes));\n', '')
mutant("scrub", "Base64 without padding not masked", S, '      all.add(Base64.getEncoder().withoutPadding().encodeToString(bytes));\n', '')
mutant("scrub", "Base64 URL-safe not masked", S, '      all.add(Base64.getUrlEncoder().encodeToString(bytes));\n', '')
mutant("scrub", "Base64 URL-safe without padding not masked", S, '      all.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));\n', '')
mutant("scrub", "JSON-escaped form not masked", S, 'if (!json.equals(v)) {', 'if (false) {')
mutant("scrub", "lines of a multi-line secret not masked", S, 'if (v.indexOf(\'\\n\') >= 0) {', 'if (false) {')
mutant("scrub", "short lines of a multi-line secret are masked too (threshold 8 -> 0)", S, 'line.strip().length() >= 8', 'line.strip().length() >= 0')
mutant("scrub", "longest secret not replaced first", S, 'sorted.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));', 'sorted.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));')
mutant("scrub", "short secrets ignored", S, 'if (v == null || v.isEmpty()) {', 'if (v == null || v.length() < 4) {')
mutant("scrub", "scrub(): only the first occurrence", S, 'out = out.replace(needle, MASK);', 'out = out.replaceFirst(java.util.regex.Pattern.quote(needle), MASK);')
mutant("scrub", "scrub(null) throws", S, 'if (text == null) {\n      return null;\n    }\n    String out', 'String out')
mutant("scrub", "describe: message not scrubbed", S, 'sb.append(": ").append(scrub(message.replaceAll("\\\\s+", " ")));', 'sb.append(": ").append(message.replaceAll("\\\\s+", " "));')
mutant("scrub", "describe: newlines kept", S, 'message.replaceAll("\\\\s+", " ")', 'message')
mutant("scrub", "describe: causes not followed", S, 't = t.getCause();', 't = null;')
mutant("scrub", "describe: cause chain not limited", S, 'if (i == MAX_CAUSES) {', 'if (false) {')
mutant("scrub", "describe: a cause loop is not detected", S, 'seen.put(t, Boolean.TRUE) == null', 'true')
mutant("scrub", "sanitize: the original is kept as the cause", S, 'out.setStackTrace(error.getStackTrace());', 'out.initCause(error);')
mutant("scrub", "sanitize: the stack trace is dropped", S, 'out.setStackTrace(error.getStackTrace());', '')
mutant("scrub", "sanitize: the raw message is used", S, 'E out = factory.apply(describe(error));', 'E out = factory.apply(String.valueOf(error.getMessage()));')
mutant("scrub", "toString shows the secrets", S, 'return "Scrubber[" + needles.size() + " forms]";', 'return "Scrubber" + needles;')
mutant("scrub", "of(map): secrets of the map are ignored", S, 'return of(secrets.values());', 'return NONE;')

# ------------------------------------------------------------------------------------------------ providers, filter, model
V = "VfsProvider.java"
mutant("provider", "problems: a value is echoed", V, 'out.add("\'" + f.name() + "\' must be a whole number.");', 'out.add("\'" + f.name() + "\' must be a whole number, not " + value + ".");')
mutant("provider", "problems: a secret among the settings is accepted", V, '} else if (f.secret()) {\n        out.add("\'" + key + "\' is a secret and must not be kept with the settings.");', '} else if (false) {\n        out.add("");')
mutant("provider", "problems: a non-secret among the secrets is accepted", V, '} else if (!f.secret()) {', '} else if (false) {')
mutant("provider", "problems: an unknown setting is accepted", V, 'if (f == null) {\n        out.add("\'" + key + "\' is not a setting', 'if (false) {\n        out.add("\'" + key + "\' is not a setting')
mutant("provider", "problems: fields of other methods are required", V, 'if (!f.appliesTo(method)) {', 'if (false) {')
mutant("provider", "problems: required fields are not required", V, 'if (f.required()) {', 'if (false) {')
mutant("provider", "problems: numbers not checked", V, 'Long.parseLong(value.trim());', '')
mutant("provider", "problems: booleans not checked", V, 'if (!value.equals("true") && !value.equals("false")) {', 'if (false) {')
mutant("provider", "problems: choices not checked", V, 'if (!f.choices().contains(value)) {', 'if (false) {')
mutant("provider", "problems: unknown method not reported", V, 'if (!authMethods().contains(method)) {', 'if (false) {')
mutant("provider", "problems: wrong type not reported", V, 'if (!type().equals(connection.type())) {', 'if (false) {')
R = "VfsProviders.java"
mutant("provider", "providers: a duplicate type replaces/joins the first", R, '} else if (byType.containsKey(p.type())) {', '} else if (false) {')
mutant("provider", "providers: a bad type is accepted", R, 'if (type == null || !type.matches(VfsConnection.TYPE_PATTERN)) {', 'if (type == null) {')
mutant("provider", "providers: an incomplete provider is accepted", R, 'p.authMethods().isEmpty() ||', 'false ||')
mutant("provider", "providers: a loading error stops the others", R, 'catch (ServiceConfigurationError | RuntimeException | LinkageError e) {\n        failures++;', 'catch (RuntimeException e) {\n        failures++;')
mutant("provider", "providers: a provider that throws is not caught", R, 'catch (RuntimeException | LinkageError e) {\n      return "it failed', 'catch (LinkageError e) {\n      return "it failed')
mutant("provider", "providers: not sorted", R, 'out.sort(Comparator.comparing(VfsProvider::type));', '')
mutant("provider", "providers: result can be changed", R, 'return List.copyOf(out);\n  }\n\n  private static String problem', 'return out;\n  }\n\n  private static String problem')
mutant("filter", "filter: case matters", "NameFilter.java", 'String n = name.toLowerCase(Locale.ROOT);', 'String n = name;')
mutant("filter", "filter: patterns not lower-cased", "NameFilter.java", 'out.add(trimmed.toLowerCase(Locale.ROOT));', 'out.add(trimmed);')
mutant("filter", "filter: ? matches nothing special", "NameFilter.java", "(pattern.charAt(p) == '?' || pattern.charAt(p) == name.charAt(n))", "(pattern.charAt(p) == name.charAt(n))")
mutant("filter", "filter: only the first pattern is used", "NameFilter.java", 'for (String p : patterns) {\n      if (matches(p, n)) {', 'for (String p : patterns.subList(0, 1)) {\n      if (matches(p, n)) {')
mutant("filter", "filter: prefix match only", "NameFilter.java", 'return p == pattern.length();', 'return true;')
mutant("filter", "filter: a very long filter is accepted", "NameFilter.java", 'if (glob.length() > MAX_LENGTH) {', 'if (false) {')
mutant("model", "entry: a folder may have a size", "VfsEntry.java", 'if (kind == Kind.FOLDER && size != UNKNOWN_SIZE) {', 'if (false) {')
mutant("model", "entry: a size below -1 is accepted", "VfsEntry.java", 'if (size < UNKNOWN_SIZE) {', 'if (false) {')
mutant("model", "page: the limit is not capped", "Page.java", 'return requested <= 0 ? MAX_LIMIT : Math.min(requested, MAX_LIMIT);', 'return requested <= 0 ? MAX_LIMIT : requested;')
mutant("model", "page: the entries are not copied", "Page.java", 'entries = List.copyOf(Objects.requireNonNull(entries, "entries"));', 'entries = Objects.requireNonNull(entries, "entries");')
mutant("model", "field: a secret may have a default", "VfsField.java", 'if (secret && defaultValue != null) {', 'if (false) {')
mutant("model", "connection: the settings are not copied", "VfsConnection.java", 'settings = Map.copyOf(Objects.requireNonNull(settings, "settings"));', 'settings = Objects.requireNonNull(settings, "settings");')
mutant("model", "connection: a bad type is accepted", "VfsConnection.java", 'if (!type.matches(TYPE_PATTERN)) {', 'if (false) {')
mutant("model", "connection: a control character in the name is accepted", "VfsConnection.java", 'name.chars().anyMatch(Character::isISOControl)', 'false')
mutant("model", "client: exists() lets NotFound through", "VfsClient.java", 'return false;\n    }\n  }', 'throw e;\n    }\n  }')
mutant("model", "client: copy is allowed by default", "VfsClient.java", 'throw new VfsException.Unsupported("This storage cannot copy inside the store.");', '')

# ------------------------------------------------------------------------------------------------ kit and core
# The contract kit's corpus of refused paths (PathCorpus.REFUSED) is checked by the kit test paths_refusedTextNeverBecomesAPath.
# No defect of a provider can break that test (it only calls VfsPath), so each VfsPath rule that the corpus covers is
# mutated in the core instead, and the kit test must notice.
# (The "absolute" rule is left out: a leading / always makes an empty first name, which the "empty name" rule refuses too,
# so removing it changes the message and not the outcome. The core tests judge it by its message.)
KITCORE_RULES = ("empty name:", "dot:", "dotdot:", "tilde:", "space: leading", "space: trailing",
                 "control: nothing", "format: format characters", "surrogate: an unpaired", "length: no limit",
                 "forbidden: '$'", "forbidden: '%'", "forbidden: '?'", "forbidden: '@'", "forbidden: ':'", "forbidden: '\\\\'")
for _g, _id, _f, _o, _n in list(M):
    if _g == "path" and _id.startswith(KITCORE_RULES):
        M.append(("kitcore", "kit corpus: " + _id, _f, _o, _n))

K = "vfs-testkit/src/main/java/io/github/rmansoor/vfs/testkit/VfsProviderContract.java"
# Every kit test, neutralised: it returns before it checks anything. FaultsAreCaughtTest injects a defect that this test
# exists to find, so the neutralised test no longer fails on it. paths_refusedTextNeverBecomesAPath has no defect to inject
# (see kitcore above).
_kit = (ROOT / K).read_text()
for _m in re.finditer(r"(  @Test\n(?:  @Tag\(SLOW\)\n)?  protected void (\w+)\(\)[^{]*\{\n)", _kit):
    if _m.group(2) != "paths_refusedTextNeverBecomesAPath":
        mutant("kit", f"kit test {_m.group(2)} checks nothing", K, _m.group(1), _m.group(1) + "    if (true) {\n      return;\n    }\n")
mutant("kit", "kit helper: an exception may be of any type", K, "T t = assertThrows(type, call::run);", '@SuppressWarnings("unchecked") T t = (T) assertThrows(Throwable.class, call::run);')
mutant("kit", "kit helper: no secret is looked for", K, "    if (s.isEmpty()) {\n      return;\n    }\n    Set<Throwable> seen", "    if (true) {\n      return;\n    }\n    Set<Throwable> seen")
# Not mutated alone: the search of the messages and of the causes is covered a second time by the search of the printed stack
# trace, which holds both. They stay in the helper for the precise failure message; removing all three is the mutant above.
mutant("kit", "kit helper: the stack trace is not searched for secrets", K, 'assertEquals(s.scrub(trace), trace, "A secret is in the printed stack trace: " + s.scrub(trace).lines().limit(3).toList());', "")
mutant("kit", "kit helper: an error without a message is accepted", K, 'assertFalse(t.getMessage().isBlank(), "An error must say what went wrong.");', "")
mutant("kit", "kit helper: a page larger than its limit is accepted", K, 'assertTrue(page.entries().size() <= Page.limit(limit), "a page has at most "', 'assertTrue(true, "a page has at most "')
# Not mutated: the check that wrongSecrets differs from the real secrets only gives a clearer message. Without it the
# credential test still fails, because nothing is denied (the fault WRONG_SECRETS_ARE_THE_RIGHT_ONES shows that).
mutant("kit", "kit: short secrets are accepted (they cannot be looked for)", K, 'assertTrue(e.getValue().length() >= TestRoot.MIN_SECRET_LENGTH,\n          "The test secret', 'assertTrue(true,\n          "The test secret')

# ------------------------------------------------------------------------------------------------ vfs-commons
C = "vfs-commons/src/main/java/io/github/rmansoor/vfs/commons/"
mutant("commons", "parser: the path of a URI is not checked", C + "VfsFileNameParser.java", "    checkPath(path);\n", "")
mutant("commons", "file object: a percent sign in a name is accepted", C + "VfsFileNameParser.java", "return VfsPath.of(relative);", 'return VfsPath.of(relative.replace("%", "pct"));')
mutant("commons", "file object: control characters in a name are accepted", C + "VfsFileNameParser.java", "return VfsPath.of(relative);", 'return VfsPath.of(relative.replaceAll("\\\\p{Cntrl}", "c"));')
mutant("commons", "file object: ${ in a name is accepted", C + "VfsFileNameParser.java", "return VfsPath.of(relative);", 'return VfsPath.of(relative.replace("$", "dollar"));')
mutant("commons", "parser: user, password, port or query are accepted", C + "VfsFileNameParser.java", "if (NOT_IN_AUTHORITY.indexOf(authority.charAt(i)) >= 0) {", "if (false) {")
mutant("commons", "parser: '@' is not refused in the connection name", C + "VfsFileNameParser.java", 'private static final String NOT_IN_AUTHORITY = "@:?#\\\\";', 'private static final String NOT_IN_AUTHORITY = ":?#\\\\";')
mutant("commons", "parser: the query secret may be echoed (commons-vfs2's own message)", C + "VfsConnectionFileProvider.java", "    org.apache.commons.vfs2.FileName name = parseUri(baseFile != null ? baseFile.getName() : null, uri);\n    return findFile(name, options);", "    return super.findFile(baseFile, uri, options);")
mutant("commons", "parser: control characters in a connection name are accepted", C + "VfsFileNameParser.java", "name.chars().anyMatch(Character::isISOControl)", "false")
mutant("commons", "parser: UTF-8 escapes are not decoded", C + "VfsFileNameParser.java", "String decoded = decodeEscapes(rest.toString(), false);", "String decoded = rest.toString();")
mutant("commons", "parser: a bad UTF-8 escape is accepted", C + "VfsFileNameParser.java", ".onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)", ".onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)")
mutant("commons", "uris: ':' in a connection name is not encoded", C + "VfsUris.java", "{'/', '?', '#', '@', ':', '\\\\', ' '}", "{'/', '?', '#', '@', '\\\\', ' '}")
mutant("commons", "uris: '/' in a connection name is not encoded", C + "VfsUris.java", "{'/', '?', '#', '@', ':', '\\\\', ' '}", "{'?', '#', '@', ':', '\\\\', ' '}")
mutant("commons", "file system: a provider's error text is not scrubbed again", C + "VfsFileSystem.java", 'action + " \\"" + name.getFriendlyURI() + "\\": " + scrubber.scrub(e.getMessage()));', 'action + " \\"" + name.getFriendlyURI() + "\\": " + e.getMessage());')
mutant("commons", "file system: an unexpected exception of the client is not scrubbed", C + "VfsFileSystem.java", 'action + " \\"" + name.getFriendlyURI() + "\\": " + scrubber.describe(e));', 'action + " \\"" + name.getFriendlyURI() + "\\": " + e.getMessage());')
mutant("commons", "file system: the error of open is not scrubbed", C + "VfsFileSystem.java", '"Cannot open the connection: " + s.scrub(e.getMessage()));\n      } catch (IllegalArgumentException e) {', '"Cannot open the connection: " + e.getMessage());\n      } catch (IllegalArgumentException e) {')
mutant("commons", "file system: an IllegalArgumentException of open is not scrubbed", C + "VfsFileSystem.java", '"Cannot open the connection: " + s.scrub(e.getMessage()));\n      } catch (RuntimeException e) {', '"Cannot open the connection: " + e.getMessage());\n      } catch (RuntimeException e) {')
mutant("commons", "file system: a crash of open is not scrubbed", C + "VfsFileSystem.java", '"Cannot open the connection: " + s.describe(e));', '"Cannot open the connection: " + e.getMessage());')
mutant("commons", "file system: the resolver's own exception message is reported", C + "VfsFileSystem.java", '"Cannot open the connection: the connection resolver failed (" + e.getClass().getSimpleName() + ")."', '"Cannot open the connection: the connection resolver failed (" + e.getMessage() + ")."')
mutant("commons", "file system: the scrubber is kept after close", C + "VfsFileSystem.java", "      client = null;\n      scrubber = Scrubber.NONE;\n", "      client = null;\n")
mutant("commons", "file system: the client is not closed with the file system", C + "VfsFileSystem.java", "    if (old != null) {\n      old.close();\n    }", "")
mutant("commons", "file system: the client is opened without a lock", C + "VfsFileSystem.java", "    synchronized (lock) {\n      if (client != null) {\n        return client;\n      }", "    {\n      if (client != null) {\n        return client;\n      }")
mutant("commons", "file system: an unknown provider type is not reported", C + "VfsFileSystem.java", "if (provider == null) {", "if (false) {")
mutant("commons", "file system: a created file object is not checked against VfsPath", C + "VfsFileSystem.java", "VfsPath path = VfsFileNameParser.toVfsPath(name.getPath());", "VfsPath path = VfsPath.ROOT;")
mutant("commons", "exception: a NotFound error loses its kind", C + "VfsFileSystemException.java", "    if (e instanceof VfsException.NotFound) {\n      return Kind.NOT_FOUND;", "    if (e instanceof VfsException.NotFound) {\n      return Kind.OTHER;")
mutant("commons", "exception: AccessDenied loses its kind", C + "VfsFileSystemException.java", "} else if (e instanceof VfsException.AccessDenied) {\n      return Kind.ACCESS_DENIED;", "} else if (e instanceof VfsException.AccessDenied) {\n      return Kind.UNAVAILABLE;")
mutant("commons", "exception: NotEmpty loses its kind", C + "VfsFileSystemException.java", "} else if (e instanceof VfsException.NotEmpty) {\n      return Kind.NOT_EMPTY;", "} else if (e instanceof VfsException.NotEmpty) {\n      return Kind.OTHER;")
mutant("commons", "file object: a listing does not give its children their entry", C + "VfsFileObject.java", "        v.preset(e);\n", "")
mutant("commons", "file object: only the first page of a listing is read", C + "VfsFileObject.java", "      token = page.nextToken();\n    } while (token != null);", "      token = null;\n    } while (token != null);")
mutant("commons", "file object: a stale entry survives a change", C + "VfsFileObject.java", "  @Override\n  protected void onChange() {\n    forget();\n  }", "  @Override\n  protected void onChange() {\n  }")
mutant("commons", "spool: the temporary file is not deleted", C + "SpoolingOutputStream.java", "    } finally {\n      cleanable.clean();\n    }", "    } finally {\n    }")
mutant("commons", "spool: the length is not counted", C + "SpoolingOutputStream.java", "    length += len;\n", "")
mutant("commons", "spool: a closed stream accepts bytes", C + "SpoolingOutputStream.java", "    if (closed) {\n      throw new IOException(\"The stream is closed.\");\n    }", "")
mutant("commons", "spool: the content never leaves memory", C + "SpoolingOutputStream.java", "if (memory != null && memory.size() + len > memoryLimit) {", "if (false) {")
mutant("commons", "spool: a failed upload is not reported", C + "SpoolingOutputStream.java", "      throw errors.apply(e);", "      return;")

# ------------------------------------------------------------------------------------------------ vfs-local
L = "vfs-local/src/main/java/io/github/rmansoor/vfs/local/LocalProvider.java"
mutant("local", "confine: a link that leads outside is followed", L, "if (!real.startsWith(boundary)) {", "if (false) {")
mutant("local", "confine: links are not resolved at all", L, "      if (Files.isSymbolicLink(next)) {\n        if (last && !followLast) {", "      if (false) {\n        if (last && !followLast) {")
mutant("local", "confine: a dangling link or a loop is followed", L, '        } catch (IOException e) {\n          throw new VfsException.AccessDenied("A link on the path leads nowhere or in a loop.");\n        }', "        } catch (IOException e) {\n          real = next;\n        }")
mutant("local", "confine: delete follows a link in the last name", L, "        if (last && !followLast) {\n          return next;\n        }", "")
mutant("local", "open: the prefix is not confined to the container", L, "Path root = confine(container, container, connection.prefix(), true);", "Path root = container.resolve(connection.prefix().toString());")
mutant("local", "open: any container is allowed", L, "if (container.startsWith(a)) {", "if (true) {")
mutant("local", "open: a sibling folder with the same name start is allowed", L, "if (container.startsWith(a)) {", "if (container.toString().startsWith(a.toString())) {")
mutant("local", "open: nothing configured allows everything", L, 'String value = System.getProperty(ROOTS_PROPERTY, "");', 'String value = System.getProperty(ROOTS_PROPERTY, "/");')
mutant("local", "open: a relative container is accepted", L, "      if (!given.isAbsolute()) {\n        throw new VfsException.InvalidPath(\"The container must be the absolute path of a folder.\");\n      }\n", "")
mutant("local", "list: links that lead outside are listed", L, "            if (!real.startsWith(root)) {\n              continue;\n            }", "")
# Not mutated: the listing's "continue" for a dangling link is a second line of defence. Without it the next call, readAttributes,
# fails on the same link and the entry is left out all the same. (A dangling link is refused for reading and writing by confine.)
mutant("local", "list: temporary files are listed", L, "if (name.startsWith(TEMP_PREFIX) || VfsPath.nameProblem(name) != null) {", "if (VfsPath.nameProblem(name) != null) {")
mutant("local", "list: names that VfsPath refuses are listed", L, "if (name.startsWith(TEMP_PREFIX) || VfsPath.nameProblem(name) != null) {", "if (name.startsWith(TEMP_PREFIX)) {")
mutant("local", "write: the new file is not published atomically", L, "Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);", "Files.copy(tmp, target, StandardCopyOption.REPLACE_EXISTING);")
mutant("local", "write: a conditional create is not atomic", L, "        Files.createLink(target, tmp);\n        Files.delete(tmp);", "        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);")
mutant("local", "write: a folder at the path is overwritten", L, "      if (Files.isDirectory(target)) {\n        throw new VfsException.AlreadyExists(\"A folder is there.\");\n      }\n", "")
mutant("local", "write: a failed write leaves its temporary file", L, "      if (tmp != null) {\n          try {\n            Files.deleteIfExists(tmp);", "      if (false) {\n          try {\n            Files.deleteIfExists(tmp);")
mutant("local", "write: the length of prefix and path together is not checked", L, "      prefix.resolve(p);\n", "")
mutant("local", "errors: the message of an I/O error is reported", L, '"The local file system failed (" + e.getClass().getSimpleName() + ")."', '"The local file system failed (" + e.getMessage() + ")."')
mutant("local", "close: a closed client keeps working", L, "      closed.set(true);", "")


# ------------------------------------------------------------------------------------------------ vfs-s3
S3 = "vfs-s3/src/main/java/io/github/rmansoor/vfs/s3/S3VfsClient.java"
S3P = "vfs-s3/src/main/java/io/github/rmansoor/vfs/s3/S3Provider.java"
mutant("s3", "prefix: the connection's prefix is not joined", S3, "return prefix.resolve(path).toString();", "return path.toString();")
mutant("s3", "conditional: the If-None-Match header is not sent", S3, 'req.ifNoneMatch("*");           // a conditional create', "// no header")
mutant("s3", "fallback: the check after a 501 is skipped", S3,
       '          if (head(file, key) != null) {\n            throw new VfsException.AlreadyExists("There is already a file at " + file + ".");\n          }\n          put(',
       "          put(")
mutant("s3", "fallback: a 501 is not remembered", S3, "          conditionalUnsupported = true;\n", "")
mutant("s3", "write: a folder at the path is overwritten", S3,
       '    if (isFolder(file, key)) {\n      throw new VfsException.AlreadyExists("There is a folder at " + file + ".");\n    }\n', "")
mutant("s3", "size: a known length over the limit is sent", S3, "    if (length > maxObjectSize) {\n      throw tooBig();", "    if (false) {\n      throw tooBig();")
mutant("s3", "size: an unknown length is spooled without a limit", S3, "Files.copy(new LimitedStream(source, maxObjectSize), spool", "Files.copy(source, spool")
mutant("s3", "token: a token without the tag is taken", S3, "if (!token.startsWith(TOKEN_TAG) || token.length() == TOKEN_TAG.length()) {", "if (token.isEmpty()) {")
mutant("s3", "order: entries are not sorted in the store's order", S3, "    items.sort((x, y) -> compareUtf8(x.sortKey, y.sortKey));\n", "")
mutant("s3", "delete: a folder with entries is not NotEmpty", S3,
       '    if (other) {\n      throw new VfsException.NotEmpty("The folder " + path + " is not empty.");\n    }\n', "")
mutant("s3", "list: a missing folder is an empty page", S3, '      throw new VfsException.NotFound("There is no folder " + folder + ".");', "      return new Page(List.of(), null);")
mutant("s3", "scrub: an access error carries the SDK's raw text and cause", S3,
       "        return scrubber.sanitize(VfsException.AccessDenied::new, e);\n      }\n      if (status == 412",
       "        return new VfsException.AccessDenied(String.valueOf(e.getMessage()), e);\n      }\n      if (status == 412")
mutant("s3", "iam: the server's identity is not used", S3P, "b.credentialsProvider(DefaultCredentialsProvider.builder().build());",
       'b.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("unused-key", "unused-secret")));')
mutant("s3", "keys: the session token is dropped", S3P, "AwsCredentials creds = token == null ? AwsBasicCredentials.create(access, secret) : AwsSessionCredentials.create(access, secret, token);",
       "AwsCredentials creds = AwsBasicCredentials.create(access, secret);")
mutant("s3", "endpoint: a user name and password in it are accepted", S3P, "    if (uri.getUserInfo() != null) {", "    if (false) {")
mutant("s3", "endpoint: a preset's placeholder is accepted", S3P, "if (endpoint.indexOf('{') >= 0 || endpoint.indexOf('}') >= 0) {", "if (false) {")

# ------------------------------------------------------------------------------------------------ vfs-azure
AZ = "vfs-azure/src/main/java/io/github/rmansoor/vfs/azure/AzureVfsClient.java"
AZP = "vfs-azure/src/main/java/io/github/rmansoor/vfs/azure/AzureProvider.java"
mutant("azure", "prefix: the connection's prefix is not joined", AZ, "return prefix.resolve(path).toString();", "return path.toString();")
mutant("azure", "conditional: If-None-Match is not sent", AZ, 'new BlobRequestConditions().setIfNoneMatch("*");', "new BlobRequestConditions();")
mutant("azure", "write: a folder at the path is overwritten", AZ,
       '    if (isFolder(file, key)) {\n      throw new VfsException.AlreadyExists("There is a folder at " + file + ".");\n    }\n', "")
mutant("azure", "size: a known length over the limit is sent", AZ, "    if (length > maxObjectSize) {\n      throw tooBig();", "    if (false) {\n      throw tooBig();")
mutant("azure", "size: an unknown length is spooled without a limit", AZ, "Files.copy(new LimitedStream(source, maxObjectSize), spool", "Files.copy(source, spool")
mutant("azure", "token: a token without the tag is taken", AZ, "if (!token.startsWith(TOKEN_TAG) || token.length() == TOKEN_TAG.length()) {", "if (token.isEmpty()) {")
mutant("azure", "order: entries are not sorted in the store's order", AZ, "    items.sort((x, y) -> compareUtf8(x.sortKey, y.sortKey));\n", "")
mutant("azure", "delete: a folder with entries is not NotEmpty", AZ,
       '    if (isFolder(path, key)) {\n      throw new VfsException.NotEmpty("The folder " + path + " is not empty.");\n    }\n', "")
mutant("azure", "scrub: an access error carries the SDK's raw text and cause", AZ,
       "      if (status == 401 || status == 403) {\n        return scrubber.sanitize(VfsException.AccessDenied::new, e);",
       "      if (status == 401 || status == 403) {\n        return new VfsException.AccessDenied(String.valueOf(e.getMessage()), e);")
mutant("azure", "scrub: the SAS signature alone is not masked", AZP, ".with(signatureOf(token));", ";")
mutant("azure", "token: a service principal's token request has no time limit", AZP, "b.credential(new TimedCredential(cb.build(), tokenTimeout));", "b.credential(cb.build());")
mutant("azure", "token: a wrapped authentication failure is not AccessDenied", AZ, "    if (authenticationFailed(e)) {", "    if (e instanceof ClientAuthenticationException) {")
mutant("azure", "endpoint: a service principal may use http", AZP, '&& endpoint.regionMatches(true, 0, "http://", 0, 7)) {', "&& false) {")
mutant("azure", "endpoint: a query (a pasted SAS) is accepted", AZP, "    if (uri.getUserInfo() != null || uri.getQuery() != null) {", "    if (uri.getUserInfo() != null) {")
mutant("azure", "sas: the token is not used", AZP, "        b.sasToken(token);\n", "")

# ------------------------------------------------------------------------------------------------ vfs-gcs
GC = "vfs-gcs/src/main/java/io/github/rmansoor/vfs/gcs/GcsVfsClient.java"
GCP = "vfs-gcs/src/main/java/io/github/rmansoor/vfs/gcs/GcsProvider.java"
mutant("gcs", "prefix: the connection's prefix is not joined", GC, "return prefix.resolve(path).toString();", "return path.toString();")
mutant("gcs", "conditional: ifGenerationMatch=0 is not sent", GC,
       "WriteChannel channel = overwrite ? storage.writer(target) : storage.writer(target, Storage.BlobWriteOption.doesNotExist());",
       "WriteChannel channel = storage.writer(target);")
mutant("gcs", "upload: a failed stream publishes what was sent (as the SDK's createFrom does)", GC,
       "    for (int n; (n = source.read(buffer)) >= 0; ) {\n      ByteBuffer b = ByteBuffer.wrap(buffer, 0, n);\n      while (b.hasRemaining()) {\n        channel.write(b);\n      }\n    }\n    channel.close();",
       "    try (channel) {\n      for (int n; (n = source.read(buffer)) >= 0; ) {\n        ByteBuffer b = ByteBuffer.wrap(buffer, 0, n);\n        while (b.hasRemaining()) {\n          channel.write(b);\n        }\n      }\n    }")
mutant("gcs", "list: entries outside the folder's prefix are taken", GC, "      if (b.getName().startsWith(dir)) {", "      if (true) {")
mutant("gcs", "write: a folder at the path is overwritten", GC,
       '    if (isFolder(file, key)) {\n      throw new VfsException.AlreadyExists("There is a folder at " + file + ".");\n    }\n', "")
mutant("gcs", "size: a known length over the limit is sent", GC, "    if (length > maxObjectSize) {\n      throw tooBig();", "    if (false) {\n      throw tooBig();")
mutant("gcs", "size: a stream is not limited", GC, "new Tracking(new LimitedStream(in, maxObjectSize));", "new Tracking(in);")
mutant("gcs", "token: a token without the tag is taken", GC, "if (!token.startsWith(TOKEN_TAG) || token.length() == TOKEN_TAG.length()) {", "if (token.isEmpty()) {")
mutant("gcs", "order: entries are not sorted in the store's order", GC, "    items.sort((x, y) -> compareUtf8(x.sortKey, y.sortKey));\n", "")
mutant("gcs", "delete: a folder with entries is not NotEmpty", GC,
       '    if (other) {\n      throw new VfsException.NotEmpty("The folder " + path + " is not empty.");\n    }\n', "")
mutant("gcs", "errors: a refused token is not AccessDenied", GC, "    if (tokenRefused(e)) {", "    if (false) {")
mutant("gcs", "scrub: the private key's forms are not masked", GCP, ".with(privateKeyForms(creds));", ";")
mutant("gcs", "endpoint: a query is accepted", GCP, "    if (uri.getUserInfo() != null || uri.getQuery() != null) {", "    if (uri.getUserInfo() != null) {")

# ------------------------------------------------------------------------------------------------ vfs-sftp
SF = "vfs-sftp/src/main/java/io/github/rmansoor/vfs/sftp/SftpVfsClient.java"
SFP = "vfs-sftp/src/main/java/io/github/rmansoor/vfs/sftp/SftpProvider.java"
mutant("sftp", "host key: a server with another key is trusted", SFP, "boolean ok = pins.matches(key);", "boolean ok = true;")
mutant("sftp", "isolation: the keys in the host's ~/.ssh are offered", SFP,
       "    ssh.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);\n", "")
mutant("sftp", "isolation: the host's ~/.ssh/config is read", SFP, ".hostConfigEntryResolver(HostConfigEntryResolver.EMPTY)", "")
mutant("sftp", "confine: a path that leads outside is used", SF,
       '    if (!within(real, inside)) {\n      throw new VfsException.AccessDenied("The path leads outside',
       '    if (false) {\n      throw new VfsException.AccessDenied("The path leads outside')
mutant("sftp", "links: a link is taken for what it is called, not where it leads", SF, "if (!a.isSymbolicLink()) {", "if (true) {")
mutant("sftp", "list: a link that leads outside is listed", SF,
       "          if (!within(real, inside)) {\n            continue;", "          if (false) {\n            continue;")
mutant("sftp", "prefix: a path too long with the prefix is sent", SF,
       "    prefix.resolve(p); // too long together with the prefix: InvalidPath, before anything is sent\n", "")
mutant("sftp", "create: create-only replaces a file that appeared", SF, "sftp.rename(tmp, target); // refused", "replace(tmp, target); // refused")
mutant("sftp", "list: temporary files of writes are listed", SF, " || name.startsWith(TEMP_PREFIX)", "")

# ------------------------------------------------------------------------------------------------ vfs-smb
SM = "vfs-smb/src/main/java/io/github/rmansoor/vfs/smb/SmbVfsClient.java"
SMP = "vfs-smb/src/main/java/io/github/rmansoor/vfs/smb/SmbProvider.java"
mutant("smbunit", "smb1: the multi-protocol (SMB 1) negotiate is sent", SMP, ".withMultiProtocolNegotiate(false)", ".withMultiProtocolNegotiate(true)")
mutant("smbunit", "signing: messages need not be signed", SMP, ".withSigningRequired(true)", ".withSigningRequired(false)")
mutant("smbunit", "dfs: referrals to other servers are followed", SMP, ".withDfsEnabled(false)", ".withDfsEnabled(true)")
mutant("smbunit", "confine: a sibling whose name starts the same is inside", SM, 'return a.equals(r) || a.startsWith(r + "\\\\");', "return a.startsWith(r);")
mutant("smbunit", "confine: names are compared with case", SM, "String a = n.toLowerCase(Locale.ROOT);", "String a = n;")
mutant("smb", "prefix: the connection's prefix is not joined", SM, "VfsPath full = prefix.resolve(p);", "VfsPath full = p;")
mutant("smb", "create: create-only replaces a file that appeared", SM, "f.rename(target, overwrite);", "f.rename(target, true);")
mutant("smb", "list: temporary files of writes are listed", SM, " || name.startsWith(TEMP_PREFIX)", "")

# ------------------------------------------------------------------------------------------------ vfs-graph
GC = "vfs-graph/src/main/java/io/github/rmansoor/vfs/graph/GraphVfsClient.java"
GH = "vfs-graph/src/main/java/io/github/rmansoor/vfs/graph/GraphHttp.java"
mutant("graph", "prefix: the connection's prefix is not joined", GC, "    return prefix.resolve(p);", "    return p;")
mutant("graph", "create: a create without overwrite replaces (conflictBehavior)", GC, 'return overwrite ? "replace" : "fail";', 'return "replace";')
mutant("graph", "delete: a folder with entries is deleted with them", GC, "if (it.folder() && hasEntries(it)) {", "if (false) {")
mutant("graph", "delete: the folder's eTag is not checked (If-Match)", GC,
       'it.folder() && it.etag() != null ? Map.of("If-Match", it.etag()) : Map.of();', "Map.<String, String>of();")
mutant("graph", "write: a file over 4 MiB is sent in one PUT", GC, "if (length >= 0 && length <= SIMPLE_MAX) {", "if (length >= 0) {")
mutant("graph", "write: a longer stream than announced is published (simple upload)", GC, "        if (!atEnd(in)) {", "        if (false) {")
mutant("graph", "write: a longer stream than announced is published (session)", GC, "if (last && !atEnd(in)) {", "if (false) {")
mutant("graph", "token: the download URL gets the token", GH, "HttpResponse<InputStream> d = stream(where, Map.of());",
       'HttpResponse<InputStream> d = stream(where, Map.of("Authorization", "Bearer " + t));')
mutant("graph", "token: the upload URL gets the token", GH, 'return send(method, uri, body, contentType, headers, "SharePoint");',
       "return graphCall(method, uri, body, contentType, headers);")
mutant("graph", "token: a next-page link to another host is followed", GH, "if (link == null || !link.startsWith(base)) {", "if (link == null) {")
mutant("graph", "https: an upload or download URL that isn't https is used", GH,
       "if (!(https || http) || u.getRawAuthority() == null) {", "if (false) {")
mutant("graph", "scrub: the access token is not scrubbed", GH, "    addSecrets(t);\n", "")
mutant("graph", "throttling: Retry-After is not honoured", GH, "return Math.max(0, Long.parseLong(v)) * 1000;", "return 1000;")
mutant("graph", "token: no cache, a token per call", GH, "if (token != null && now < tokenEnds - TOKEN_MARGIN_MILLIS) {", "if (false) {")

# Considered and left out, because no test can tell them from the original (equivalent), or no emulator can show them:
#   smb "confine: the server's name of an opened entry is not checked" (confined()): the check works on Windows, where a
#     symbolic link is a reparse point that smbj follows. Samba hides links from every client (README), so no test here
#     can make an open land outside the prefix; inside() itself is mutated above, through SmbProviderTest.
#   smb "delete: a link is deleted through, not itself" (FILE_OPEN_REPARSE_POINT): the same reason, Samba shows no link.
#   smb "encryption: a session that isn't encrypted is taken when encryption is required": Samba 4.23 encrypts every SMB 3
#     session it can, so the refusal can't be shown against it; the setting's checks are in SmbProviderTest.
#   s3/azure/gcs "list: names that VfsPath refuses are listed" (the nameProblem check): equivalent, because folder.child(name)
#     refuses the same names and the entry is skipped; the check is kept for clarity.
#   s3/gcs "close: a closed client keeps working": the SDK clients refuse calls after close() themselves, so the contract
#     test passes either way; the own check makes the error the same for every provider.
#   gcs "read: the generation found by stat is not pinned": fake-gcs-server cannot replace an object in the middle of a
#     read in a way a test can time; not tested, and so not mutated.
#   gcs "key: another credential type is taken": the type check is inside ServiceAccountCredentials.fromStream, and the
#     provider's types (it needs a ServiceAccountCredentials) leave no one-line change that accepts another type. A
#     first try (the general loader, then fromStream) was equivalent for that reason. GcsProviderTest checks that external
#     account and user credential files are refused and that the command of an external account file never runs.
#   s3 "keys: the secret is not added to the scrubber" (scrubber.with(secret, token)): equivalent, Scrubber.of(secrets)
#     already holds both values.


# What judges each group: the Maven goals and the tests.
SUREFIRE = ["-Dsurefire.failIfNoSpecifiedTests=false", "-Denforcer.skip=true"]
RUNS = {
    "core": ["-pl", "vfs-core", "test"],
    "kitcore": ["-pl", "vfs-core,vfs-testkit", "test", "-Dtest=InMemoryFullContractTest#paths_refusedTextNeverBecomesAPath"],
    "kit": ["-pl", "vfs-core,vfs-testkit", "test", "-Dtest=FaultsAreCaughtTest"],
    "commons": ["-pl", "vfs-core,vfs-testkit,vfs-commons", "test", "-Dtest=VfsConnection*Test,SpoolingOutputStreamTest,Adapter*ContractTest"],
    "local": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-local", "test", "-Dtest=LocalConfinementTest,LocalContractTest,LocalPrefixContractTest"],
    "s3": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-s3", "test",
           "-Dtest=S3ContractTest,S3MinioBehaviourTest,S3StubServerTest,S3ProviderTest,S3IamMethodTest"],
    "azure": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-azure", "test",
              "-Dtest=AzureContractTest,AzureSasContractTest,AzureBehaviourTest,AzureStubServerTest,AzureProviderTest,AzureServicePrincipalTest"],
    "gcs": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-gcs", "test", "-Dtest=GcsContractTest,GcsBehaviourTest,GcsProviderTest"],
    "smbunit": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-smb", "test", "-Dtest=SmbProviderTest"],
    "smb": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-smb", "test", "-Dtest=SmbContractTest,SmbSambaBehaviourTest,SmbProviderTest"],
    "graph": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-graph", "test",
              "-Dtest=GraphContractTest,GraphCertificateContractTest,GraphScriptedStoreTest,GraphProviderTest"],
    "sftp": ["-pl", "vfs-core,vfs-testkit,vfs-commons,vfs-sftp", "test", "-Dtest=SftpContractTest,SftpProviderTest,SftpIsolationTest"],
}


def run_tests(group="path"):
    run = RUNS.get(group, RUNS["core"])
    try:
        p = subprocess.run(["mvn", "-q", "-B", "-ntp"] + MVN_FLAGS + SUREFIRE + run, cwd=ROOT, capture_output=True, text=True,
                           timeout=900)
    except subprocess.TimeoutExpired:
        return "killed", "timeout: a mutant that makes a test hang is caught by the time limit"
    out = p.stdout + p.stderr
    if p.returncode == 0:
        return "survived", out
    if "COMPILATION ERROR" in out:
        return "does not compile", out
    return "killed", out


def main():
    args = sys.argv[1:]
    if args == ["--check"]:
        bad = 0
        for group, mid, file, old, new in M:
            n = source(file).read_text().count(old)
            if n != 1 or old == new:
                print(f"[{group}] {mid}: the text to change occurs {n} times in {file}" if n != 1 else f"[{group}] {mid}: no change")
                bad += 1
        print(f"{len(M)} mutants, {bad} cannot be applied")
        return 1 if bad else 0
    if args == ["--list"]:
        for g, mid, *_ in M:
            print(f"[{g}] {mid}")
        return 0
    if args[:1] == ["--only"]:
        chosen = [m for m in M if any(a in m[1] for a in args[1:])]
    else:
        chosen = [m for m in M if not args or m[0] in args]
    results = {"killed": 0, "survived": [], "does not compile": []}
    for group, mid, file, old, new in chosen:
        path = source(file)
        original = path.read_text()
        n = original.count(old)
        if n != 1:
            print(f"ERROR: [{group}] {mid}: the text to change occurs {n} times in {file}, expected 1")
            return 2
        try:
            path.write_text(original.replace(old, new))
            status, out = run_tests(group)
        finally:
            path.write_text(original)
        if status == "killed":
            results["killed"] += 1
            failed = [l.strip() for l in out.splitlines() if l.strip().startswith("[ERROR]") and ("Test." in l or "Test:" in l or "Test.java" in l)]
            print(f"killed    [{group}] {mid}")
        else:
            results[status].append(mid)
            print(f"{status.upper():9} [{group}] {mid}")
        sys.stdout.flush()
    print()
    print(f"{len(chosen)} mutants: {results['killed']} killed, {len(results['survived'])} survived, "
          f"{len(results['does not compile'])} did not compile")
    for k in ("survived", "does not compile"):
        for mid in results[k]:
            print(f"  {k}: {mid}")
    return 1 if results["survived"] or results["does not compile"] else 0


if __name__ == "__main__":
    sys.exit(main())
