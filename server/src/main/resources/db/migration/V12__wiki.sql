-- The Wiki is a disposable, versioned projection of published text and facts.
-- Outbox workers only publish those inputs. They cannot republish a removed Wiki page.
CREATE TABLE vb_wiki_state (
  kb_id BIGINT PRIMARY KEY,
  fingerprint CHAR(64) NOT NULL,
  CONSTRAINT wiki_library FOREIGN KEY (kb_id) REFERENCES vb_library(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE vb_wiki_page (
  kb_id BIGINT NOT NULL,
  page_id VARCHAR(80) NOT NULL,
  revision CHAR(64) NOT NULL,
  node TEXT NOT NULL,
  body LONGTEXT NOT NULL,
  searchable LONGTEXT NOT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (kb_id,page_id),
  CONSTRAINT wiki_owner FOREIGN KEY (kb_id) REFERENCES vb_library(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Outgoing links are also in the node for graph reads. This index serves backlinks.
CREATE TABLE vb_wiki_link (
  kb_id BIGINT NOT NULL,
  source_id VARCHAR(80) NOT NULL,
  target_id VARCHAR(80) NOT NULL,
  PRIMARY KEY (kb_id,source_id,target_id),
  KEY wiki_incoming (kb_id,target_id,source_id),
  CONSTRAINT wiki_source FOREIGN KEY (kb_id,source_id)
    REFERENCES vb_wiki_page(kb_id,page_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE vb_wiki_evidence (
  kb_id BIGINT NOT NULL,
  page_id VARCHAR(80) NOT NULL,
  media_id BIGINT NOT NULL,
  generation CHAR(36) NOT NULL,
  version CHAR(36) NOT NULL,
  segment_id VARCHAR(50) NOT NULL,
  PRIMARY KEY (kb_id,page_id,media_id,segment_id),
  KEY wiki_by_media (kb_id,media_id,generation,version),
  CONSTRAINT wiki_evidence_page FOREIGN KEY (kb_id,page_id)
    REFERENCES vb_wiki_page(kb_id,page_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
