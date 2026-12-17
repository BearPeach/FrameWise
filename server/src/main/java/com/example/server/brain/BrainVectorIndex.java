package com.example.server.brain;

import com.example.server.brain.Brain.Evidence;
import com.example.server.service.QdrantVectorStore;
import com.example.server.service.QdrantVectorStore.BrainPoint;
import com.example.server.utils.EmbeddingUtils;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class BrainVectorIndex {
  private final JdbcTemplate db;
  private final QdrantVectorStore store;
  private final EmbeddingUtils embeddings;

  BrainVectorIndex(JdbcTemplate db, QdrantVectorStore store, EmbeddingUtils embeddings) {
    this.db = db;
    this.store = store;
    this.embeddings = embeddings;
  }

  private void requireEnabled() {
    if (!store.brainEnabled()) throw new IllegalStateException("向量检索未启用");
  }

  void index(Evidence first, Map<String, List<Evidence>> chunks) {
    requireEnabled();
    var batch = new ArrayList<BrainPoint>(16);
    var cached = new java.util.HashMap<String, byte[]>();
    for (var row :
        db.queryForList(
            "SELECT chunk_id,embedding FROM vb_vector_cache WHERE media_id=? AND version=?",
            first.mediaId(),
            first.version()))
      cached.put((String) row.get("chunk_id"), (byte[]) row.get("embedding"));
    var writes = new ArrayList<Object[]>();
    for (var entry : chunks.entrySet()) {
      var hit = cached.get(entry.getKey());
      List<Double> vector;
      if (hit == null) {
        String text =
            String.join(
                "\n", entry.getValue().stream().map(Evidence::indexText).distinct().toList());
        vector = embed(text);
        var bytes = ByteBuffer.allocate(Double.BYTES * vector.size());
        vector.forEach(bytes::putDouble);
        writes.add(
            new Object[] {
              first.mediaId(), first.version(), entry.getKey(), vector.size(), bytes.array()
            });
      } else {
        var bytes = ByteBuffer.wrap(hit);
        vector = new ArrayList<>(bytes.remaining() / Double.BYTES);
        while (bytes.hasRemaining()) vector.add(bytes.getDouble());
      }
      batch.add(new BrainPoint(BrainSearch.key(first), entry.getKey(), vector));
      if (batch.size() == 16) {
        flush(writes, batch);
        batch.clear();
      }
    }
    if (!batch.isEmpty()) flush(writes, batch);
  }

  private void flush(List<Object[]> writes, List<BrainPoint> batch) {
    if (!writes.isEmpty()) {
      db.batchUpdate(
          """
            INSERT INTO vb_vector_cache(media_id,version,chunk_id,dimension,embedding)
            VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE chunk_id=chunk_id
            """,
          List.copyOf(writes));
      writes.clear();
    }
    store.upsertBrain(List.copyOf(batch));
  }

  private List<Double> embed(String text) {
    var result = embeddings.embed(text);
    if (result.isEmpty() || result.stream().anyMatch(v -> v == null || !Double.isFinite(v)))
      throw new IllegalStateException("模型未返回有效向量");
    return result;
  }

  List<String> search(Set<String> keys, String query, int perCourse, double threshold) {
    requireEnabled();
    return store.searchBrain(keys, embed(query), perCourse, threshold).stream()
        .filter(hit -> keys.contains(hit.scope()) && hit.chunkId().startsWith(hit.scope() + ":"))
        .filter(hit -> Double.isFinite(hit.score()) && hit.score() >= threshold)
        .map(QdrantVectorStore.BrainHit::chunkId)
        .distinct()
        .toList();
  }

  void delete(long mediaId, String version) {
    var dimensions =
        db.queryForList(
            "SELECT DISTINCT dimension FROM vb_vector_cache WHERE media_id=? AND version=?",
            Integer.class,
            mediaId,
            version);
    for (int dimension : dimensions) store.deleteBrain(mediaId + ":" + version, dimension);
    db.update("DELETE FROM vb_vector_cache WHERE media_id=? AND version=?", mediaId, version);
  }
}
