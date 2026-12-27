package io.github.rmansoor.vfs.smb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** SMB only, against Samba: links out of the folder, what the share holds after a write, and a read cut short. */
class SmbSambaBehaviourTest {

  private static final String SECRET = "TOP SECRET: outside the folder";

  private final SmbProvider provider = new SmbProvider();

  private static String sh(SmbTarget t, String script) throws Exception {
    var r = t.container.execInContainer("sh", "-c", script);
    if (r.getExitCode() != 0) {
      throw new IllegalStateException("on the server: " + script + " -> " + r.getStderr());
    }
    return r.getStdout();
  }

  private static String text(VfsClient c, String path) throws Exception {
    try (InputStream in = c.read(VfsPath.of(path))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String names(List<VfsEntry> entries) {
    return entries.stream().map(e -> e.path().name()).sorted().toList().toString();
  }

  /** A folder {@code links} with {@code inside} (the connection's folder) and {@code outside}, and the links. */
  private static void makeLinks(SmbTarget t) throws Exception {
    sh(t, "cd /shares/" + SambaEmulator.SHARE + " && rm -rf links && mkdir -p links/inside/sub links/outside"
        + " && printf '%s' '" + SECRET + "' > links/outside/secret.txt && printf fine > links/inside/ok.txt"
        + " && ln -s ../outside links/inside/dirlink && ln -s ../outside/secret.txt links/inside/filelink"
        + " && ln -s .. links/inside/sub/back && chown -R 1000:1000 links && chmod -R a+rwX links");
  }

  /**
   * Samba follows a link on the server and gives the client no sign of it (no reparse point, the link's own name), so
   * no SMB client can tell a link from a file. With the share set up as the README asks ({@code follow symlinks = no},
   * {@code wide links = no}; see {@link SambaEmulator}), the server refuses every link, and the provider says so cleanly.
   */
  @Test
  void onAHardenedSambaShareALinkLeadsNowhere() throws Exception {
    SmbTarget t = SambaEmulator.target();
    makeLinks(t);
    try (VfsClient client = provider.open(t.connection(VfsPath.of("links/inside")), Map.of("password", t.password))) {
      assertEquals("fine", text(client, "ok.txt"));
      for (String path : List.of("filelink", "dirlink/secret.txt")) {   // the links that lead outside
        VfsException e = assertThrows(VfsException.class, () -> text(client, path), path);
        assertTrue(e instanceof VfsException.NotFound || e instanceof VfsException.AccessDenied, path + ": " + e);
        assertFalse(e.getMessage().contains(SECRET));
      }
      assertThrows(VfsException.class, () -> client.write(VfsPath.of("dirlink/new.txt"),
          new ByteArrayInputStream(new byte[] {1}), 1, null, false));
      assertThrows(VfsException.class, () -> client.delete(VfsPath.of("dirlink/secret.txt")));
      String listed = names(client.list(VfsPath.ROOT, null, 100, null).entries());
      assertFalse(listed.contains(SECRET), listed);
    }
    assertEquals(SECRET, sh(t, "cat /shares/" + SambaEmulator.SHARE + "/links/outside/secret.txt"));
    assertEquals("", sh(t, "ls /shares/" + SambaEmulator.SHARE + "/links/outside | grep -v '^secret.txt$' || true").trim());
  }

  @Test
  void writesLeaveNoTemporaryFileAndListingsHideOthers() throws Exception {
    SmbTarget t = SambaEmulator.target();
    String folder = t.newFolder("temps");
    sh(t, "printf crashed > '/shares/" + SambaEmulator.SHARE + "/" + folder + "/" + SmbVfsClient.TEMP_PREFIX + "left-over'"
        + " && chown 1000:1000 '/shares/" + SambaEmulator.SHARE + "/" + folder + "/" + SmbVfsClient.TEMP_PREFIX + "left-over'");
    try (VfsClient client = provider.open(t.connection(VfsPath.of(folder)), Map.of("password", t.password))) {
      for (int i = 0; i < 3; i++) {
        client.write(VfsPath.of("f.txt"), new ByteArrayInputStream(("v" + i).getBytes(StandardCharsets.UTF_8)), -1, null, true);
      }
      assertEquals("v2", text(client, "f.txt"));
      assertEquals("[f.txt]", names(client.list(VfsPath.ROOT, null, 100, null).entries()));
    }
    String dir = "/shares/" + SambaEmulator.SHARE + "/" + folder;
    assertEquals(List.of(SmbVfsClient.TEMP_PREFIX + "left-over", "f.txt"),
        List.of(sh(t, "ls -A '" + dir + "' | sort").trim().split("\\s+")), "only the old left-over and the file");
    sh(t, "rm -f '" + dir + "/" + SmbVfsClient.TEMP_PREFIX + "left-over'");   // hidden from listings, so from deleteTree
    t.deleteTree(folder);
  }
}
