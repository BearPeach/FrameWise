package com.example.server.controller;

import com.example.server.brain.Brain;
import com.example.server.brain.BrainWiki;
import com.example.server.brain.Wiki;
import com.example.server.common.Result;
import com.example.server.service.AuthService;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/analysis/kb/{kb}/wiki")
public class WikiController {
  private final BrainWiki wiki;

  public WikiController(BrainWiki wiki) {
    this.wiki = wiki;
  }

  @GetMapping("/graph")
  public Result<Wiki.Graph> graph(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user, @PathVariable long kb) {
    return Result.ok(wiki.graph(user, kb));
  }

  @GetMapping("/pages")
  public Result<List<Wiki.Node>> list(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user, @PathVariable long kb) {
    return Result.ok(wiki.graph(user, kb).nodes());
  }

  @GetMapping("/pages/{id}")
  public Result<Wiki.Article> page(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @PathVariable String id) {
    return Result.ok(wiki.page(user, kb, id));
  }

  @GetMapping("/search")
  public Result<List<String>> search(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestParam String q) {
    return Result.ok(wiki.search(user, kb, q));
  }

  public record Open(
      String fingerprint, long mediaId, String version, String segmentId, List<String> refs) {}

  @PostMapping("/pages/{id}/play")
  public Result<Brain.Playback> play(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @PathVariable String id,
      @RequestBody Open body) {
    return Result.ok(
        wiki.play(
            user,
            kb,
            id,
            body.fingerprint(),
            body.mediaId(),
            body.version(),
            body.segmentId(),
            body.refs()));
  }
}
