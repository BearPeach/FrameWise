package com.example.server.brain;

import static com.example.server.brain.Wiki.*;

import java.util.*;
import java.util.function.Function;

/**
 * A dependency shared by two courses can change their aliases, titles, citations or reading links.
 */
final class WikiDelta {
  record Source(String fingerprint, Set<String> dependencies) {}

  record Plan(
      Map<Long, Source> updated, Set<Long> removed, Set<Long> affected, List<Input> inputs) {}

  static Set<String> dependencies(Input input) {
    var dependencies = new TreeSet<String>();
    dependencies.add("title:" + WikiBuilder.title(input.member()));
    for (var fact : input.facts())
      EntityAlignment.terms(fact)
          .forEach(
              t -> {
                dependencies.add("key:" + t.key());
                EntityAlignment.names(t)
                    .map(EntityAlignment::spelling)
                    .forEach(name -> dependencies.add("name:" + name));
              });
    return dependencies;
  }

  static Plan plan(
      Map<Long, Source> previous,
      Map<Long, String> signatures,
      Function<Set<Long>, List<Input>> load,
      boolean all) {
    var removed = new TreeSet<>(previous.keySet());
    removed.removeAll(signatures.keySet());
    var changed = new TreeSet<Long>();
    signatures.forEach(
        (mid, key) -> {
          if (all || !previous.containsKey(mid) || !previous.get(mid).fingerprint().equals(key))
            changed.add(mid);
        });
    var inputs = new ArrayList<>(load.apply(changed));
    var updated = new TreeMap<Long, Source>();
    for (var input : inputs) {
      long mid = input.member().mediaId();
      updated.put(mid, new Source(signatures.get(mid), dependencies(input)));
    }
    var affected = new TreeSet<>(removed);
    affected.addAll(changed);
    if (!all && !affected.isEmpty()) {
      // Walk both snapshots. A deleted source may be the only bridge between two old pages.
      var inverted = new HashMap<String, Set<Long>>();
      var forward = new HashMap<Long, Set<String>>();
      for (var map : List.of(previous, updated))
        map.forEach(
            (mid, source) -> {
              forward.computeIfAbsent(mid, k -> new HashSet<>()).addAll(source.dependencies());
              for (String d : source.dependencies())
                inverted.computeIfAbsent(d, k -> new HashSet<>()).add(mid);
            });
      var queue = new ArrayDeque<>(affected);
      while (!queue.isEmpty()) {
        for (var d : forward.getOrDefault(queue.removeFirst(), Set.of())) {
          var related = inverted.remove(d);
          if (related != null) for (long id : related) if (affected.add(id)) queue.addLast(id);
        }
      }
      var more = new TreeSet<>(affected);
      more.removeAll(removed);
      more.removeAll(changed);
      if (!more.isEmpty()) inputs.addAll(load.apply(more));
    }
    return new Plan(updated, removed, affected, inputs);
  }

  /** Reuse the one published, already verified example for each unchanged course. */
  static Page guide(
      String name,
      Collection<Node> retained,
      Page oldGuide,
      List<Page> rebuilt,
      Map<String, Brain.Evidence> evidence) {
    var examples = new HashMap<String, Block>();
    if (oldGuide != null)
      for (var b : oldGuide.blocks())
        if (b.links().size() == 1 && b.links().getFirst().startsWith("course-"))
          examples.put(b.links().getFirst(), b);
    var lessons = new ArrayList<Page>();
    var topics = new ArrayList<Page>();
    int concepts = 0;
    for (var n : retained) {
      if (n.type().equals("CONCEPT")) {
        concepts++;
        continue;
      }
      if (n.type().equals("TOPIC")) {
        topics.add(new Page(n.id(), n.type(), n.title(), n.summary(), n.aliases(), List.of()));
      } else if (n.type().equals("COURSE")) {
        var block = Objects.requireNonNull(examples.get(n.id()), "Wiki 目录不完整");
        for (var cite : block.citations())
          evidence.putIfAbsent(cite.evidence().id(), cite.evidence());
        lessons.add(
            new Page(n.id(), n.type(), n.title(), n.summary(), n.aliases(), List.of(block)));
      }
    }
    for (var page : rebuilt) {
      switch (page.type()) {
        case "CONCEPT" -> concepts++;
        case "COURSE" -> lessons.add(page);
        case "TOPIC" -> topics.add(page);
      }
    }
    lessons.sort(
        Comparator.comparingLong(p -> Long.parseLong(p.id().substring("course-".length()))));
    topics.sort(Comparator.comparing(Page::id));
    return WikiBuilder.guide(name, topics, lessons, concepts);
  }
}
