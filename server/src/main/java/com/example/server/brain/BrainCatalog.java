package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import com.example.server.dto.VideoContext;
import com.example.server.service.MediaService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BrainCatalog {
  final JdbcTemplate db;
  private final MediaService media;
  private final ObjectMapper json;
  final String vectorRevision;
  static final String GRAPH_REV = "facts-3";

  public BrainCatalog(
      JdbcTemplate db,
      MediaService media,
      ObjectMapper json,
      @Value("${ai.embedding.model}") String model,
      @Value("${ai.embedding.revision:1}") String rev) {
    this.db = db;
    this.media = media;
    this.json = json;
    this.vectorRevision =
        UUID.nameUUIDFromBytes(
                (model + "|" + rev).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .toString();
  }

  static String uid() {
    return UUID.randomUUID().toString();
  }

  static String name(String raw) {
    if (raw == null || raw.isBlank() || raw.strip().length() > 80)
      throw new IllegalArgumentException("请输入 1 至 80 个字符的库名");
    return raw.strip();
  }

  public List<Library> list(long user) {
    var libraries =
        db.query(
            "SELECT id,name FROM vb_library WHERE user_id=? ORDER BY id",
            (rs, n) -> new Library(rs.getLong(1), rs.getString(2), List.of()),
            user);
    if (libraries.isEmpty()) return libraries;
    var members = groupedMembers(null, user);
    return libraries.stream()
        .map(k -> new Library(k.id(), k.name(), members.getOrDefault(k.id(), List.of())))
        .toList();
  }

  @Transactional
  public Library create(long user, String raw) {
    var keys = new GeneratedKeyHolder();
    String label = name(raw);
    try {
      db.update(
          c -> {
            var q =
                c.prepareStatement(
                    "INSERT INTO vb_library(user_id,name) VALUES(?,?)",
                    java.sql.Statement.RETURN_GENERATED_KEYS);
            q.setLong(1, user);
            q.setString(2, label);
            return q;
          },
          keys);
    } catch (DuplicateKeyException duplicate) {
      throw new IllegalArgumentException("该库名已存在");
    }
    return new Library(Objects.requireNonNull(keys.getKey()).longValue(), label, List.of());
  }

  @Transactional
  public void rename(long user, long kb, String label) {
    own(user, kb);
    try {
      db.update("UPDATE vb_library SET name=? WHERE id=? AND user_id=?", name(label), kb, user);
      WikiRefresh.library(db, kb);
    } catch (DuplicateKeyException duplicate) {
      throw new IllegalArgumentException("该库名已存在");
    }
  }

  void own(long user, long kb) {
    if (db.queryForList(
            "SELECT id FROM vb_library WHERE id=? AND user_id=? FOR UPDATE", Long.class, kb, user)
        .isEmpty()) throw new NoSuchElementException("找不到知识库");
  }

  @Transactional
  public void remove(long user, long kb, Long id) {
    own(user, kb);
    if (id == null) db.update("DELETE FROM vb_library WHERE id=? AND user_id=?", kb, user);
    else db.update("DELETE FROM vb_member WHERE kb_id=? AND media_id=?", kb, id);
    if (id != null) WikiRefresh.library(db, kb);
    // Foreign keys revoke membership first. Worker removal is version and generation scoped.
  }

  static Set<Long> selection(List<Long> ids) {
    if (ids == null
        || ids.isEmpty()
        || ids.size() > 100
        || ids.stream().anyMatch(i -> i == null || i <= 0))
      throw new IllegalArgumentException("请勾选 1 至 100 门课程");
    return new LinkedHashSet<>(ids);
  }

  @Transactional
  public void add(long user, long kb, List<Long> ids) {
    own(user, kb);
    var selected = new TreeSet<>(selection(ids));
    var args = new ArrayList<Object>();
    args.add(user);
    args.addAll(selected);
    var owned =
        db.queryForList(
            "SELECT id FROM media_files WHERE user_id=? AND status='COMPLETED' AND id IN ("
                + String.join(",", Collections.nCopies(selected.size(), "?"))
                + ") ORDER BY id FOR UPDATE",
            Long.class,
            args.toArray());
    if (!selected.equals(new TreeSet<>(owned))) throw new NoSuchElementException("视频不可用");
    db.batchUpdate(
        "INSERT INTO vb_member(kb_id,media_id,generation) VALUES(?,?,?) ON DUPLICATE KEY UPDATE media_id=media_id",
        selected.stream().map(id -> new Object[] {kb, id, uid()}).toList());
    db.batchUpdate(
        "INSERT INTO vb_document(media_id,version) VALUES(?,?) ON DUPLICATE KEY UPDATE media_id=media_id",
        selected.stream().map(id -> new Object[] {id, uid()}).toList());
    schedule(selected);
    WikiRefresh.library(db, kb);
  }

  void schedule(long id) {
    schedule(List.of(id));
  }

  void schedule(Collection<Long> ids) {
    if (ids.isEmpty()) return;
    var placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    db.update(
        "INSERT IGNORE INTO vb_job(kb_id,media_id,version,generation,branch,config_rev) "
            + "SELECT 0,media_id,version,'','TEXT','1' FROM vb_document WHERE media_id IN ("
            + placeholders
            + ") AND context_version IS NULL",
        ids.toArray());
    var args = new ArrayList<Object>();
    args.add(vectorRevision);
    args.addAll(ids);
    db.update(
        "INSERT IGNORE INTO vb_job(kb_id,media_id,version,generation,branch,config_rev) "
            + "SELECT 0,media_id,version,'','VECTOR',? FROM vb_document WHERE media_id IN ("
            + placeholders
            + ") AND context_version IS NOT NULL",
        args.toArray());
    args.set(0, GRAPH_REV);
    db.update(
        "INSERT IGNORE INTO vb_job(kb_id,media_id,version,generation,branch,config_rev) "
            + "SELECT m.kb_id,d.media_id,d.version,m.generation,'GRAPH',? FROM vb_document d "
            + "JOIN vb_member m ON d.media_id=m.media_id WHERE d.media_id IN ("
            + placeholders
            + ") AND d.context_version IS NOT NULL",
        args.toArray());
  }

  @Transactional
  public void retry(long user, long kb, long id) {
    own(user, kb);
    if (members(kb, user).stream().noneMatch(m -> m.mediaId() == id))
      throw new NoSuchElementException("视频不在库中");
    db.update(
        """
      UPDATE vb_job j JOIN vb_document d ON d.media_id=j.media_id AND j.version=d.version
      SET j.attempts=0,j.state='PENDING',j.message='',j.next_at=NOW(3)
      WHERE j.media_id=? AND j.kb_id IN(0,?) AND j.state='FAILED'
      """,
        id,
        kb);
    db.update(
        "UPDATE vb_document SET version=?,context_version=NULL,partial=0 WHERE media_id=? AND partial=1",
        uid(),
        id);
    schedule(id);
    WikiRefresh.media(db, id);
  }

  List<Member> members(long kb, long user) {
    return groupedMembers(kb, user).getOrDefault(kb, List.of());
  }

  private Map<Long, List<Member>> groupedMembers(Long kb, long user) {
    return groupedMembers(kb, user, Set.of());
  }

  private Map<Long, List<Member>> groupedMembers(Long kb, long user, Set<Long> selected) {
    var args = new ArrayList<Object>(List.of(vectorRevision, GRAPH_REV, user));
    if (kb != null) args.add(kb);
    args.addAll(selected);
    Map<Long, List<Member>> result = new LinkedHashMap<>();
    db.query(
        """
      SELECT f.id,f.filename,d.version,
        CASE WHEN a.updated_at>d.updated_at AND JSON_VALID(a.payload) AND
            d.context_version<>JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.coverage.version')) THEN 'PENDING'
          WHEN d.partial=1 THEN 'PARTIAL' ELSE COALESCE(t.state,'PENDING') END,
        COALESCE(v.state,'PENDING'),COALESCE(g.state,'PENDING'),
        CONCAT_WS(' ',NULLIF(t.message,''),NULLIF(v.message,''),NULLIF(g.message,'')),k.id
      FROM vb_member m JOIN vb_library k ON k.id=m.kb_id
      JOIN media_files f ON f.id=m.media_id AND f.user_id=k.user_id AND f.status='COMPLETED'
      JOIN vb_document d ON d.media_id=f.id
      LEFT JOIN agent_checkpoints a ON a.media_id=f.id AND a.checkpoint_key='media:context'
      LEFT JOIN vb_job t ON t.media_id=f.id AND t.version=d.version AND t.branch='TEXT'
      LEFT JOIN vb_job v ON v.media_id=f.id AND v.version=d.version AND v.branch='VECTOR' AND v.config_rev=?
      LEFT JOIN vb_job g ON g.media_id=f.id AND g.version=d.version AND g.branch='GRAPH'
        AND g.kb_id=m.kb_id AND g.generation=m.generation AND g.config_rev=?
      WHERE k.user_id=?
      """
            + (kb == null ? "" : " AND k.id=?")
            + (selected.isEmpty()
                ? ""
                : " AND m.media_id IN ("
                    + String.join(",", Collections.nCopies(selected.size(), "?"))
                    + ")")
            + " ORDER BY k.id,f.id",
        r -> {
          result
              .computeIfAbsent(r.getLong(8), key -> new ArrayList<>())
              .add(
                  new Member(
                      r.getLong(1),
                      r.getString(2),
                      r.getString(3),
                      r.getString(4),
                      r.getString(5),
                      r.getString(6),
                      r.getString(7)));
        },
        args.toArray());
    return result;
  }

  List<Evidence> segments(long mid, String version) {
    return segments(Map.of(mid, version));
  }

  List<Evidence> segments(Map<Long, String> versions) {
    var keys =
        versions.entrySet().stream()
            .map(e -> new EvidenceWindow.Key(e.getKey(), e.getValue(), 'a', 0))
            .toList();
    var rows = new ArrayList<Evidence>();
    for (int i = 0; i < keys.size(); i += 128)
      rows.addAll(readBatch(null, null, keys.subList(i, Math.min(keys.size(), i + 128))));
    return rows;
  }

  private List<Evidence> readBatch(Long user, Long kb, List<EvidenceWindow.Key> keys) {
    var args = new ArrayList<Object>();
    String joins = "";
    if (kb != null) {
      joins =
          """
          JOIN vb_member m ON m.media_id=f.id AND m.kb_id=?
          JOIN vb_library k ON k.id=m.kb_id AND k.user_id=? AND f.user_id=k.user_id AND f.status='COMPLETED'
          JOIN vb_document d ON d.media_id=s.media_id AND d.version=s.version
          """;
      args.add(kb);
      args.add(user);
    }
    var conditions = new StringJoiner(" OR ");
    for (var key : keys) {
      args.add(key.media());
      args.add(key.version());
      String range =
          switch (key.kind()) {
            case 'c' -> {
              args.add(300000L * key.number());
              args.add(300000L * (1L + key.number()));
              yield " AND s.start_ms>=? AND s.start_ms<?";
            }
            case 's' -> {
              args.add(key.number());
              yield " AND s.ordinal=?";
            }
            case 'w' -> {
              args.add(Math.max(0, key.number() - 4));
              args.add((long) key.number() + 4);
              yield " AND s.ordinal BETWEEN ? AND ?";
            }
            case 'a' -> "";
            default -> throw new IllegalArgumentException();
          };
      conditions.add("(s.media_id=? AND s.version=?" + range + ")");
    }
    return db.query(
        """
      SELECT s.ordinal,s.start_ms,s.end_ms,s.transcript,s.ocr,f.filename,s.media_id,s.version,s.speech_breaks
      FROM vb_segment s JOIN media_files f ON f.id=s.media_id
      """
            + joins
            + " WHERE "
            + conditions
            + " ORDER BY s.media_id,s.ordinal",
        (r, n) -> {
          long mid = r.getLong(7);
          String version = r.getString(8);
          try {
            // Legacy OCR is always a JSON array. A typed object cannot be forged by OCR text.
            String payload = r.getString(5);
            String vision =
                payload.stripLeading().startsWith("{")
                    ? json.readTree(payload).path("vision").asText("").strip()
                    : "";
            List<String> texts =
                vision.isEmpty()
                    ? json.readValue(payload, new TypeReference<List<String>>() {})
                    : List.of();
            String speech = r.getString(4);
            if (!vision.isEmpty() && !speech.isBlank())
              throw new IllegalStateException("视觉描述与原文混存");
            String sid = "s" + r.getInt(1);
            String key = mid + ":" + version + ":";
            String source =
                !vision.isEmpty()
                    ? "VISION"
                    : speech.isBlank() ? (texts.isEmpty() ? "NONE" : "OCR") : "ASR";
            return new Evidence(
                key + sid,
                mid,
                r.getString(6),
                version,
                sid,
                r.getLong(2),
                r.getLong(3),
                source,
                !vision.isEmpty() ? vision : speech.isBlank() ? String.join(" ", texts) : speech,
                speech,
                texts,
                key + "c" + (r.getLong(2) / 300000),
                r.getString(9) == null
                    ? List.of()
                    : json.readValue(r.getString(9), new TypeReference<List<Integer>>() {}));
          } catch (java.io.IOException e) {
            throw new IllegalStateException("索引损坏，请重新构建", e);
          }
        },
        args.toArray());
  }

  void persist(long id, String version, VideoContext ctx) {
    persist(id, version, ctx, Map.of());
  }

  void persist(long id, String version, VideoContext ctx, Map<Integer, List<Integer>> offsets) {
    if (ctx.segments().isEmpty()
        || ctx.segments().stream()
            .allMatch(
                s ->
                    s.transcript().isBlank()
                        && s.ocrTexts().isEmpty()
                        && s.visionDescription().isBlank()))
      throw new IllegalStateException("没有可用的语音、文字或视觉线索");
    int n = 0;
    var writes = new ArrayList<Object[]>();
    for (var s : ctx.segments()) {
      String ocr;
      try {
        ocr =
            json.writeValueAsString(
                s.visionDescription().isBlank()
                    ? s.ocrTexts()
                    : Map.of("vision", s.visionDescription()));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      var breaks = offsets.get(n);
      writes.add(
          new Object[] {
            id,
            version,
            n++,
            s.startMs(),
            s.endMs(),
            s.transcript(),
            ocr,
            breaks == null ? null : breaks.toString()
          });
    }
    for (int i = 0; i < writes.size(); i += 128)
      db.batchUpdate(
          "INSERT INTO vb_segment(media_id,version,ordinal,start_ms,end_ms,transcript,ocr,speech_breaks) VALUES(?,?,?,?,?,?,?,?)",
          writes.subList(i, Math.min(writes.size(), i + 128)));
    db.update(
        "UPDATE vb_document SET context_version=?,partial=? WHERE media_id=? AND version=?",
        Objects.requireNonNullElse(ctx.coverage().version(), "legacy"),
        ctx.coverage().degraded(),
        id,
        version);
    schedule(id);
  }

  private Map<Long, String> versions(long user, long kb, Set<Long> ids) {
    Map<Long, String> result = new LinkedHashMap<>();
    for (var m : groupedMembers(kb, user, ids).getOrDefault(kb, List.of()))
      if (ids.contains(m.mediaId())) {
        if (!Set.of("PARTIAL", "READY").contains(m.textStatus()))
          throw new IllegalArgumentException("所选视频尚未完成文本索引，请稍后重试");
        result.put(m.mediaId(), m.version());
      }
    if (!result.keySet().equals(ids)) throw new NoSuchElementException("视频已移出或无权访问，请刷新来源");
    return Collections.unmodifiableMap(result);
  }

  public Scope scope(long user, long kb, List<Long> ids) {
    var versions = versions(user, kb, selection(ids));
    return new Scope(
        user, kb, versions, new EvidenceWindow(versions, keys -> readBatch(user, kb, keys)));
  }

  public void verify(Scope scope) {
    if (!versions(scope.userId(), scope.kbId(), scope.versions().keySet()).equals(scope.versions()))
      throw new IllegalArgumentException("视频索引已更新，请重新检索");
  }

  public Playback play(
      long user, long kb, List<Long> ids, long id, String version, String segment) {
    return play(user, kb, ids, id, version, segment, List.of());
  }

  public Playback play(
      long user,
      long kb,
      List<Long> ids,
      long id,
      String version,
      String segment,
      List<String> refs) {
    var scope = versions(user, kb, selection(ids));
    if (version == null || !version.equals(scope.get(id)))
      throw new IllegalArgumentException("引用已失效，请重新检索");
    List<Evidence> all;
    boolean partial = false;
    if (segment == null) {
      all = segments(id, version);
    } else {
      var requested = new LinkedHashSet<String>();
      requested.add(segment);
      if (refs != null) {
        if (refs.size() > 512) throw new IllegalArgumentException("合并回放片段过多");
        requested.addAll(refs);
      }
      var keys = new ArrayList<EvidenceWindow.Key>();
      for (String sid : requested) {
        if (sid == null || !sid.matches("s(0|[1-9][0-9]{0,8})"))
          throw new NoSuchElementException("片段不存在");
        keys.add(
            new EvidenceWindow.Key(
                id, version, sid.equals(segment) ? 'w' : 's', Integer.parseInt(sid.substring(1))));
      }
      var rows = readBatch(user, kb, keys);
      var found = new HashSet<String>();
      rows.forEach(row -> found.add(row.segmentId()));
      if (!found.containsAll(requested)) throw new NoSuchElementException("片段不存在");
      int center = keys.getFirst().number();
      all =
          rows.stream()
              .filter(
                  e ->
                      requested.contains(e.segmentId())
                          || Math.abs(Integer.parseInt(e.segmentId().substring(1)) - center) <= 3)
              .toList();
      partial = rows.size() != all.size() || center > 3 || requested.size() > 1;
    }
    if (all.isEmpty()) throw new NoSuchElementException("片段不存在");
    var url = media.readableSource(media.requireOwnedMedia(id, user).getFilePath());
    if (!versions(user, kb, scope.keySet()).equals(scope))
      throw new IllegalArgumentException("来源已变更，请刷新");
    return new Playback(url, all, partial);
  }
}
