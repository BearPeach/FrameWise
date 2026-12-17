package com.example.server.brain;

import org.springframework.jdbc.core.JdbcTemplate;

/** Each invalidation replaces a generation token. An older build cannot acknowledge newer work. */
final class WikiRefresh {
  private WikiRefresh() {}

  private static final String UPSERT =
      """
       ON DUPLICATE KEY UPDATE request_id=UUID(),due=NOW(3)+INTERVAL 1 SECOND,failures=0
      """;

  static void library(JdbcTemplate db, long kb) {
    db.update(
        "INSERT INTO vb_wiki_refresh(kb_id,request_id,due) VALUES(?,UUID(),NOW(3)+INTERVAL 1 SECOND) "
            + UPSERT,
        kb);
  }

  static void media(JdbcTemplate db, long media) {
    db.update(
        """
      INSERT INTO vb_wiki_refresh(kb_id,request_id,due)
      SELECT kb_id,UUID(),NOW(3)+INTERVAL 1 SECOND FROM vb_member WHERE media_id=?
      """
            + UPSERT,
        media);
  }
}
