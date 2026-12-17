package com.example.server.brain;

import static com.example.server.brain.GraphFacts.*;

import java.util.*;
import java.util.stream.Stream;

/** Scope-local entity resolution. Source terms and projection proof hashes remain immutable. */
final class EntityAlignment {
  private final Map<Term, Term> canonical = new HashMap<>();
  private final Map<String, Set<String>> rawKeys = new TreeMap<>();

  static String spelling(String name) {
    String n = norm(name);
    // Only collapse separators in long alphabetic names. Keep C++, C#, release codes, dots etc.
    return n.matches("[a-z][a-z _-]{7,}") ? n.replaceAll("[ _-]+", "") : n;
  }

  static Stream<String> names(Term t) {
    return Stream.concat(Stream.of(t.name()), t.aliases().stream());
  }

  static Stream<Term> terms(Fact f) {
    return f.relation() ? Stream.of(f.subject(), f.object()) : Stream.of(f.subject());
  }

  private static boolean local(Term t) {
    return t.type().equals("未释义缩写");
  }

  private static boolean generic(Term t) {
    return t.type().equals("课程术语");
  }

  private static final Comparator<Term> ORDER =
      Comparator.comparing(EntityAlignment::generic)
          .thenComparing(Term::key)
          .thenComparing(Term::name)
          .thenComparing(Term::type);

  private static Term merge(Collection<Term> terms) {
    Term first = terms.stream().min(ORDER).orElseThrow();
    if (terms.size() == 1) return first;
    var aliases = new TreeSet<String>();
    terms.forEach(t -> names(t).forEach(aliases::add));
    aliases.remove(first.name());
    return new Term(first.key(), first.name(), first.type(), List.copyOf(aliases));
  }

  private static void context(Map<Term, Set<String>> ctx, Term a, Term b) {
    if (!local(b)) ctx.computeIfAbsent(a, k -> new TreeSet<>()).add(spelling(b.name()));
  }

  EntityAlignment(Collection<Fact> facts) {
    var ctx = new HashMap<Term, Set<String>>();
    var labels = new TreeMap<String, Set<Term>>();
    var unresolved = new LinkedHashSet<Term>();
    for (var f : facts) {
      terms(f)
          .forEach(
              t -> {
                if (local(t)) unresolved.add(t);
                else labels.computeIfAbsent(spelling(t.name()), k -> new LinkedHashSet<>()).add(t);
              });
      if (f.relation()) {
        context(ctx, f.subject(), f.object());
        context(ctx, f.object(), f.subject());
      }
    }
    var groups = new LinkedHashMap<Term, Set<Term>>();
    for (var group : labels.values()) {
      long types = group.stream().filter(t -> !generic(t)).map(Term::type).distinct().count();
      if (types <= 1) groups.put(merge(group), group);
      else
        for (var t : group) {
          var split = new Term(t.key() + "#" + norm(t.type()), t.name(), t.type(), t.aliases());
          groups.computeIfAbsent(split, k -> new LinkedHashSet<>()).add(t);
        }
    }
    // Attach a standalone long spelling only to a unique compatible explicit alias.
    var aliases = new HashMap<String, Set<Term>>();
    for (var t : groups.keySet())
      for (String a : t.aliases())
        aliases.computeIfAbsent(spelling(a), k -> new LinkedHashSet<>()).add(t);
    for (var t : List.copyOf(groups.keySet())) {
      var candidates = aliases.getOrDefault(spelling(t.name()), Set.of());
      if (!generic(t) || !t.aliases().isEmpty() || candidates.size() != 1 || t.name().length() < 4)
        continue;
      var target = candidates.iterator().next();
      if (!target.equals(t)) groups.get(target).addAll(groups.remove(t));
    }
    // A bare acronym needs a unique best expansion with an independently shared neighbour.
    // Do not let previous guesses vote on later decisions.
    var resolved = new HashMap<Term, Term>();
    for (var t : unresolved) {
      var neighbours = ctx.getOrDefault(t, Set.of());
      Term winner = null;
      int best = 0;
      for (var candidate : aliases.getOrDefault(spelling(t.name()), Set.of())) {
        var shared = new HashSet<String>();
        for (var item : groups.get(candidate)) shared.addAll(ctx.getOrDefault(item, Set.of()));
        shared.retainAll(neighbours);
        if (shared.size() > best) {
          best = shared.size();
          winner = candidate;
        } else if (shared.size() == best) winner = null;
      }
      if (winner != null) resolved.put(t, winner);
      else groups.put(t, new LinkedHashSet<>(List.of(t)));
    }
    resolved.forEach((t, target) -> groups.get(target).add(t));
    groups.forEach(
        (anchor, raw) -> {
          var list = new TreeSet<String>();
          raw.forEach(t -> names(t).forEach(list::add));
          list.remove(anchor.name());
          var term = new Term(anchor.key(), anchor.name(), anchor.type(), List.copyOf(list));
          for (var t : raw) {
            canonical.put(t, term);
            rawKeys.computeIfAbsent(term.key(), k -> new TreeSet<>()).add(t.key());
          }
        });
  }

  Fact align(Fact f) {
    return new Fact(
        f.evidenceId(),
        f.source(),
        f.quote(),
        canonical.getOrDefault(f.subject(), f.subject()),
        f.predicate(),
        f.relation() ? canonical.getOrDefault(f.object(), f.object()) : null);
  }

  Set<String> keys(String canonicalKey) {
    return rawKeys.getOrDefault(canonicalKey, Set.of(canonicalKey));
  }

  Map<String, Set<String>> bridges() {
    var out = new TreeMap<String, Set<String>>();
    rawKeys.values().stream()
        .filter(group -> group.size() > 1)
        .forEach(
            group -> {
              for (var key : group) out.put(key, group);
            });
    return out;
  }
}
