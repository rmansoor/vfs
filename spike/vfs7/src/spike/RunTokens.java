package spike;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The server's side of the acting user (CWBA-393 design): a random token per run, mapped to its user here and nowhere
 * else. A pipeline can carry a token; it can't make one for another user, because it never sees this table.
 */
public final class RunTokens {
  private static final SecureRandom RANDOM = new SecureRandom();
  private final Map<String, String> users = new ConcurrentHashMap<>();

  /** Made by the server when a run starts, for the user who started it (or the schedule's owner). */
  public String start( String user ) {
    byte[] b = new byte[ 32 ];
    RANDOM.nextBytes( b );
    String token = HexFormat.of().formatHex( b );
    users.put( token, user );
    return token;
  }

  /** The run's user, or empty for a token the server never made or that ended. */
  public Optional<String> userOf( String token ) {
    return token == null ? Optional.empty() : Optional.ofNullable( users.get( token ) );
  }

  /** The run ended: its token is worth nothing from now on. */
  public void end( String token ) {
    users.remove( token );
  }
}
