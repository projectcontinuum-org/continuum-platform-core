package org.projectcontinuum.core.api.server.repository.jdbc

/**
 * The rule that decides which registry rows the node explorer lists, as SQL fragments shared by the listing and
 * search queries of [NodeTreeEntryRepository].
 *
 * A node is listed only while its registration is valid: `expires_at` is set and still in the future (database clock).
 * A node whose worker stopped renewing it, and a node whose worker never reported a time to live, are not listed.
 * A category is listed only if a listed node sits somewhere below it, so the palette never shows an empty folder.
 *
 * The fragments use unqualified column names, so they work in any query block that reads one `node_tree_entries` row
 * source (or the `subtree` rows below). Rows are never deleted: a hidden node is listed again as soon as its worker
 * registers it again. Looking a node up by its exact id does not use these fragments, because runs, workflow
 * validation and documentation must keep working for a node whose worker is briefly away.
 */
internal object NodeTreeVisibility {

  /** A node row whose registration has not expired. */
  const val LIVE_NODE = "type = 'CONTINUUM_NODE' AND expires_at IS NOT NULL AND expires_at > now()"

  /**
   * True when a listed node exists at any depth below the category row aliased `n` in the enclosing query. It walks
   * the subtree of that category and stops at the first listed node.
   */
  const val HAS_LIVE_DESCENDANT = """
    EXISTS (
      WITH RECURSIVE subtree(id, type, expires_at) AS (
        SELECT c.id, c.type, c.expires_at FROM node_tree_entries c WHERE c.parent_id = n.id
        UNION ALL
        SELECT c.id, c.type, c.expires_at FROM node_tree_entries c JOIN subtree s ON c.parent_id = s.id
      )
      SELECT 1 FROM subtree WHERE $LIVE_NODE
    )
  """

  /** A row of the enclosing query (aliased `n`) that the explorer shows: a listed node or a category with one. */
  const val LISTED_ENTRY = "($LIVE_NODE) OR (type = 'CATEGORY' AND $HAS_LIVE_DESCENDANT)"
}
