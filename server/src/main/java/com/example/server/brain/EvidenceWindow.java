package com.example.server.brain;

import com.example.server.brain.Brain.Evidence;
import java.util.*;

/** Request-local, version-pinned evidence. Negative lookups are cached too. */
final class EvidenceWindow {
  record Key(long media, String version, char kind, int number) {
    String prefix() {
      return media + ":" + version + ":";
    }
  }

  interface Fetch {
    List<Evidence> read(List<Key> keys);
  }

  private final Map<Long, String> versions;
  private final Fetch fetch;
  private final Map<String, Evidence> loaded = new LinkedHashMap<>();
  private final Set<Key> seen = new HashSet<>();
  private final Map<String, Long> fixtures = new HashMap<>();

  EvidenceWindow(Map<Long, String> versions, Fetch fetch) {
    this.versions = Map.copyOf(versions);
    this.fetch = fetch;
  }

  static EvidenceWindow snapshot(Map<Long, String> versions, List<Evidence> rows) {
    var result = new EvidenceWindow(versions, null);
    result.accept(rows);
    result
        .loaded
        .values()
        .forEach(
            e -> {
              result.fixtures.put(e.chunkId(), e.mediaId());
              if (e.segmentId().matches("s[0-9]+"))
                for (var p : SemanticPassages.pieces(e))
                  result.fixtures.put(p.chunkId(), e.mediaId());
            });
    return result;
  }

  private void accept(List<Evidence> rows) {
    for (var e : rows)
      if (e.version().equals(versions.get(e.mediaId()))
          && e.startMs() >= 0
          && e.endMs() > e.startMs()) loaded.putIfAbsent(e.id(), e);
  }

  private Key key(String id, char kind) {
    if (id == null || id.length() > 100) return null;
    if (kind == 'c' && id.lastIndexOf(":p") > 0) {
      int at = id.lastIndexOf(":p");
      String part = id.substring(at + 2);
      if (!part.matches("(0|[1-9][0-9]{0,9})[.](0|[1-9][0-9]{0,8})")) return null;
      return key(id.substring(0, at) + ":s" + part.substring(0, part.indexOf('.')), 's');
    }
    int i = id.indexOf(':'), j = id.lastIndexOf(':');
    if (i <= 0 || j <= i || j + 2 >= id.length() || id.charAt(j + 1) != kind) return null;
    try {
      long mid = Long.parseLong(id.substring(0, i));
      var version = versions.get(mid);
      int number = Integer.parseInt(id.substring(j + 2));
      if (version == null || number < 0 || !id.equals(mid + ":" + version + ":" + kind + number))
        return null;
      return new Key(mid, version, kind, number);
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  Long course(String chunk) {
    if (fetch == null) return fixtures.get(chunk);
    var k = key(chunk, 'c');
    return k == null ? null : k.media();
  }

  synchronized void load(Collection<String> ids, char kind) {
    if (fetch == null) return;
    var pending = new LinkedHashSet<Key>();
    for (String id : ids) {
      if (kind == 's' && loaded.containsKey(id)) continue;
      var k = key(id, kind);
      if (k != null
          && !seen.contains(k)
          && (k.kind() != 's' || !loaded.containsKey(k.prefix() + "s" + k.number())))
        pending.add(k);
    }
    var batch = List.copyOf(pending);
    for (int i = 0; i < batch.size(); i += 128) {
      var part = batch.subList(i, Math.min(batch.size(), i + 128));
      accept(fetch.read(part));
      seen.addAll(part);
    }
  }

  synchronized List<Evidence> around(Evidence e) {
    var k = key(e.id(), 's');
    if (k == null) return List.of();
    var ids = List.of(k.prefix() + "s" + (k.number() - 1), k.prefix() + "s" + (k.number() + 1));
    load(ids, 's');
    return ids.stream().map(loaded::get).filter(Objects::nonNull).toList();
  }

  synchronized List<Evidence> rows() {
    return List.copyOf(loaded.values());
  }

  synchronized Evidence get(String id) {
    return loaded.get(id);
  }
}
