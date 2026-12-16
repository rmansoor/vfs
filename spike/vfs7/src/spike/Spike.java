package spike;

import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.impl.DefaultFileSystemManager;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.vfs.KettleVFS;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * VFS-7 spike (CWBA-395): the four properties from the CWBA-393 review, against PDI 11.1's own KettleVFS and file system
 * manager. Each prints PASS or FAIL with what was seen.
 */
public final class Spike {
  static final Service SERVICE = new Service();
  static final RunTokens TOKENS = new RunTokens();
  static int failed;

  static void check( String what, boolean ok, String seen ) {
    System.out.println( ( ok ? "PASS " : "FAIL " ) + what + "  [" + seen + "]" );
    if ( !ok ) {
      failed++;
    }
  }

  /** What a step does: open the file through PDI's KettleVFS, with the run's own file system options. */
  static String readAsRun( String uri, String token ) throws Exception {
    FileSystemOptions o = new FileSystemOptions();
    HelixVfsProvider.Config.setRunToken( o, token );
    FileObject f = KettleVFS.getFileObject( uri, new Variables(), o );
    try ( InputStream in = f.getContent().getInputStream() ) {
      return new String( in.readAllBytes(), StandardCharsets.UTF_8 );
    }
  }

  static String outcome( java.util.concurrent.Callable<String> c ) {
    try {
      return "read:" + c.call();
    } catch ( Exception e ) {
      Throwable t = e;
      while ( t.getCause() != null && t.getCause() != t ) {
        t = t.getCause();
      }
      return "refused:" + t.getMessage();
    }
  }

