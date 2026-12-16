package spike;

import org.apache.commons.vfs2.Capability;
import org.apache.commons.vfs2.FileName;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystem;
import org.apache.commons.vfs2.FileSystemConfigBuilder;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.FileType;
import org.apache.commons.vfs2.provider.AbstractFileName;
import org.apache.commons.vfs2.provider.AbstractFileObject;
import org.apache.commons.vfs2.provider.AbstractFileSystem;
import org.apache.commons.vfs2.provider.AbstractOriginatingFileProvider;
import org.apache.commons.vfs2.provider.GenericFileName;
import org.apache.commons.vfs2.provider.HostFileNameParser;

import java.io.InputStream;
import java.util.Collection;
import java.util.List;

/**
 * The thin Helix file system of the CWBA-393 design, behind its own scheme {@code hvfs://<connection>/<path>}.
 *
 * <p>Every list, stat and read calls the service, as the run's user. The user is never taken from the pipeline: the
 * provider reads only a run token from the file system options the engine set for the run, and asks {@link RunTokens}
 * (the server's own table) whose run it is. No secret is held here, and nothing is cached, so a removed share stops the
 * next call. One file system per (connection, token), so two runs never share an answer.</p>
 */
public final class HelixVfsProvider extends AbstractOriginatingFileProvider {
  public static final String SCHEME = "hvfs";
  static final Collection<Capability> CAPS = List.of( Capability.READ_CONTENT, Capability.GET_TYPE, Capability.URI );

  /** The run token in a file system's options: set by the engine for the run, never by a step's settings. */
  public static final class Config extends FileSystemConfigBuilder {
    static final Config INSTANCE = new Config();

    public static void setRunToken( FileSystemOptions o, String token ) {
      INSTANCE.setParam( o, "runToken", token );
    }

    static String runToken( FileSystemOptions o ) {
      return o == null ? null : (String) INSTANCE.getParam( o, "runToken" );
    }

    @Override
    protected Class<? extends FileSystem> getConfigClass() {
      return Fs.class;
    }
  }

  private final Service service;
  private final RunTokens tokens;

  public HelixVfsProvider( Service service, RunTokens tokens ) {
    this.service = service;
    this.tokens = tokens;
    setFileNameParser( new HostFileNameParser( -1 ) );
  }

  @Override
  public Collection<Capability> getCapabilities() {
    return CAPS;
  }

  @Override
  protected FileSystem doCreateFileSystem( FileName root, FileSystemOptions options ) {
    return new Fs( root, options, service, tokens );
  }

  @Override
  public FileSystemConfigBuilder getConfigBuilder() {
    return Config.INSTANCE;
  }

  static final class Fs extends AbstractFileSystem {
    final Service service;
    final RunTokens tokens;

    Fs( FileName root, FileSystemOptions options, Service service, RunTokens tokens ) {
      super( root, null, options );
      this.service = service;
      this.tokens = tokens;
    }

    /** The run's user, looked up now: a token the server never made, or that ended, is refused. */
    String user() throws FileSystemException {
      return tokens.userOf( Config.runToken( getFileSystemOptions() ) )
        .orElseThrow( () -> new FileSystemException( "This run has no valid run token: files in VFS connections can't be read." ) );
    }

    String connection() {
      return ( (GenericFileName) getRootName() ).getHostName();
    }

    @Override
    protected FileObject createFile( AbstractFileName name ) {
      return new Obj( name, this );
    }

    @Override
    protected void addCapabilities( Collection<Capability> caps ) {
      caps.addAll( CAPS );
    }
  }

  static final class Obj extends AbstractFileObject<Fs> {
    Obj( AbstractFileName name, Fs fs ) {
      super( name, fs );
    }

    private String path() {
      String p = getName().getPath();
      return p.startsWith( "/" ) ? p.substring( 1 ) : p;
    }

    @Override
    protected FileType doGetType() throws Exception {
      Fs fs = getAbstractFileSystem();
      return fs.service.exists( fs.user(), fs.connection(), path() ) ? FileType.FILE : FileType.IMAGINARY;
    }

    @Override
    protected String[] doListChildren() {
      return new String[ 0 ];
    }

    @Override
    protected long doGetContentSize() throws Exception {
      Fs fs = getAbstractFileSystem();
      return fs.service.size( fs.user(), fs.connection(), path() );
    }

    @Override
    protected InputStream doGetInputStream( int bufferSize ) throws Exception {
      Fs fs = getAbstractFileSystem();
      return fs.service.read( fs.user(), fs.connection(), path() );
    }

    /** Not cached: every question goes to the service. */
    @Override
    public boolean isAttached() {
      return false;
    }

    @Override
    protected void doDetach() {
    }
  }
}
