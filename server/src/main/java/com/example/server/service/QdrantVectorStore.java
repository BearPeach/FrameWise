package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.dto.VideoChunk;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class QdrantVectorStore {
  private final ArtifactWrites writes;

  private static final Logger log = LoggerFactory.getLogger(QdrantVectorStore.class);
  private static final MediaType JSON_MEDIA_TYPE =
      MediaType.parse("application/json; charset=utf-8");

  private final boolean enabled;
  private final String baseUrl;
  private final String apiKey;
  private final String collection;
  private final AtomicBoolean collectionReady = new AtomicBoolean();
  private final Map<Integer, AtomicBoolean> brainCollections = new ConcurrentHashMap<>();
  private final OkHttpClient client =
      new OkHttpClient.Builder()
          .connectTimeout(3, TimeUnit.SECONDS)
          .readTimeout(10, TimeUnit.SECONDS)
          .build();

  public QdrantVectorStore(
      ArtifactWrites writes,
      @Value("${vector.qdrant.enabled:true}") boolean enabled,
      @Value("${vector.qdrant.url:http://localhost:6333}") String baseUrl,
      @Value("${vector.qdrant.api-key:}") String apiKey,
      @Value("${vector.qdrant.collection:video_chunks}") String collection) {
    this.writes = writes;
    if (!collection.matches("[A-Za-z0-9_-]{1,128}")) {
      throw new IllegalArgumentException("Qdrant collection name is invalid");
    }
    this.enabled = enabled;
    this.baseUrl = baseUrl.replaceAll("/+$", "");
    this.apiKey = apiKey;
    this.collection = collection;
  }

  public int upsert(Long mediaId, List<VideoChunk> chunks) {
    if (!enabled) return 0;
    List<VideoChunk> vectorized =
        chunks.stream().filter(chunk -> !chunk.embedding().isEmpty()).toList();
    if (vectorized.isEmpty()) return 0;
    String ticket = writes.reserve(mediaId, null);
    try {
      ensureCollection(vectorized.get(0).embedding().size());
      JSONArray points = new JSONArray();
      for (VideoChunk chunk : vectorized) {
        JSONObject payload = new JSONObject();
        payload.put("mediaId", mediaId);
        payload.put("startMs", chunk.startTime());
        payload.put("endMs", chunk.endTime());

        JSONObject point = new JSONObject();
        point.put("id", pointId(mediaId, chunk));
        point.put("vector", chunk.embedding());
        point.put("payload", payload);
        points.add(point);
      }
      JSONObject body = new JSONObject();
      body.put("points", points);
      execute(
          new Request.Builder()
              .url(baseUrl + "/collections/" + collection + "/points?wait=true")
              .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
      writes.settled(ticket);
      return points.size();
    } catch (RuntimeException e) {
      collectionReady.set(false);
      throw new IllegalStateException("Qdrant 分段向量写入失败", e);
    }
  }

  public List<VectorHit> search(Long mediaId, List<Double> queryEmbedding, int limit) {
    if (!enabled || queryEmbedding.isEmpty()) return List.of();
    try {
      ensureCollection(queryEmbedding.size());
      JSONObject match = new JSONObject();
      match.put("value", mediaId);
      JSONObject condition = new JSONObject();
      condition.put("key", "mediaId");
      condition.put("match", match);
      JSONObject filter = new JSONObject();
      filter.put("must", List.of(condition));

      JSONObject body = new JSONObject();
      body.put("query", queryEmbedding);
      body.put("filter", filter);
      body.put("limit", limit);
      body.put("with_payload", true);
      String response =
          execute(
              new Request.Builder()
                  .url(baseUrl + "/collections/" + collection + "/points/query")
                  .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));

      JSONObject result = JSON.parseObject(response).getJSONObject("result");
      JSONArray points = result == null ? null : result.getJSONArray("points");
      if (points == null) return List.of();
      List<VectorHit> hits = new ArrayList<>(points.size());
      for (int i = 0; i < points.size(); i++) {
        JSONObject point = points.getJSONObject(i);
        JSONObject payload = point.getJSONObject("payload");
        if (payload == null) continue;
        hits.add(
            new VectorHit(
                payload.getLongValue("startMs"),
                payload.getLongValue("endMs"),
                point.getDoubleValue("score")));
      }
      return hits;
    } catch (RuntimeException e) {
      collectionReady.set(false);
      throw new IllegalStateException("Qdrant 语义检索失败", e);
    }
  }

  public void deleteMedia(Long mediaId) {
    if (!enabled) return;
    try {
      JSONObject match = new JSONObject();
      match.put("value", mediaId);
      JSONObject condition = new JSONObject();
      condition.put("key", "mediaId");
      condition.put("match", match);
      JSONObject filter = new JSONObject();
      filter.put("must", List.of(condition));
      JSONObject body = new JSONObject();
      body.put("filter", filter);
      execute(
          new Request.Builder()
              .url(baseUrl + "/collections/" + collection + "/points/delete?wait=true")
              .post(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
    } catch (RuntimeException e) {
      throw new IllegalStateException("Qdrant cleanup failed", e);
    }
  }

  // FrameWise never writes the legacy collection. Dimensions may coexist during a model upgrade.
  public record BrainPoint(String scope, String chunkId, List<Double> vector) {}

  public record BrainHit(String scope, String chunkId, double score) {}

  public boolean brainEnabled() {
    return enabled;
  }

  private String brainCollection(int size) {
    if (!enabled) throw new IllegalStateException("向量检索未启用");
    if (size <= 0) throw new IllegalArgumentException("缺少向量维度");
    return collection + "_vb_" + size;
  }

  public void upsertBrain(List<BrainPoint> batch) {
    if (batch.isEmpty()) return;
    int size = batch.getFirst().vector().size();
    String target = brainCollection(size);
    var ready = brainCollections.computeIfAbsent(size, k -> new AtomicBoolean());
    ensureCollection(size, target, ready);
    JSONArray points = new JSONArray();
    for (var row : batch) {
      if (row.vector().size() != size) throw new IllegalArgumentException("向量维度不一致");
      var id = UUID.nameUUIDFromBytes(row.chunkId().getBytes(StandardCharsets.UTF_8)).toString();
      var payload = Map.of("scope", row.scope(), "chunkId", row.chunkId());
      points.add(Map.of("id", id, "vector", row.vector(), "payload", payload));
    }
    try {
      execute(
          request(baseUrl + "/collections/" + target + "/points?wait=true")
              .put(
                  RequestBody.create(
                      JSON.toJSONString(Map.of("points", points)), JSON_MEDIA_TYPE)));
    } catch (RuntimeException e) {
      ready.set(false);
      throw e;
    }
  }

  public List<BrainHit> searchBrain(
      Set<String> scopes, List<Double> query, int perCourse, double threshold) {
    if (scopes.isEmpty()) return List.of();
    String target = brainCollection(query.size());
    // Pair media and version in one key. Independent "any" filters admit stale combinations.
    var condition = Map.of("key", "scope", "match", Map.of("any", scopes));
    var body =
        Map.of(
            "query",
            query,
            "filter",
            Map.of("must", List.of(condition)),
            "group_by",
            "scope",
            "group_size",
            perCourse,
            "limit",
            scopes.size(),
            "score_threshold",
            threshold,
            "with_payload",
            true);
    String response =
        execute(
            request(baseUrl + "/collections/" + target + "/points/query/groups")
                .post(RequestBody.create(JSON.toJSONString(body), JSON_MEDIA_TYPE)));
    var groups = JSON.parseObject(response).getJSONObject("result").getJSONArray("groups");
    List<BrainHit> result = new ArrayList<>();
    for (int g = 0; g < groups.size(); g++) {
      var hits = groups.getJSONObject(g).getJSONArray("hits");
      for (int i = 0; i < hits.size(); i++) {
        var hit = hits.getJSONObject(i);
        var payload = hit.getJSONObject("payload");
        String key = payload.getString("scope");
        double score = hit.getDoubleValue("score");
        if (key != null && scopes.contains(key) && Double.isFinite(score) && score >= threshold)
          result.add(new BrainHit(key, payload.getString("chunkId"), score));
      }
    }
    result.sort(
        Comparator.comparingDouble(BrainHit::score).reversed().thenComparing(BrainHit::chunkId));
    return result;
  }

  public void deleteBrain(String scope, int dimension) {
    String target = brainCollection(dimension);
    var condition = Map.of("key", "scope", "match", Map.of("value", scope));
    var body = Map.of("filter", Map.of("must", List.of(condition)));
    execute(
        request(baseUrl + "/collections/" + target + "/points/delete?wait=true")
            .post(RequestBody.create(JSON.toJSONString(body), JSON_MEDIA_TYPE)));
  }

  private void ensureCollection(int vectorSize) {
    ensureCollection(vectorSize, collection, collectionReady);
  }

  private void ensureCollection(int vectorSize, String collection, AtomicBoolean collectionReady) {
    if (collectionReady.get()) return;
    synchronized (collectionReady) {
      if (collectionReady.get()) return;
      Request.Builder lookup = request(baseUrl + "/collections/" + collection).get();
      try (Response response = client.newCall(lookup.build()).execute()) {
        if (response.isSuccessful()) {
          var vectors =
              JSON.parseObject(response.body().string())
                  .getJSONObject("result")
                  .getJSONObject("config")
                  .getJSONObject("params")
                  .getJSONObject("vectors");
          if (vectors == null
              || vectors.getIntValue("size") != vectorSize
              || !"Cosine".equalsIgnoreCase(vectors.getString("distance")))
            throw new IllegalStateException("Qdrant collection dimension or distance mismatch");
          collectionReady.set(true);
          return;
        }
        if (response.code() != 404) {
          throw new IllegalStateException("Qdrant collection lookup failed: " + response.code());
        }
      } catch (Exception e) {
        throw new IllegalStateException("Qdrant collection lookup failed", e);
      }

      JSONObject vectors = new JSONObject();
      vectors.put("size", vectorSize);
      vectors.put("distance", "Cosine");
      JSONObject body = new JSONObject();
      body.put("vectors", vectors);
      execute(
          request(baseUrl + "/collections/" + collection)
              .put(RequestBody.create(body.toString(), JSON_MEDIA_TYPE)));
      collectionReady.set(true);
    }
  }

  private String execute(Request.Builder request) {
    try (Response response = client.newCall(withApiKey(request).build()).execute()) {
      String body = response.body() == null ? "" : response.body().string();
      if (response.code() == 404
          && response.request().url().encodedPath().endsWith("/points/delete")) return body;
      if (!response.isSuccessful()) {
        throw new IllegalStateException("Qdrant API failed: " + response.code() + " " + body);
      }
      return body;
    } catch (Exception e) {
      throw new IllegalStateException("Qdrant request failed", e);
    }
  }

  private Request.Builder request(String url) {
    return withApiKey(new Request.Builder().url(url));
  }

  private Request.Builder withApiKey(Request.Builder request) {
    if (!apiKey.isBlank()) request.header("api-key", apiKey);
    return request;
  }

  private String pointId(Long mediaId, VideoChunk chunk) {
    String source = mediaId + ":" + chunk.startTime() + ":" + chunk.endTime();
    return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
  }

  public record VectorHit(long startMs, long endMs, double score) {}
}
