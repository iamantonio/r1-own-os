import assert from "node:assert/strict";
import { MuseVaultScope } from "./muse_scope.js";

const def = new MuseVaultScope(undefined);
for (const f of ["lists", "memos", "daily"]) assert.ok(def.allows(f), `default shares ${f}`);
for (const f of ["memory", "agents", "vision"]) assert.ok(!def.allows(f), `default keeps ${f} private`);
assert.equal(def.describe(), "lists, memos, daily");

const all = new MuseVaultScope("*");
assert.ok(all.allows("memory") && all.allows("agents"));
assert.equal(all.describe(), "every vault folder");

const none = new MuseVaultScope("none");
assert.ok(!none.allows("lists"));
assert.equal(none.describe(), "no vault folders");

const custom = new MuseVaultScope(" Lists , Vision ");
assert.ok(custom.allows("lists") && custom.allows("VISION") && !custom.allows("memos"));

console.log("MUSE VAULT SCOPE TEST PASSED");
