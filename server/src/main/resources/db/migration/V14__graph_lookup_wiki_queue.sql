-- The compact graph projection is rebuildable from vb_graph_source. No model calls on upgrade.
ALTER TABLE vb_graph_source ADD COLUMN topology LONGTEXT NULL;

CREATE TABLE vb_graph_fact (
  kb_id BIGINT NOT NULL,
  media_id BIGINT NOT NULL,
  version CHAR(36) NOT NULL,
  generation CHAR(36) NOT NULL,
  ordinal INT NOT NULL,
  subject_hash CHAR(36) NOT NULL,
  object_hash CHAR(36),
  fact MEDIUMTEXT NOT NULL,
  PRIMARY KEY(kb_id,media_id,version,generation,ordinal),
  INDEX graph_outgoing(kb_id,subject_hash),
  INDEX graph_incoming(kb_id,object_hash),
  CONSTRAINT vb_fact_source FOREIGN KEY(kb_id,media_id,version,generation)
    REFERENCES vb_graph_source(kb_id,media_id,version,generation) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE vb_wiki_refresh (
  kb_id BIGINT PRIMARY KEY,
  request_id CHAR(36) NOT NULL,
  due DATETIME(3) NOT NULL,
  failures INT NOT NULL DEFAULT 0,
  INDEX wiki_refresh_due(due,kb_id),
  CONSTRAINT wiki_refresh_library FOREIGN KEY(kb_id) REFERENCES vb_library(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO vb_wiki_refresh(kb_id,request_id,due)
SELECT id,UUID(),NOW(3) FROM vb_library;
