package io.github.rmansoor.vfs.commons;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.rmansoor.vfs.VfsException;
import org.junit.jupiter.api.Test;

/** What a not-found error says is missing survives the trip through commons-vfs2 and back. */
class VfsFileSystemExceptionTest {

  @Test
  void aMissingContainerStaysAMissingContainer() {
    VfsException.NotFound in = new VfsException.NotFound("The bucket does not exist.", VfsException.NotFound.Missing.CONTAINER);
    VfsFileSystemException wrapped = VfsFileSystemException.of(in, "Cannot list \"vfsc://x/\": " + in.getMessage());
    assertEquals(VfsFileSystemException.Kind.NOT_FOUND, wrapped.kind());
    assertEquals(VfsException.NotFound.Missing.CONTAINER, wrapped.missing());
    VfsException back = wrapped.asVfsException();
    assertEquals(VfsException.NotFound.Missing.CONTAINER, ((VfsException.NotFound) back).missing());
  }

  @Test
  void aMissingPathStaysAMissingPath() {
    VfsFileSystemException wrapped = VfsFileSystemException.of(new VfsException.NotFound("There is no folder a."), "Cannot list: no folder");
    assertEquals(VfsException.NotFound.Missing.PATH, ((VfsException.NotFound) wrapped.asVfsException()).missing());
    assertEquals(VfsException.NotFound.Missing.PATH,
        ((VfsException.NotFound) new VfsFileSystemException(VfsFileSystemException.Kind.NOT_FOUND, "x").asVfsException()).missing());
  }
}
