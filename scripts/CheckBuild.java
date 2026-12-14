import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Build checks for one Maven module, run by Maven in the verify phase (see the root pom) and by CI:
 *
 * <ol>
 * <li>no source file under src/ mentions the Pentaho or Kettle packages;</li>
 * <li>pom.xml has no dependency, plugin, parent or extension from a Pentaho or Kettle group;</li>
 * <li>no class file under target/classes or target/test-classes refers to those packages (its constant pool is
 * searched), and every class file has the given major version (61 is Java 17).</li>
 * </ol>
 *
 * Usage: java scripts/CheckBuild.java MAJOR MODULE_DIR. Exits 1 and lists every problem when a check fails.
 * A directory that does not exist (a pom-only module has no classes) is skipped.
 */
public final class CheckBuild {

  // Built from pieces so that this file would pass its own source check.
  private static final String PKG = "org" + "." + "pentaho";
  private static final String PKG_SLASH = "org" + "/" + "pentaho";
  private static final byte[] PKG_SLASH_BYTES = PKG_SLASH.getBytes(StandardCharsets.UTF_8);
  private static final byte[] PKG_DOT_BYTES = PKG.getBytes(StandardCharsets.UTF_8);
  private static final Set<String> SOURCE_EXTENSIONS = Set.of(".java", ".xml", ".properties", ".json", ".yml", ".yaml", ".txt", ".md");

  public static void main(String[] args) throws Exception {
    if (args.length != 2) {
      System.err.println("usage: java CheckBuild.java MAJOR MODULE_DIR");
      System.exit(2);
    }
    int major = Integer.parseInt(args[0]);
    Path module = Paths.get(args[1]).toAbsolutePath().normalize();
    List<String> problems = new ArrayList<>();
    int sources = 0;
    int classes = 0;

    Path src = module.resolve("src");
    if (Files.isDirectory(src)) {
      for (Path p : files(src)) {
        String name = p.getFileName().toString();
        if (SOURCE_EXTENSIONS.stream().anyMatch(name::endsWith)) {
          sources++;
          String text = Files.readString(p, StandardCharsets.UTF_8);
          if (text.contains(PKG) || text.contains(PKG_SLASH)) {
            problems.add("source mentions the Pentaho packages: " + module.relativize(p));
          }
        }
      }
    }

    Path pom = module.resolve("pom.xml");
    if (Files.isRegularFile(pom)) {
      sources++;
      checkPom(pom, problems);
    }

    for (String dir : List.of("target/classes", "target/test-classes")) {
      Path root = module.resolve(dir);
      if (!Files.isDirectory(root)) {
        continue;
      }
      for (Path p : files(root)) {
        if (p.getFileName().toString().endsWith(".class")) {
          classes++;
          checkClass(module, p, major, problems);
        }
      }
    }

    System.out.println("CheckBuild " + module.getFileName() + ": " + sources + " source files, " + classes
      + " class files, expected major version " + major + ": " + (problems.isEmpty() ? "ok" : problems.size() + " problem(s)"));
    problems.forEach(p -> System.err.println("  " + p));
    System.exit(problems.isEmpty() ? 0 : 1);
  }

  private static List<Path> files(Path root) throws IOException {
    try (Stream<Path> s = Files.walk(root)) {
      return s.filter(Files::isRegularFile).sorted().toList();
    }
  }

  private static boolean pentahoGroup(String g) {
    String group = g.trim();
    return group.equals(PKG) || group.startsWith(PKG + ".") || group.equals("pentaho") || group.equals("pentaho-kettle");
  }

  private static void checkPom(Path pom, List<String> problems) throws Exception {
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
    f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    Document doc = f.newDocumentBuilder().parse(pom.toFile());
    // Every element that has a groupId child: dependencies, plugins, the parent, extensions, exclusions.
    NodeList all = doc.getElementsByTagName("*");
    for (int i = 0; i < all.getLength(); i++) {
      Element e = (Element) all.item(i);
      String tag = e.getTagName();
      if (!tag.equals("dependency") && !tag.equals("plugin") && !tag.equals("parent") && !tag.equals("extension")) {
        continue;
      }
      NodeList kids = e.getChildNodes();
      for (int k = 0; k < kids.getLength(); k++) {
        if (kids.item(k) instanceof Element c && c.getTagName().equals("groupId") && pentahoGroup(c.getTextContent())) {
          problems.add("pom has a " + tag + " from a Pentaho or Kettle group: " + c.getTextContent().trim());
        }
      }
    }
  }

  private static void checkClass(Path module, Path file, int major, List<String> problems) throws IOException {
    byte[] bytes;
    try (InputStream in = Files.newInputStream(file)) {
      bytes = in.readAllBytes();
    }
    String where = module.relativize(file).toString();
    if (bytes.length < 10 || (bytes[0] & 0xff) != 0xCA || (bytes[1] & 0xff) != 0xFE || (bytes[2] & 0xff) != 0xBA || (bytes[3] & 0xff) != 0xBE) {
      problems.add("not a class file: " + where);
      return;
    }
    int found = ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
    if (found != major) {
      problems.add("class file version " + found + ", expected " + major + ": " + where);
    }
    if (indexOf(bytes, PKG_SLASH_BYTES) >= 0 || indexOf(bytes, PKG_DOT_BYTES) >= 0) {
      problems.add("class file refers to the Pentaho packages: " + where);
    }
  }

  private static int indexOf(byte[] data, byte[] needle) {
    outer:
    for (int i = 0; i <= data.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (data[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
