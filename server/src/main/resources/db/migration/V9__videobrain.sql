CREATE TABLE vb_library (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  name VARCHAR(80) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY library_name (user_id,name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE vb_member (
  kb_id BIGINT NOT NULL,
  media_id BIGINT NOT NULL,
  generation CHAR(36) NOT NULL,
  PRIMARY KEY (kb_id,media_id),
  KEY member_media (media_id),
  CONSTRAINT vb_kb FOREIGN KEY (kb_id) REFERENCES vb_library(id) ON DELETE CASCADE,
  CONSTRAINT vb_media FOREIGN KEY (media_id) REFERENCES media_files(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE vb_document (
  media_id BIGINT PRIMARY KEY,
  version CHAR(36) NOT NULL,
  context_version VARCHAR(100),
  partial BOOLEAN NOT NULL DEFAULT FALSE,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE vb_segment (
  media_id BIGINT NOT NULL,
  version CHAR(36) NOT NULL,
  ordinal INT NOT NULL,
  start_ms BIGINT NOT NULL,
  end_ms BIGINT NOT NULL,
  transcript MEDIUMTEXT NOT NULL,
  ocr MEDIUMTEXT NOT NULL,
  PRIMARY KEY (media_id,version,ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- Durable outbox and worker leases. kb_id=0 for reusable per-media branches.
CREATE TABLE vb_job (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  kb_id BIGINT NOT NULL,
  media_id BIGINT NOT NULL,
  version CHAR(36) NOT NULL,
  generation CHAR(36) NOT NULL,
  branch VARCHAR(16) NOT NULL,
  config_rev VARCHAR(80) NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  message VARCHAR(255) NOT NULL DEFAULT '',
  attempts INT NOT NULL DEFAULT 0,
  next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY job_identity (kb_id,media_id,version,generation,branch,config_rev),
  KEY due_jobs (state,next_at),
  KEY media_jobs (media_id,version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
