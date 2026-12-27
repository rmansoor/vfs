package io.github.rmansoor.vfs.sftp;

/** The contract kit against OpenSSH ({@link OpenSshEmulator}), signing in with the password. */
class SftpOpenSshContractTest extends SftpContractTest {

  @Override
  protected SftpTarget target() {
    return OpenSshEmulator.target();
  }
}
