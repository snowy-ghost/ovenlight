// The local relay with a Date on every answer, as the deployed relay's edge gives it: wrangler
// dev dates nothing, and the connector counts nothing from an undated answer. Everything else
// passes through as it came, both ways. Used by this folder's e2e.sh and the iPhone's.
//
//   node dated.mjs <listen-port> <upstream-port>
import http from "node:http";
import { pipeline } from "node:stream";

const [port, upstream] = process.argv.slice(2).map(Number);
// A connection per request: a pooled one the upstream has just closed would fail a request.
const agent = new http.Agent();

http.createServer((req, res) => {
  const up = http.request({ host: "127.0.0.1", port: upstream, method: req.method, path: req.url, headers: req.rawHeaders, agent }, (answer) => {
    // With no Date among them, the server adds its own. Connection and Keep-Alive say how the
    // upstream treats this proxy's connection, so the server sets the client's itself.
    const headers = [];
    for (let i = 0; i < answer.rawHeaders.length; i += 2) {
      if (!["date", "connection", "keep-alive"].includes(answer.rawHeaders[i].toLowerCase())) headers.push(answer.rawHeaders[i], answer.rawHeaders[i + 1]);
    }
    res.writeHead(answer.statusCode, answer.statusMessage, headers);
    pipeline(answer, res, () => {});
  });
  up.on("error", (err) => {
    if (res.headersSent) return res.destroy();
    res.writeHead(502, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ error: `no answer from 127.0.0.1:${upstream}: ${err.code ?? err.message}` }));
  });
  pipeline(req, up, () => {});
}).listen(port, "127.0.0.1");