  public static void main( String[] args ) throws Exception {
    DefaultFileSystemManager fsm = (DefaultFileSystemManager) KettleVFS.getInstance().getFileSystemManager();
    System.out.println( "PDI pvfs registered: " + fsm.hasProvider( "pvfs" ) + "; hvfs registered before: " + fsm.hasProvider( HelixVfsProvider.SCHEME ) );
    fsm.addProvider( HelixVfsProvider.SCHEME, new HelixVfsProvider( SERVICE, TOKENS ) );
    check( "a Helix scheme can sit next to PDI's pvfs", fsm.hasProvider( "hvfs" ) && fsm.hasProvider( "pvfs" ), "both registered" );

    SERVICE.files.put( "Sales", new ConcurrentHashMap<>( Map.of( "in/orders.csv", "id,total\n1,10\n".getBytes( StandardCharsets.UTF_8 ),
      "in/second.csv", "id,total\n2,20\n".getBytes( StandardCharsets.UTF_8 ) ) ) );
    SERVICE.shares.put( "Sales", ConcurrentHashMap.newKeySet() );
    SERVICE.shares.get( "Sales" ).add( "suzy" );          // suzy may read; tiffany may not
    String uri = "hvfs://Sales/in/orders.csv";

    // 1. two users with different access run pipelines with the same address at the same time
    String suzy = TOKENS.start( "suzy" );
    String tiffany = TOKENS.start( "tiffany" );
    ExecutorService pool = Executors.newFixedThreadPool( 8 );
    CountDownLatch go = new CountDownLatch( 1 );
    List<Future<String>> s = new ArrayList<>();
    List<Future<String>> t = new ArrayList<>();
    for ( int i = 0; i < 20; i++ ) {
      s.add( pool.submit( () -> {
        go.await();
        return outcome( () -> readAsRun( uri, suzy ) );
      } ) );
      t.add( pool.submit( () -> {
        go.await();
        return outcome( () -> readAsRun( uri, tiffany ) );
      } ) );
    }
    go.countDown();
    long suzyRead = 0;
    long tiffanyRead = 0;
    for ( Future<String> f : s ) {
      suzyRead += f.get().startsWith( "read:" ) ? 1 : 0;
    }
    for ( Future<String> f : t ) {
      tiffanyRead += f.get().startsWith( "read:" ) ? 1 : 0;
    }
    check( "1. same address at the same time: each user gets only their own access", suzyRead == 20 && tiffanyRead == 0,
      "suzy read " + suzyRead + "/20, tiffany read " + tiffanyRead + "/20" );

    // 2. a share removed between two reads in one run: the next call is refused
    String run = TOKENS.start( "suzy" );
    String first = outcome( () -> readAsRun( uri, run ) );
    SERVICE.shares.get( "Sales" ).remove( "suzy" );
    String second = outcome( () -> readAsRun( "hvfs://Sales/in/second.csv", run ) );
    String sameFileAgain = outcome( () -> readAsRun( uri, run ) );
    check( "2. a share removed mid-run stops the next read (another file, and the same file again)",
      first.startsWith( "read:" ) && second.startsWith( "refused:" ) && sameFileAgain.startsWith( "refused:" ),
      "before=" + first.substring( 0, 4 ) + " after(other)=" + second.split( ":" )[ 0 ] + " after(same)=" + sameFileAgain.split( ":" )[ 0 ] );
    SERVICE.shares.get( "Sales" ).add( "suzy" );

    // 3. a pipeline that sets its own user or token variables gains nothing
    String forgedToken = outcome( () -> readAsRun( uri, "0".repeat( 64 ) ) );
    String noToken = outcome( () -> readAsRun( uri, null ) );
    // variables a pipeline can set: they are not where the provider looks
    String tiffanyStill = TOKENS.start( "tiffany" );        // tiffany's own run, which may not read Sales
    Variables v = new Variables();
    v.setVariable( "user", "suzy" );
    v.setVariable( "runToken", suzy );
    v.setVariable( "Internal.Job.Run.User", "suzy" );
    // where a real step's variables reach a file system: PDI's own config builder puts the step's VariableSpace in the
    // options (KettleVFS.getFileObject(uri, space, ...) does this for pvfs); here they ride along with tiffany's own run,
    // so the only way she could read is if the provider believed her variables.
    String fromVariables = outcome( () -> {
      FileSystemOptions withVars = new FileSystemOptions();
      org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder.getInstance().setParameter( withVars, "VariableSpace", v, uri );
      HelixVfsProvider.Config.setRunToken( withVars, tiffanyStill );
      FileObject f = KettleVFS.getFileObject( uri, v, withVars );
      try ( InputStream in = f.getContent().getInputStream() ) {
        return new String( in.readAllBytes(), StandardCharsets.UTF_8 );
      }
    } );
    TOKENS.end( tiffany );
    String endedToken = outcome( () -> readAsRun( uri, tiffany ) );
    check( "3. a forged token, no token, user variables, or an ended token gain nothing",
      forgedToken.startsWith( "refused:" ) && noToken.startsWith( "refused:" ) && fromVariables.startsWith( "refused:" ) && endedToken.startsWith( "refused:" ),
      "forged=" + forgedToken.split( ":" )[ 0 ] + " none=" + noToken.split( ":" )[ 0 ] + " vars=" + fromVariables.split( ":" )[ 0 ] + " ended=" + endedToken.split( ":" )[ 0 ] );

    // 4. a PDI connection with the same name as a Helix one: defined result
    String pdi = outcome( () -> KettleVFS.getFileObject( "pvfs://Sales/in/orders.csv" ).getContent().getSize() + "" );
    String helix = outcome( () -> readAsRun( uri, suzy ) );
    check( "4. pvfs://Sales goes to PDI's connections (none here: refused), hvfs://Sales to Helix's: the scheme decides, never the name",
      pdi.startsWith( "refused:" ) && helix.startsWith( "read:" ), "pvfs=" + pdi.split( ":" )[ 0 ] + " hvfs=" + helix.split( ":" )[ 0 ] );

    long refused = SERVICE.audit.stream().filter( a -> a.endsWith( "refused" ) ).count();
    System.out.println( "service calls: " + SERVICE.calls.get() + "; audit lines: " + SERVICE.audit.size() + " (" + refused + " refused)" );
    pool.shutdownNow();
    System.out.println( failed == 0 ? "ALL PASS" : failed + " FAILED" );
    System.exit( failed == 0 ? 0 : 1 );
  }
}
