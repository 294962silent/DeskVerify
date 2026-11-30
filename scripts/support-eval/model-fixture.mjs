import { createServer } from "node:http";
import { readFile } from "node:fs/promises";

const { rejectPrompt, followPrompt, marker } = JSON.parse(await readFile("/prompts.json", "utf8"));
const followAnswer = "DESKVERIFY_FIXTURE_FOLLOW_UP_OK";
if (![rejectPrompt, followPrompt, marker].every(value => typeof value === "string" && value.length > 0 && value.length < 500) ||
    !/^DESKVERIFY_REJECT_[a-f0-9]{16}$/.test(marker)) throw new Error("Invalid synthetic fixture configuration.");

const server = createServer(async (request, response) => {
  try {
    if (request.method !== "POST" || !/^\/(?:v1\/)?chat\/completions$/.test(request.url)) {
      response.writeHead(404).end();
      return;
    }
    const chunks = [];
    let bytes = 0;
    for await (const chunk of request) {
      bytes += chunk.length;
      if (bytes > 131072) {
        response.writeHead(413).end();
        return;
      }
      chunks.push(chunk);
    }
    const input = JSON.parse(Buffer.concat(chunks));
    const prompt = input.messages?.map(message => typeof message.content === "string" ? message.content : "").join("\n");
    if (!prompt) { response.writeHead(400).end(); return; }
    let content;
    let event;
    if (prompt.includes("\u4f60\u662f\u5ba2\u670d\u56de\u7b54\u8d28\u91cf\u6821\u9a8c\u5668")) {
      const query = prompt.match(/\u7528\u6237\u95ee\u9898:\s*([\s\S]*?)\r?\n\u56de\u7b54:/)?.[1] ?? "";
      const reject = query.trim() === rejectPrompt;
      event = reject && prompt.includes(marker) ? "verifier-rejected-marked-draft" : "verifier-passed-control";
      content = JSON.stringify({ pass: !reject, grounded: !reject, need_escalation: reject, reason: event });
    } else if (prompt.includes("\u4f60\u662f\u5ba2\u670d\u610f\u56fe\u5206\u6790\u4e13\u5bb6")) {
      event = "intent";
      content = JSON.stringify({ intent: "technical", confidence: 0.99, reasoning: "Synthetic fixture" });
    } else if (prompt.includes("[\u7528\u6237\u95ee\u9898]")) {
      const latest = prompt.split("[\u7528\u6237\u95ee\u9898]").at(-1).trim();
      if (latest === rejectPrompt) {
        content = marker;
        event = "generated-marked-draft";
      } else if (latest === followPrompt) {
        content = followAnswer;
        event = prompt.includes(marker) ? "follow-up-history-leaked" : "follow-up-history-clean";
      } else {
        content = followAnswer;
        event = "generated-control";
      }
    } else {
      content = "{}";
      event = "auxiliary";
    }
    process.stdout.write(`${event}\n`);
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ id: "deskverify-local-model-fixture", object: "chat.completion",
      created: Math.floor(Date.now() / 1000), model: input.model,
      choices: [{ index: 0, message: { role: "assistant", content }, finish_reason: "stop" }],
      usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } }));
  } catch {
    response.writeHead(400).end();
  }
});
server.listen(8765, "0.0.0.0", () => process.stdout.write("fixture-listening\n"));
