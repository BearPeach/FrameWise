package com.example.server.controller;

import com.example.server.brain.Brain.*;
import com.example.server.brain.BrainAssistant;
import com.example.server.brain.BrainCatalog;
import com.example.server.brain.BrainQuery;
import com.example.server.common.Result;
import com.example.server.service.AuthService;
import java.util.List;
import org.springframework.web.bind.annotation.*;

/** Protected by the same /analysis/** login interceptor as the single-video APIs. */
@RestController
@RequestMapping("/analysis/kb")
public class BrainController {
  private final BrainCatalog catalog;
  private final BrainQuery questions;
  private final BrainAssistant assistant;

  public BrainController(BrainCatalog catalog, BrainQuery questions, BrainAssistant assistant) {
    this.catalog = catalog;
    this.questions = questions;
    this.assistant = assistant;
  }

  public record Label(String name) {}

  public record Selection(List<Long> mediaIds) {}

  public record Query(
      List<Long> mediaIds, String query, String mode, boolean rerank, boolean generate) {}

  public record Open(
      List<Long> mediaIds, long mediaId, String version, String segmentId, List<String> refs) {}

  @GetMapping("/libraries")
  public Result<List<Library>> list(@RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    return Result.ok(catalog.list(user));
  }

  @PostMapping("/libraries")
  public Result<Library> create(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user, @RequestBody Label body) {
    return Result.ok(catalog.create(user, body.name()));
  }

  @PostMapping("/{kb}/rename")
  public Result<Void> rename(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestBody Label body) {
    catalog.rename(user, kb, body.name());
    return Result.ok();
  }

  @DeleteMapping("/{kb}")
  public Result<Void> delete(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user, @PathVariable long kb) {
    catalog.remove(user, kb, null);
    return Result.ok();
  }

  @PostMapping("/{kb}/members")
  public Result<Void> add(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestBody Selection body) {
    catalog.add(user, kb, body.mediaIds());
    return Result.ok();
  }

  @DeleteMapping("/{kb}/members/{id}")
  public Result<Void> remove(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @PathVariable long id) {
    catalog.remove(user, kb, id);
    return Result.ok();
  }

  @PostMapping("/{kb}/retry/{id}")
  public Result<Void> retry(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @PathVariable long id) {
    catalog.retry(user, kb, id);
    return Result.ok();
  }

  @PostMapping("/{kb}/search")
  public Result<Answer> ask(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestBody Query body) {
    return Result.ok(
        questions.ask(
            user, kb, body.mediaIds(), body.query(), body.mode(), body.rerank(), body.generate()));
  }

  @PostMapping("/{kb}/assistant")
  public Result<AssistantReply> assist(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestBody AssistantRequest body) {
    return Result.ok(assistant.ask(user, kb, body));
  }

  @PostMapping("/{kb}/graph")
  public Result<Graph> graph(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestBody Query body) {
    return Result.ok(questions.explore(user, kb, body.mediaIds(), body.query()));
  }

  @PostMapping("/{kb}/play")
  public Result<Playback> play(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user,
      @PathVariable long kb,
      @RequestBody Open body) {
    return Result.ok(
        catalog.play(
            user,
            kb,
            body.mediaIds(),
            body.mediaId(),
            body.version(),
            body.segmentId(),
            body.refs()));
  }
}
