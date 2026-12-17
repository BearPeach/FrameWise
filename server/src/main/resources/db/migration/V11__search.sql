-- Save embeddings before remote writes so failed batches and replays do not re-embed.
-- Retain dimensions through retirement until all old Qdrant points are removed.
CREATE TABLE vb_vector_cache (
  media_id BIGINT NOT NULL,
  version CHAR(36) NOT NULL,
  chunk_id VARCHAR(120) NOT NULL,
  dimension INT NOT NULL,
  embedding MEDIUMBLOB NOT NULL,
  PRIMARY KEY (media_id,version,chunk_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
