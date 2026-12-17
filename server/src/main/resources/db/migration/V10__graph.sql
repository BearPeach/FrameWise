-- An immutable evidence snapshot per membership. The separate generation prevents an
-- old cleanup job from deleting a later re-addition of the same video.
CREATE TABLE vb_graph_source (
  kb_id BIGINT NOT NULL,
  media_id BIGINT NOT NULL,
  version CHAR(36) NOT NULL,
  generation CHAR(36) NOT NULL,
  revision VARCHAR(80) NOT NULL,
  facts LONGTEXT NOT NULL,
  replicated BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (kb_id,media_id,version,generation),
  KEY vb_graph_pending (replicated,kb_id,media_id),
  CONSTRAINT vb_graph_member FOREIGN KEY (kb_id,media_id)
    REFERENCES vb_member(kb_id,media_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
