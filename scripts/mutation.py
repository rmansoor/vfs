#!/usr/bin/env python3
"""Mutation check for vfs-core.

Removes one protection at a time from the source (a "mutant"), runs the vfs-core tests, and requires them to fail.
A mutant the tests do not catch is a "survivor": either a missing test, or an equivalent change that is explained
below. Each mutant must change the source exactly once, so a refactoring that moves the code makes this script fail
loudly instead of silently testing nothing. The source is restored after every mutant.

  scripts/mutation.py              run every mutant
  scripts/mutation.py path scrub   run the mutants whose group is "path" or "scrub"
  scripts/mutation.py --only TEXT  run the mutants whose id contains TEXT
  scripts/mutation.py --list       list them

Needs Maven and JDK 17 or later on the path. Takes a few minutes. Not part of CI (it is slow); run it when the
rules in VfsPath, Scrubber, NameFilter or VfsProviders change.
"""
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "vfs-core/src/main/java/io/github/rmansoor/vfs"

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


def run_tests():
    p = subprocess.run(["mvn", "-q", "-B", "-ntp", "-Denforcer.skip=true", "-pl", "vfs-core", "test"], cwd=ROOT,
                       capture_output=True, text=True)
    out = p.stdout + p.stderr
    if p.returncode == 0:
        return "survived", out
    if "COMPILATION ERROR" in out:
        return "does not compile", out
    return "killed", out


def main():
    args = sys.argv[1:]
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
        path = SRC / file
        original = path.read_text()
        n = original.count(old)
        if n != 1:
            print(f"ERROR: [{group}] {mid}: the text to change occurs {n} times in {file}, expected 1")
            return 2
        try:
            path.write_text(original.replace(old, new))
            status, out = run_tests()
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
