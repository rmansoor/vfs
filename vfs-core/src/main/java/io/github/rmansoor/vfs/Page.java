package io.github.rmansoor.vfs;

import java.util.List;
import java.util.Objects;

/**
 * One page of a folder listing.
 *
 * @param entries   the entries of this page, in the provider's order (names ascending, each name once); the list is
 *                  unmodifiable
 * @param nextToken what to pass to the next {@link VfsClient#list} call to get the following page, or {@code null}
 *                  when this is the last page. The token is opaque, and valid only for the same folder, filter and
 *                  client.
 */
public record Page(List<VfsEntry> entries, String nextToken) {

  /** The most entries one page holds, and what a limit of zero or less means. */
  public static final int MAX_LIMIT = 1000;

  /**
   * Copies the list so the page cannot change.
   *
   * @param entries the entries
   * @param nextToken the token for the next page, or null
   */
  public Page {
    entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
  }

  /**
   * Whether more entries follow.
   *
   * @return true when {@link #nextToken()} is set
   */
  public boolean hasMore() {
    return nextToken != null;
  }

  /**
   * The number of entries to fetch for a requested limit: a limit of zero or less means {@link #MAX_LIMIT}, and a
   * limit above it is lowered to it.
   *
   * @param requested what the caller asked for
   * @return a number from 1 to {@link #MAX_LIMIT}
   */
  public static int limit(int requested) {
    return requested <= 0 ? MAX_LIMIT : Math.min(requested, MAX_LIMIT);
  }
}
