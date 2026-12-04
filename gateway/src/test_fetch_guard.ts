import assert from "node:assert/strict";
import http from "node:http";
import { fetchPinned, isPrivateIp, safeFetchPublicText } from "./tools/index.js";

async function run(): Promise<void> {
  // Private, reserved and disguised addresses are refused.
  for (const ip of ["127.0.0.1", "10.1.2.3", "192.168.0.5", "100.97.1.2", "169.254.169.254", "0.0.0.0",
    "198.18.0.1", "224.0.0.1", "::1", "::", "fd00::1", "fe80::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "::ffff:7f00:1", "[::1]",
    "::127.0.0.1", "::7f00:1", "64:ff9b::7f00:1", "fe81::1", "febf::1", "fec0::1"]) {
    assert.ok(isPrivateIp(ip), `${ip} must be private`);
  }
  for (const ip of ["8.8.8.8", "1.1.1.1", "2606:4700:4700::1111"]) assert.ok(!isPrivateIp(ip), `${ip} is public`);

  // fetch_url never reaches loopback, by name or by mapped address.
  for (const url of ["http://127.0.0.1:9/", "http://localhost/", "http://[::ffff:127.0.0.1]/", "file:///etc/passwd"]) {
    let sentTo = "";
    const r = await safeFetchPublicText(url, (h) => (sentTo = h));
    assert.equal(r.ok, false, `${url} must be blocked`);
    assert.equal(sentTo, "", `${url}: a blocked request is not counted as sent`);
  }

  // The pinned request itself works and caps the body.
  const server = http.createServer((req, res) => {
    res.writeHead(200, { "Content-Type": "text/plain" });
    res.end(req.url === "/big" ? "x".repeat(2 * 1024 * 1024) : `host=${req.headers.host}`);
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", () => r()));
  const port = (server.address() as { port: number }).port;
  const small = await fetchPinned(new URL(`http://example.test:${port}/hi`), "127.0.0.1", 4);
  assert.equal(small.status, 200);
  assert.equal(small.body, `host=example.test:${port}`, "connects to the pinned address, keeps the Host name");
  const big = await fetchPinned(new URL(`http://example.test:${port}/big`), "127.0.0.1", 4);
  assert.ok(big.body.length <= 512 * 1024, `body capped (${big.body.length})`);
  server.close();
  console.log("FETCH GUARD TEST PASSED");
}

run().catch((err) => {
  console.error("FETCH GUARD TEST FAILED:", err);
  process.exit(1);
});
