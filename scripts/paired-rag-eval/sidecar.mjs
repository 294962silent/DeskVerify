import { createServer, request } from "node:http";
import { readFile } from "node:fs/promises";

const settings = JSON.parse(await readFile("/prompts.json", "utf8"));
const port = settings.port;
const capability = settings.capability;
if (!Number.isInteger(port) || port < 1024 || port > 65535 || !/^[a-f0-9]{64}$/.test(capability)) {
  throw new Error("Invalid private relay configuration.");
}
const server = createServer((incoming, response) => {
  if (incoming.method !== "POST" || !/^\/(?:v1\/)?chat\/completions$/.test(incoming.url) ||
      incoming.headers.authorization !== "Bearer deskverify-fixture-only") {
    response.writeHead(404).end();
    return;
  }
  const outbound = request({ hostname: "host.docker.internal", port, path: "/chat/completions",
    method: "POST", headers: { "Content-Type": "application/json", "X-Paired-Relay": capability },
    timeout: 28000 }, upstream => {
    response.writeHead(upstream.statusCode, { "Content-Type": "application/json" });
    upstream.pipe(response);
  });
  outbound.on("error", () => { if (!response.headersSent) response.writeHead(502); response.end(); });
  outbound.on("timeout", () => outbound.destroy());
  incoming.on("aborted", () => outbound.destroy());
  incoming.pipe(outbound);
});
server.requestTimeout = 30000;
server.listen(8765, "0.0.0.0");
