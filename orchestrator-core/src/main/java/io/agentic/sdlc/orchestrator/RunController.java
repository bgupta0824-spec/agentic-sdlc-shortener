package io.agentic.sdlc.orchestrator;

import io.agentic.sdlc.orchestrator.graph.ApprovalNotFoundException;
import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.graph.RunNotFoundException;
import io.agentic.sdlc.orchestrator.graph.RunStateException;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** REST endpoints for HITL approval and run status. */
@RestController
@RequestMapping("/api/runs")
public class RunController {

  /** Optional JSON body for approve/reject. */
  public record ApprovalRequest(String approver, String reason) {
  }

  private final GraphEngine engine;

  public RunController(GraphEngine engine) {
    this.engine = Objects.requireNonNull(engine, "engine must not be null");
  }

  @PostMapping("/{id}/approvals/{gateId}/approve")
  public ResponseEntity<?> approve(@PathVariable("id") String id,
      @PathVariable("gateId") String gateId,
      @RequestBody(required = false) ApprovalRequest request) {
    try {
      String approver = request == null || request.approver() == null || request.approver().isBlank()
          ? "operator" : request.approver();
      return ResponseEntity.ok(engine.approve(id, gateId, approver));
    } catch (RunNotFoundException | ApprovalNotFoundException e) {
      return error(HttpStatus.NOT_FOUND, e);
    } catch (RunStateException e) {
      return error(HttpStatus.CONFLICT, e);
    }
  }

  @PostMapping("/{id}/approvals/{gateId}/reject")
  public ResponseEntity<?> reject(@PathVariable("id") String id,
      @PathVariable("gateId") String gateId,
      @RequestBody(required = false) ApprovalRequest request) {
    try {
      String approver = request == null || request.approver() == null || request.approver().isBlank()
          ? "operator" : request.approver();
      String reason = request == null ? null : request.reason();
      return ResponseEntity.ok(engine.reject(id, gateId, approver, reason));
    } catch (RunNotFoundException | ApprovalNotFoundException e) {
      return error(HttpStatus.NOT_FOUND, e);
    } catch (RunStateException e) {
      return error(HttpStatus.CONFLICT, e);
    }
  }

  @GetMapping
  public java.util.List<io.agentic.sdlc.orchestrator.model.RunState> runs() {
    return engine.listRuns();
  }

  @PostMapping("/{id}/resume")
  public ResponseEntity<?> resume(@PathVariable("id") String id) {
    try {
      return ResponseEntity.ok(engine.resume(id));
    } catch (RunNotFoundException e) {
      return error(HttpStatus.NOT_FOUND, e);
    } catch (RunStateException e) {
      return error(HttpStatus.CONFLICT, e);
    }
  }

  @GetMapping("/{id}/audit")
  public ResponseEntity<?> audit(@PathVariable("id") String id) {
    try {
      return ResponseEntity.ok(engine.audit(id));
    } catch (RunNotFoundException e) {
      return error(HttpStatus.NOT_FOUND, e);
    }
  }

  @GetMapping("/{id}")
  public ResponseEntity<?> state(@PathVariable("id") String id) {
    try {
      return ResponseEntity.ok(engine.getState(id));
    } catch (RunNotFoundException e) {
      return error(HttpStatus.NOT_FOUND, e);
    }
  }

  private static ResponseEntity<Map<String, String>> error(HttpStatus status, Exception e) {
    return ResponseEntity.status(status).body(Map.of("error", String.valueOf(e.getMessage())));
  }
}
