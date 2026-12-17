package com.example.server.brain;

import com.example.server.service.AgentExecutionBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class BgeReranker {
  static final int LIMIT = 48;
  private final String key, base, model;
  private final long timeout;
  private final ObjectMapper json;
  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

  BgeReranker(
      ObjectMapper json,
      @Value("${ai.rerank.api-key:}") String key,
      @Value("${ai.rerank.base-url:}") String base,
      @Value("${ai.rerank.model:BAAI/bge-reranker-v2-m3}") String model,
      @Value("${ai.rerank.timeout-ms:4000}") long timeout) {
    this.json = json;
    this.key = key;
    this.base = base.replaceFirst("/+$", "");
    this.model = model;
    this.timeout = timeout;
  }

  double[] score(String query, List<String> documents) {
    if (documents.isEmpty() || documents.size() > LIMIT || key.isBlank() || base.isBlank())
      throw new IllegalStateException("重排服务未配置或输入无效");
    long remaining = Math.min(timeout, AgentExecutionBudget.remainingMillis());
    if (remaining <= 0) throw new IllegalStateException("重排时间不足");
    try {
      var req =
          HttpRequest.newBuilder(URI.create(base + "/rerank"))
              .timeout(Duration.ofMillis(remaining))
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofByteArray(
                      json.writeValueAsBytes(
                          Map.of(
                              "model",
                              model,
                              "query",
                              query,
                              "documents",
                              documents,
                              "top_n",
                              documents.size(),
                              "return_documents",
                              false))))
              .build();
      var response = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != 200)
        throw new IllegalStateException("重排响应 " + response.statusCode());
      return parse(response.body(), documents.size());
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new java.util.concurrent.CancellationException();
    } catch (java.io.IOException failed) {
      throw new IllegalStateException("重排服务连接失败", failed);
    }
  }

  double[] parse(byte[] data, int size) throws java.io.IOException {
    var rows = json.readTree(data).path("results");
    if (!rows.isArray() || rows.size() != size) throw new IllegalStateException("重排结果不完整");
    var result = new double[size];
    var seen = new BitSet(size);
    for (var row : rows) {
      var idx = row.path("index");
      int i = idx.asInt(-1);
      var value = row.path("relevance_score");
      if (!idx.isIntegralNumber()
          || !idx.canConvertToInt()
          || i < 0
          || i >= size
          || seen.get(i)
          || !value.isNumber()
          || !Double.isFinite(value.asDouble())
          || value.asDouble() < 0
          || value.asDouble() > 1) throw new IllegalStateException("重排结果无效");
      seen.set(i);
      result[i] = value.asDouble();
    }
    return result;
  }
}
