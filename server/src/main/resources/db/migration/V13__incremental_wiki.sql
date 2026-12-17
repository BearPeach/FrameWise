-- The source map must survive a membership removal until the next Wiki publish.
CREATE TABLE vb_wiki_source (
  kb_id BIGINT NOT NULL,
  media_id BIGINT NOT NULL,
  fingerprint CHAR(64) NOT NULL,
  dependencies LONGTEXT NOT NULL,
  PRIMARY KEY (kb_id,media_id),
  CONSTRAINT wiki_source_library FOREIGN KEY (kb_id) REFERENCES vb_library(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX vb_segment_window ON vb_segment(media_id,version,start_ms);
