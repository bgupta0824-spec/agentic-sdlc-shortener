package io.agentic.sdlc.orchestrator;

import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.model.RunState;
import java.nio.file.Path;

/** Small command line front end for HITL approve/reject and status. */
public final class OrchestratorCli {

  private OrchestratorCli() {
  }

  public static void main(String[] args) {
    if (args.length < 1) {
      usage();
      System.exit(2);
      return;
    }
    GraphEngine engine = new GraphEngine(
        Path.of(System.getProperty("orchestrator.runs-dir", "runs")),
        Path.of(System.getProperty("orchestrator.services-dir", "services/url-shortener")),
        Path.of(System.getProperty("orchestrator.policy-file", "policy-pack/guardrails.yaml")));
    try {
      switch (args[0]) {
        case "approve" -> {
          requireArgs(args, 3);
          String approver = args.length > 3 ? args[3] : "cli-operator";
          print(engine.approve(args[1], args[2], approver));
        }
        case "reject" -> {
          requireArgs(args, 3);
          String reason = args.length > 3 ? args[3] : null;
          print(engine.reject(args[1], args[2], "cli-operator", reason));
        }
        case "status" -> {
          requireArgs(args, 2);
          print(engine.getState(args[1]));
        }
        case "resume" -> {
          requireArgs(args, 2);
          print(engine.resume(args[1]));
        }
        default -> {
          usage();
          System.exit(2);
        }
      }
    } catch (RuntimeException e) {
      System.err.println("ERROR: " + e.getMessage());
      System.exit(1);
    }
  }

  private static void requireArgs(String[] args, int count) {
    if (args.length < count) {
      usage();
      System.exit(2);
    }
  }

  private static void print(RunState state) {
    System.out.println("runId:          " + state.runId());
    System.out.println("status:         " + state.status());
    System.out.println("currentStage:   " + state.currentStage());
    System.out.println("planVersion:    " + state.planVersion());
    if (state.pendingApproval() != null) {
      System.out.println("pendingGateId:  " + state.pendingApproval().approvalId());
      System.out.println("pendingRules:   " + state.pendingApproval().ruleId());
      System.out.println("pendingReason:  " + state.pendingApproval().reason());
    }
  }

  private static void usage() {
    System.err.println("Usage:");
    System.err.println("  approve <runId> <gateId> [approver]");
    System.err.println("  reject  <runId> <gateId> [reason]");
    System.err.println("  status  <runId>");
    System.err.println("  resume  <runId>");
  }
}
