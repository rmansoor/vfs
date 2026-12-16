package spike;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for IVfsConnectionService with the rule #41's service keeps: every call decides on the acting user and the
 * shares as they are at that moment, nothing cached. Files live in memory.
 */
public final class Service {
  /** connection name -> users who may read it. Changed while runs read, to test revocation. */
  public final Map<String, Set<String>> shares = new ConcurrentHashMap<>();
  /** connection name -> path -> content. */
  public final Map<String, Map<String, byte[]>> files = new ConcurrentHashMap<>();
  public final AtomicInteger calls = new AtomicInteger();
  public final List<String> audit = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** A connection by name, ignoring case, as IVfsConnectionService.find does. */
  private String key( String connection ) {
    for ( String k : shares.keySet() ) {
      if ( k.equalsIgnoreCase( connection ) ) {
        return k;
      }
    }
    return connection;
  }

  private void check( String user, String connection, String op, String path ) throws IOException {
    calls.incrementAndGet();
    Set<String> who = shares.get( key( connection ) );
    boolean ok = who != null && who.contains( user );
    audit.add( op + " by=" + user + " conn=" + connection + " path=" + path + " result=" + ( ok ? "ok" : "refused" ) );
    if ( !ok ) {
      throw new IOException( "The VFS connection \"" + connection + "\" isn't shared with " + user );
    }
  }

  public InputStream read( String user, String connection, String path ) throws IOException {
    check( user, connection, "read", path );
    byte[] b = files.getOrDefault( key( connection ), Map.of() ).get( path );
    if ( b == null ) {
      throw new java.io.FileNotFoundException( path );
    }
    return new ByteArrayInputStream( b );
  }

  public boolean exists( String user, String connection, String path ) throws IOException {
    check( user, connection, "stat", path );
    return files.getOrDefault( key( connection ), Map.of() ).containsKey( path );
  }

  public long size( String user, String connection, String path ) throws IOException {
    check( user, connection, "stat", path );
    return files.getOrDefault( key( connection ), Map.of() ).get( path ).length;
  }
}
