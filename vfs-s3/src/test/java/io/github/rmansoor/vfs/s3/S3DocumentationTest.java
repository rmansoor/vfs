package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The documentation says what the story requires: the iam method is the server's identity, with its warning. */
class S3DocumentationTest {

  @Test
  void theReadmeDocumentsTheIamMethodWithItsWarning() throws Exception {
    String readme = Files.readString(Path.of("README.md"), StandardCharsets.UTF_8);
    int at = readme.indexOf("### The `iam` method");
    assertTrue(at >= 0, "README.md has a section on the iam method");
    String section = readme.substring(at, Math.min(readme.length(), at + 2500));
    assertTrue(section.contains("Warning"), "the section carries the warning");
    assertTrue(section.contains("server's own identity") || section.contains("identity of the server"), "it says whose identity is used");
    assertTrue(section.contains("administrators"), "it says who may use the method");
    for (String needle : new String[] {"s3:GetObject", "s3:PutObject", "s3:ListBucket", "s3:DeleteObject"}) {
      assertTrue(readme.contains(needle), "the README lists the permission " + needle);
    }
    for (String preset : new String[] {"MinIO", "Wasabi", "Cloudflare R2", "Backblaze B2", "IBM", "Oracle"}) {
      assertTrue(readme.contains(preset), "the README names the preset " + preset);
    }
  }

  @Test
  void theJavadocOfTheProviderCarriesTheSameWarning() throws Exception {
    String source = Files.readString(Path.of("src/main/java/io/github/rmansoor/vfs/s3/S3Provider.java"), StandardCharsets.UTF_8);
    assertTrue(source.contains("<strong>Warning:</strong> every user who may use such a"), "the Javadoc of S3Provider has the warning");
  }
}
