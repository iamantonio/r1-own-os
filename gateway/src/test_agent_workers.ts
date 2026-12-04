import assert from "node:assert/strict";
import { ToolRegistry } from "./tools/index.js";

// The queue_agent_job tool must tell the model which workers the Mac really
// has, so "use Antigravity" maps to the 'antigravity' worker instead of
// silently falling back to the default agent.
const describe = (workers?: string[]) => {
  const reg = new ToolRegistry({
    vault: {} as never,
    mcp: { listTools: () => [] } as never,
    enqueueAgentJob: () => ({}) as never,
    listWorkers: workers ? () => workers : undefined,
  });
  const decl = reg.getDeclarations().find((d) => d.name === "queue_agent_job")!;
  const props = (decl.parameters as { properties: Record<string, { description: string }> }).properties;
  return props.worker.description;
};

const live = describe(["default", "claude", "antigravity", "mac-control"]);
assert.ok(live.includes("'antigravity'") && live.includes("'claude'"), live);
assert.ok(describe().includes("e.g."), "falls back to examples with no bridge");
console.log("AGENT WORKERS TEST PASSED");
