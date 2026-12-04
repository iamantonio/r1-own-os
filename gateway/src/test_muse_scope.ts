import assert from "node:assert/strict";
import { MuseVaultScope } from "./muse_scope.js";

const def = new MuseVaultScope(undefined);
for (const f of ["lists", "memos"]) assert.ok(def.allows(f), `default shares ${f}`);
for (const f of ["memory", "agents", "vision", "daily"]) assert.ok(!def.allows(f), `default keeps ${f} private`);
assert.equal(def.describe(), "lists, memos");
// Digests summarise every folder: readable only when everything is shared.
assert.ok(!new MuseVaultScope("lists,daily").allows("daily"), "naming daily is not enough");
assert.equal(new MuseVaultScope("daily").describe(), "no vault folders");

const all = new MuseVaultScope("*");
assert.ok(all.allows("memory") && all.allows("agents") && all.allows("daily"));
assert.equal(all.describe(), "every vault folder");

const none = new MuseVaultScope("none");
assert.ok(!none.allows("lists"));
assert.equal(none.describe(), "no vault folders");

const custom = new MuseVaultScope(" Lists , Vision ");
assert.ok(custom.allows("lists") && custom.allows("VISION") && !custom.allows("memos"));

console.log("MUSE VAULT SCOPE TEST PASSED");
